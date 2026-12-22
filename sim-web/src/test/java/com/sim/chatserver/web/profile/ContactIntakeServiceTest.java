package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.service.identity.PublicInteractionService;
import javax.sql.DataSource;

class ContactIntakeServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-17T21:00:00Z");
    private static final ScopedIdentity.Grant GRANT = new ScopedIdentity.Grant("a".repeat(64), "embed", "customer");
    private static final ContactIntakeService.Source SOURCE = new ContactIntakeService.Source("site", "https://site.example.test", GRANT);
    private static final ScopedIdentity.Access BACKEND = new ScopedIdentity.Access("backend", "customer", ScopedIdentity.Role.INTEGRATION);

    private static ContactIntakeService.Policy policy() {
        return new ContactIntakeService.Policy(true, Set.of(SOURCE), Set.of(ContactIntakeService.Field.values()),
                Set.of(ContactIntakeService.Purpose.values()), Duration.ofMinutes(2));
    }

    private static ContactIntakeService.Request request(Map<String, String> fields, boolean assistance, boolean marketing, boolean followUp) {
        return new ContactIntakeService.Request(UUID.randomUUID(), fields, assistance, marketing, followUp, "synthetic-receipt");
    }

    private static ContactIntakeService service(ContactIntakeService.Policy policy, ContactIntakeService.ReceiptVerifier verifier) {
        return new ContactIntakeService(policy, verifier, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ContactIntakeService.Approval approve(ContactIntakeService.ConsentInput input) {
        return new ContactIntakeService.Approval(input.source(), input.submissionId(), input.digest(), input.purposes(),
                NOW.minusSeconds(1), NOW.plusSeconds(30));
    }

    @Test
    void disabledMissingVerifierAndUnauthorizedSourcesNeverInvokeVerification() {
        var verifier = mock(ContactIntakeService.ReceiptVerifier.class);
        var request = request(Map.of("work_email", "visitor@example.test"), true, false, false);
        assertThrows(SecurityException.class, () -> service(ContactIntakeService.Policy.disabled(), verifier).prepare(BACKEND, SOURCE, request));
        assertThrows(SecurityException.class, () -> service(policy(), null).prepare(BACKEND, SOURCE, request));
        for (ScopedIdentity.Role role : List.of(ScopedIdentity.Role.ADMIN, ScopedIdentity.Role.ANALYST)) {
            var actor = new ScopedIdentity.Access("actor", "customer", role);
            assertThrows(SecurityException.class, () -> service(policy(), verifier).prepare(actor, SOURCE, request));
        }
        var wrongCustomer = new ScopedIdentity.Access("backend", "other", ScopedIdentity.Role.INTEGRATION);
        assertThrows(SecurityException.class, () -> service(policy(), verifier).prepare(wrongCustomer, SOURCE, request));
        var wrongSource = new ContactIntakeService.Source("other-site", SOURCE.origin(), GRANT);
        assertThrows(SecurityException.class, () -> service(policy(), verifier).prepare(BACKEND, wrongSource, request));
        verifyNoInteractions(verifier);
    }

    @Test
    void validContactRemainsSelfReportedReviewOnlyAndMarketingIsSeparate() {
        var input = new AtomicReference<ContactIntakeService.ConsentInput>();
        var intake = service(policy(), candidate -> { input.set(candidate); return approve(candidate); });
        var fields = new HashMap<>(Map.of("name", "Synthetic Visitor", "work_email", "Visitor@example.test",
                "company", "Synthetic Company", "company_country", "US", "product_interest", "Training"));
        var request = request(fields, true, false, true);
        fields.put("name", "Changed after submission");
        var draft = intake.prepare(BACKEND, SOURCE, request);
        assertEquals("Synthetic Visitor", draft.fields().get("name"));
        assertEquals("Visitor@example.test", draft.fields().get("work_email"));
        assertEquals(ScopedIdentity.Level.SELF_REPORTED, draft.level());
        assertEquals(ContactIntakeService.CrmAction.REVIEW_ONLY, draft.crmAction());
        assertEquals(Set.of(ContactIntakeService.Purpose.ASSISTANCE), draft.purposes());
        assertTrue(draft.followUpRequested());
        assertEquals(NOW, draft.receivedAt());
        assertFalse(draft.toString().contains("Visitor"));
        assertFalse(request.toString().contains("synthetic-receipt"));
        assertFalse(input.get().toString().contains("Visitor"));
        assertThrows(UnsupportedOperationException.class, () -> draft.fields().put("company", "Other"));
    }

    @Test
    void assistanceOptInAndPolicyPurposeAreRequiredBeforeVerification() {
        var verifier = mock(ContactIntakeService.ReceiptVerifier.class);
        assertThrows(SecurityException.class, () -> service(policy(), verifier).prepare(BACKEND, SOURCE,
                request(Map.of("work_email", "visitor@example.test"), false, true, false)));
        var assistanceOnly = new ContactIntakeService.Policy(true, Set.of(SOURCE), policy().fields(),
                Set.of(ContactIntakeService.Purpose.ASSISTANCE), Duration.ofMinutes(2));
        assertThrows(SecurityException.class, () -> service(assistanceOnly, verifier).prepare(BACKEND, SOURCE,
                request(Map.of("work_email", "visitor@example.test"), true, true, false)));
        verifyNoInteractions(verifier);
    }

    @Test
    void invalidOrIdentityClaimFieldsCannotBecomeContactDrafts() {
        var verifier = mock(ContactIntakeService.ReceiptVerifier.class);
        for (String key : List.of("authenticated", "salesforce_contact_id", "visitor_id", "timezone", "raw_user_agent")) {
            assertThrows(IllegalArgumentException.class,
                    () -> request(Map.of("work_email", "visitor@example.test", key, "not-authority"), true, false, false));
        }
        for (String email : List.of("not-an-address", "Display Name <visitor@example.test>", "first@example.test,second@example.test")) {
            assertThrows(IllegalArgumentException.class, () -> service(policy(), verifier).prepare(BACKEND, SOURCE,
                    request(Map.of("work_email", email), true, false, false)));
        }
        assertThrows(IllegalArgumentException.class, () -> request(Map.of("work_email", "visitor@example.test", "name", "private\nfixture"), true, false, false));
        assertThrows(IllegalArgumentException.class, () -> service(policy(), verifier).prepare(BACKEND, SOURCE,
                request(Map.of("work_email", "visitor@example.test", "company_country", "ZZ"), true, false, false)));
        verifyNoInteractions(verifier);
    }

    @Test
    void claimEditsPurposeChangesAndSourceChangesInvalidateAnOldApproval() {
        var captured = new AtomicReference<ContactIntakeService.Approval>();
        var intake = service(policy(), input -> { var approval = approve(input); captured.set(approval); return approval; });
        var original = request(Map.of("work_email", "visitor@example.test"), true, false, false);
        intake.prepare(BACKEND, SOURCE, original);
        var oldApproval = captured.get();
        var replay = service(policy(), input -> oldApproval);
        var edited = new ContactIntakeService.Request(original.submissionId(), Map.of("work_email", "other@example.test"), true, false, false, original.receipt());
        assertThrows(SecurityException.class, () -> replay.prepare(BACKEND, SOURCE, edited));
        var marketing = new ContactIntakeService.Request(original.submissionId(), original.fields(), true, true, false, original.receipt());
        assertThrows(SecurityException.class, () -> replay.prepare(BACKEND, SOURCE, marketing));
        var otherSource = new ContactIntakeService.Source("site-b", "https://other.example.test", GRANT);
        var otherPolicy = new ContactIntakeService.Policy(true, Set.of(otherSource), policy().fields(), policy().purposes(), Duration.ofMinutes(2));
        assertThrows(SecurityException.class, () -> service(otherPolicy, input -> oldApproval).prepare(BACKEND, otherSource, original));
        assertEquals(original.submissionId(), replay.prepare(BACKEND, SOURCE, original).submissionId());
    }

    @Test
    void expiredFutureOldAndRevokedApprovalsAreDeniedWithoutRawErrors() {
        var request = request(Map.of("work_email", "visitor@example.test"), true, false, false);
        for (Instant[] times : List.of(new Instant[]{NOW.minusSeconds(30), NOW},
                new Instant[]{NOW.plusSeconds(1), NOW.plusSeconds(30)},
                new Instant[]{NOW.minusSeconds(121), NOW.plusSeconds(30)})) {
            assertThrows(SecurityException.class, () -> service(policy(), input -> new ContactIntakeService.Approval(
                    input.source(), input.submissionId(), input.digest(), input.purposes(), times[0], times[1])).prepare(BACKEND, SOURCE, request));
        }
        var active = new AtomicBoolean(true);
        var intake = service(policy(), input -> active.get() ? approve(input) : null);
        intake.prepare(BACKEND, SOURCE, request);
        active.set(false);
        assertThrows(SecurityException.class, () -> intake.prepare(BACKEND, SOURCE, request));
        var failing = service(policy(), input -> { throw new IllegalStateException("private provider details"); });
        SecurityException failure = assertThrows(SecurityException.class, () -> failing.prepare(BACKEND, SOURCE, request));
        assertEquals("Contact intake is disabled or not authorized", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void digestIsOrderIndependentAndFollowUpIntentIsBound() {
        var digests = new java.util.ArrayList<String>();
        var intake = service(policy(), input -> { digests.add(input.digest()); return approve(input); });
        UUID id = UUID.randomUUID();
        intake.prepare(BACKEND, SOURCE, new ContactIntakeService.Request(id, Map.of("work_email", "visitor@example.test", "company", "Synthetic"), true, false, false, "receipt"));
        intake.prepare(BACKEND, SOURCE, new ContactIntakeService.Request(id, Map.of("company", "Synthetic", "work_email", "visitor@example.test"), true, false, false, "receipt"));
        intake.prepare(BACKEND, SOURCE, new ContactIntakeService.Request(id, Map.of("company", "Synthetic", "work_email", "visitor@example.test"), true, false, true, "receipt"));
        assertEquals(digests.get(0), digests.get(1));
        assertNotEquals(digests.get(1), digests.get(2));
    }

    @Test
    void malformedSourcesAndOversizedInputsAreRejectedWithoutEchoingValues() {
        for (String origin : List.of("http:private-fixture", "https://user:private@site.test", "https://site.test/path",
                "https://site.test?private=value", "https://[broken", "ftp://site.test")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> new ContactIntakeService.Source("site", origin, GRANT));
            assertEquals("Invalid bounded contact intake", failure.getMessage());
            assertNull(failure.getCause());
        }
        assertThrows(IllegalArgumentException.class, () -> request(Map.of("work_email", "visitor@example.test", "use_case", "x".repeat(2049)), true, false, false));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeService.Request(UUID.randomUUID(),
                Map.of("work_email", "visitor@example.test"), true, false, false, "\u00e9".repeat(2049)));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeService.Policy(true, Set.of(SOURCE), policy().fields(), policy().purposes(), Duration.ZERO));
    }

    @Test
    void explicitMarketingRequiresAnExactPurposeApprovalAndDoesNotRequestSupportContact() {
        var request = request(Map.of("work_email", "visitor@example.test"), true, true, false);
        var draft = service(policy(), ContactIntakeServiceTest::approve).prepare(BACKEND, SOURCE, request);
        assertEquals(Set.of(ContactIntakeService.Purpose.ASSISTANCE, ContactIntakeService.Purpose.MARKETING_FOLLOW_UP), draft.purposes());
        assertFalse(draft.followUpRequested());
        var extraPurpose = service(policy(), input -> new ContactIntakeService.Approval(input.source(), input.submissionId(),
                input.digest(), Set.of(ContactIntakeService.Purpose.values()), NOW, NOW.plusSeconds(30)));
        assertThrows(SecurityException.class, () -> extraPurpose.prepare(BACKEND, SOURCE,
                request(Map.of("work_email", "visitor@example.test"), true, false, false)));
    }

    @Test
    void approvalMustStillBeValidWhenVerifierReturnsAndClockCannotMoveBackwards() {
        var request = request(Map.of("work_email", "visitor@example.test"), true, false, false);
        for (Instant received : List.of(NOW.plusSeconds(31), NOW.minusSeconds(1))) {
            Clock clock = mock(Clock.class);
            when(clock.instant()).thenReturn(NOW, received);
            var intake = new ContactIntakeService(policy(), ContactIntakeServiceTest::approve, clock);
            assertThrows(SecurityException.class, () -> intake.prepare(BACKEND, SOURCE, request));
        }
    }

    @Test
    void preparedAndReviewedDraftsPreserveTheOriginalVerifierIssuanceTime() {
        var intake = service(policy(), ContactIntakeServiceTest::approve);
        var draft = intake.prepare(BACKEND, SOURCE, request(Map.of("work_email", "visitor@example.test"), true, false, false));
        assertEquals(NOW.minusSeconds(1), draft.consentIssuedAt());
        var admin = new ScopedIdentity.Access("reviewer", "customer", ScopedIdentity.Role.ADMIN);
        assertEquals(draft.consentIssuedAt(), intake.review(admin, draft).consentIssuedAt());
        var legacy = new ContactIntakeService.Draft(SOURCE, UUID.randomUUID(), draft.fields(), draft.purposes(), false, NOW);
        assertNull(legacy.consentIssuedAt());
    }

    @Test
    void anonymousCollectorStillRejectsContactClaimsBeforeStorage() {
        DataSource source = mock(DataSource.class);
        var site = new PublicInteractionService.Site("site", SOURCE.origin(), GRANT, Set.of("timezone"), Duration.ofHours(1),
                new PublicInteractionService.Limits(8192, Duration.ofMinutes(1), 20, 10, 10, 100));
        var collector = new PublicInteractionService(source, new PublicInteractionService.Policy(true, Map.of(site.id(), site)),
                input -> true, Clock.fixed(NOW, ZoneOffset.UTC));
        PublicInteractionService.Rejected failure = assertThrows(PublicInteractionService.Rejected.class,
                () -> collector.begin(site.id(), site.origin()).accept(new PublicInteractionService.Request(UUID.randomUUID(),
                        UUID.randomUUID(), UUID.randomUUID(), "synthetic-receipt", Map.of("work_email", "visitor@example.test")), false));
        assertEquals(PublicInteractionService.Reason.CONTEXT, failure.reason());
        verifyNoInteractions(source);
    }

    @Test
    void reviewRequiresAdminCustomerAndApprovedSourceAndRedactsFieldsWithoutRefreshingTime() {
        var intake = service(policy(), ContactIntakeServiceTest::approve);
        var draft = intake.prepare(BACKEND, SOURCE, request(Map.of("work_email", "visitor@example.test", "name", "Synthetic Visitor"), true, false, false));
        var admin = new ScopedIdentity.Access("reviewer", "customer", ScopedIdentity.Role.ADMIN);
        assertEquals(draft.receivedAt(), intake.review(admin, draft).receivedAt());
        for (ScopedIdentity.Role role : List.of(ScopedIdentity.Role.ANALYST, ScopedIdentity.Role.INTEGRATION)) {
            assertThrows(SecurityException.class, () -> intake.review(new ScopedIdentity.Access("reader", "customer", role), draft));
        }
        assertThrows(SecurityException.class, () -> intake.review(new ScopedIdentity.Access("reader", "other", ScopedIdentity.Role.ADMIN), draft));
        var reduced = new ContactIntakeService.Policy(true, Set.of(SOURCE), Set.of(ContactIntakeService.Field.WORK_EMAIL),
                policy().purposes(), Duration.ofMinutes(2));
        var view = service(reduced, null).review(admin, draft);
        assertEquals(Map.of("work_email", "visitor@example.test"), view.fields());
        assertEquals(draft.receivedAt(), view.receivedAt());
    }

    @Test
    void reviewRendererEscapesClaimsAndNeverRendersReceiptIdentifiersOrActionControls() {
        var intake = service(policy(), ContactIntakeServiceTest::approve);
        var draft = intake.prepare(BACKEND, SOURCE, request(Map.of("work_email", "visitor@example.test",
                "name", "Synthetic <script>visitor</script>", "company", "Example Company"), true, false, true));
        var reviewer = new ScopedIdentity.Access("reviewer", "customer", ScopedIdentity.Role.ADMIN);
        String html = ContactIntakeReviewRenderer.render("/sim", intake, reviewer, draft);
        assertTrue(html.contains("Self-reported contact details"));
        assertTrue(html.contains("Salesforce mode: Review only"));
        assertTrue(html.contains("&lt;script&gt;visitor&lt;/script&gt;"));
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("synthetic-receipt"));
        assertFalse(html.contains(draft.submissionId().toString()));
        assertFalse(html.contains("<form"));
        assertFalse(html.contains("<button"));
    }

    @Test
    void reviewRendererCannotBypassReadAuthorization() {
        var intake = service(policy(), ContactIntakeServiceTest::approve);
        var draft = intake.prepare(BACKEND, SOURCE, request(Map.of("work_email", "visitor@example.test"), true, false, false));
        var analyst = new ScopedIdentity.Access("analyst", "customer", ScopedIdentity.Role.ANALYST);
        assertThrows(SecurityException.class, () -> ContactIntakeReviewRenderer.render("/sim", intake, analyst, draft));
        assertThrows(SecurityException.class, () -> ContactIntakeReviewRenderer.render("/sim", service(ContactIntakeService.Policy.disabled(), null), BACKEND, draft));
    }

    @Test
    void reviewDenyOnPurposeRemovalAndDoesNotTreatAConsentApprovalAsIdentityVerification() {
        var intake = service(policy(), ContactIntakeServiceTest::approve);
        var draft = intake.prepare(BACKEND, SOURCE, request(Map.of("work_email", "visitor@example.test"), true, true, false));
        var admin = new ScopedIdentity.Access("reviewer", "customer", ScopedIdentity.Role.ADMIN);
        var restricted = new ContactIntakeService.Policy(true, Set.of(SOURCE), policy().fields(),
                Set.of(ContactIntakeService.Purpose.ASSISTANCE), Duration.ofMinutes(2));
        assertThrows(SecurityException.class, () -> service(restricted, null).review(admin, draft));
        assertEquals(ScopedIdentity.Level.SELF_REPORTED, intake.review(admin, draft).level());
        assertEquals(ContactIntakeService.CrmAction.REVIEW_ONLY, intake.review(admin, draft).crmAction());
    }
}