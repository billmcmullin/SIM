package com.sim.chatserver.web.profile;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.util.CommonLiteralConstants;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

public final class ContactIntakeService {
    private static final String INVALID = "Invalid bounded contact intake";
    private static final String DENIED = "Contact intake is disabled or not authorized";
    private static final Set<String> COUNTRIES = Set.of(Locale.getISOCountries());
    private static final String KEY_WORK_EMAIL = "work_email";
    private static final String KEY_COMPANY = "company";
    private static final String KEY_COMPANY_COUNTRY = "company_country";
    private static final String KEY_COMPANY_REGION = "company_region";
    private static final String KEY_PRODUCT_INTEREST = "product_interest";
    private static final String KEY_USE_CASE = "use_case";
    private static final String KEY_ASSISTANCE_INTEREST = "assistance_interest";
    private static final String SITE_ID_PATTERN = "[a-z0-9][a-z0-9_-]{0,63}";
    private static final String HTTP_SCHEME = "http";
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");
    private static final String DIGEST_PATTERN = CommonLiteralConstants.REGEX_SHA256_HEX;
    private static final String DIGEST_DOMAIN = "sim-contact-intake-v1";
    private static final String DIGEST_ALGORITHM = CommonLiteralConstants.DIGEST_SHA_256;
    private static final String DIGEST_UNAVAILABLE = "SHA-256 is required";
    private static final String REDACTED_SOURCE = "ContactIntake.Source[redacted]";
    private static final String REDACTED_REQUEST = "ContactIntake.Request[redacted]";
    private static final String REDACTED_INPUT = "ContactIntake.ConsentInput[redacted]";
    private static final String REDACTED_APPROVAL = "ContactIntake.Approval[redacted]";
    private static final String REDACTED_CHALLENGE = "ContactIntake.ConsentChallenge[redacted]";
    private static final String REDACTED_DRAFT = "ContactIntake.Draft[self-reported,review-only,redacted]";

    public enum Purpose { ASSISTANCE, MARKETING_FOLLOW_UP }
    public enum CrmAction { REVIEW_ONLY }
    public enum Field {
        NAME(CommonLiteralConstants.FIELD_NAME, 256), WORK_EMAIL(KEY_WORK_EMAIL, 254), COMPANY(KEY_COMPANY, 256),
        COMPANY_COUNTRY(KEY_COMPANY_COUNTRY, 2), COMPANY_REGION(KEY_COMPANY_REGION, 128),
        PRODUCT_INTEREST(KEY_PRODUCT_INTEREST, 256), USE_CASE(KEY_USE_CASE, 2048),
        ASSISTANCE_INTEREST(KEY_ASSISTANCE_INTEREST, 2048);

        private final String key;
        private final int maximumCharacters;
        Field(String key, int maximumCharacters) { this.key = key; this.maximumCharacters = maximumCharacters; }
        public String key() { return key; }
        public int maximumCharacters() { return maximumCharacters; }
    }
    private static final Map<String, Field> FIELDS = Arrays.stream(Field.values())
            .collect(Collectors.toUnmodifiableMap(Field::key, field -> field));

    public record Source(String siteId, String origin, ScopedIdentity.Grant grant) {
        public Source(String siteId, String origin, ScopedIdentity.Grant grant) {
            if (grant == null || siteId == null || !siteId.matches(SITE_ID_PATTERN)) throw new IllegalArgumentException(INVALID);
            bounded(origin, 2048);
            try {
                URI uri = URI.create(origin);
                String host = uri.getHost();
                boolean local = HTTP_SCHEME.equals(uri.getScheme()) && host != null && LOOPBACK_HOSTS.contains(host);
                if ((!CommonLiteralConstants.SCHEME_HTTPS.equals(uri.getScheme()) && !local) || host == null
                        || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                        || !uri.getRawPath().isEmpty() || uri.getPort() == 0 || uri.getPort() > 65535) {
                    throw new IllegalArgumentException(INVALID);
                }
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException(INVALID);
            }
            this.siteId = siteId;
            this.origin = origin;
            this.grant = grant;
        }
        @Override public String toString() { return REDACTED_SOURCE; }
    }

