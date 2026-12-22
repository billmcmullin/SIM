package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.sql.SQLException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import com.sim.chatserver.service.identity.ScopedIdentity;

class ContactProfileJdbcStoreTest {
    private static final Instant NOW = Instant.parse("2026-11-18T20:00:00Z");
    private static final String SCHEMA = "sim_contact_" + "a".repeat(32);
    private static final ContactIntakeService.Source SOURCE = new ContactIntakeService.Source("site", "https://intake.example.test",
            new ScopedIdentity.Grant("b".repeat(64), "embed", "customer"));
    private static final ScopedIdentity.Access BACKEND = new ScopedIdentity.Access("backend", "customer", ScopedIdentity.Role.INTEGRATION);
    private static final ScopedIdentity.Access ADMIN = new ScopedIdentity.Access("reviewer", "customer", ScopedIdentity.Role.ADMIN);
    private static final UUID PROFILE = UUID.randomUUID();

    @Test
    void disabledStoreCannotInitializeReadWriteOrQueryOutcomes() {
        var database = mock(DataSource.class);
        var store = store(database, ContactIntakeService.Policy.disabled());
        var draft = draft(NOW);
        assertThrows(SecurityException.class, () -> store.initialize(BACKEND, SOURCE));
        assertThrows(SecurityException.class, () -> store.retain(BACKEND, PROFILE, "consent-v1", draft));
        assertThrows(SecurityException.class, () -> store.load(ADMIN, SOURCE, PROFILE));
        assertThrows(SecurityException.class, () -> store.recordedAt(BACKEND, SOURCE, PROFILE, draft.submissionId()));
        verifyNoInteractions(database);
    }

    @Test
    void rolesCustomersAndExactSourcesAreCheckedBeforeStorage() {
        var database = mock(DataSource.class);
        var store = store(database, policy());
        var analyst = new ScopedIdentity.Access("analyst", "customer", ScopedIdentity.Role.ANALYST);
        var wrong = new ScopedIdentity.Access("backend", "other-customer", ScopedIdentity.Role.INTEGRATION);
        assertThrows(SecurityException.class, () -> store.initialize(ADMIN, SOURCE));
        assertThrows(SecurityException.class, () -> store.retain(ADMIN, PROFILE, "consent-v1", draft(NOW)));
        assertThrows(SecurityException.class, () -> store.retain(wrong, PROFILE, "consent-v1", draft(NOW)));
        assertThrows(SecurityException.class, () -> store.load(BACKEND, SOURCE, PROFILE));
        assertThrows(SecurityException.class, () -> store.load(analyst, SOURCE, PROFILE));
        assertThrows(SecurityException.class, () -> store.recordedAt(ADMIN, SOURCE, PROFILE, UUID.randomUUID()));
        var other = new ContactIntakeService.Source("other-site", SOURCE.origin(), SOURCE.grant());
        assertThrows(SecurityException.class, () -> store.recordedAt(BACKEND, other, PROFILE, UUID.randomUUID()));
        verifyNoInteractions(database);
    }

    @Test
    void invalidIdentifiersConsentVersionsAndDraftsNeverReachTheDatabase() {
        var database = mock(DataSource.class);
        var store = store(database, policy());
        assertThrows(IllegalArgumentException.class, () -> store.retain(BACKEND, null, "consent-v1", draft(NOW)));
        assertThrows(IllegalArgumentException.class, () -> store.retain(BACKEND, new UUID(0, 0), "consent-v1", draft(NOW)));
        assertThrows(IllegalArgumentException.class, () -> store.retain(BACKEND, PROFILE, "unapproved version", draft(NOW)));
        assertThrows(IllegalArgumentException.class, () -> store.retain(BACKEND, PROFILE, "consent-v1", null));
        assertThrows(IllegalArgumentException.class, () -> store.retain(BACKEND, PROFILE, "consent-v1",
            new ContactIntakeService.Draft(SOURCE, UUID.randomUUID(), Map.of("work_email", "visitor@example.test"),
                Set.of(ContactIntakeService.Purpose.ASSISTANCE), false, NOW)));
        assertThrows(IllegalArgumentException.class, () -> store.retain(BACKEND, PROFILE, "consent-v1",
                new ContactIntakeService.Draft(SOURCE, UUID.randomUUID(), Map.of("name", "Sandbox"),
                        Set.of(ContactIntakeService.Purpose.ASSISTANCE), false, NOW)));
        verifyNoInteractions(database);
    }

