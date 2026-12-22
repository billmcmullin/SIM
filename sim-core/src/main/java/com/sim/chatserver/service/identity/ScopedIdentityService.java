package com.sim.chatserver.service.identity;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import javax.sql.DataSource;

public final class ScopedIdentityService {
    private static final String TEXT_IDENTITY_VERIFICATION_REQUIRES_AN_EXPECTED_CHAT_SCOPE = "Identity verification requires an expected chat scope";

    private static final Logger LOG = Logger.getLogger(ScopedIdentityService.class.getCanonicalName());
    private static final String STORAGE_BUSY = "Scoped identity storage is busy; no new evidence was committed";
    private static final String OBSERVATION_REASON = "observation";
    private static final String VERIFIED_ROLE = "VERIFIED_ROLE";
    private static final String VERIFIED_REASON = "server-verified";
    private static final String REVIEW_ROLE = "REVIEW_ROLE";
    private static final String EXPECTED_EVENT_REQUIRED = "Expected reviewed event is required";
    private static final String REVIEW_SOURCE = "operator-review";
    private static final String EVIDENCE_TIME_REQUIRED = "An existing evidence time is required";
    private static final String AUDIT_ROLE = "AUDIT_ROLE";
    private static final String INVALID_AUDIT_LIMIT = "Audit limit must be between 1 and 100";
    private static final String PURGE_ROLE_OR_DISABLED = "PURGE_ROLE_OR_DISABLED";
    private static final String PURGE_CUSTOMER = "PURGE_CUSTOMER";
    private static final String VERIFIER_DENIED = "VERIFIER";
    private static final String NEWER_ATTRIBUTION = "A newer scoped attribution is already recorded";
    private static final String REVIEW_MISMATCH = "Scoped attribution changed; reviewed event no longer matches";
    private static final String ANONYMOUS_LINK_POLICY = "ANONYMOUS_LINK_POLICY";
    private static final String CORRECTION_REQUIRED = "A different external subject requires reviewed correction";
    private static final String POLICY_OR_SCOPE = "POLICY_OR_SCOPE";
    private static final String OUTSIDE_RETENTION = "Evidence is future-dated or outside retention";
    private static final String DENIAL_LOG = "Scoped identity request denied: {0}";
    private static final String DENIAL_PREFIX = "Scoped identity request denied: ";

    public static final class BusyException extends IllegalStateException {
        public BusyException() {
            super(STORAGE_BUSY);
        }
    }

    @FunctionalInterface
    public interface Verifier {
        ScopedIdentity.Proof verify(String assertion, Instant now);
    }

    @FunctionalInterface
    public interface ScopedVerifier extends Verifier {
        ScopedIdentity.BoundProof verify(String assertion, ScopedIdentity.Scope scope, Instant now);

        @Override default ScopedIdentity.Proof verify(String assertion, Instant now) {
            throw new SecurityException(TEXT_IDENTITY_VERIFICATION_REQUIRES_AN_EXPECTED_CHAT_SCOPE);
        }
    }

    interface Repository {
        ScopedIdentity.Event append(ScopedIdentity.Event event, UUID expected, boolean allowAnonymous) throws SQLException;
        Optional<ScopedIdentity.Event> find(ScopedIdentity.Scope scope, Instant asOf) throws SQLException;
        List<ScopedIdentity.Audit> audit(ScopedIdentity.Scope scope, int limit, Instant now) throws SQLException;
        int purge(Set<ScopedIdentity.Grant> grants, Instant now, Instant cutoff) throws SQLException;
    }

    private final Repository repository;
    private final ScopedIdentityPolicy policy;
    private final Verifier verifier;
    private final Clock clock;

    public ScopedIdentityService(DataSource dataSource, ScopedIdentityPolicy policy, Verifier verifier, Clock clock) {
        this(new ScopedIdentityJdbcStore(dataSource), policy, verifier, clock);
    }

    ScopedIdentityService(Repository repository, ScopedIdentityPolicy policy, Verifier verifier, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.policy = Objects.requireNonNull(policy);
        this.verifier = verifier;
        this.clock = Objects.requireNonNull(clock);
    }

