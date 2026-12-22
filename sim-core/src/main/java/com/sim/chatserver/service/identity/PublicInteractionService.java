package com.sim.chatserver.service.identity;

import java.net.URI;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import javax.sql.DataSource;

public final class PublicInteractionService {
    private static final String TEXT_CAPTURE_AUTHORIZATION_REQUIRES_APPROVAL_AWARE_VERIFICATION = "Capture authorization requires approval-aware verification";
    private static final String DIGEST_PATTERN = com.sim.chatserver.util.CommonLiteralConstants.REGEX_SHA256_HEX;
    private static final String TEXT_INVALID_CAPTURE_AUTHORIZATION_WINDOW = "Invalid capture authorization window";
    private static final String TEXT_PUBLICINTERACTION_CAPTUREAPPROVAL_ANONYMOUS_REDACTED = "PublicInteraction.CaptureApproval[anonymous,redacted]";

    private static final String INVALID_POLICY = "Invalid public interaction policy";
    private static final String INVALID_REQUEST = "Invalid public interaction request";
    private static final String PAGE_ORIGIN = "page_origin";
    private static final String HTTPS = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTPS;
    private static final String HTTP = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTP;
    private static final String LOCALHOST = com.sim.chatserver.util.CommonLiteralConstants.HOST_LOCALHOST;
    private static final String LOOPBACK = "127.0.0.1";
    private static final String LOOPBACK_IPV6 = "[::1]";
    private static final String REQUEST_REDACTED = "PublicInteraction.Request[redacted]";
    private static final String CONSENT_REDACTED = "PublicInteraction.ConsentInput[redacted]";
    private static final String EVENT_REDACTED = "PublicInteraction.Event[anonymous,redacted]";

    public enum Reason { DISABLED, ORIGIN, CONTEXT, CONSENT, RATE_LIMIT, CONFLICT, CAPACITY }

    public static final class Rejected extends IllegalStateException {
        private static final long serialVersionUID = -1932153260420039491L;
        private static final String REASON_FIELD = "reason";
        private Reason reason;

        public Rejected(Reason reason) {
            super(Objects.requireNonNull(reason).name());
            this.reason = reason;
        }

        public Reason reason() { return reason; }

        private void readObject(ObjectInputStream input) throws IOException, ClassNotFoundException {
            var fields = input.readFields();
            Object candidate = fields.get(REASON_FIELD, null);
            if (!(candidate instanceof Reason restored) || !restored.name().equals(getMessage())) {
                throw new InvalidObjectException(INVALID_REQUEST);
            }
            reason = restored;
        }
    }

    public record Limits(int maximumBodyBytes, Duration window, int requestsPerWindow,
            int requestsPerVisitor, int visitorSlots, int maximumStoredEvents) {
        public Limits {
            if (maximumBodyBytes < 256 || maximumBodyBytes > 65536 || !positiveSeconds(window)
                    || window.getSeconds() > 3600 || requestsPerWindow < 1 || requestsPerWindow > 100000
                    || requestsPerVisitor < 1 || requestsPerVisitor > requestsPerWindow
                    || visitorSlots < 1 || visitorSlots > requestsPerWindow
                    || maximumStoredEvents < 1 || maximumStoredEvents > 1000000) {
                throw new IllegalArgumentException(INVALID_POLICY);
            }
        }
    }

    public record Site(String id, String origin, ScopedIdentity.Grant grant, Set<String> fields,
            Duration retention, Limits limits) {
        public Site(String id, String origin, ScopedIdentity.Grant grant, Set<String> fields, Duration retention, Limits limits) {
            ScopedIdentity.token(id);
            this.grant = Objects.requireNonNull(grant);
            this.limits = Objects.requireNonNull(limits);
            this.fields = Set.copyOf(fields);
            if (!positiveSeconds(retention) || retention.getSeconds() > Integer.MAX_VALUE
                || !ScopedIdentity.CONTEXT_FIELDS.containsAll(this.fields)) {
                throw new IllegalArgumentException(INVALID_POLICY);
            }
            validateOrigin(origin);
            this.id = id; this.origin = origin; this.retention = retention;
        }

        String key() {
            return ScopedIdentityJdbcStore.key(id, origin, grant.upstreamKey(), grant.embedId(), grant.customerId());
        }

        void validate(Map<String, String> context) {
            var validationPolicy = new ScopedIdentityPolicy(true, retention, Duration.ZERO, Set.of(grant), Set.of(), fields, false);
            Map<String, String> snapshot = ScopedIdentity.contextSnapshot(context);
            validationPolicy.validateContext(snapshot);
            String suppliedOrigin = snapshot.get(PAGE_ORIGIN);
            if (suppliedOrigin != null && !origin.equals(suppliedOrigin)) {
                throw new IllegalArgumentException(INVALID_REQUEST);
            }
        }
    }