    @Test
    void futureExpiredAndNonMicrosecondSubmissionsAreRejectedBeforeStorage() {
        var database = mock(DataSource.class);
        var store = store(database, policy());
        for (Instant invalid : new Instant[] {NOW.plusSeconds(1), NOW.minus(Duration.ofDays(800)), NOW.minusNanos(1)}) {
            assertThrows(IllegalArgumentException.class, () -> store.retain(BACKEND, PROFILE, "consent-v1", draft(invalid)));
        }
        verifyNoInteractions(database);
    }

    @Test
    void namespaceAndCapacityAreExplicitAndBounded() {
        var database = mock(DataSource.class);
        for (String invalid : new String[] {"public", "sim_contact_unsafe;DROP SCHEMA public", "sim_contact_" + "a".repeat(33)}) {
            assertThrows(IllegalArgumentException.class, () -> new ContactProfileJdbcStore(database, cipher(), policy(),
                    Clock.fixed(NOW, ZoneOffset.UTC), invalid, 16));
        }
        for (int invalid : new int[] {0, 4097}) {
            assertThrows(IllegalArgumentException.class, () -> new ContactProfileJdbcStore(database, cipher(), policy(),
                    Clock.fixed(NOW, ZoneOffset.UTC), SCHEMA, invalid));
        }
        verifyNoInteractions(database);
    }