    public ScopedIdentity.View observe(ScopedIdentity.Access access, ScopedIdentity.Scope scope,
            ScopedIdentity.Observation observation) throws SQLException {
        authorize(access, scope, true);
        policy.validateContext(observation.context());
        Instant now = now();
        Instant observedAt = observation.observedAt().truncatedTo(ChronoUnit.MICROS);
        Instant expires = expires(observedAt, now);
        var event = new ScopedIdentity.Event(UUID.randomUUID(), scope, observation.level(), ScopedIdentity.Action.OBSERVE,
            null, observation.source(), observedAt, now, null, expires,
                observation.context(), access.actorId(), OBSERVATION_REASON, null);
        return repository.append(event, null, policy.allowAnonymousLinking()).view(false, policy.fields());
    }

    public ScopedIdentity.View authenticate(ScopedIdentity.Access access, ScopedIdentity.Scope scope,
            String assertion, Map<String, String> context) throws SQLException {
        authorize(access, scope, true);
        if (access.role() != ScopedIdentity.Role.INTEGRATION) throw denied(VERIFIED_ROLE);
        policy.validateContext(context);
        return verified(access, scope, assertion, context, ScopedIdentity.Action.LINK, null, VERIFIED_REASON);
    }

    public ScopedIdentity.View correct(ScopedIdentity.Access access, ScopedIdentity.Scope scope,
            String assertion, UUID expectedEvent, String reasonCode) throws SQLException {
        authorize(access, scope, true);
        if (access.role() != ScopedIdentity.Role.ADMIN) throw denied(REVIEW_ROLE);
        if (expectedEvent == null) throw new IllegalArgumentException(EXPECTED_EVENT_REQUIRED);
        ScopedIdentity.token(reasonCode);
        return verified(access, scope, assertion, Map.of(), ScopedIdentity.Action.CORRECT, expectedEvent, reasonCode);
    }

    public ScopedIdentity.View unlink(ScopedIdentity.Access access, ScopedIdentity.Scope scope,
            UUID expectedEvent, String reasonCode) throws SQLException {
        authorize(access, scope, true);
        if (access.role() != ScopedIdentity.Role.ADMIN) throw denied(REVIEW_ROLE);
        if (expectedEvent == null) throw new IllegalArgumentException(EXPECTED_EVENT_REQUIRED);
        ScopedIdentity.token(reasonCode);
        Instant now = now();
        var event = new ScopedIdentity.Event(UUID.randomUUID(), scope, ScopedIdentity.Level.ANONYMOUS,
                ScopedIdentity.Action.UNLINK, null, REVIEW_SOURCE, now, now, null,
                expires(now, now), Map.of(), access.actorId(), reasonCode, expectedEvent);
        return repository.append(event, expectedEvent, policy.allowAnonymousLinking()).view(false, policy.fields());
    }

    public Optional<ScopedIdentity.View> find(ScopedIdentity.Access access, ScopedIdentity.Scope scope,
            Instant asOf) throws SQLException {
        authorize(access, scope, false);
        Instant now = now();
        if (asOf == null) throw new IllegalArgumentException(EVIDENCE_TIME_REQUIRED);
        Instant effectiveTime = asOf.truncatedTo(ChronoUnit.MICROS);
        if (effectiveTime.isAfter(now)) throw new IllegalArgumentException(EVIDENCE_TIME_REQUIRED);
        return repository.find(scope, effectiveTime).filter(event -> event.expiresAt().isAfter(now)
                && event.observedAt().plus(policy.retention()).isAfter(now))
                .map(event -> event.view(access.role() == ScopedIdentity.Role.ANALYST, policy.fields()));
    }

    public List<ScopedIdentity.Audit> audit(ScopedIdentity.Access access, ScopedIdentity.Scope scope,
            int limit) throws SQLException {
        authorize(access, scope, false);
        if (access.role() != ScopedIdentity.Role.ADMIN) throw denied(AUDIT_ROLE);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException(INVALID_AUDIT_LIMIT);
        Instant now = now();
        return repository.audit(scope, limit, now).stream()
                .filter(event -> event.at().plus(policy.retention()).isAfter(now)).toList();
    }

