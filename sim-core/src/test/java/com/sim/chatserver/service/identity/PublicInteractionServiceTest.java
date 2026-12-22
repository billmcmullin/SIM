package com.sim.chatserver.service.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class PublicInteractionServiceTest {
    @org.junit.jupiter.api.Test
    void approvedOriginReturnsOnlyThePinnedServerPolicyValue() {
        var site = new PublicInteractionService.Site("site", "https://site.example.test",
                new ScopedIdentity.Grant("a".repeat(64), "embed", "customer"), java.util.Set.of(),
                java.time.Duration.ofDays(1), new PublicInteractionService.Limits(8192, java.time.Duration.ofMinutes(1), 10, 5, 5, 10));
        var service = new PublicInteractionService((event, capacity) -> new PublicInteractionService.Result(false, java.time.Instant.EPOCH),
                new PublicInteractionService.Policy(true, java.util.Map.of(site.id(), site)), input -> true, java.time.Clock.systemUTC());
        String requestOrigin = new String(site.origin());
        org.junit.jupiter.api.Assertions.assertSame(site.origin(), service.approvedOrigin(site.id(), requestOrigin));
        org.junit.jupiter.api.Assertions.assertNotSame(requestOrigin, service.approvedOrigin(site.id(), requestOrigin));
        org.junit.jupiter.api.Assertions.assertTrue(service.allowsOrigin(site.id(), requestOrigin));
        org.junit.jupiter.api.Assertions.assertNull(service.approvedOrigin(site.id(), "https://other.example.test"));
        org.junit.jupiter.api.Assertions.assertNull(service.approvedOrigin("unknown", requestOrigin));
    }

    @org.junit.jupiter.api.Test
    void originValidationUsesANonNullImmutableSnapshot() {
        var site = new PublicInteractionService.Site("site", "https://site.example.test",
                new ScopedIdentity.Grant("a".repeat(64), "embed", "customer"), java.util.Set.of("page_origin"),
                java.time.Duration.ofDays(1), new PublicInteractionService.Limits(8192, java.time.Duration.ofMinutes(1), 10, 5, 5, 10));
        var invalid = new java.util.HashMap<String, String>();
        invalid.put("page_origin", null);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> site.validate(invalid));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> site.validate(java.util.Map.of("page_origin", "https://other.example.test")));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> site.validate(java.util.Map.of("page_origin", site.origin())));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> site.validate(java.util.Map.of()));
    }

    @org.junit.jupiter.api.Test
    void serializedRejectionRejectsInvalidReasonBeforeRestoringState() throws Exception {
        var rejection = new PublicInteractionService.Rejected(PublicInteractionService.Reason.CONSENT);
        var reasonField = PublicInteractionService.Rejected.class.getDeclaredField("reason");
        reasonField.setAccessible(true);
        reasonField.set(rejection, null);
        var bytes = new java.io.ByteArrayOutputStream();
        try (var output = new java.io.ObjectOutputStream(bytes)) { output.writeObject(rejection); }
        try (var input = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
            org.junit.jupiter.api.Assertions.assertThrows(java.io.InvalidObjectException.class, input::readObject);
        }
    }

    @org.junit.jupiter.api.Test
    void serializedRejectionPreservesItsValidatedReason() throws Exception {
        for (var reason : PublicInteractionService.Reason.values()) {
            var bytes = new java.io.ByteArrayOutputStream();
            try (var output = new java.io.ObjectOutputStream(bytes)) { output.writeObject(new PublicInteractionService.Rejected(reason)); }
            try (var input = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
                var restored = (PublicInteractionService.Rejected) input.readObject();
                org.junit.jupiter.api.Assertions.assertEquals(reason, restored.reason());
                org.junit.jupiter.api.Assertions.assertEquals(reason.name(), restored.getMessage());
            }
        }
    }

    private final MutableClock clock = new MutableClock();
    private final MemoryRepository repository = new MemoryRepository();
    private final PublicInteractionService.Site site = new PublicInteractionService.Site(
            "synthetic", "https://public.example.test",
            new ScopedIdentity.Grant("a".repeat(64), "public-embed", "synthetic-customer"),
            Set.of("page_origin", "page_path", "language"), Duration.ofHours(1),
            new PublicInteractionService.Limits(4096, Duration.ofMinutes(1), 8, 2, 3, 10));

    @Test
    void disabledUnknownAndUnboundCollectorsNeverReachConsentOrStorage() {
        AtomicInteger checks = new AtomicInteger();
        var disabled = new PublicInteractionService(repository, PublicInteractionService.Policy.disabled(),
                input -> { checks.incrementAndGet(); return true; }, clock);
        assertRejected(PublicInteractionService.Reason.DISABLED,
                () -> disabled.begin(site.id(), site.origin()));
        var unbound = new PublicInteractionService(repository, policy(), null, clock);
        assertRejected(PublicInteractionService.Reason.DISABLED,
                () -> unbound.begin(site.id(), site.origin()));
        assertRejected(PublicInteractionService.Reason.DISABLED,
                () -> service(input -> true).begin("unknown", site.origin()));
        assertRejected(PublicInteractionService.Reason.DISABLED,
            () -> service(input -> true).begin(null, site.origin()));
        assertEquals(0, checks.get());
        assertTrue(repository.events.isEmpty());
    }

    @Test
    void originsAndFieldsFailClosedBeforeConsent() {
        AtomicInteger checks = new AtomicInteger();
        var service = service(input -> { checks.incrementAndGet(); return true; });
        for (String origin : List.of("null", "https://other.example.test", site.origin() + "/")) {
            assertRejected(PublicInteractionService.Reason.ORIGIN, () -> service.begin(site.id(), origin));
        }
        for (Map<String, String> fields : List.of(Map.of("username", "forged"),
                Map.of("page_path", "/docs?token=secret"), Map.of("page_origin", "https://other.example.test"))) {
            assertRejected(PublicInteractionService.Reason.CONTEXT,
                    () -> service.begin(site.id(), site.origin()).accept(request(fields), true));
        }
        assertEquals(0, checks.get());
        assertTrue(repository.events.isEmpty());
    }

    @Test
    void onlyAnonymousEvidenceWithAuthoritativeTimeAndNoReceiptIsStored() throws Exception {
        var request = request(Map.of("page_path", "/docs", "language", "en"));
        var service = service(input -> {
            assertEquals(request.eventId(), input.eventId());
            assertEquals(request.visitorId(), input.visitorId());
            assertEquals(site.origin(), input.origin());
            assertFalse(input.toString().contains("synthetic-receipt"));
            clock.now = clock.now.plusSeconds(2);
            return true;
        });
        var result = service.begin(site.id(), site.origin()).accept(request, true);
        assertFalse(result.duplicate());
        assertEquals(clock.instant(), result.observedAt());
        var event = repository.events.get(0);
        assertEquals(ScopedIdentity.Level.ANONYMOUS, event.level());
        assertEquals(site.grant(), event.grant());
        assertEquals(clock.instant().plus(site.retention()), event.expiresAt());
        assertTrue(event.peerPresent());
        assertFalse(event.toString().contains("synthetic-receipt"));
        assertFalse(request.toString().contains("synthetic-receipt"));
    }

    @Test
    void consentDenialAndVerifierErrorsNeverPersistOrLeakValues() {
        var request = request(Map.of());
        for (PublicInteractionService.ConsentVerifier verifier : List.<PublicInteractionService.ConsentVerifier>of(
                input -> false, input -> { throw new IllegalArgumentException("synthetic-receipt"); })) {
            var failure = assertThrows(PublicInteractionService.Rejected.class,
                    () -> service(verifier).begin(site.id(), site.origin()).accept(request, false));
            assertEquals(PublicInteractionService.Reason.CONSENT, failure.reason());
            assertFalse(failure.getMessage().contains("synthetic-receipt"));
        }
        assertTrue(repository.events.isEmpty());
    }

    @Test
    void transactionalVerifierNeverFallsBackToStandaloneVerificationOrInsertion() {
        var calls = new AtomicInteger();
        PublicInteractionService.TransactionalCaptureVerifier verifier = new PublicInteractionService.TransactionalCaptureVerifier() {
            @Override public PublicInteractionService.CaptureApproval authorize(PublicInteractionService.ConsentInput input) {
                calls.incrementAndGet();
                return PublicInteractionService.CaptureApproval.forInput(input, input.now(), input.now().plusSeconds(60),
                        input.now(), input.now().plusSeconds(30));
            }
            @Override public PublicInteractionService.Result capture(javax.sql.DataSource expected,
                    PublicInteractionService.ConsentInput input, PublicInteractionService.CaptureWrite write) {
                throw new AssertionError("Unsupported repository must reject before reaching the verifier");
            }
        };
        assertRejected(PublicInteractionService.Reason.CONSENT,
                () -> service(verifier).begin(site.id(), site.origin()).accept(request(Map.of()), false));
        assertEquals(0, calls.get());
        assertTrue(repository.events.isEmpty());
    }

    @Test
    void captureApprovalExpiryIsCheckedAfterVerifierCompletion() {
        PublicInteractionService.CaptureVerifier verifier = input -> {
            clock.now = clock.now.plusSeconds(2);
            return PublicInteractionService.CaptureApproval.forInput(input, input.now().minusSeconds(60),
                    input.now().plus(Duration.ofDays(179)), input.now(), input.now().plusSeconds(1));
        };
        assertRejected(PublicInteractionService.Reason.CONSENT,
                () -> service(verifier).begin(site.id(), site.origin()).accept(request(Map.of()), false));
        assertTrue(repository.events.isEmpty());
    }

    @Test
    void captureApprovalCannotAuthorizeAnotherVisitorOrReceipt() {
        for (int field = 0; field < 10; field++) {
            final int changed = field;
            PublicInteractionService.CaptureVerifier verifier = input -> {
            var grant = new ScopedIdentity.Grant(changed == 2 ? "b".repeat(64) : input.grant().upstreamKey(),
                changed == 3 ? "another-embed" : input.grant().embedId(),
                changed == 4 ? "another-customer" : input.grant().customerId());
            var other = new PublicInteractionService.ConsentInput(changed == 0 ? "another-site" : input.siteId(),
                changed == 1 ? "https://other.example.test" : input.origin(), grant,
                changed == 5 ? UUID.randomUUID() : input.eventId(), changed == 6 ? UUID.randomUUID() : input.visitorId(),
                changed == 7 ? UUID.randomUUID() : input.sessionId(), changed == 8 ? "other-digest" : input.digest(),
                changed == 9 ? "another-receipt" : input.receipt(), input.now());
            return PublicInteractionService.CaptureApproval.forInput(other, input.now().minusSeconds(60),
                input.now().plus(Duration.ofDays(179)), input.now(), input.now().plusSeconds(30));
            };
            assertRejected(PublicInteractionService.Reason.CONSENT,
                () -> service(verifier).begin(site.id(), site.origin()).accept(request(Map.of()), false));
        }
        assertTrue(repository.events.isEmpty());
    }

        @Test
        void typedApprovalPersistsOnlyAnonymousEvidenceAndCannotUseTheBooleanPath() throws Exception {
        PublicInteractionService.CaptureVerifier verifier = input -> {
            clock.now = clock.now.plusSeconds(2);
            var approval = PublicInteractionService.CaptureApproval.forInput(input, input.now().minusSeconds(60),
                input.now().plus(Duration.ofDays(179)), input.now(), input.now().plusSeconds(30));
            assertFalse(approval.toString().contains(input.receipt()));
            return approval;
        };
        assertThrows(SecurityException.class, () -> verifier.permits(null));
        var result = service(verifier).begin(site.id(), site.origin()).accept(request(Map.of("language", "en")), true);
        assertEquals(clock.instant(), result.observedAt());
        assertEquals(ScopedIdentity.Level.ANONYMOUS, repository.events.getFirst().level());
        assertEquals(1, repository.events.size());
        }

        @Test
        void approvalWindowsAreBoundedToTheOriginalVisitorAndShortReceiptLifetime() {
        Instant issued = clock.instant();
        Instant visitorEnd = issued.plus(Duration.ofDays(180));
        new PublicInteractionService.CaptureApproval("a".repeat(64), issued, visitorEnd, issued, issued.plusSeconds(300));
        for (Instant[] window : List.of(
            new Instant[]{issued, visitorEnd.plusSeconds(1), issued, issued.plusSeconds(30)},
            new Instant[]{issued, visitorEnd, issued, issued.plusSeconds(301)},
            new Instant[]{issued, issued, issued, issued.plusSeconds(30)},
            new Instant[]{issued, visitorEnd, issued, issued},
            new Instant[]{issued, visitorEnd, issued.minusSeconds(1), issued.plusSeconds(30)},
            new Instant[]{issued, issued.plusSeconds(10), issued, issued.plusSeconds(11)})) {
            assertThrows(IllegalArgumentException.class, () -> new PublicInteractionService.CaptureApproval(
                "a".repeat(64), window[0], window[1], window[2], window[3]));
        }
        assertThrows(IllegalArgumentException.class, () -> new PublicInteractionService.CaptureApproval(
            "not-a-binding", issued, visitorEnd, issued, issued.plusSeconds(30)));
        }

        @Test
        void nullFutureAndExactBoundaryApprovalsNeverReachStorage() {
        for (int variant = 0; variant < 4; variant++) {
            final int selected = variant;
            PublicInteractionService.CaptureVerifier verifier = input -> switch (selected) {
            case 0 -> null;
            case 1 -> PublicInteractionService.CaptureApproval.forInput(input, input.now().plusSeconds(1),
                input.now().plus(Duration.ofDays(180)), input.now().plusSeconds(1), input.now().plusSeconds(30));
            case 2 -> PublicInteractionService.CaptureApproval.forInput(input, input.now().minus(Duration.ofDays(180)),
                input.now(), input.now().minusSeconds(1), input.now());
            default -> PublicInteractionService.CaptureApproval.forInput(input, input.now().minusSeconds(60),
                input.now().plus(Duration.ofDays(179)), input.now().plusSeconds(1), input.now().plusSeconds(30));
            };
            assertRejected(PublicInteractionService.Reason.CONSENT,
                () -> service(verifier).begin(site.id(), site.origin()).accept(request(Map.of()), false));
        }
        assertTrue(repository.events.isEmpty());
        }

        @Test
        void approvalIsRecheckedWhenTheObservationTimestampIsFinalized() {
        Instant start = clock.instant();
        AtomicInteger reads = new AtomicInteger();
        Clock finalizingClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return reads.incrementAndGet() >= 5 ? start.plusSeconds(1) : start; }
        };
        PublicInteractionService.CaptureVerifier verifier = input -> PublicInteractionService.CaptureApproval.forInput(input,
            start.minusSeconds(60), start.plus(Duration.ofDays(179)), start, start.plusSeconds(1));
        var service = new PublicInteractionService(repository, policy(), verifier, finalizingClock);
        assertRejected(PublicInteractionService.Reason.CONSENT,
            () -> service.begin(site.id(), site.origin()).accept(request(Map.of()), false));
        assertTrue(reads.get() >= 5);
        assertTrue(repository.events.isEmpty());
        }

    @Test
    void retriesAreDeduplicatedButConsentIsCheckedAgain() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        var service = service(input -> checks.incrementAndGet() < 3);
        var request = request(Map.of("language", "en"));
        assertFalse(service.begin(site.id(), site.origin()).accept(request, false).duplicate());
        clock.now = clock.now.plusSeconds(61);
        assertTrue(service.begin(site.id(), site.origin()).accept(request, false).duplicate());
        clock.now = clock.now.plusSeconds(61);
        assertRejected(PublicInteractionService.Reason.CONSENT,
                () -> service.begin(site.id(), site.origin()).accept(request, false));
        assertEquals(1, repository.events.size());
        assertEquals(3, checks.get());
    }

    @Test
    void sameEventCannotBeReusedWithDifferentContext() throws Exception {
        var service = service(input -> true);
        var request = request(Map.of("language", "en"));
        service.begin(site.id(), site.origin()).accept(request, false);
        var changed = new PublicInteractionService.Request(request.eventId(), request.visitorId(),
                request.sessionId(), request.consentReceipt(), Map.of("language", "fr"));
        assertRejected(PublicInteractionService.Reason.CONFLICT,
                () -> service.begin(site.id(), site.origin()).accept(changed, false));
        assertEquals(1, repository.events.size());
    }

    @Test
    void admissionIsSingleUseAndVisitorAndSiteBudgetsAreBounded() throws Exception {
        var service = service(input -> true);
        var request = request(Map.of());
        var submission = service.begin(site.id(), site.origin());
        submission.accept(request, false);
        assertRejected(PublicInteractionService.Reason.CONFLICT, () -> submission.accept(request, false));
        service.begin(site.id(), site.origin()).accept(request, false);
        assertRejected(PublicInteractionService.Reason.RATE_LIMIT,
                () -> service.begin(site.id(), site.origin()).accept(request, false));
        for (int index = 0; index < 5; index++) service.begin(site.id(), site.origin());
        assertRejected(PublicInteractionService.Reason.RATE_LIMIT, () -> service.begin(site.id(), site.origin()));
        clock.now = clock.now.plusSeconds(61);
        assertFalse(service.begin(site.id(), site.origin()).accept(request(Map.of()), false).duplicate());
    }

    @Test
    void identifiersContextAndPolicyAreImmutableAndExplicit() {
        var fields = new HashMap<>(Map.of("language", "en"));
        var request = request(fields);
        fields.put("language", "fr");
        assertEquals("en", request.context().get("language"));
        assertThrows(UnsupportedOperationException.class, () -> request.context().put("ip", "raw"));
        assertThrows(IllegalArgumentException.class, () -> new PublicInteractionService.Request(
                UUID.randomUUID(), UUID.nameUUIDFromBytes(new byte[]{1}), UUID.randomUUID(), "receipt", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new PublicInteractionService.Site(
                site.id(), "https://user:secret@example.test", site.grant(), site.fields(), site.retention(), site.limits()));
    }

    @Test
    void visitorSlotsAreNotEvictedToResetLimitsAndClockRollbackDoesNotResetThem() throws Exception {
        var service = service(input -> true);
        for (int index = 0; index < 3; index++) {
            service.begin(site.id(), site.origin()).accept(request(Map.of()), false);
        }
        assertRejected(PublicInteractionService.Reason.RATE_LIMIT,
                () -> service.begin(site.id(), site.origin()).accept(request(Map.of()), false));
        clock.now = clock.now.minusSeconds(10);
        assertRejected(PublicInteractionService.Reason.RATE_LIMIT,
                () -> service.begin(site.id(), site.origin()).accept(request(Map.of()), false));
        assertEquals(3, repository.events.size());
    }

    @Test
    void canonicalContextOrderAndRenewedConsentDoNotChangeReplayIdentity() throws Exception {
        var service = service(input -> true);
        var firstFields = new java.util.LinkedHashMap<String, String>();
        firstFields.put("page_path", "/docs");
        firstFields.put("language", "en");
        var first = request(firstFields);
        service.begin(site.id(), site.origin()).accept(first, false);
        var secondFields = new java.util.LinkedHashMap<String, String>();
        secondFields.put("language", "en");
        secondFields.put("page_path", "/docs");
        var second = new PublicInteractionService.Request(first.eventId(), first.visitorId(), first.sessionId(),
                "renewed-synthetic-receipt", secondFields);
        assertTrue(service.begin(site.id(), site.origin()).accept(second, true).duplicate());
        assertEquals(1, repository.events.size());
    }

    @Test
    void deniedConsentCannotFillVisitorCapacity() throws Exception {
        var permitted = new java.util.concurrent.atomic.AtomicBoolean(false);
        var service = service(input -> permitted.get());
        for (int index = 0; index < 3; index++) {
            assertRejected(PublicInteractionService.Reason.CONSENT,
                    () -> service.begin(site.id(), site.origin()).accept(request(Map.of()), false));
        }
        permitted.set(true);
        assertFalse(service.begin(site.id(), site.origin()).accept(request(Map.of()), false).duplicate());
        assertEquals(1, repository.events.size());
    }

    private PublicInteractionService.Policy policy() {
        return new PublicInteractionService.Policy(true, Map.of(site.id(), site));
    }

    private PublicInteractionService service(PublicInteractionService.ConsentVerifier verifier) {
        return new PublicInteractionService(repository, policy(), verifier, clock);
    }

    private PublicInteractionService.Request request(Map<String, String> context) {
        return new PublicInteractionService.Request(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "synthetic-receipt", context);
    }

    private void assertRejected(PublicInteractionService.Reason reason, org.junit.jupiter.api.function.Executable action) {
        assertEquals(reason, assertThrows(PublicInteractionService.Rejected.class, action).reason());
    }

    private static final class MemoryRepository implements PublicInteractionService.Repository {
        final List<PublicInteractionService.Event> events = new ArrayList<>();

        @Override
        public PublicInteractionService.Result insert(PublicInteractionService.Event event, int capacity) {
            for (var existing : events) {
                if (existing.siteKey().equals(event.siteKey()) && existing.eventId().equals(event.eventId())) {
                    if (!existing.digest().equals(event.digest())) {
                        throw new PublicInteractionService.Rejected(PublicInteractionService.Reason.CONFLICT);
                    }
                    return new PublicInteractionService.Result(true, existing.observedAt());
                }
            }
            if (events.size() >= capacity) throw new PublicInteractionService.Rejected(PublicInteractionService.Reason.CAPACITY);
            events.add(event);
            return new PublicInteractionService.Result(false, event.observedAt());
        }
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-16T12:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}