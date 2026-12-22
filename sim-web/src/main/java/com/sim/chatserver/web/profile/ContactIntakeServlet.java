package com.sim.chatserver.web.profile;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.util.CommonLiteralConstants;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@WebServlet(name = "ContactIntakeServlet", urlPatterns = "/contact/intake/*")
public final class ContactIntakeServlet extends HttpServlet {
    private static final String TEXT_CONTACT_SUBMISSION_OUTCOME_UNAVAILABLE = "Contact submission outcome unavailable";

    private static final long serialVersionUID = 1L;
    private static final Logger LOG = Logger.getLogger(ContactIntakeServlet.class.getCanonicalName());
    private static final String IO_FAILURE = "Unable to complete contact intake response";
    private static final String INVALID_LIMITS = "Invalid bounded intake limits";
    private static final String TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
    private static final String VERSION_PATTERN = "[A-Za-z0-9._-]{1,64}";
    private static final String INVALID_AUTHORIZATION = "Invalid intake session authorization";
    private static final String AUTHORIZATION_REDACTED = "ContactIntake.Authorization[redacted]";
    public static final String BINDING_ATTRIBUTE = "com.sim.chatserver.contactIntake";
    public static final String AUTHORIZATION_ATTRIBUTE = "com.sim.chatserver.contactIntakeAuthorization";
    public static final String CSRF_HEADER = "X-CSRF-Token";
    public static final String CONSENT_VERSION_HEADER = "X-Consent-Version";
    private static final Set<String> CANDIDATE_FIELDS = Set.of("submission_id", "fields", "assistance_opt_in", "marketing_opt_in", "follow_up_requested");
    private static final ObjectReader REQUEST_JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(3).maxStringLength(4096).maxNumberLength(16).build())
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).reader();
            private static final ObjectWriter RESPONSE_JSON = new ObjectMapper().writer();

    public record Limits(int maximumBodyBytes, int maximumRequests, Duration window, int maximumPending) {
        public Limits(int maximumBodyBytes, int maximumRequests, Duration window, int maximumPending) {
            this.window = Objects.requireNonNull(window);
            if (maximumBodyBytes < 256 || maximumBodyBytes > 32768 || maximumRequests < 1 || maximumRequests > 1000
                    || maximumPending < 1 || maximumPending > 128 || window.isNegative() || window.isZero()
                    || window.getNano() != 0 || window.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalArgumentException(INVALID_LIMITS);
            }
            this.maximumBodyBytes = maximumBodyBytes;
            this.maximumRequests = maximumRequests;
            this.maximumPending = maximumPending;
        }
    }

    @FunctionalInterface
    public interface DraftSink { void retain(Authorization authorization, ContactIntakeService.Draft draft) throws SQLException; }

    private sealed interface IntakeBinding permits Binding, DurableBinding {
        boolean enabled();
        ContactIntakeService service();
        Limits limits();
        Clock clock();
    }

    public record Binding(boolean enabled, ContactIntakeService service, ContactConsentReceiptRegistry registry,
            DraftSink sink, Limits limits, Clock clock) implements IntakeBinding {
        public Binding(boolean enabled, ContactIntakeService service, ContactConsentReceiptRegistry registry,
                DraftSink sink, Limits limits, Clock clock) {
            this.service = Objects.requireNonNull(service); this.registry = Objects.requireNonNull(registry);
            this.sink = Objects.requireNonNull(sink); this.limits = Objects.requireNonNull(limits);
            this.clock = Objects.requireNonNull(clock); this.enabled = enabled;
        }
    }

    @FunctionalInterface
    public interface SubmissionGuard {
        void check(HttpServletRequest request, Authorization authorization, ContactIntakeService.Request submission);
    }

    public record DurableBinding(boolean enabled, ContactIntakeService service, ContactProfileJdbcStore store,
            Limits limits, Clock clock, Duration receiptValidity, SubmissionGuard submissionGuard) implements IntakeBinding {
        public DurableBinding(boolean enabled, ContactIntakeService service, ContactProfileJdbcStore store,
                Limits limits, Clock clock, Duration receiptValidity) {
            this(enabled, service, store, limits, clock, receiptValidity, (request, authorization, submission) -> { });
        }
        public DurableBinding(boolean enabled, ContactIntakeService service, ContactProfileJdbcStore store,
                Limits limits, Clock clock, Duration receiptValidity, SubmissionGuard submissionGuard) {
            this.service = Objects.requireNonNull(service); this.store = Objects.requireNonNull(store); this.limits = Objects.requireNonNull(limits);
            this.clock = Objects.requireNonNull(clock); this.receiptValidity = Objects.requireNonNull(receiptValidity);
            this.submissionGuard = Objects.requireNonNull(submissionGuard);
            this.enabled = enabled;
            if (receiptValidity.isNegative() || receiptValidity.isZero() || receiptValidity.getNano() != 0
                    || receiptValidity.compareTo(Duration.ofHours(1)) > 0
                    || enabled && receiptValidity.compareTo(service.receiptMaximumAge()) > 0) throw new IllegalArgumentException(INVALID_LIMITS);
        }
    }

    public static final class Authorization {
        private record Pending(byte[] tokenHash, Instant expiresAt) { }
        private final UUID ownerId;
        private final UUID receiptAuthorizationId = UUID.randomUUID();
        private final ScopedIdentity.Access backend;
        private final ContactIntakeService.Source source;
        private final String csrfToken;
        private final String consentVersion;
        private final Instant issuedAt;
        private final Instant expiresAt;
        private final Map<UUID, Pending> pending = new HashMap<>();
        private Instant lastSeen;
        private Instant windowStart;
        private int requests;
        private boolean invalidated;
        private byte[] sessionHash;

        public Authorization(UUID ownerId, ScopedIdentity.Access backend, ContactIntakeService.Source source,
                String csrfToken, String consentVersion, Instant issuedAt, Instant expiresAt) {
            this.ownerId = Objects.requireNonNull(ownerId); this.backend = Objects.requireNonNull(backend);
            this.source = Objects.requireNonNull(source);
            if (ownerId.version() != 4 || ownerId.variant() != 2 || backend.role() != ScopedIdentity.Role.INTEGRATION
                    || !source.grant().customerId().equals(backend.customerId()) || csrfToken == null
                    || !csrfToken.matches(TOKEN_PATTERN) || consentVersion == null
                    || !consentVersion.matches(VERSION_PATTERN) || issuedAt == null || expiresAt == null
                    || !expiresAt.isAfter(issuedAt) || expiresAt.isAfter(issuedAt.plus(Duration.ofHours(1)))) {
                throw new IllegalArgumentException(INVALID_AUTHORIZATION);
            }
            this.csrfToken = csrfToken; this.consentVersion = consentVersion;
            this.issuedAt = issuedAt; this.expiresAt = expiresAt;
        }

        public UUID ownerId() { return ownerId; }
        public UUID receiptAuthorizationId() { return receiptAuthorizationId; }
        public ScopedIdentity.Access backend() { return backend; }
        public ContactIntakeService.Source source() { return source; }
        public String consentVersion() { return consentVersion; }

        public synchronized void invalidate() { invalidated = true; pending.clear(); }

        private synchronized void admit(IntakeBinding binding, String sessionId) {
            bindSession(sessionId);
            Instant now = live(binding.clock());
            pending.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expiresAt()));
            if (windowStart == null || !now.isBefore(windowStart.plus(binding.limits().window()))) {
                windowStart = now; requests = 0;
            }
            if (requests >= binding.limits().maximumRequests()) throw new CapacityException();
            requests++;
        }

        private synchronized String issue(IntakeBinding binding, ContactIntakeService.Request request, String sessionId) throws SQLException {
            bindSession(sessionId);
            Instant now = live(binding.clock());
            pending.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expiresAt()));
            if (pending.size() >= binding.limits().maximumPending()) throw new CapacityException();
            String token;
            Duration validity;
            if (binding instanceof DurableBinding durable) {
                long remaining = Duration.between(now, expiresAt).getSeconds();
                if (remaining < 1) throw new SecurityException();
                validity = durable.receiptValidity().compareTo(Duration.ofSeconds(remaining)) < 0
                        ? durable.receiptValidity() : Duration.ofSeconds(remaining);
                token = durable.store().issueReceipt(backend, ownerId, receiptAuthorizationId, consentVersion,
                        durable.service().challenge(backend, source, request), validity);
                live(binding.clock());
            } else {
                Binding local = (Binding) binding;
                validity = local.registry().validity();
                token = local.registry().issue(backend, local.service().challenge(backend, source, request));
            }
            Instant expiry = now.plus(validity);
            pending.put(request.submissionId(), new Pending(hash(token), expiry.isBefore(expiresAt) ? expiry : expiresAt));
            return token;
        }

        private synchronized void submit(IntakeBinding binding, ContactIntakeService.Request request, String sessionId) throws SQLException {
            bindSession(sessionId);
            Instant now = live(binding.clock());
            Pending proof = pending.get(request.submissionId());
            if (proof == null || !now.isBefore(proof.expiresAt())
                    || !MessageDigest.isEqual(proof.tokenHash(), hash(request.receipt()))) throw new SecurityException();
            if (binding instanceof DurableBinding durable) {
                if (!durable.store().submitReceipt(backend, source, ownerId, receiptAuthorizationId, consentVersion, request)) {
                    throw new SQLException(TEXT_CONTACT_SUBMISSION_OUTCOME_UNAVAILABLE);
                }
                pending.remove(request.submissionId());
            } else {
                Binding local = (Binding) binding;
                var draft = local.service().prepare(backend, source, request);
                pending.remove(request.submissionId());
                local.sink().retain(this, draft);
            }
        }

        private Instant live(Clock clock) {
            Instant now = clock.instant();
            if (invalidated || now.isBefore(issuedAt) || !now.isBefore(expiresAt)
                    || lastSeen != null && now.isBefore(lastSeen)) throw new SecurityException();
            lastSeen = now;
            return now;
        }

        private void bindSession(String sessionId) {
            if (sessionId == null || sessionId.isBlank() || sessionId.length() > 256) throw new SecurityException();
            byte[] candidate = hash(sessionId);
            if (sessionHash != null && !MessageDigest.isEqual(sessionHash, candidate)) throw new SecurityException();
            if (sessionHash == null) sessionHash = candidate;
        }

        @Override public String toString() { return AUTHORIZATION_REDACTED; }
    }

    private static final class CapacityException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    @Override protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader(CommonLiteralConstants.HEADER_CACHE_CONTROL, CommonLiteralConstants.CACHE_CONTROL_NO_STORE);
        response.setHeader(CommonLiteralConstants.HEADER_X_CONTENT_TYPE_OPTIONS, CommonLiteralConstants.VALUE_NOSNIFF);
        response.setHeader(CommonLiteralConstants.HEADER_REFERRER_POLICY, CommonLiteralConstants.REFERRER_POLICY_NO_REFERRER);
        response.setHeader(CommonLiteralConstants.HEADER_CONTENT_SECURITY_POLICY, "default-src 'none'; frame-ancestors 'none'; base-uri 'none'");
        Object configured = getServletContext().getAttribute(BINDING_ATTRIBUTE);
        if (!(configured instanceof IntakeBinding binding) || !binding.enabled()) { error(response, 404, CommonLiteralConstants.VALUE_DISABLED); return; }
        String path = request.getPathInfo();
        if (!"/receipt".equals(path) && !"/submit".equals(path)) { error(response, 404, "not_found"); return; }
        if (!CommonLiteralConstants.HTTP_METHOD_POST.equals(request.getMethod())) {
            response.setHeader("Allow", CommonLiteralConstants.HTTP_METHOD_POST); error(response, 405, "method_not_allowed"); return;
        }
        try {
            var session = request.getSession(false);
            Object state = session == null ? null : session.getAttribute(AUTHORIZATION_ATTRIBUTE);
            if (!(state instanceof Authorization authorization)) { error(response, 401, "unauthorized"); return; }
            String origin = singleHeader(request, "Origin");
            String csrf = singleHeader(request, CSRF_HEADER);
            String version = singleHeader(request, CONSENT_VERSION_HEADER);
            String fetchSite = request.getHeader("Sec-Fetch-Site");
            if (!authorization.source.origin().equals(origin) || csrf == null || !csrf.matches(TOKEN_PATTERN)
                    || !MessageDigest.isEqual(authorization.csrfToken.getBytes(StandardCharsets.US_ASCII), csrf.getBytes(StandardCharsets.US_ASCII))
                    || !authorization.consentVersion.equals(version) || fetchSite != null && !"same-origin".equals(fetchSite)
                    || request.getHeader("Authorization") != null) { error(response, 403, CommonLiteralConstants.ERROR_FORBIDDEN); return; }
            if (request.getQueryString() != null) { error(response, 400, "invalid_request"); return; }
            authorization.admit(binding, session.getId());
            String media = request.getContentType();
            String encoding = request.getCharacterEncoding();
                if (media == null || !CommonLiteralConstants.CONTENT_TYPE_APPLICATION_JSON.equalsIgnoreCase(media.split(";", 2)[0].trim())
                    || encoding != null && !StandardCharsets.UTF_8.name().equalsIgnoreCase(encoding) || request.getHeader("Content-Encoding") != null) {
                error(response, 415, "unsupported_media_type"); return;
            }
            int maximum = binding.limits().maximumBodyBytes();
            if (request.getContentLengthLong() > maximum) { error(response, 413, "payload_too_large"); return; }
            byte[] bytes = request.getInputStream().readNBytes(maximum + 1);
            if (bytes.length > maximum) { error(response, 413, "payload_too_large"); return; }
            boolean receipt = "/receipt".equals(path);
            ContactIntakeService.Request candidate;
            try { candidate = parse(bytes, !receipt); }
            catch (IllegalArgumentException failure) { error(response, 400, "invalid_request"); return; }
            if (session.getAttribute(AUTHORIZATION_ATTRIBUTE) != authorization) throw new SecurityException();
            if (binding instanceof DurableBinding durable) durable.submissionGuard().check(request, authorization, candidate);
            if (receipt) write(response, 201, Map.of("receipt", authorization.issue(binding, candidate, session.getId())));
            else { authorization.submit(binding, candidate, session.getId()); write(response, 202, Map.of(CommonLiteralConstants.KEY_STATUS, "prepared")); }
        } catch (CapacityException failure) { error(response, 429, "rate_or_capacity"); }
        catch (SecurityException failure) { error(response, 403, CommonLiteralConstants.ERROR_FORBIDDEN); }
        catch (IllegalArgumentException failure) { error(response, 400, "invalid_request"); }
        catch (SQLException | IOException | RuntimeException failure) { error(response, 503, CommonLiteralConstants.VALUE_UNAVAILABLE); }
    }

    private static ContactIntakeService.Request parse(byte[] bytes, boolean withReceipt) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode root = REQUEST_JSON.readTree(text);
            if (root == null || !root.isObject() || root.size() != CANDIDATE_FIELDS.size() + (withReceipt ? 1 : 0)) throw new IllegalArgumentException();
            var names = root.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (!CANDIDATE_FIELDS.contains(name) && !(withReceipt && "consent_receipt".equals(name))) throw new IllegalArgumentException();
            }
            JsonNode fields = root.get("fields");
            if (fields == null || !fields.isObject() || fields.size() > ContactIntakeService.Field.values().length) throw new IllegalArgumentException();
            Map<String, String> claims = new HashMap<>();
            for (var entry : fields.properties()) {
                if (!entry.getValue().isTextual()) throw new IllegalArgumentException();
                claims.put(entry.getKey(), entry.getValue().textValue());
            }
            String id = text(root, "submission_id");
            UUID submissionId = UUID.fromString(id);
            if (!submissionId.toString().equals(id)) throw new IllegalArgumentException();
            return new ContactIntakeService.Request(submissionId, claims, bool(root, "assistance_opt_in"), bool(root, "marketing_opt_in"),
                    bool(root, "follow_up_requested"), withReceipt ? text(root, "consent_receipt") : "challenge-only");
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Invalid bounded contact JSON");
        }
    }

    private static String text(JsonNode root, String name) {
        JsonNode value = root.get(name);
        if (value == null || !value.isTextual()) throw new IllegalArgumentException();
        return value.textValue();
    }

    private static boolean bool(JsonNode root, String name) {
        JsonNode value = root.get(name);
        if (value == null || !value.isBoolean()) throw new IllegalArgumentException();
        return value.booleanValue();
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (values == null || !values.hasMoreElements()) return null;
        String value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }

    private static byte[] hash(String token) {
        try { return MessageDigest.getInstance(CommonLiteralConstants.DIGEST_SHA_256).digest(token.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("Required receipt digest unavailable"); }
    }

    private static void error(HttpServletResponse response, int status, String code) {
        if (!response.isCommitted()) write(response, status, Map.of(CommonLiteralConstants.KEY_STATUS, CommonLiteralConstants.KEY_ERROR, CommonLiteralConstants.KEY_CODE, code));
    }

    private static void write(HttpServletResponse response, int status, Map<String, String> body) {
        response.setStatus(status); response.setCharacterEncoding(StandardCharsets.UTF_8.name()); response.setContentType("application/json;charset=UTF-8");
        try {
            response.getWriter().write(RESPONSE_JSON.writeValueAsString(body));
        } catch (IOException failure) {
            LOG.warning(IO_FAILURE);
            if (!response.isCommitted()) response.setStatus(status >= HttpServletResponse.SC_BAD_REQUEST ? status : HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        }
    }

    private void readObject(ObjectInputStream input) throws IOException {
        throw new InvalidObjectException("Contact intake serialization is disabled");
    }
}