package com.sim.chatserver.service.identity;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

class ScopedIdentityJdbcStoreTest {
    private final ScopedIdentity.Scope scope = new ScopedIdentity.Scope("a".repeat(64), "embed", "customer", "session");
    private final ScopedIdentity.Access admin = new ScopedIdentity.Access("actor", "customer", ScopedIdentity.Role.ADMIN);
    private final Instant now = Instant.parse("2026-11-16T12:00:00Z");

    @Test
    void disabledServiceCannotOpenConnectionsOrCreateTables() {
        DataSource source = mock(DataSource.class);
        var service = new ScopedIdentityService(source, ScopedIdentityPolicy.disabled(), null, Clock.fixed(now, ZoneOffset.UTC));
        assertThrows(SecurityException.class, () -> service.find(admin, scope, now));
        verifyNoInteractions(source);
    }

    @Test
    void missingSchemaReadIsEmptyWithoutCreatingTables() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet result = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(ScopedIdentityJdbcStore.SCHEMA_EXISTS_SQL)).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getBoolean(1)).thenReturn(false);
        assertTrue(service(source).find(admin, scope, now).isEmpty());
        verify(connection).prepareStatement(ScopedIdentityJdbcStore.SCHEMA_EXISTS_SQL);
        verify(connection, never()).setAutoCommit(false);
    }

    @Test
    void failedAppendRollsBackEventHeadAndAuditWithoutCommitting() throws Exception {
        FailureFixture fixture = new FailureFixture(true);
        assertThrows(SQLException.class, () -> service(fixture.source).observe(admin, scope,
                new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED, "test", now, Map.of())));
        verify(fixture.connection).rollback();
        verify(fixture.connection, never()).commit();
        verify(fixture.connection).setAutoCommit(true);
    }

    @Test
    void callerOwnedTransactionUsesSavepointRatherThanGlobalCommitOrRollback() throws Exception {
        FailureFixture fixture = new FailureFixture(false);
        assertThrows(SQLException.class, () -> service(fixture.source).observe(admin, scope,
                new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED, "test", now, Map.of())));
        verify(fixture.connection).rollback(fixture.checkpoint);
        verify(fixture.connection).releaseSavepoint(fixture.checkpoint);
        verify(fixture.connection, never()).rollback();
        verify(fixture.connection, never()).commit();
    }

    @Test
    void lengthPrefixedKeysCannotConfuseOpaqueIdentifierBoundaries() {
        assertNotEquals(ScopedIdentityJdbcStore.key("a|b", "c"), ScopedIdentityJdbcStore.key("a", "b|c"));
        assertNotEquals(ScopedIdentityJdbcStore.scopeKey(scope), ScopedIdentityJdbcStore.scopeKey(
                new ScopedIdentity.Scope(scope.upstreamKey(), scope.embedId(), "other", scope.sessionId())));
    }

    @Test
    void busyLockFailsBeforeAnyEventWriteAndRollsBack() throws Exception {
        FailureFixture fixture = new FailureFixture(true);
        when(fixture.lockResult.getBoolean(1)).thenReturn(false);
        assertThrows(ScopedIdentityService.BusyException.class, () -> service(fixture.source).observe(admin, scope,
                new ScopedIdentity.Observation(ScopedIdentity.Level.OBSERVED, "test", now, Map.of())));
        verify(fixture.connection, never()).prepareStatement(ScopedIdentityJdbcStore.INSERT_EVENT_SQL);
        verify(fixture.connection).rollback();
        verify(fixture.connection, never()).commit();
    }

    private ScopedIdentityService service(DataSource source) {
        return new ScopedIdentityService(source, new ScopedIdentityPolicy(true, Duration.ofHours(1), Duration.ZERO,
                Set.of(scope.grant()), Set.of(), Set.of(), false), null, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static final class FailureFixture {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final Savepoint checkpoint = mock(Savepoint.class);
        final ResultSet lockResult = mock(ResultSet.class);

        FailureFixture(boolean owned) throws Exception {
            var schema = mock(PreparedStatement.class);
            var schemaResult = mock(ResultSet.class);
            var empty = mock(PreparedStatement.class);
            var emptyResult = mock(ResultSet.class);
            var insert = mock(PreparedStatement.class);
            var other = mock(PreparedStatement.class);
            var lock = mock(PreparedStatement.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(owned);
            when(connection.setSavepoint()).thenReturn(checkpoint);
            when(schema.executeQuery()).thenReturn(schemaResult);
            when(schemaResult.next()).thenReturn(true);
            when(schemaResult.getBoolean(1)).thenReturn(true);
            when(empty.executeQuery()).thenReturn(emptyResult);
            when(emptyResult.next()).thenReturn(false);
            when(insert.executeUpdate()).thenThrow(new SQLException("synthetic failure"));
            when(lock.executeQuery()).thenReturn(lockResult);
            when(lockResult.next()).thenReturn(true);
            when(lockResult.getBoolean(1)).thenReturn(true);
            when(connection.prepareStatement(anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                if (sql.equals("SELECT pg_try_advisory_xact_lock(?)")) return lock;
                if (sql.equals(ScopedIdentityJdbcStore.SCHEMA_EXISTS_SQL)) return schema;
                if (sql.equals(ScopedIdentityJdbcStore.CURRENT_SQL) || sql.equals(ScopedIdentityJdbcStore.HEAD_EXISTS_SQL)) return empty;
                if (sql.equals(ScopedIdentityJdbcStore.INSERT_EVENT_SQL)) return insert;
                return other;
            });
        }
    }
}