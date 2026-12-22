package com.sim.chatserver.service.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class ScopedIdentityTest {
    private static final String UPSTREAM = "a".repeat(64);

    @Test
    void identicalSessionIdsRemainSeparatedByUpstreamEmbedAndCustomer() {
        var scope = new ScopedIdentity.Scope(UPSTREAM, "embed", "customer-a", "same-session");
        assertNotEquals(scope, new ScopedIdentity.Scope("b".repeat(64), "embed", "customer-a", "same-session"));
        assertNotEquals(scope, new ScopedIdentity.Scope(UPSTREAM, "other-embed", "customer-a", "same-session"));
        assertNotEquals(scope, new ScopedIdentity.Scope(UPSTREAM, "embed", "customer-b", "same-session"));
        assertEquals(scope, new ScopedIdentity.Scope(UPSTREAM, "embed", "customer-a", "same-session"));
    }

    @Test
    void externalSubjectsPreserveExactIssuerCustomerAndOpaqueSubjectCase() {
        var subject = new ScopedIdentity.Subject("https://issuer.test/realm", "customer-a", "Subject-A");
        assertNotEquals(subject, new ScopedIdentity.Subject("https://issuer.test/realm", "customer-a", "subject-a"));
        assertNotEquals(subject, new ScopedIdentity.Subject("https://issuer.test/realm", "customer-b", "Subject-A"));
        assertNotEquals(subject, new ScopedIdentity.Subject("https://issuer.test/other", "customer-a", "Subject-A"));
        assertEquals("Subject-A", subject.subjectId());
    }

    @Test
    void scopeAndSubjectRejectAmbiguousOversizedAndCredentialBearingValues() {
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Scope("not-a-key", "embed", "customer", "session"));
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Scope(UPSTREAM, "embed", "customer", " session"));
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Scope(UPSTREAM, "embed", "customer", "x\nforged"));
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Scope(UPSTREAM, "embed", "customer", "\u00e9".repeat(65)));
        for (String issuer : new String[]{"http://issuer.test", "https://user:secret@issuer.test", "https://issuer.test?token=secret", "https://issuer.test/#fragment"}) {
            assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Subject(issuer, "customer", "subject"));
        }
    }

    @Test
    void browserOrModelObservationsCannotAssertAuthenticatedIdentityOrRawSensitiveFields() {
        Instant now = Instant.parse("2026-11-16T12:00:00Z");
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Observation(
                ScopedIdentity.Level.AUTHENTICATED, "browser", now, Map.of()));
        for (String field : new String[]{"ip", "user_agent", "email", "name", "password", "authenticated", "customer_id"}) {
            assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Observation(
                    ScopedIdentity.Level.OBSERVED, "browser", now, Map.of(field, "untrusted")));
        }
    }

    @Test
    void contextIsAnImmutableBoundedSnapshotRatherThanAnIdentityLookupHint() {
        Map<String, String> input = new HashMap<>();
        input.put("language", "en");
        var observation = new ScopedIdentity.Observation(ScopedIdentity.Level.SELF_REPORTED,
                "local-test", Instant.parse("2026-11-16T12:00:00Z"), input);
        input.put("language", "fr");
        assertEquals("en", observation.context().get("language"));
        assertThrows(UnsupportedOperationException.class, () -> observation.context().put("language", "de"));
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED,
                "local-test", observation.observedAt(), Map.of("page_path", "x".repeat(2049))));
    }

    @Test
    void partiallyPopulatedOrMixedAuthenticatedEvidenceIsRejected() {
        var scope = new ScopedIdentity.Scope(UPSTREAM, "embed", "customer", "session");
        var subject = new ScopedIdentity.Subject("https://issuer.test", "customer", "subject");
        Instant now = Instant.parse("2026-11-16T12:00:00Z");
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Event(java.util.UUID.randomUUID(),
                scope, ScopedIdentity.Level.OBSERVED, ScopedIdentity.Action.OBSERVE, subject, "test", now, now,
                null, now.plusSeconds(60), Map.of(), "actor", "test", null));
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Event(java.util.UUID.randomUUID(),
                scope, ScopedIdentity.Level.AUTHENTICATED, ScopedIdentity.Action.OBSERVE, subject, "test", now, now,
                now, now.plusSeconds(60), Map.of(), "actor", "test", null));
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.Event(java.util.UUID.randomUUID(),
            scope, ScopedIdentity.Level.AUTHENTICATED, ScopedIdentity.Action.LINK, subject, "test", now, now,
            now.plusSeconds(1), now.plusSeconds(60), Map.of(), "actor", "test", null));
    }

    @Test
    void recordStringRepresentationsDoNotLeakOpaqueSubjectsActorsOrPageValues() {
        var scope = new ScopedIdentity.Scope(UPSTREAM, "private-embed", "private-customer", "private-session");
        var subject = new ScopedIdentity.Subject("https://issuer.test", "private-customer", "private-subject");
        var actor = new ScopedIdentity.Access("private-actor", "private-customer", ScopedIdentity.Role.ADMIN);
        var observation = new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED, "widget", Instant.EPOCH,
                Map.of("page_path", "/private-path"));
        for (Object value : java.util.List.of(scope, scope.grant(), subject, actor, observation,
                new ScopedIdentity.Proof(subject, "portal", Instant.EPOCH),
                new ScopedIdentity.BoundProof(scope, new ScopedIdentity.Proof(subject, "portal", Instant.EPOCH)))) {
            org.junit.jupiter.api.Assertions.assertFalse(value.toString().contains("private-"));
        }
    }

    @Test
    void boundProofRejectsMissingValuesAndCustomerMismatch() {
        var scope = new ScopedIdentity.Scope(UPSTREAM, "embed", "customer-a", "session");
        var proof = new ScopedIdentity.Proof(new ScopedIdentity.Subject("https://issuer.test", "customer-b", "subject"),
                "portal", Instant.EPOCH);
        assertThrows(NullPointerException.class, () -> new ScopedIdentity.BoundProof(null, proof));
        assertThrows(NullPointerException.class, () -> new ScopedIdentity.BoundProof(scope, null));
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentity.BoundProof(scope, proof));
    }
}