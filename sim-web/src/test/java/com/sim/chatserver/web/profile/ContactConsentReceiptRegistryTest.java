package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import com.sim.chatserver.service.identity.ScopedIdentity;

class ContactConsentReceiptRegistryTest {
    private static final Instant NOW = Instant.parse("2026-11-17T23:00:00Z");
    private static final ContactIntakeService.Source SOURCE = new ContactIntakeService.Source("synthetic-site", "https://intake.example.test",
            new ScopedIdentity.Grant("a".repeat(64), "embed", "customer"));
    private static final ScopedIdentity.Access BACKEND = new ScopedIdentity.Access("backend", "customer", ScopedIdentity.Role.INTEGRATION);

    @Test
    void disabledRegistryCannotIssueRevokeOrVerify() {
        var registry = new ContactConsentReceiptRegistry(ContactConsentReceiptRegistry.Configuration.disabled(), Clock.fixed(NOW, ZoneOffset.UTC));
        assertThrows(SecurityException.class, () -> registry.issue(BACKEND, challenge(UUID.randomUUID())));
        assertThrows(SecurityException.class, () -> registry.revoke(BACKEND, SOURCE, UUID.randomUUID()));
        assertNull(registry.verify(input(challenge(UUID.randomUUID()), "invalid")));
    }

    @Test
    void issuedReceiptWorksWithActualIntakeExactlyOnce() {
        var fixture = new Fixture(2);
        var request = request(UUID.randomUUID(), "Sandbox", "challenge-only");
        var challenge = fixture.intake.challenge(BACKEND, SOURCE, request);
        String token = fixture.registry.issue(BACKEND, challenge);
        var submitted = request(request.submissionId(), "Sandbox", token);
        var draft = fixture.intake.prepare(BACKEND, SOURCE, submitted);
        assertEquals(ContactIntakeService.CrmAction.REVIEW_ONLY, draft.crmAction());
        assertEquals(ScopedIdentity.Level.SELF_REPORTED, draft.level());
        assertThrows(SecurityException.class, () -> fixture.intake.prepare(BACKEND, SOURCE, submitted));
        assertFalse(challenge.toString().contains("customer"));
        assertFalse(fixture.registry.toString().contains(token));
    }

    @Test
    void subMicrosecondIssuanceMatchesIntakeTimestampPrecision() {
        var fixture = new Fixture(1);
        fixture.clock.now = NOW.plusNanos(999);
        var request = request(UUID.randomUUID(), "Precision fixture", "placeholder");
        String token = fixture.registry.issue(BACKEND, fixture.intake.challenge(BACKEND, SOURCE, request));
        assertEquals(NOW, fixture.intake.prepare(BACKEND, SOURCE,
                request(request.submissionId(), "Precision fixture", token)).receivedAt());
    }

    @Test
    void challengeRejectsUnauthorizedOrDisallowedClaimsBeforeIssuance() {
        var fixture = new Fixture(2);
        var analyst = new ScopedIdentity.Access("analyst", "customer", ScopedIdentity.Role.ANALYST);
        assertThrows(SecurityException.class, () -> fixture.intake.challenge(analyst, SOURCE, request(UUID.randomUUID(), "Sandbox", "placeholder")));
        var invalid = new ContactIntakeService.Request(UUID.randomUUID(), Map.of("work_email", "not an email"), true, false, false, "placeholder");
        assertThrows(IllegalArgumentException.class, () -> fixture.intake.challenge(BACKEND, SOURCE, invalid));
        var disabled = new ContactIntakeService(ContactIntakeService.Policy.disabled(), fixture.registry, fixture.clock);
        assertThrows(SecurityException.class, () -> disabled.challenge(BACKEND, SOURCE, request(UUID.randomUUID(), "Sandbox", "placeholder")));
    }