    @Test
    void databaseExceptionsDoNotExposeSensitiveDriverDetails() throws SQLException {
        var database = mock(DataSource.class);
        when(database.getConnection()).thenThrow(new SQLException("visitor@example.test secret-driver-detail", "08001", 7));
        var failure = assertThrows(SQLException.class,
                () -> store(database, policy()).retain(BACKEND, PROFILE, "consent-v1", draft(NOW)));
        assertEquals("Contact profile storage unavailable", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals("08001", failure.getSQLState());
    }

    @Test
    void failedRollbackNeverEnablesAutoCommitOnAnUncertainTransaction() throws SQLException {
        var database = mock(DataSource.class);
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(database.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement("CREATE SCHEMA " + SCHEMA)).thenReturn(statement);
        when(statement.execute()).thenThrow(new SQLException("synthetic statement failure"));
        doThrow(new SQLException("synthetic rollback failure")).when(connection).rollback();
        var failure = assertThrows(SQLException.class, () -> store(database, policy()).initialize(BACKEND, SOURCE));
        assertEquals("Contact profile storage unavailable", failure.getMessage());
        verify(connection).setAutoCommit(false);
        verify(connection, never()).setAutoCommit(true);
        verify(connection, never()).commit();
        verify(connection).close();
    }

    @Test
    void statementSetupFailureClosesTheStatementAndPreservesThePrimaryError() throws SQLException {
        for (boolean closeFails : new boolean[] {false, true}) {
            var database = mock(DataSource.class);
            var connection = mock(Connection.class);
            var statement = mock(PreparedStatement.class);
            when(database.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareStatement("CREATE SCHEMA " + SCHEMA)).thenReturn(statement);
            var setupFailure = new SQLException("synthetic timeout setup failure", "HYT00", 7);
            doThrow(setupFailure).when(statement).setQueryTimeout(3);
            if (closeFails) doThrow(new SQLException("synthetic close failure", "ZZZZZ", 8)).when(statement).close();
            var failure = assertThrows(SQLException.class, () -> store(database, policy()).initialize(BACKEND, SOURCE));
            assertEquals("HYT00", failure.getSQLState());
            assertEquals(7, failure.getErrorCode());
            assertEquals(closeFails ? 1 : 0, setupFailure.getSuppressed().length);
            verify(statement).close();
            verify(connection).rollback();
            verify(connection, never()).commit();
        }
    }

    @Test
    void scopeHashUsesTheExistingUtf8LengthPrefixFormat() throws Exception {
        var source = new ContactIntakeService.Source(SOURCE.siteId(), SOURCE.origin(),
                new ScopedIdentity.Grant(SOURCE.grant().upstreamKey(), "embed-\u00e9", SOURCE.grant().customerId()));
        var method = ContactProfileJdbcStore.class.getDeclaredMethod("scope", ContactIntakeService.Source.class);
        method.setAccessible(true);
        try (var bytes = new java.io.ByteArrayOutputStream(); var output = new java.io.DataOutputStream(bytes)) {
            for (String part : java.util.List.of("sim-contact-storage-scope-v1", source.siteId(), source.origin(),
                    source.grant().upstreamKey(), source.grant().embedId(), source.grant().customerId())) {
                byte[] encoded = part.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                output.writeInt(encoded.length);
                output.write(encoded);
            }
            output.flush();
            String expected = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
            assertEquals(expected, method.invoke(null, source));
        }
    }

    @Test
    void privacyChangesRequireEnabledBackendScopeBeforeDatabaseAccess() {
        var database = mock(DataSource.class);
        var disabled = store(database, ContactIntakeService.Policy.disabled());
        assertThrows(SecurityException.class, () -> disabled.withdraw(BACKEND, SOURCE, PROFILE, ContactIntakeService.Purpose.ASSISTANCE));
        assertThrows(SecurityException.class, () -> disabled.eraseContact(BACKEND, SOURCE, PROFILE));
        var enabled = store(database, policy());
        var wrong = new ScopedIdentity.Access("backend", "other-customer", ScopedIdentity.Role.INTEGRATION);
        var other = new ContactIntakeService.Source("other-site", SOURCE.origin(), SOURCE.grant());
        assertThrows(SecurityException.class, () -> enabled.withdraw(ADMIN, SOURCE, PROFILE, ContactIntakeService.Purpose.ASSISTANCE));
        assertThrows(SecurityException.class, () -> enabled.eraseContact(ADMIN, SOURCE, PROFILE));
        assertThrows(SecurityException.class, () -> enabled.eraseContact(wrong, SOURCE, PROFILE));
        assertThrows(SecurityException.class, () -> enabled.eraseContact(BACKEND, other, PROFILE));
        verifyNoInteractions(database);
    }

    @Test
    void invalidPrivacyTargetsFailBeforeDatabaseAccess() {
        var database = mock(DataSource.class);
        var enabled = store(database, policy());
        assertThrows(IllegalArgumentException.class, () -> enabled.withdraw(BACKEND, SOURCE, null, ContactIntakeService.Purpose.ASSISTANCE));
        assertThrows(IllegalArgumentException.class, () -> enabled.withdraw(BACKEND, SOURCE, PROFILE, null));
        assertThrows(IllegalArgumentException.class, () -> enabled.eraseContact(BACKEND, SOURCE, new UUID(0, 0)));
        verifyNoInteractions(database);
    }

    @Test
    void durableReceiptsRequireEnabledBackendAuthorityBeforeDatabaseAccess() {
        var database = mock(DataSource.class);
        var disabled = store(database, ContactIntakeService.Policy.disabled());
        UUID authorization = UUID.randomUUID();
        assertThrows(SecurityException.class, () -> disabled.issueReceipt(BACKEND, PROFILE, authorization, "consent-v1", challenge(), Duration.ofSeconds(30)));
        assertThrows(SecurityException.class, () -> disabled.submitReceipt(BACKEND, SOURCE, PROFILE, authorization, "consent-v1", receiptRequest()));
        assertThrows(SecurityException.class, () -> disabled.revokeReceipt(BACKEND, SOURCE, PROFILE, authorization, "consent-v1", UUID.randomUUID()));
        var enabled = store(database, policy());
        assertThrows(SecurityException.class, () -> enabled.issueReceipt(ADMIN, PROFILE, authorization, "consent-v1", challenge(), Duration.ofSeconds(30)));
        assertThrows(SecurityException.class, () -> enabled.submitReceipt(ADMIN, SOURCE, PROFILE, authorization, "consent-v1", receiptRequest()));
        assertThrows(SecurityException.class, () -> enabled.revokeReceipt(ADMIN, SOURCE, PROFILE, authorization, "consent-v1", UUID.randomUUID()));
        verifyNoInteractions(database);
    }

    @Test
    void durableReceiptBindingsAndLifetimeAreExplicitAndBounded() {
        var database = mock(DataSource.class);
        var enabled = store(database, policy());
        assertThrows(IllegalArgumentException.class, () -> enabled.issueReceipt(BACKEND, PROFILE, null, "consent-v1", challenge(), Duration.ofSeconds(30)));
        for (Duration invalid : new Duration[] {Duration.ZERO, Duration.ofMillis(1), Duration.ofMinutes(2)}) {
            assertThrows(IllegalArgumentException.class, () -> enabled.issueReceipt(BACKEND, PROFILE, UUID.randomUUID(), "consent-v1", challenge(), invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> enabled.submitReceipt(BACKEND, SOURCE, PROFILE, new UUID(0, 0), "consent-v1", receiptRequest()));
        assertThrows(IllegalArgumentException.class, () -> enabled.revokeReceipt(BACKEND, SOURCE, PROFILE, UUID.randomUUID(), "invalid version", UUID.randomUUID()));
        verifyNoInteractions(database);
    }

    @Test
    void durableIssuanceNeverReturnsATokenFromACallerOwnedTransaction() throws SQLException {
        var database = mock(DataSource.class);
        var connection = mock(Connection.class);
        when(database.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(false);
        assertThrows(SQLException.class, () -> store(database, policy()).issueReceipt(BACKEND, PROFILE, UUID.randomUUID(),
                "consent-v1", challenge(), Duration.ofSeconds(30)));
        verify(connection, never()).setAutoCommit(false);
        verify(connection, never()).commit();
        verify(connection).close();
    }

    private static ContactIntakeService.ConsentChallenge challenge() {
        return new ContactIntakeService.ConsentChallenge(SOURCE, UUID.randomUUID(), "a".repeat(64), Set.of(ContactIntakeService.Purpose.ASSISTANCE));
    }

    private static ContactIntakeService.Request receiptRequest() {
        return new ContactIntakeService.Request(UUID.randomUUID(), Map.of("work_email", "visitor@example.test"), true, false, false, "x".repeat(43));
    }

    private static ContactProfileJdbcStore store(DataSource database, ContactIntakeService.Policy policy) {
        return new ContactProfileJdbcStore(database, cipher(), policy, Clock.fixed(NOW, ZoneOffset.UTC), SCHEMA, 16);
    }

    private static ContactIntakeService.Policy policy() {
        return new ContactIntakeService.Policy(true, Set.of(SOURCE), Set.of(ContactIntakeService.Field.values()),
                Set.of(ContactIntakeService.Purpose.values()), Duration.ofMinutes(1));
    }

    private static ContactProfileCipher cipher() {
        return new ContactProfileCipher("test-key", Map.of("test-key", new SecretKeySpec(new byte[32], "AES")));
    }

    private static ContactIntakeService.Draft draft(Instant time) {
        return new ContactIntakeService.Draft(SOURCE, UUID.randomUUID(), Map.of("work_email", "visitor@example.test"),
            Set.of(ContactIntakeService.Purpose.ASSISTANCE), false, time, time);
    }
}