    public record Policy(boolean enabled, Set<Source> sources, Set<Field> fields,
            Set<Purpose> purposes, Duration receiptMaximumAge) {
        public Policy(boolean enabled, Set<Source> sources, Set<Field> fields, Set<Purpose> purposes, Duration receiptMaximumAge) {
            this.enabled = enabled;
            this.sources = Set.copyOf(sources);
            this.fields = Set.copyOf(fields);
            this.purposes = Set.copyOf(purposes);
            this.receiptMaximumAge = Objects.requireNonNull(receiptMaximumAge);
            if (this.sources.size() > 128 || receiptMaximumAge.isNegative() || receiptMaximumAge.getNano() != 0
                    || receiptMaximumAge.compareTo(Duration.ofHours(1)) > 0
                    || (enabled && (this.sources.isEmpty() || !this.fields.contains(Field.WORK_EMAIL)
                        || !this.purposes.contains(Purpose.ASSISTANCE) || receiptMaximumAge.isZero()))) {
                throw new IllegalArgumentException(INVALID);
            }
        }
        public static Policy disabled() { return new Policy(false, Set.of(), Set.of(), Set.of(), Duration.ZERO); }
    }

    public record Request(UUID submissionId, Map<String, String> fields, boolean assistanceOptIn,
            boolean marketingOptIn, boolean followUpRequested, String receipt) {
        public Request(UUID submissionId, Map<String, String> fields, boolean assistanceOptIn,
            boolean marketingOptIn, boolean followUpRequested, String receipt) {
            if (submissionId == null || submissionId.version() != 4 || submissionId.variant() != 2) throw new IllegalArgumentException(INVALID);
            this.submissionId = submissionId;
            this.fields = snapshot(fields);
            bounded(receipt, 4096);
            if (receipt.getBytes(StandardCharsets.UTF_8).length > 4096) throw new IllegalArgumentException(INVALID);
            this.assistanceOptIn = assistanceOptIn;
            this.marketingOptIn = marketingOptIn;
            this.followUpRequested = followUpRequested;
            this.receipt = receipt;
        }
        @Override public String toString() { return REDACTED_REQUEST; }
    }

    public record ConsentInput(Source source, UUID submissionId, String digest,
            Set<Purpose> purposes, String receipt, Instant now) {
        public ConsentInput(Source source, UUID submissionId, String digest, Set<Purpose> purposes, String receipt, Instant now) {
            this.source = source; this.submissionId = submissionId; this.digest = digest;
            this.purposes = Set.copyOf(purposes); this.receipt = receipt; this.now = now;
        }
        @Override public String toString() { return REDACTED_INPUT; }
    }

    public record Approval(Source source, UUID submissionId, String digest,
            Set<Purpose> purposes, Instant issuedAt, Instant expiresAt) {
        public Approval(Source source, UUID submissionId, String digest, Set<Purpose> purposes, Instant issuedAt, Instant expiresAt) {
            this.source = Objects.requireNonNull(source);
            this.submissionId = Objects.requireNonNull(submissionId);
            if (digest == null || !digest.matches(DIGEST_PATTERN)) throw new IllegalArgumentException(INVALID);
            this.digest = digest;
            this.purposes = Set.copyOf(purposes);
            if (issuedAt == null || expiresAt == null || !expiresAt.isAfter(issuedAt)) throw new IllegalArgumentException(INVALID);
            this.issuedAt = issuedAt; this.expiresAt = expiresAt;
        }
        @Override public String toString() { return REDACTED_APPROVAL; }
    }

    @FunctionalInterface
    public interface ReceiptVerifier { Approval verify(ConsentInput input); }