    public record Policy(boolean enabled, Map<String, Site> sites) {
        public Policy(boolean enabled, Map<String, Site> sites) {
            this.sites = Map.copyOf(sites);
            if (this.sites.size() > 128 || this.sites.entrySet().stream().anyMatch(entry -> !entry.getKey().equals(entry.getValue().id()))) {
                throw new IllegalArgumentException(INVALID_POLICY);
            }
            this.enabled = enabled;
        }

        public static Policy disabled() { return new Policy(false, Map.of()); }
    }

    public record Request(UUID eventId, UUID visitorId, UUID sessionId, String consentReceipt,
            Map<String, String> context) {
        public Request(UUID eventId, UUID visitorId, UUID sessionId, String consentReceipt, Map<String, String> context) {
            randomId(eventId);
            randomId(visitorId);
            randomId(sessionId);
            ScopedIdentity.identifier(consentReceipt, 4096);
            this.context = Map.copyOf(context);
            if (this.context.size() > ScopedIdentity.CONTEXT_FIELDS.size()) throw new IllegalArgumentException(INVALID_REQUEST);
            this.eventId = eventId; this.visitorId = visitorId; this.sessionId = sessionId; this.consentReceipt = consentReceipt;
        }

        @Override public String toString() { return REQUEST_REDACTED; }
    }

    public record ConsentInput(String siteId, String origin, ScopedIdentity.Grant grant, UUID eventId,
            UUID visitorId, UUID sessionId, String digest, String receipt, Instant now) {
        @Override public String toString() { return CONSENT_REDACTED; }
    }

    @FunctionalInterface
    public interface ConsentVerifier { boolean permits(ConsentInput input); }

    @FunctionalInterface
    public interface CaptureVerifier extends ConsentVerifier {
        CaptureApproval authorize(ConsentInput input);

        @Override default boolean permits(ConsentInput input) {
            throw new SecurityException(TEXT_CAPTURE_AUTHORIZATION_REQUIRES_APPROVAL_AWARE_VERIFICATION);
        }
    }

    public record CaptureApproval(String binding, Instant visitorIssuedAt, Instant visitorExpiresAt,
            Instant receiptIssuedAt, Instant receiptExpiresAt) {
        public CaptureApproval {
            visitorIssuedAt = Objects.requireNonNull(visitorIssuedAt);
            visitorExpiresAt = Objects.requireNonNull(visitorExpiresAt);
            receiptIssuedAt = Objects.requireNonNull(receiptIssuedAt);
            receiptExpiresAt = Objects.requireNonNull(receiptExpiresAt);
            if (binding == null || !binding.matches(DIGEST_PATTERN) || !visitorExpiresAt.isAfter(visitorIssuedAt)
                    || Duration.between(visitorIssuedAt, visitorExpiresAt).compareTo(Duration.ofDays(180)) > 0
                    || receiptIssuedAt.isBefore(visitorIssuedAt) || !receiptExpiresAt.isAfter(receiptIssuedAt)
                    || receiptExpiresAt.isAfter(visitorExpiresAt)
                    || Duration.between(receiptIssuedAt, receiptExpiresAt).compareTo(Duration.ofMinutes(5)) > 0) {
                throw new IllegalArgumentException(TEXT_INVALID_CAPTURE_AUTHORIZATION_WINDOW);
            }
        }

        public static CaptureApproval forInput(ConsentInput input, Instant visitorIssuedAt, Instant visitorExpiresAt,
                Instant receiptIssuedAt, Instant receiptExpiresAt) {
            return new CaptureApproval(captureBinding(input), visitorIssuedAt, visitorExpiresAt, receiptIssuedAt, receiptExpiresAt);
        }

        private boolean matches(ConsentInput input, Instant now) {
            return binding.equals(captureBinding(input)) && !now.isBefore(visitorIssuedAt) && now.isBefore(visitorExpiresAt)
                    && !now.isBefore(receiptIssuedAt) && now.isBefore(receiptExpiresAt);
        }

        @Override public String toString() { return TEXT_PUBLICINTERACTION_CAPTUREAPPROVAL_ANONYMOUS_REDACTED; }
    }

    private static String captureBinding(ConsentInput input) {
        return ScopedIdentityJdbcStore.key(input.siteId(), input.origin(), input.grant().upstreamKey(), input.grant().embedId(),
                input.grant().customerId(), input.eventId().toString(), input.visitorId().toString(), input.sessionId().toString(),
                input.digest(), input.receipt());
    }