    @Test
    void issueAndRevocationRequireExactBackendCustomerAndSource() {
        var fixture = new Fixture(2);
        for (var role : Set.of(ScopedIdentity.Role.ADMIN, ScopedIdentity.Role.ANALYST)) {
            var denied = new ScopedIdentity.Access("operator", "customer", role);
            assertThrows(SecurityException.class, () -> fixture.registry.issue(denied, challenge(UUID.randomUUID())));
        }
        var wrong = new ScopedIdentity.Access("backend", "other-customer", ScopedIdentity.Role.INTEGRATION);
        assertThrows(SecurityException.class, () -> fixture.registry.issue(wrong, challenge(UUID.randomUUID())));
        var other = new ContactIntakeService.Source("other", SOURCE.origin(), SOURCE.grant());
        assertThrows(SecurityException.class, () -> fixture.registry.issue(BACKEND,
                new ContactIntakeService.ConsentChallenge(other, UUID.randomUUID(), "b".repeat(64), Set.of(ContactIntakeService.Purpose.ASSISTANCE))));
        assertThrows(SecurityException.class, () -> fixture.registry.revoke(wrong, SOURCE, UUID.randomUUID()));
    }

    @Test
    void tamperedBindingsFailWithoutConsumingTheValidReceipt() {
        var fixture = new Fixture(2);
        var challenge = challenge(UUID.randomUUID());
        String token = fixture.registry.issue(BACKEND, challenge);
        var other = new ContactIntakeService.Source("other", SOURCE.origin(), SOURCE.grant());
        assertNull(fixture.registry.verify(new ContactIntakeService.ConsentInput(other, challenge.submissionId(), challenge.digest(), challenge.purposes(), token, NOW)));
        assertNull(fixture.registry.verify(new ContactIntakeService.ConsentInput(SOURCE, UUID.randomUUID(), challenge.digest(), challenge.purposes(), token, NOW)));
        assertNull(fixture.registry.verify(new ContactIntakeService.ConsentInput(SOURCE, challenge.submissionId(), "c".repeat(64), challenge.purposes(), token, NOW)));
        assertNull(fixture.registry.verify(new ContactIntakeService.ConsentInput(SOURCE, challenge.submissionId(), challenge.digest(),
                Set.of(ContactIntakeService.Purpose.ASSISTANCE, ContactIntakeService.Purpose.MARKETING_FOLLOW_UP), token, NOW)));
        assertEquals(challenge.digest(), fixture.registry.verify(input(challenge, token)).digest());
    }

    @Test
    void revokedAndConsumedReservationsCannotBeReissuedBeforeExpiry() {
        var fixture = new Fixture(2);
        var first = challenge(UUID.randomUUID());
        String firstToken = fixture.registry.issue(BACKEND, first);
        fixture.registry.revoke(BACKEND, SOURCE, first.submissionId());
        fixture.registry.revoke(BACKEND, SOURCE, first.submissionId());
        assertNull(fixture.registry.verify(input(first, firstToken)));
        assertThrows(SecurityException.class, () -> fixture.registry.issue(BACKEND, first));
        var second = challenge(UUID.randomUUID());
        String secondToken = fixture.registry.issue(BACKEND, second);
        assertNotEquals(firstToken, secondToken);
        fixture.registry.verify(input(second, secondToken));
        assertThrows(SecurityException.class, () -> fixture.registry.issue(BACKEND, second));
        assertThrows(SecurityException.class, () -> fixture.registry.issue(BACKEND, challenge(UUID.randomUUID())));
    }

    @Test
    void expiryIsExactAndExpiredReservationsReleaseCapacity() {
        var fixture = new Fixture(1);
        var first = challenge(UUID.randomUUID());
        String token = fixture.registry.issue(BACKEND, first);
        fixture.clock.now = NOW.plusSeconds(60);
        assertNull(fixture.registry.verify(input(first, token)));
        String replacement = fixture.registry.issue(BACKEND, challenge(UUID.randomUUID()));
        assertTrue(replacement.matches("[A-Za-z0-9_-]{43}"));
        assertNull(fixture.registry.verify(input(first, "short")));
        assertNull(fixture.registry.verify(null));
    }

    @Test
    void clockRollbackCannotRestoreOrIssueProofs() {
        var fixture = new Fixture(2);
        var challenge = challenge(UUID.randomUUID());
        String token = fixture.registry.issue(BACKEND, challenge);
        fixture.clock.now = NOW.minusSeconds(1);
        assertThrows(SecurityException.class, () -> fixture.registry.verify(input(challenge, token)));
        assertThrows(SecurityException.class, () -> fixture.registry.issue(BACKEND, challenge(UUID.randomUUID())));
    }

