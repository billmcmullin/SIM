package com.sim.chatserver.web.profile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.util.CommonLiteralConstants;

public final class ContactConsentReceiptRegistry implements ContactIntakeService.ReceiptVerifier {
    private static final String DENIED = "Contact consent receipt unavailable or not authorized";
    private static final String INVALID_CONFIGURATION = "Invalid bounded receipt configuration";
    private static final String TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
    private static final String HASH_ALGORITHM = CommonLiteralConstants.DIGEST_SHA_256;
    private static final String HASH_UNAVAILABLE = "Required receipt digest unavailable";
    private static final String REDACTED = "ContactConsentReceiptRegistry[redacted]";

    public record Configuration(boolean enabled, Set<ContactIntakeService.Source> sources,
            int capacity, Duration validity) {
        public Configuration(boolean enabled, Set<ContactIntakeService.Source> sources, int capacity, Duration validity) {
            this.sources = Set.copyOf(sources);
            this.validity = Objects.requireNonNull(validity);
            if (this.sources.size() > 128 || capacity < 0 || capacity > 4096 || validity.isNegative()
                    || validity.getNano() != 0 || validity.compareTo(Duration.ofHours(1)) > 0
                    || (enabled && (this.sources.isEmpty() || capacity == 0 || validity.isZero()))) {
                throw new IllegalArgumentException(INVALID_CONFIGURATION);
            }
            this.enabled = enabled; this.capacity = capacity;
        }
        public static Configuration disabled() { return new Configuration(false, Set.of(), 0, Duration.ZERO); }
    }

    private record Key(ContactIntakeService.Source source, UUID submissionId) { }

    private static final class Entry {
        final ContactIntakeService.ConsentChallenge challenge;
        final Instant issuedAt;
        final Instant expiresAt;
        String tokenHash;
        Entry(ContactIntakeService.ConsentChallenge challenge, Instant issuedAt, Instant expiresAt, String tokenHash) {
            this.challenge = challenge; this.issuedAt = issuedAt; this.expiresAt = expiresAt; this.tokenHash = tokenHash;
        }
    }

    private final Configuration configuration;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<Key, Entry> reservations = new HashMap<>();
    private final Map<String, Entry> activeTokens = new HashMap<>();
    private Instant lastSeen;

    public ContactConsentReceiptRegistry(Configuration configuration, Clock clock) {
        this.configuration = Objects.requireNonNull(configuration);
        this.clock = Objects.requireNonNull(clock);
    }

    public Duration validity() { return configuration.validity(); }

    public synchronized String issue(ScopedIdentity.Access backend, ContactIntakeService.ConsentChallenge challenge) {
        if (challenge == null) throw new SecurityException(DENIED);
        authorize(backend, challenge.source());
        Instant now = now();
        prune(now);
        Key key = new Key(challenge.source(), challenge.submissionId());
        if (reservations.containsKey(key) || reservations.size() >= configuration.capacity()) throw new SecurityException(DENIED);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String tokenHash = hash(token);
        if (activeTokens.containsKey(tokenHash)) throw new SecurityException(DENIED);
        Instant issuedAt = now.truncatedTo(ChronoUnit.MICROS);
        Entry entry = new Entry(challenge, issuedAt, issuedAt.plus(configuration.validity()), tokenHash);
        reservations.put(key, entry);
        activeTokens.put(tokenHash, entry);
        return token;
    }

    @Override public synchronized ContactIntakeService.Approval verify(ContactIntakeService.ConsentInput input) {
        if (!configuration.enabled() || input == null || input.receipt() == null
                || !input.receipt().matches(TOKEN_PATTERN)) return null;
        Instant now = now();
        prune(now);
        Entry entry = activeTokens.get(hash(input.receipt()));
        if (entry == null || !entry.challenge.source().equals(input.source())
                || !entry.challenge.submissionId().equals(input.submissionId())
                || !entry.challenge.digest().equals(input.digest())
                || !entry.challenge.purposes().equals(input.purposes())) return null;
        activeTokens.remove(entry.tokenHash);
        entry.tokenHash = null;
        return new ContactIntakeService.Approval(entry.challenge.source(), entry.challenge.submissionId(),
                entry.challenge.digest(), entry.challenge.purposes(), entry.issuedAt, entry.expiresAt);
    }

    public synchronized void revoke(ScopedIdentity.Access backend, ContactIntakeService.Source source, UUID submissionId) {
        authorize(backend, source);
        if (submissionId == null) throw new SecurityException(DENIED);
        Instant now = now();
        prune(now);
        Entry entry = reservations.get(new Key(source, submissionId));
        if (entry != null && entry.tokenHash != null) {
            activeTokens.remove(entry.tokenHash);
            entry.tokenHash = null;
        }
    }

    private void authorize(ScopedIdentity.Access backend, ContactIntakeService.Source source) {
        if (!configuration.enabled() || backend == null || source == null
                || backend.role() != ScopedIdentity.Role.INTEGRATION || !configuration.sources().contains(source)
                || !source.grant().customerId().equals(backend.customerId())) throw new SecurityException(DENIED);
    }

    private Instant now() {
        Instant now = clock.instant();
        if (lastSeen != null && now.isBefore(lastSeen)) throw new SecurityException(DENIED);
        lastSeen = now;
        return now;
    }

    private void prune(Instant now) {
        reservations.entrySet().removeIf(record -> {
            Entry entry = record.getValue();
            if (now.isBefore(entry.expiresAt)) return false;
            if (entry.tokenHash != null) activeTokens.remove(entry.tokenHash);
            return true;
        });
    }

    private static String hash(String token) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance(HASH_ALGORITHM).digest(token.getBytes(StandardCharsets.US_ASCII))); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(HASH_UNAVAILABLE); }
    }

    @Override public String toString() { return REDACTED; }
}