    public record Result(boolean duplicate, Instant observedAt) {
        public Result(boolean duplicate, Instant observedAt) {
            this.duplicate = duplicate; this.observedAt = Objects.requireNonNull(observedAt);
        }
    }

    record Event(String siteKey, String siteId, ScopedIdentity.Grant grant, UUID eventId, UUID visitorId,
            UUID sessionId, Map<String, String> context, String digest, Instant observedAt,
            Instant expiresAt, boolean peerPresent) {
        Event(String siteKey, String siteId, ScopedIdentity.Grant grant, UUID eventId, UUID visitorId, UUID sessionId,
                Map<String, String> context, String digest, Instant observedAt, Instant expiresAt, boolean peerPresent) {
            this.context = Map.copyOf(context); this.siteKey = siteKey; this.siteId = siteId; this.grant = grant;
            this.eventId = eventId; this.visitorId = visitorId; this.sessionId = sessionId; this.digest = digest;
            this.observedAt = observedAt; this.expiresAt = expiresAt; this.peerPresent = peerPresent;
        }
        ScopedIdentity.Level level() { return ScopedIdentity.Level.ANONYMOUS; }
        @Override public String toString() { return EVENT_REDACTED; }
    }

    interface TransactionalCaptureVerifier extends CaptureVerifier {
        Result capture(DataSource expectedDataSource, ConsentInput input, CaptureWrite write) throws SQLException;
    }

    @FunctionalInterface
    interface CaptureWrite {
        Result insert(Connection connection, CaptureApproval approval) throws SQLException;
    }

    interface Repository {
        Result insert(Event event, int capacity) throws SQLException;

        default Result capture(TransactionalCaptureVerifier verifier, ConsentInput input,
                Function<CaptureApproval, Event> event, int capacity) throws SQLException {
            throw new Rejected(Reason.CONSENT);
        }
    }

    private final Repository repository;
    private final Policy policy;
    private final ConsentVerifier verifier;
    private final Clock clock;
    private final Map<String, Budget> budgets = new HashMap<>();

    public PublicInteractionService(DataSource dataSource, Policy policy, ConsentVerifier verifier, Clock clock) {
        this(new PublicInteractionJdbcStore(dataSource), policy, verifier, clock);
    }

    PublicInteractionService(Repository repository, Policy policy, ConsentVerifier verifier, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.policy = Objects.requireNonNull(policy);
        this.verifier = verifier;
        this.clock = Objects.requireNonNull(clock);
        policy.sites().forEach((id, site) -> budgets.put(id, new Budget(site.limits())));
    }

    public boolean enabledFor(String siteId) {
        return siteId != null && policy.enabled() && verifier != null && policy.sites().containsKey(siteId);
    }

    public boolean allowsOrigin(String siteId, String origin) {
        return approvedOrigin(siteId, origin) != null;
    }

    public String approvedOrigin(String siteId, String candidate) {
        if (siteId == null || !policy.enabled() || verifier == null) return null;
        Site site = policy.sites().get(siteId);
        return site != null && site.origin().equals(candidate) ? site.origin() : null;
    }

    public Submission begin(String siteId, String origin) {
        if (!enabledFor(siteId)) throw new Rejected(Reason.DISABLED);
        if (!allowsOrigin(siteId, origin)) throw new Rejected(Reason.ORIGIN);
        Site site = policy.sites().get(siteId);
        Budget budget = budgets.get(siteId);
        Instant windowStart = budget.admit(now());
        return new Submission(this, site, budget, windowStart);
    }

    public static final class Submission {
        private final PublicInteractionService service;
        private final Site site;
        private final Budget budget;
        private final Instant windowStart;
        private final AtomicBoolean consumed = new AtomicBoolean();

        private Submission(PublicInteractionService service, Site site, Budget budget, Instant windowStart) {
            this.service = service;
            this.site = site;
            this.budget = budget;
            this.windowStart = windowStart;
        }

        public int maximumBodyBytes() { return site.limits().maximumBodyBytes(); }