    public record ConsentChallenge(Source source, UUID submissionId, String digest, Set<Purpose> purposes) {
        public ConsentChallenge(Source source, UUID submissionId, String digest, Set<Purpose> purposes) {
            this.source = Objects.requireNonNull(source);
            if (submissionId == null || submissionId.version() != 4 || submissionId.variant() != 2
                || digest == null || !digest.matches(DIGEST_PATTERN)) throw new IllegalArgumentException(INVALID);
            this.submissionId = submissionId; this.digest = digest; this.purposes = Set.copyOf(purposes);
            if (!this.purposes.contains(Purpose.ASSISTANCE)) throw new IllegalArgumentException(INVALID);
        }
        @Override public String toString() { return REDACTED_CHALLENGE; }
    }

    public record Draft(Source source, UUID submissionId, Map<String, String> fields,
            Set<Purpose> purposes, boolean followUpRequested, Instant receivedAt, Instant consentIssuedAt) {
        public Draft(Source source, UUID submissionId, Map<String, String> fields, Set<Purpose> purposes,
                boolean followUpRequested, Instant receivedAt) {
            this(source, submissionId, fields, purposes, followUpRequested, receivedAt, null);
        }
        public Draft(Source source, UUID submissionId, Map<String, String> fields, Set<Purpose> purposes,
            boolean followUpRequested, Instant receivedAt, Instant consentIssuedAt) {
            this.source = Objects.requireNonNull(source);
            this.submissionId = Objects.requireNonNull(submissionId);
            this.fields = snapshot(fields);
            this.purposes = Set.copyOf(purposes);
            this.receivedAt = Objects.requireNonNull(receivedAt);
            this.followUpRequested = followUpRequested;
            if (consentIssuedAt != null && (consentIssuedAt.isAfter(receivedAt)
                    || Duration.between(consentIssuedAt, receivedAt).compareTo(Duration.ofHours(1)) > 0)) {
                throw new IllegalArgumentException(INVALID);
            }
            this.consentIssuedAt = consentIssuedAt;
        }
        public ScopedIdentity.Level level() { return ScopedIdentity.Level.SELF_REPORTED; }
        public CrmAction crmAction() { return CrmAction.REVIEW_ONLY; }
        @Override public String toString() { return REDACTED_DRAFT; }
    }

    private final Policy policy;
    private final ReceiptVerifier verifier;
    private final Clock clock;

    public ContactIntakeService(Policy policy, ReceiptVerifier verifier, Clock clock) {
        this.policy = Objects.requireNonNull(policy);
        this.verifier = verifier;
        this.clock = Objects.requireNonNull(clock);
    }

    Duration receiptMaximumAge() { return policy.receiptMaximumAge(); }

    public ConsentChallenge challenge(ScopedIdentity.Access access, Source source, Request request) {
        Set<Purpose> purposes = validateSubmission(access, source, request);
        return new ConsentChallenge(source, request.submissionId(), digest(source, request), purposes);
    }

    private Set<Purpose> validateSubmission(ScopedIdentity.Access access, Source source, Request request) {
        if (!policy.enabled() || verifier == null || access == null || source == null
                || access.role() != ScopedIdentity.Role.INTEGRATION || !policy.sources().contains(source)
                || !source.grant().customerId().equals(access.customerId())) throw new SecurityException(DENIED);
        if (request == null || !request.assistanceOptIn()) throw new SecurityException(DENIED);
        Set<Purpose> purposes = request.marketingOptIn()
                ? Set.of(Purpose.ASSISTANCE, Purpose.MARKETING_FOLLOW_UP) : Set.of(Purpose.ASSISTANCE);
        if (!policy.purposes().containsAll(purposes)) throw new SecurityException(DENIED);
        validate(request.fields());
        return purposes;
    }

