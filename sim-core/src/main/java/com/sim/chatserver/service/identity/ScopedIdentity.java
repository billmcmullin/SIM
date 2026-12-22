package com.sim.chatserver.service.identity;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public final class ScopedIdentity {
    private static final String TEXT_INVALID_SCOPE_BOUND_IDENTITY_PROOF = "Invalid scope-bound identity proof";
    private static final String TEXT_SCOPEDIDENTITY_BOUNDPROOF_REDACTED = "ScopedIdentity.BoundProof[redacted]";

    private static final String PAGE_ORIGIN = "page_origin";
    private static final String PAGE_PATH = "page_path";
    private static final String LANGUAGE = "language";
    private static final String TIMEZONE = "timezone";
    private static final String BROWSER_FAMILY = "browser_family";
    private static final String DEVICE_CATEGORY = "device_category";
    private static final String GRANT_REDACTED = "ScopedIdentity.Grant[redacted]";
    private static final String SCOPE_REDACTED = "ScopedIdentity.Scope[redacted]";
    private static final String SUBJECT_REDACTED = "ScopedIdentity.Subject[redacted]";
    private static final String PROOF_REDACTED = "ScopedIdentity.Proof[redacted]";
    private static final String HTTPS_SCHEME = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTPS;
    private static final String INVALID_ISSUER = "Invalid issuer";
    private static final String ISSUER_REQUIRED = "Issuer must be a credential-free HTTPS identifier";
    private static final String ROLE_REQUIRED = "Role is required";
    private static final String ACCESS_PREFIX = "ScopedIdentity.Access[role=";
    private static final String LEVEL_REQUIRED = "Evidence level is required";
    private static final String OBSERVATION_AUTH_DENIED = "Observations cannot assert authenticated identity";
    private static final String OBSERVATION_TIME_REQUIRED = "Observation time is required";
    private static final String OBSERVATION_PREFIX = "ScopedIdentity.Observation[level=";
    private static final String SUBJECT_REQUIRED = "Subject is required";
    private static final String VERIFICATION_TIME_REQUIRED = "Verification time is required";
    private static final String VIEW_PREFIX = "ScopedIdentity.View[level=";
    private static final String ACTION_PREFIX = ",action=";
    private static final String AUDIT_PREFIX = "ScopedIdentity.Audit[action=";
    private static final String INVALID_EVENT = "Invalid scoped evidence event";
    private static final String PORTAL_VERIFICATION = "server_verified_portal";
    private static final String NO_VERIFICATION = "none";
    private static final String EVENT_PREFIX = "ScopedIdentity.Event[level=";
    private static final String CONTEXT_REQUIRED = "A bounded context map is required";
    private static final String UNSUPPORTED_FIELD = "Unsupported interaction field";
    private static final String TOKEN_PATTERN = "[A-Za-z0-9._-]{1,64}";
    private static final String TOKEN_REQUIRED = "A bounded source/reason token is required";
    private static final String UPSTREAM_PATTERN = com.sim.chatserver.util.CommonLiteralConstants.REGEX_SHA256_HEX;
    private static final String UPSTREAM_REQUIRED = "A canonical upstream key is required";
    private static final String INVALID_IDENTIFIER = "Invalid bounded opaque identifier";
    private static final String INVALID_ENCODING = "Invalid opaque identifier encoding";
    static final Set<String> CONTEXT_FIELDS = Set.of(PAGE_ORIGIN, PAGE_PATH, LANGUAGE, TIMEZONE,
            BROWSER_FAMILY, DEVICE_CATEGORY);

    private ScopedIdentity() {
    }

    public enum Level { ANONYMOUS, SELF_REPORTED, OBSERVED, INFERRED, AUTHENTICATED }
    public enum Role { ADMIN, ANALYST, INTEGRATION }
    public enum Action { OBSERVE, LINK, CORRECT, UNLINK }

    public record Grant(String upstreamKey, String embedId, String customerId) {
        public Grant {
            upstream(upstreamKey);
            identifier(embedId, 128);
            identifier(customerId, 128);
        }

        @Override public String toString() { return GRANT_REDACTED; }
    }

    public record Scope(String upstreamKey, String embedId, String customerId, String sessionId) {
        public Scope {
            upstream(upstreamKey);
            identifier(embedId, 128);
            identifier(customerId, 128);
            identifier(sessionId, 128);
        }

        public Grant grant() {
            return new Grant(upstreamKey, embedId, customerId);
        }

        @Override public String toString() { return SCOPE_REDACTED; }
    }

    public record Subject(String issuer, String customerId, String subjectId) {
        public Subject {
            identifier(issuer, 512);
            identifier(customerId, 128);
            identifier(subjectId, 128);
            try {
                URI uri = URI.create(issuer);
                if (!HTTPS_SCHEME.equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                        || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                        || uri.getPort() == 0 || uri.getPort() > 65535) {
                    throw new IllegalArgumentException(INVALID_ISSUER);
                }
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException(ISSUER_REQUIRED);
            }
        }

        @Override public String toString() { return SUBJECT_REDACTED; }
    }

    public record Access(String actorId, String customerId, Role role) {
        public Access(String actorId, String customerId, Role role) {
            identifier(actorId, 128);
            identifier(customerId, 128);
            this.actorId = actorId;
            this.customerId = customerId;
            this.role = Objects.requireNonNull(role, ROLE_REQUIRED);
        }

        @Override public String toString() { return ACCESS_PREFIX + role + ']'; }
    }

    public record Observation(Level level, String source, Instant observedAt, Map<String, String> context) {
        public Observation(Level level, String source, Instant observedAt, Map<String, String> context) {
            this.level = Objects.requireNonNull(level, LEVEL_REQUIRED);
            if (level == Level.AUTHENTICATED) {
                throw new IllegalArgumentException(OBSERVATION_AUTH_DENIED);
            }
            token(source);
            this.source = source;
            this.observedAt = Objects.requireNonNull(observedAt, OBSERVATION_TIME_REQUIRED);
            this.context = contextSnapshot(context);
        }

        @Override public String toString() { return OBSERVATION_PREFIX + level + ']'; }
    }

    public record Proof(Subject subject, String source, Instant verifiedAt) {
        public Proof(Subject subject, String source, Instant verifiedAt) {
            this.subject = Objects.requireNonNull(subject, SUBJECT_REQUIRED);
            token(source);
            this.source = source;
            this.verifiedAt = Objects.requireNonNull(verifiedAt, VERIFICATION_TIME_REQUIRED);
        }

        @Override public String toString() { return PROOF_REDACTED; }
    }

    public record BoundProof(Scope scope, Proof proof) {
        public BoundProof {
            scope = Objects.requireNonNull(scope);
            proof = Objects.requireNonNull(proof);
            if (!scope.customerId().equals(proof.subject().customerId())) {
                throw new IllegalArgumentException(TEXT_INVALID_SCOPE_BOUND_IDENTITY_PROOF);
            }
        }

        @Override public String toString() { return TEXT_SCOPEDIDENTITY_BOUNDPROOF_REDACTED; }
    }

    public record View(UUID eventId, Scope scope, Level level, Action action, Subject subject,
            String source, Instant observedAt, Instant verifiedAt, Instant expiresAt,
            Map<String, String> context, boolean subjectRedacted) {
        public View(UUID eventId, Scope scope, Level level, Action action, Subject subject, String source,
                Instant observedAt, Instant verifiedAt, Instant expiresAt, Map<String, String> context, boolean subjectRedacted) {
            this.context = Map.copyOf(context);
            this.eventId = eventId; this.scope = scope; this.level = level; this.action = action; this.subject = subject;
            this.source = source; this.observedAt = observedAt; this.verifiedAt = verifiedAt; this.expiresAt = expiresAt;
            this.subjectRedacted = subjectRedacted;
        }

        @Override public String toString() { return VIEW_PREFIX + level + ACTION_PREFIX + action + ']'; }
    }

    public record Audit(UUID eventId, Action action, String actorId, String reasonCode,
            Instant at, Instant expiresAt, UUID previousEventId) {
        @Override public String toString() { return AUDIT_PREFIX + action + ']'; }
    }

    record Event(UUID id, Scope scope, Level level, Action action, Subject subject, String source,
            Instant observedAt, Instant recordedAt, Instant verifiedAt, Instant expiresAt,
            Map<String, String> context, String actorId, String reasonCode, UUID previousEventId) {
        Event(UUID id, Scope scope, Level level, Action action, Subject subject, String source, Instant observedAt,
                Instant recordedAt, Instant verifiedAt, Instant expiresAt, Map<String, String> context,
                String actorId, String reasonCode, UUID previousEventId) {
            this.id = Objects.requireNonNull(id);
            this.scope = Objects.requireNonNull(scope);
            this.level = Objects.requireNonNull(level);
            this.action = Objects.requireNonNull(action);
            this.observedAt = Objects.requireNonNull(observedAt);
            this.recordedAt = Objects.requireNonNull(recordedAt);
            this.expiresAt = Objects.requireNonNull(expiresAt);
            token(source);
            token(reasonCode);
            identifier(actorId, 128);
            this.context = contextSnapshot(context);
            if (observedAt.isAfter(recordedAt) || !expiresAt.isAfter(observedAt)
                    || (verifiedAt != null && verifiedAt.isAfter(recordedAt))
                    || (level == Level.AUTHENTICATED ? subject == null || verifiedAt == null : subject != null || verifiedAt != null)
                    || (action == Action.OBSERVE && level == Level.AUTHENTICATED)
                    || ((action == Action.LINK || action == Action.CORRECT) && level != Level.AUTHENTICATED)
                    || (action == Action.UNLINK && level != Level.ANONYMOUS)
                    || ((action == Action.CORRECT || action == Action.UNLINK) && previousEventId == null)
                    || (subject != null && !subject.customerId().equals(scope.customerId()))) {
                throw new IllegalArgumentException(INVALID_EVENT);
            }
            this.subject = subject; this.source = source; this.verifiedAt = verifiedAt;
            this.actorId = actorId; this.reasonCode = reasonCode; this.previousEventId = previousEventId;
        }

        View view(boolean redacted, Set<String> approvedFields) {
            Map<String, String> visible = redacted ? Map.of() : context.entrySet().stream()
                .filter(entry -> approvedFields.contains(entry.getKey()))
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
            return new View(id, scope, level, action, redacted ? null : subject, source,
                observedAt, verifiedAt, expiresAt, visible,
                    redacted && subject != null);
        }

        String verificationMethod() {
            return level == Level.AUTHENTICATED ? PORTAL_VERIFICATION : NO_VERIFICATION;
        }

        @Override public String toString() { return EVENT_PREFIX + level + ACTION_PREFIX + action + ']'; }
    }

    static Map<String, String> contextSnapshot(Map<String, String> context) {
        if (context == null || context.size() > CONTEXT_FIELDS.size()) {
            throw new IllegalArgumentException(CONTEXT_REQUIRED);
        }
        for (var entry : context.entrySet()) {
            if (!CONTEXT_FIELDS.contains(entry.getKey())) {
                throw new IllegalArgumentException(UNSUPPORTED_FIELD);
            }
            identifier(entry.getValue(), 2048);
        }
        return Map.copyOf(context);
    }

    static void token(String value) {
        if (value == null || !value.matches(TOKEN_PATTERN)) {
            throw new IllegalArgumentException(TOKEN_REQUIRED);
        }
    }

    static void upstream(String value) {
        if (value == null || !value.matches(UPSTREAM_PATTERN)) {
            throw new IllegalArgumentException(UPSTREAM_REQUIRED);
        }
    }

    static void identifier(String value, int maximumBytes) {
        if (value == null || value.isBlank() || !value.equals(value.strip()) || value.length() > maximumBytes
                || value.getBytes(StandardCharsets.UTF_8).length > maximumBytes
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(INVALID_IDENTIFIER);
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (Character.isHighSurrogate(character)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) {
                    throw new IllegalArgumentException(INVALID_ENCODING);
                }
            } else if (Character.isLowSurrogate(character)) {
                throw new IllegalArgumentException(INVALID_ENCODING);
            }
        }
    }
}