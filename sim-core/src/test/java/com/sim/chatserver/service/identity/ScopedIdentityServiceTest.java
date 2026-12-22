package com.sim.chatserver.service.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class ScopedIdentityServiceTest {
    private final ScopedIdentity.Scope scope = new ScopedIdentity.Scope("a".repeat(64), "embed", "customer", "session");
    private final ScopedIdentity.Access integration = new ScopedIdentity.Access("integration", "customer", ScopedIdentity.Role.INTEGRATION);
    private final ScopedIdentity.Access admin = new ScopedIdentity.Access("operator", "customer", ScopedIdentity.Role.ADMIN);
    private final MutableClock clock = new MutableClock();
    private final MemoryRepository repository = new MemoryRepository();

    @Test
    void disabledAndUnauthorizedOperationsNeverReachStorage() throws Exception {
        var disabled = new ScopedIdentityService(repository, ScopedIdentityPolicy.disabled(), null, clock);
        assertThrows(SecurityException.class, () -> disabled.observe(admin, scope, observation()));
        assertThrows(SecurityException.class, () -> disabled.find(admin, scope, clock.instant()));
        var service = service(false);
        assertThrows(SecurityException.class, () -> service.observe(
                new ScopedIdentity.Access("actor", "other", ScopedIdentity.Role.ADMIN), scope, observation()));
        assertEquals(0, repository.calls);
    }

    @Test
    void observationsStayUnverifiedAndDoNotCreateSubjects() throws Exception {
        var service = service(false);
        var result = service.observe(integration, scope, observation());
        assertEquals(ScopedIdentity.Level.OBSERVED, result.level());
        assertNull(result.subject());
        assertNull(result.verifiedAt());
        assertEquals(1, repository.events.size());
    }

    @Test
    void authenticatedAttributionRequiresIntegrationRoleTrustedVerifierAndFreshProof() {
        var service = service(false);
        assertThrows(SecurityException.class, () -> service.authenticate(admin, scope, "subject-a", Map.of()));
        var missingVerifier = new ScopedIdentityService(repository, policy(false), null, clock);
        assertThrows(SecurityException.class, () -> missingVerifier.authenticate(integration, scope, "subject-a", Map.of()));
        for (ScopedIdentity.Proof proof : List.of(
                new ScopedIdentity.Proof(new ScopedIdentity.Subject("https://unapproved.test", "customer", "subject"), "portal", clock.instant()),
                new ScopedIdentity.Proof(new ScopedIdentity.Subject("https://issuer.test", "other", "subject"), "portal", clock.instant()),
                new ScopedIdentity.Proof(subject("subject"), "portal", clock.instant().minusSeconds(31)),
                new ScopedIdentity.Proof(subject("subject"), "portal", clock.instant().plusSeconds(1)))) {
            var invalid = new ScopedIdentityService(repository, policy(false), (assertion, now) -> proof, clock);
            assertThrows(SecurityException.class, () -> invalid.authenticate(integration, scope, "assertion", Map.of()));
        }
        assertEquals(0, repository.events.size());
    }

    @Test
    void verifierFailuresDoNotLeakTheAssertion() {
        var service = new ScopedIdentityService(repository, policy(false), (assertion, now) -> {
            throw new IllegalArgumentException("private-token-value");
        }, clock);
        var failure = assertThrows(SecurityException.class,
                () -> service.authenticate(integration, scope, "private-token-value", Map.of()));
        assertFalse(failure.getMessage().contains("private-token-value"));
    }

    @Test
    void scopeBoundVerifierReceivesTheTargetAndCannotBeUsedWithoutIt() throws Exception {
        ScopedIdentityService.ScopedVerifier verifier = (assertion, expectedScope, now) -> {
            assertEquals(scope, expectedScope);
            return new ScopedIdentity.BoundProof(expectedScope, new ScopedIdentity.Proof(subject("portal-user"), "portal", now));
        };
        assertThrows(SecurityException.class, () -> verifier.verify("fictional-assertion", clock.instant()));
        var service = new ScopedIdentityService(repository, policy(false), verifier, clock);
        var result = service.authenticate(integration, scope, "fictional-assertion", Map.of());
        assertEquals(ScopedIdentity.Level.AUTHENTICATED, result.level());
        assertEquals("portal-user", result.subject().subjectId());
        assertEquals(1, repository.events.size());
    }

    @Test
    void aBoundPortalProofCannotBeReusedForAnotherAllowedScope() {
        ScopedIdentityService.ScopedVerifier verifier = (assertion, expectedScope, now) ->
                new ScopedIdentity.BoundProof(scope, new ScopedIdentity.Proof(subject("portal-user"), "portal", now));
        for (var target : List.of(
                new ScopedIdentity.Scope(scope.upstreamKey(), scope.embedId(), scope.customerId(), "other-session"),
                new ScopedIdentity.Scope("b".repeat(64), scope.embedId(), scope.customerId(), scope.sessionId()),
                new ScopedIdentity.Scope(scope.upstreamKey(), "other-embed", scope.customerId(), scope.sessionId()),
                new ScopedIdentity.Scope(scope.upstreamKey(), scope.embedId(), "other-customer", scope.sessionId()))) {
            var allowed = new ScopedIdentityPolicy(true, Duration.ofSeconds(60), Duration.ofSeconds(30),
                    Set.copyOf(List.of(scope.grant(), target.grant())), Set.of("https://issuer.test"), Set.of(), false);
            var service = new ScopedIdentityService(repository, allowed, verifier, clock);
            var caller = new ScopedIdentity.Access("integration", target.customerId(), ScopedIdentity.Role.INTEGRATION);
            assertThrows(SecurityException.class, () -> service.authenticate(caller, target, "fictional-assertion", Map.of()));
        }
        assertEquals(0, repository.calls);
    }

    @Test
    void scopeBoundVerificationStillRequiresAnApprovedFreshProofAndSanitizesFailures() {
        ScopedIdentityService.ScopedVerifier missing = (assertion, expectedScope, now) -> null;
        var missingService = new ScopedIdentityService(repository, policy(false), missing, clock);
        assertThrows(SecurityException.class, () -> missingService.authenticate(integration, scope, "private-assertion", Map.of()));
        for (var proof : List.of(
                new ScopedIdentity.Proof(new ScopedIdentity.Subject("https://unapproved.test", "customer", "private-subject"), "portal", clock.instant()),
                new ScopedIdentity.Proof(subject("private-subject"), "portal", clock.instant().minusSeconds(31)),
                new ScopedIdentity.Proof(subject("private-subject"), "portal", clock.instant().plusSeconds(1)))) {
            ScopedIdentityService.ScopedVerifier invalid = (assertion, expectedScope, now) -> new ScopedIdentity.BoundProof(scope, proof);
            var service = new ScopedIdentityService(repository, policy(false), invalid, clock);
            var failure = assertThrows(SecurityException.class,
                    () -> service.authenticate(integration, scope, "private-assertion", Map.of()));
            assertFalse(failure.getMessage().contains("private-"));
            assertNull(failure.getCause());
        }
        ScopedIdentityService.ScopedVerifier throwing = (assertion, expectedScope, now) -> {
            throw new IllegalArgumentException("private-assertion");
        };
        var failedService = new ScopedIdentityService(repository, policy(false), throwing, clock);
        var failure = assertThrows(SecurityException.class,
                () -> failedService.authenticate(integration, scope, "private-assertion", Map.of()));
        assertFalse(failure.getMessage().contains("private-"));
        assertNull(failure.getCause());
        assertEquals(0, repository.calls);
    }

    @Test
    void scopeBoundProofAgeIsRecheckedAfterVerifierCompletion() {
        ScopedIdentityService.ScopedVerifier verifier = (assertion, expectedScope, start) -> {
            clock.now = clock.now.plusSeconds(31);
            return new ScopedIdentity.BoundProof(expectedScope, new ScopedIdentity.Proof(subject("portal-user"), "portal", start));
        };
        var service = new ScopedIdentityService(repository, policy(false), verifier, clock);
        assertThrows(SecurityException.class, () -> service.authenticate(integration, scope, "fictional-assertion", Map.of()));
        assertEquals(0, repository.calls);
    }

    @Test
    void scopeBoundProofsPreserveReviewedCorrectionAndHistoricalEvidence() throws Exception {
        ScopedIdentityService.ScopedVerifier verifier = (assertion, expectedScope, now) -> new ScopedIdentity.BoundProof(
                expectedScope, new ScopedIdentity.Proof(subject(assertion), "portal", now));
        var service = new ScopedIdentityService(repository, policy(false), verifier, clock);
        var original = service.authenticate(integration, scope, "portal-user-a", Map.of());
        clock.now = clock.now.plusSeconds(1);
        var corrected = service.correct(admin, scope, "portal-user-b", original.eventId(), "operator-reviewed");
        assertEquals("portal-user-b", corrected.subject().subjectId());
        assertEquals("portal-user-a", service.find(admin, scope, original.observedAt()).orElseThrow().subject().subjectId());
        assertEquals(2, repository.events.size());
    }

    @Test
    void returningPortalSubjectIsRecognizedAcrossDistinctScopedSessionsWithoutRenewingOldEvidence() throws Exception {
        ScopedIdentityService.ScopedVerifier verifier = (assertion, expectedScope, now) -> new ScopedIdentity.BoundProof(
                expectedScope, new ScopedIdentity.Proof(subject("returning-portal-user"), "portal", now));
        var service = new ScopedIdentityService(repository, policy(false), verifier, clock);
        var original = service.authenticate(integration, scope, "fictional-first-session", Map.of());
        clock.now = clock.now.plusSeconds(1);
        var returningScope = new ScopedIdentity.Scope(scope.upstreamKey(), scope.embedId(), scope.customerId(), "returning-session");
        var returning = service.authenticate(integration, returningScope, "fictional-returning-session", Map.of());
        assertEquals(original.subject(), returning.subject());
        assertFalse(original.scope().equals(returning.scope()));
        var retained = service.find(admin, scope, clock.instant()).orElseThrow();
        assertEquals(original.eventId(), retained.eventId());
        assertEquals(original.expiresAt(), retained.expiresAt());
        assertEquals(2, repository.events.size());
    }

    @Test
    void accountSwitchCannotOverwriteAnotherPortalSubjectInTheSameConversation() throws Exception {
        ScopedIdentityService.ScopedVerifier verifier = (assertion, expectedScope, now) -> new ScopedIdentity.BoundProof(
                expectedScope, new ScopedIdentity.Proof(subject(assertion), "portal", now));
        var service = new ScopedIdentityService(repository, policy(false), verifier, clock);
        var original = service.authenticate(integration, scope, "portal-user-a", Map.of());
        clock.now = clock.now.plusSeconds(1);
        assertThrows(IllegalStateException.class, () -> service.authenticate(integration, scope, "portal-user-b", Map.of()));
        var retained = service.find(admin, scope, clock.instant()).orElseThrow();
        assertEquals(original.eventId(), retained.eventId());
        assertEquals("portal-user-a", retained.subject().subjectId());
        assertEquals(1, repository.events.size());
    }

    @Test
    void portalProofDoesNotSilentlyAdoptAnonymousConversationHistory() throws Exception {
        ScopedIdentityService.ScopedVerifier verifier = (assertion, expectedScope, now) -> new ScopedIdentity.BoundProof(
                expectedScope, new ScopedIdentity.Proof(subject("portal-user"), "portal", now));
        var service = new ScopedIdentityService(repository, policy(false), verifier, clock);
        var original = service.observe(integration, scope, observation());
        clock.now = clock.now.plusSeconds(1);
        assertThrows(SecurityException.class, () -> service.authenticate(integration, scope, "fictional-assertion", Map.of()));
        var retained = service.find(admin, scope, clock.instant()).orElseThrow();
        assertEquals(original.eventId(), retained.eventId());
        assertEquals(ScopedIdentity.Level.OBSERVED, retained.level());
        assertNull(retained.subject());
        assertEquals(1, repository.events.size());
    }

    @Test
    void anonymousHistoryIsNotLinkedWithoutSeparatePolicyAndIsNeverRewritten() throws Exception {
        var service = service(false);
        var anonymous = service.observe(integration, scope, observation());
        clock.now = clock.now.plusSeconds(1);
        assertThrows(SecurityException.class, () -> service.authenticate(integration, scope, "subject-a", Map.of()));
        var approved = service(true);
        var linked = approved.authenticate(integration, scope, "subject-a", Map.of());
        assertEquals(ScopedIdentity.Level.AUTHENTICATED, linked.level());
        assertEquals(clock.instant(), linked.observedAt());
        assertEquals(ScopedIdentity.Level.OBSERVED,
                approved.find(admin, scope, anonymous.observedAt()).orElseThrow().level());
        assertNull(repository.events.get(0).subject());
    }

    @Test
    void subjectChangeNeedsReviewedCorrectionWithExpectedCurrentEvent() throws Exception {
        var service = service(false);
        var original = service.authenticate(integration, scope, "subject-a", Map.of());
        clock.now = clock.now.plusSeconds(1);
        assertThrows(IllegalStateException.class, () -> service.authenticate(integration, scope, "subject-b", Map.of()));
        assertThrows(IllegalStateException.class, () -> service.correct(admin, scope, "subject-b", UUID.randomUUID(), "reviewed"));
        var corrected = service.correct(admin, scope, "subject-b", original.eventId(), "operator-reviewed");
        assertEquals("subject-b", corrected.subject().subjectId());
        assertEquals("subject-a", service.find(admin, scope, original.observedAt()).orElseThrow().subject().subjectId());
        assertEquals(2, repository.events.size());
    }

    @Test
    void unlinkIsAnAppendOnlyReviewedEventAndAuditIsAdminOnly() throws Exception {
        var service = service(false);
        var linked = service.authenticate(integration, scope, "subject-a", Map.of());
        clock.now = clock.now.plusSeconds(1);
        var unlinked = service.unlink(admin, scope, linked.eventId(), "reviewed-unlink");
        assertEquals(ScopedIdentity.Action.UNLINK, unlinked.action());
        assertNull(service.find(admin, scope, clock.instant()).orElseThrow().subject());
        assertEquals(2, service.audit(admin, scope, 20).size());
        assertThrows(SecurityException.class, () -> service.audit(integration, scope, 20));
        assertThrows(IllegalArgumentException.class, () -> service.audit(admin, scope, 101));
    }

    @Test
    void analystsReceiveProvenanceWithoutSubjectOrContextAndCannotWrite() throws Exception {
        var service = service(false);
        service.authenticate(integration, scope, "subject-a", Map.of("language", "en"));
        var analyst = new ScopedIdentity.Access("analyst", "customer", ScopedIdentity.Role.ANALYST);
        var result = service.find(analyst, scope, clock.instant()).orElseThrow();
        assertEquals(ScopedIdentity.Level.AUTHENTICATED, result.level());
        assertTrue(result.subjectRedacted());
        assertNull(result.subject());
        assertTrue(result.context().isEmpty());
        assertThrows(SecurityException.class, () -> service.observe(analyst, scope, observation()));
        assertThrows(SecurityException.class, () -> service.purgeExpired(analyst));
    }

    @Test
    void futureExpiredAndDisallowedEvidenceIsRejectedBeforeStorage() {
        var service = service(false);
        for (Instant observed : List.of(clock.instant().plusSeconds(1), clock.instant().minusSeconds(60))) {
            assertThrows(IllegalArgumentException.class, () -> service.observe(integration, scope,
                    new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED, "widget", observed, Map.of())));
        }
        assertThrows(SecurityException.class, () -> service.observe(integration, scope,
                new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED, "widget", clock.instant(), Map.of("timezone", "UTC"))));
        assertEquals(0, repository.events.size());
    }

    @Test
    void expiryAndPurgeCannotResurrectAnOlderIdentityAfterUnlink() throws Exception {
        var longPolicy = new ScopedIdentityPolicy(true, Duration.ofSeconds(600), Duration.ofSeconds(30),
                Set.of(scope.grant()), Set.of("https://issuer.test"), Set.of("language"), false);
        var originalService = new ScopedIdentityService(repository, longPolicy, verifier(), clock);
        var original = originalService.authenticate(integration, scope, "subject-a", Map.of());
        clock.now = clock.now.plusSeconds(1);
        var shortService = service(false);
        shortService.unlink(admin, scope, original.eventId(), "reviewed-unlink");
        clock.now = clock.now.plusSeconds(61);
        assertTrue(shortService.find(admin, scope, clock.instant()).isEmpty());
        originalService.purgeExpired(admin);
        assertTrue(originalService.find(admin, scope, clock.instant()).isEmpty());
    }

    @Test
    void staleAuthenticatedRequestCannotBeInsertedBeforeTheCurrentAttribution() throws Exception {
        var service = service(false);
        service.authenticate(integration, scope, "subject-a", Map.of());
        clock.now = clock.now.minusSeconds(1);
        assertThrows(IllegalStateException.class, () -> service.authenticate(integration, scope, "subject-a", Map.of()));
        assertEquals(1, repository.events.size());
    }

    @Test
    void missingActorOrReviewReferenceIsDeniedBeforeStorage() {
        var service = service(false);
        assertThrows(SecurityException.class, () -> service.find(null, scope, clock.instant()));
        assertThrows(SecurityException.class, () -> service.purgeExpired(null));
        assertThrows(IllegalArgumentException.class, () -> service.correct(admin, scope, "assertion", null, "reviewed"));
        assertThrows(IllegalArgumentException.class, () -> service.unlink(admin, scope, null, "reviewed"));
        assertEquals(0, repository.calls);
    }

    @Test
    void removedContextFieldsAreNotReexposedByHistoricalReads() throws Exception {
        var wide = new ScopedIdentityPolicy(true, Duration.ofSeconds(60), Duration.ZERO,
                Set.of(scope.grant()), Set.of(), Set.of("language", "timezone"), false);
        var original = new ScopedIdentityService(repository, wide, null, clock);
        original.observe(integration, scope, new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED,
                "widget", clock.instant(), Map.of("language", "en", "timezone", "UTC")));
        assertEquals(Map.of("language", "en"), service(false).find(admin, scope, clock.instant()).orElseThrow().context());
    }

    @Test
    void unapprovedIssuerConfigurationCannotInvokeEvenTheInjectedVerifier() {
        var called = new java.util.concurrent.atomic.AtomicBoolean();
        var anonymousOnly = new ScopedIdentityPolicy(true, Duration.ofSeconds(60), Duration.ZERO,
                Set.of(scope.grant()), Set.of(), Set.of(), false);
        var service = new ScopedIdentityService(repository, anonymousOnly, (assertion, now) -> {
            called.set(true);
            return new ScopedIdentity.Proof(subject("subject"), "portal", now);
        }, clock);
        assertThrows(SecurityException.class, () -> service.authenticate(integration, scope, "assertion", Map.of()));
        assertFalse(called.get());
        assertEquals(0, repository.calls);
    }

    @Test
    void authenticatedEffectiveTimeIsCapturedAfterVerifierCompletion() throws Exception {
        var service = new ScopedIdentityService(repository, policy(false), (assertion, start) -> {
            clock.now = clock.now.plusSeconds(2);
            return new ScopedIdentity.Proof(subject("subject-a"), "portal", clock.instant());
        }, clock);
        var result = service.authenticate(integration, scope, "assertion", Map.of());
        assertEquals(clock.instant(), result.observedAt());
        assertEquals(clock.instant(), result.verifiedAt());
    }

    @Test
    void observationAndLookupUseConsistentDatabaseTimestampPrecision() throws Exception {
        clock.now = clock.now.plusNanos(789);
        var service = service(false);
        var result = service.observe(integration, scope, observation());
        assertEquals(0, result.observedAt().getNano() % 1000);
        assertTrue(service.find(admin, scope, clock.instant()).isPresent());
    }

    private ScopedIdentity.Observation observation() {
        return new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED, "widget", clock.instant(), Map.of("language", "en"));
    }

    private ScopedIdentity.Subject subject(String value) {
        return new ScopedIdentity.Subject("https://issuer.test", "customer", value);
    }

    private ScopedIdentityService.Verifier verifier() {
        return (assertion, now) -> new ScopedIdentity.Proof(subject(assertion), "portal", now);
    }

    private ScopedIdentityPolicy policy(boolean allowAnonymous) {
        return new ScopedIdentityPolicy(true, Duration.ofSeconds(60), Duration.ofSeconds(30),
                Set.of(scope.grant()), Set.of("https://issuer.test"), Set.of("language"), allowAnonymous);
    }

    private ScopedIdentityService service(boolean allowAnonymous) {
        return new ScopedIdentityService(repository, policy(allowAnonymous), verifier(), clock);
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-16T12:00:00Z");
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }

    private static final class MemoryRepository implements ScopedIdentityService.Repository {
        final List<ScopedIdentity.Event> events = new ArrayList<>();
        final Map<ScopedIdentity.Scope, ScopedIdentity.Event> heads = new HashMap<>();
        int calls;

        public ScopedIdentity.Event append(ScopedIdentity.Event event, UUID expected, boolean allowAnonymous) {
            calls++;
            ScopedIdentityService.validateTransition(heads.get(event.scope()), heads.containsKey(event.scope()), event, expected, allowAnonymous);
            events.add(event);
            var old = heads.get(event.scope());
            if (old == null || !event.observedAt().isBefore(old.observedAt())) heads.put(event.scope(), event);
            return event;
        }

        public Optional<ScopedIdentity.Event> find(ScopedIdentity.Scope scope, Instant asOf) {
            calls++;
            var head = heads.get(scope);
            if (head == null) return Optional.empty();
            if (!asOf.isBefore(head.observedAt())) return events.contains(head) ? Optional.of(head) : Optional.empty();
            return events.stream().filter(event -> event.scope().equals(scope) && !event.observedAt().isAfter(asOf))
                    .max(Comparator.comparing(ScopedIdentity.Event::observedAt));
        }

        public List<ScopedIdentity.Audit> audit(ScopedIdentity.Scope scope, int limit, Instant now) {
            calls++;
            return events.stream().filter(event -> event.scope().equals(scope) && event.expiresAt().isAfter(now))
                    .limit(limit).map(event -> new ScopedIdentity.Audit(event.id(), event.action(), event.actorId(),
                            event.reasonCode(), event.recordedAt(), event.expiresAt(), event.previousEventId())).toList();
        }

        public int purge(Set<ScopedIdentity.Grant> grants, Instant now, Instant cutoff) {
            calls++;
            int before = events.size();
            events.removeIf(event -> grants.contains(event.scope().grant())
                    && (!event.expiresAt().isAfter(now) || !event.observedAt().isAfter(cutoff)));
            heads.keySet().removeIf(scope -> events.stream().noneMatch(event -> event.scope().equals(scope)));
            return before - events.size();
        }
    }
}