    @Test
    void actualIntakeRejectsChangedFieldsAndFollowUpChoices() {
        var fixture = new Fixture(2);
        var original = request(UUID.randomUUID(), "Original", "placeholder");
        String token = fixture.registry.issue(BACKEND, fixture.intake.challenge(BACKEND, SOURCE, original));
        assertThrows(SecurityException.class, () -> fixture.intake.prepare(BACKEND, SOURCE, request(original.submissionId(), "Changed", token)));
        var changedIntent = new ContactIntakeService.Request(original.submissionId(), original.fields(), true, false, false, token);
        assertThrows(SecurityException.class, () -> fixture.intake.prepare(BACKEND, SOURCE, changedIntent));
        assertEquals("Original", fixture.intake.prepare(BACKEND, SOURCE, request(original.submissionId(), "Original", token)).fields().get("name"));
    }

    @Test
    void concurrentVerificationAcceptsOnlyOneCaller() throws Exception {
        var fixture = new Fixture(1);
        var challenge = challenge(UUID.randomUUID());
        String token = fixture.registry.issue(BACKEND, challenge);
        try (var executor = Executors.newFixedThreadPool(4)) {
            var calls = new ArrayList<Callable<Boolean>>();
            for (int index = 0; index < 12; index++) calls.add(() -> fixture.registry.verify(input(challenge, token)) != null);
            int accepted = 0;
            for (var result : executor.invokeAll(calls)) if (result.get()) accepted++;
            assertEquals(1, accepted);
        }
    }

    @Test
    void configurationAndChallengeBoundsFailClosed() {
        assertThrows(IllegalArgumentException.class, () -> new ContactConsentReceiptRegistry.Configuration(true, Set.of(SOURCE), 4097, Duration.ofMinutes(1)));
        assertThrows(IllegalArgumentException.class, () -> new ContactConsentReceiptRegistry.Configuration(true, Set.of(SOURCE), 1, Duration.ofMillis(1)));
        assertThrows(IllegalArgumentException.class, () -> new ContactConsentReceiptRegistry.Configuration(true, Set.of(SOURCE), 1, Duration.ofHours(2)));
        assertThrows(IllegalArgumentException.class, () -> new ContactConsentReceiptRegistry.Configuration(true, Set.of(), 1, Duration.ofMinutes(1)));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeService.ConsentChallenge(SOURCE, UUID.randomUUID(), "invalid", Set.of(ContactIntakeService.Purpose.ASSISTANCE)));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeService.ConsentChallenge(SOURCE, UUID.randomUUID(), "a".repeat(64), Set.of()));
    }

    private static ContactIntakeService.Request request(UUID id, String name, String token) {
        return new ContactIntakeService.Request(id, Map.of("work_email", "visitor@example.test", "name", name), true, false, true, token);
    }

    private static ContactIntakeService.ConsentChallenge challenge(UUID id) {
        return new ContactIntakeService.ConsentChallenge(SOURCE, id, "b".repeat(64), Set.of(ContactIntakeService.Purpose.ASSISTANCE));
    }

    private static ContactIntakeService.ConsentInput input(ContactIntakeService.ConsentChallenge challenge, String token) {
        return new ContactIntakeService.ConsentInput(challenge.source(), challenge.submissionId(), challenge.digest(), challenge.purposes(), token, NOW);
    }

    private static final class Fixture {
        final MutableClock clock = new MutableClock();
        final ContactConsentReceiptRegistry registry;
        final ContactIntakeService intake;
        Fixture(int capacity) {
            registry = new ContactConsentReceiptRegistry(new ContactConsentReceiptRegistry.Configuration(true, Set.of(SOURCE), capacity, Duration.ofMinutes(1)), clock);
            intake = new ContactIntakeService(new ContactIntakeService.Policy(true, Set.of(SOURCE), Set.of(ContactIntakeService.Field.values()),
                    Set.of(ContactIntakeService.Purpose.values()), Duration.ofMinutes(2)), registry, clock);
        }
    }

    private static final class MutableClock extends Clock {
        Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException(); return this; }
        @Override public Instant instant() { return now; }
    }
}