        public Result accept(Request request, boolean peerPresent) throws SQLException {
            if (!consumed.compareAndSet(false, true)) throw new Rejected(Reason.CONFLICT);
            try {
                site.validate(request.context());
            } catch (IllegalArgumentException | SecurityException error) {
                throw new Rejected(Reason.CONTEXT);
            }
            String digest = digest(site.key(), request);
            Instant beforeVerification = service.now();
            var input = new ConsentInput(site.id(), site.origin(), site.grant(), request.eventId(),
                    request.visitorId(), request.sessionId(), digest, request.consentReceipt(), beforeVerification);
            if (service.verifier instanceof TransactionalCaptureVerifier transactional) {
                try {
                    return service.repository.capture(transactional, input, approval -> {
                        if (approval == null || !approval.matches(input, service.now())) throw new Rejected(Reason.CONSENT);
                        return event(request, peerPresent, input, beforeVerification, approval);
                    }, site.limits().maximumStoredEvents());
                } catch (Rejected failure) {
                    throw failure;
                } catch (RuntimeException failure) {
                    throw new Rejected(Reason.CONSENT);
                }
            }
            CaptureApproval approval = null;
            try {
                if (service.verifier instanceof CaptureVerifier captureVerifier) {
                    approval = captureVerifier.authorize(input);
                    if (approval == null || !approval.matches(input, service.now())) throw new Rejected(Reason.CONSENT);
                } else if (!service.verifier.permits(input)) {
                    throw new Rejected(Reason.CONSENT);
                }
            } catch (RuntimeException error) {
                throw new Rejected(Reason.CONSENT);
            }
            return service.repository.insert(event(request, peerPresent, input, beforeVerification, approval),
                    site.limits().maximumStoredEvents());
        }

        private Event event(Request request, boolean peerPresent, ConsentInput input, Instant beforeVerification, CaptureApproval approval) {
            budget.visitor(request.visitorId(), windowStart, service.now());
            Instant observedAt = service.now();
            if (approval != null && !approval.matches(input, observedAt)) throw new Rejected(Reason.CONSENT);
            if (observedAt.isBefore(beforeVerification) || !observedAt.isBefore(windowStart.plus(site.limits().window()))) {
                throw new Rejected(Reason.RATE_LIMIT);
            }
                return new Event(site.key(), site.id(), site.grant(), request.eventId(),
                    request.visitorId(), request.sessionId(), request.context(), input.digest(), observedAt,
                    observedAt.plus(site.retention()), peerPresent);
        }
    }

    private static final class Budget {
        private final Limits limits;
        private final Map<UUID, Integer> visitors = new HashMap<>();
        private Instant start;
        private int requests;

        private Budget(Limits limits) { this.limits = limits; }

        synchronized Instant admit(Instant now) {
            if (start == null || !now.isBefore(start.plus(limits.window()))) {
                start = now;
                requests = 0;
                visitors.clear();
            }
            if (requests >= limits.requestsPerWindow()) throw new Rejected(Reason.RATE_LIMIT);
            requests++;
            return start;
        }

        synchronized void visitor(UUID visitorId, Instant expectedStart, Instant now) {
            if (!expectedStart.equals(start) || now.isBefore(start) || !now.isBefore(start.plus(limits.window()))) {
                throw new Rejected(Reason.RATE_LIMIT);
            }
            Integer count = visitors.get(visitorId);
            if (count == null && visitors.size() >= limits.visitorSlots()
                    || count != null && count >= limits.requestsPerVisitor()) throw new Rejected(Reason.RATE_LIMIT);
            visitors.put(visitorId, count == null ? 1 : count + 1);
        }
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }

    static String digest(String siteKey, Request request) {
        List<String> values = new ArrayList<>(List.of(siteKey, request.eventId().toString(),
                request.visitorId().toString(), request.sessionId().toString()));
        request.context().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            values.add(entry.getKey());
            values.add(entry.getValue());
        });
        return ScopedIdentityJdbcStore.key(values.toArray(String[]::new));
    }

    private static boolean positiveSeconds(Duration duration) {
        return duration != null && !duration.isNegative() && !duration.isZero() && duration.getNano() == 0;
    }

    private static void randomId(UUID id) {
        if (id == null || id.version() != 4 || id.variant() != 2) throw new IllegalArgumentException(INVALID_REQUEST);
    }

    private static void validateOrigin(String value) {
        try {
            URI uri = URI.create(value);
            boolean local = Set.of(LOCALHOST, LOOPBACK, LOOPBACK_IPV6).contains(uri.getHost());
            if (!(HTTPS.equals(uri.getScheme()) || HTTP.equals(uri.getScheme()) && local)
                    || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || !uri.getRawPath().isEmpty()
                    || uri.getPort() == 0 || uri.getPort() > 65535
                    || HTTPS.equals(uri.getScheme()) && uri.getPort() == 443
                    || HTTP.equals(uri.getScheme()) && uri.getPort() == 80
                    || !uri.getHost().equals(uri.getHost().toLowerCase(java.util.Locale.ROOT))
                    || !uri.toASCIIString().equals(value)) throw new IllegalArgumentException(INVALID_POLICY);
        } catch (IllegalArgumentException | NullPointerException error) {
            throw new IllegalArgumentException(INVALID_POLICY);
        }
    }
}