    public int purgeExpired(ScopedIdentity.Access access) throws SQLException {
        if (!policy.enabled() || access == null || access.role() != ScopedIdentity.Role.ADMIN) throw denied(PURGE_ROLE_OR_DISABLED);
        Set<ScopedIdentity.Grant> grants = policy.grants().stream()
                .filter(grant -> grant.customerId().equals(access.customerId())).collect(Collectors.toUnmodifiableSet());
        if (grants.isEmpty()) throw denied(PURGE_CUSTOMER);
        Instant now = now();
        return repository.purge(grants, now, now.minus(policy.retention()));
    }

    private ScopedIdentity.View verified(ScopedIdentity.Access access, ScopedIdentity.Scope scope,
            String assertion, Map<String, String> context, ScopedIdentity.Action action,
            UUID expectedEvent, String reasonCode) throws SQLException {
        Instant now = now();
        ScopedIdentity.Proof proof;
        try {
            ScopedIdentity.identifier(assertion, 16384);
            if (verifier == null || policy.trustedIssuers().isEmpty() || policy.verificationMaxAge().isZero()) {
                throw new SecurityException();
            }
            if (verifier instanceof ScopedVerifier scopedVerifier) {
                var bound = scopedVerifier.verify(assertion, scope, now);
                if (bound == null || !scope.equals(bound.scope())) throw new SecurityException();
                proof = bound.proof();
            } else {
                proof = verifier.verify(assertion, now);
            }
            now = now();
            if (proof != null) {
                proof = new ScopedIdentity.Proof(proof.subject(), proof.source(), proof.verifiedAt().truncatedTo(ChronoUnit.MICROS));
            }
            if (proof == null || !policy.trustedIssuers().contains(proof.subject().issuer())
                    || !proof.subject().customerId().equals(scope.customerId())
                    || proof.verifiedAt().isAfter(now) || policy.verificationMaxAge().isZero()
                    || proof.verifiedAt().isBefore(now.minus(policy.verificationMaxAge()))) {
                throw new SecurityException();
            }
        } catch (RuntimeException error) {
            throw denied(VERIFIER_DENIED);
        }
        var event = new ScopedIdentity.Event(UUID.randomUUID(), scope, ScopedIdentity.Level.AUTHENTICATED,
                action, proof.subject(), proof.source(), now, now, proof.verifiedAt(), expires(now, now),
                context, access.actorId(), reasonCode, expectedEvent);
        return repository.append(event, expectedEvent, policy.allowAnonymousLinking()).view(false, policy.fields());
    }

    static void validateTransition(ScopedIdentity.Event current, boolean headExists, ScopedIdentity.Event next,
            UUID expected, boolean allowAnonymous) {
        if (next.action() != ScopedIdentity.Action.OBSERVE && current != null
                && next.observedAt().isBefore(current.observedAt())) {
            throw new IllegalStateException(NEWER_ATTRIBUTION);
        }
        if (next.action() == ScopedIdentity.Action.CORRECT || next.action() == ScopedIdentity.Action.UNLINK) {
            if (current == null || expected == null || !current.id().equals(expected)) {
                throw new IllegalStateException(REVIEW_MISMATCH);
            }
        }
        if (next.level() == ScopedIdentity.Level.AUTHENTICATED) {
            boolean currentAuthenticated = current != null && current.level() == ScopedIdentity.Level.AUTHENTICATED
                    && current.expiresAt().isAfter(next.recordedAt());
            if (headExists && !currentAuthenticated && !allowAnonymous) {
                throw denied(ANONYMOUS_LINK_POLICY);
            }
            if (next.action() == ScopedIdentity.Action.LINK && current != null && current.subject() != null
                    && !current.subject().equals(next.subject())) {
                throw new IllegalStateException(CORRECTION_REQUIRED);
            }
        }
    }

    private void authorize(ScopedIdentity.Access access, ScopedIdentity.Scope scope, boolean write) {
        try {
            policy.authorize(access, scope, write);
        } catch (SecurityException error) {
            throw denied(POLICY_OR_SCOPE);
        }
    }

    private Instant expires(Instant observedAt, Instant now) {
        Instant expires = observedAt.plus(policy.retention());
        if (observedAt.isAfter(now) || !expires.isAfter(now)) {
            throw new IllegalArgumentException(OUTSIDE_RETENTION);
        }
        return expires;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static SecurityException denied(String code) {
        LOG.log(Level.WARNING, DENIAL_LOG, code);
        return new SecurityException(DENIAL_PREFIX + code);
    }
}