    public Draft prepare(ScopedIdentity.Access access, Source source, Request request) {
        Set<Purpose> purposes = validateSubmission(access, source, request);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String digest = digest(source, request);
        Approval approval;
        try { approval = verifier.verify(new ConsentInput(source, request.submissionId(), digest, purposes, request.receipt(), now)); }
        catch (RuntimeException failure) { throw new SecurityException(DENIED); }
        Instant receivedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (approval == null || receivedAt.isBefore(now) || !approval.source().equals(source)
                || !approval.submissionId().equals(request.submissionId()) || !approval.digest().equals(digest)
                || !approval.purposes().equals(purposes) || approval.issuedAt().isAfter(receivedAt)
                || approval.issuedAt().isBefore(receivedAt.minus(policy.receiptMaximumAge()))
                || !approval.expiresAt().isAfter(receivedAt)) throw new SecurityException(DENIED);
        return new Draft(source, request.submissionId(), request.fields(), purposes, request.followUpRequested(), receivedAt, approval.issuedAt());
    }

    public Draft review(ScopedIdentity.Access reviewer, Draft draft) {
        if (!policy.enabled() || reviewer == null || draft == null || reviewer.role() != ScopedIdentity.Role.ADMIN
                || !policy.sources().contains(draft.source()) || !draft.source().grant().customerId().equals(reviewer.customerId())
                || !policy.purposes().containsAll(draft.purposes()) || draft.receivedAt().isAfter(clock.instant())) {
            throw new SecurityException(DENIED);
        }
        Map<String, String> visible = draft.fields().entrySet().stream()
                .filter(entry -> policy.fields().contains(FIELDS.get(entry.getKey())))
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
        return new Draft(draft.source(), draft.submissionId(), visible, draft.purposes(), draft.followUpRequested(), draft.receivedAt(), draft.consentIssuedAt());
    }

    private void validate(Map<String, String> fields) {
        if (!fields.containsKey(Field.WORK_EMAIL.key())) throw new IllegalArgumentException(INVALID);
        fields.forEach((key, value) -> {
            Field field = FIELDS.get(key);
            if (field == null || !policy.fields().contains(field)) throw new IllegalArgumentException(INVALID);
            bounded(value, field.maximumCharacters);
        });
        try {
            String email = fields.get(Field.WORK_EMAIL.key());
            InternetAddress[] addresses = InternetAddress.parse(email, true);
            if (addresses.length != 1 || addresses[0].isGroup() || addresses[0].getPersonal() != null
                    || !email.equals(addresses[0].getAddress())) throw new IllegalArgumentException(INVALID);
            addresses[0].validate();
        } catch (AddressException failure) { throw new IllegalArgumentException(INVALID); }
        String country = fields.get(Field.COMPANY_COUNTRY.key());
        if (country != null && !COUNTRIES.contains(country)) throw new IllegalArgumentException(INVALID);
    }

    private static Map<String, String> snapshot(Map<String, String> fields) {
        if (fields == null || fields.size() > FIELDS.size()) throw new IllegalArgumentException(INVALID);
        int bytes = 0;
        for (var entry : fields.entrySet()) {
            if (entry.getKey() == null || !FIELDS.containsKey(entry.getKey())) throw new IllegalArgumentException(INVALID);
            bounded(entry.getValue(), 2048);
            bytes += entry.getValue().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > 16384) throw new IllegalArgumentException(INVALID);
        }
        return Map.copyOf(fields);
    }

    private static void bounded(String value, int maximumCharacters) {
        if (value == null || value.isBlank() || !value.equals(value.strip()) || value.length() > maximumCharacters * 2
                || value.codePointCount(0, value.length()) > maximumCharacters
                || value.codePoints().anyMatch(Character::isISOControl) || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException(INVALID);
        }
    }

    private static String digest(Source source, Request request) {
        List<String> parts = new ArrayList<>(List.of(DIGEST_DOMAIN, source.siteId(), source.origin(),
                source.grant().upstreamKey(), source.grant().embedId(), source.grant().customerId(),
                request.submissionId().toString(), Boolean.toString(request.assistanceOptIn()),
                Boolean.toString(request.marketingOptIn()), Boolean.toString(request.followUpRequested())));
        new TreeMap<>(request.fields()).forEach((key, value) -> { parts.add(key); parts.add(value); });
        try {
            MessageDigest digest = MessageDigest.getInstance(DIGEST_ALGORITHM);
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(DIGEST_UNAVAILABLE); }
    }
}