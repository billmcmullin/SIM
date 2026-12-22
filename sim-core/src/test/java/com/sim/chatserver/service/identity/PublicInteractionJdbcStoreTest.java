package com.sim.chatserver.service.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

class PublicInteractionJdbcStoreTest {
    private final Instant now = Instant.parse("2026-11-16T12:00:00Z");
    private final PublicInteractionService.Event event = new PublicInteractionService.Event("a".repeat(64),
            "synthetic", new ScopedIdentity.Grant("b".repeat(64), "public-embed", "synthetic-customer"),
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Map.of("language", "en"),
            "c".repeat(64), now, now.plusSeconds(3600), true);

    @Test
    void insertionIsPreparedAnonymousAndCommittedWithoutIdentityOrReceiptData() throws Exception {
        var fixture = new Fixture();
        var result = fixture.store.insert(event, 10);
        assertFalse(result.duplicate());
        var insert = fixture.statement(PublicInteractionJdbcStore.INSERT_SQL);
        verify(insert).setString(1, event.siteKey());
        verify(insert).setString(3, event.grant().upstreamKey());
        verify(insert).setString(9, "ANONYMOUS");
        verify(insert).setString(10, "server_peer_unverified");
        verify(insert).setTimestamp(12, Timestamp.from(now));
        verify(insert).executeUpdate();
        verify(fixture.connection).commit();
        assertTrue(fixture.statements.keySet().stream().noneMatch(sql -> sql.contains("sim_identity_events")
                || sql.contains("customer_identity") || sql.contains("widget_chat_metadata")));
    }

    @Test
    void identicalRetryReturnsOriginalTimeWithoutInsertingOrCountingCapacity() throws Exception {
        var fixture = new Fixture();
        var rows = fixture.rows(PublicInteractionJdbcStore.FIND_SQL);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn(event.digest());
        when(rows.getTimestamp(2)).thenReturn(Timestamp.from(now.minusSeconds(1)));
        var result = fixture.store.insert(event, 1);
        assertTrue(result.duplicate());
        assertEquals(now.minusSeconds(1), result.observedAt());
        assertFalse(fixture.statements.containsKey(PublicInteractionJdbcStore.INSERT_SQL));
        verify(fixture.connection).commit();
    }

    @Test
    void changedReplayRollsBackRatherThanOverwriting() throws Exception {
        var fixture = new Fixture();
        var rows = fixture.rows(PublicInteractionJdbcStore.FIND_SQL);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn("d".repeat(64));
        var failure = assertThrows(PublicInteractionService.Rejected.class, () -> fixture.store.insert(event, 10));
        assertEquals(PublicInteractionService.Reason.CONFLICT, failure.reason());
        verify(fixture.connection).rollback();
        verify(fixture.connection, never()).commit();
        assertFalse(fixture.statements.containsKey(PublicInteractionJdbcStore.INSERT_SQL));
    }

    @Test
    void capacityAndContentionFailWithoutCommitting() throws Exception {
        var full = new Fixture();
        when(full.rows("SELECT count(*) FROM sim_public_interactions WHERE site_key = ?").getLong(1)).thenReturn(10L);
        assertEquals(PublicInteractionService.Reason.CAPACITY,
                assertThrows(PublicInteractionService.Rejected.class, () -> full.store.insert(event, 10)).reason());
        verify(full.connection).rollback();
        var busy = new Fixture();
        when(busy.rows("SELECT pg_try_advisory_xact_lock(?)").getBoolean(1)).thenReturn(false);
        assertEquals(PublicInteractionService.Reason.RATE_LIMIT,
                assertThrows(PublicInteractionService.Rejected.class, () -> busy.store.insert(event, 10)).reason());
        verify(busy.connection).rollback();
        verify(busy.connection, never()).commit();
    }

    @Test
    void callerOwnedTransactionUsesSavepointAndNeverCommits() throws Exception {
        var fixture = new Fixture();
        when(fixture.connection.getAutoCommit()).thenReturn(false);
        Savepoint checkpoint = mock(Savepoint.class);
        when(fixture.connection.setSavepoint()).thenReturn(checkpoint);
        fixture.store.insert(event, 10);
        verify(fixture.connection).releaseSavepoint(checkpoint);
        verify(fixture.connection, never()).commit();
        verify(fixture.connection, never()).setAutoCommit(true);
    }

    @Test
    void explicitConnectionInsertionLeavesTransactionOwnershipWithCaller() throws Exception {
        var fixture = new Fixture();
        when(fixture.connection.getAutoCommit()).thenReturn(false);
        var result = fixture.store.insert(fixture.connection, event, 10);
        assertFalse(result.duplicate());
        verify(fixture.dataSource, never()).getConnection();
        verify(fixture.connection, never()).commit();
        verify(fixture.connection, never()).rollback();
        verify(fixture.connection, never()).close();
        verify(fixture.connection, never()).setAutoCommit(true);
        verify(fixture.connection, never()).setSavepoint();
        verify(fixture.statement(PublicInteractionJdbcStore.INSERT_SQL)).executeUpdate();
    }

    @Test
    void explicitConnectionRequiresAnActiveTransaction() throws Exception {
        var fixture = new Fixture();
        assertThrows(IllegalStateException.class, () -> fixture.store.insert(fixture.connection, event, 10));
        verify(fixture.dataSource, never()).getConnection();
        verify(fixture.connection, never()).prepareStatement(anyString());
        assertFalse(fixture.statements.containsKey(PublicInteractionJdbcStore.INSERT_SQL));
    }

    @Test
    void transactionalCaptureWritesOnlyThroughTheVerifierConnection() throws Exception {
        var fixture = new Fixture();
        when(fixture.connection.getAutoCommit()).thenReturn(false);
        var input = new PublicInteractionService.ConsentInput(event.siteId(), "https://site.example.test", event.grant(),
                event.eventId(), event.visitorId(), event.sessionId(), event.digest(), "a".repeat(43), now);
        PublicInteractionService.TransactionalCaptureVerifier verifier = new PublicInteractionService.TransactionalCaptureVerifier() {
            @Override public PublicInteractionService.CaptureApproval authorize(PublicInteractionService.ConsentInput ignored) {
                throw new AssertionError("Standalone authorization is not atomic");
            }
            @Override public PublicInteractionService.Result capture(DataSource expected,
                    PublicInteractionService.ConsentInput actual, PublicInteractionService.CaptureWrite write) throws SQLException {
                org.junit.jupiter.api.Assertions.assertSame(fixture.dataSource, expected);
                org.junit.jupiter.api.Assertions.assertSame(input, actual);
                return write.insert(fixture.connection, PublicInteractionService.CaptureApproval.forInput(actual,
                        now.minusSeconds(1), now.plusSeconds(60), now.minusSeconds(1), now.plusSeconds(30)));
            }
        };
        assertFalse(fixture.store.capture(verifier, input, approval -> event, 10).duplicate());
        verify(fixture.dataSource, never()).getConnection();
        verify(fixture.connection, never()).commit();
        verify(fixture.connection, never()).rollback();
        verify(fixture.connection, never()).close();
    }

    @Test
    void cleanupUsesBothStoredExpiryAndCurrentRetentionCap() throws Exception {
        var fixture = new Fixture();
        fixture.store.insert(event, 10);
        var purge = fixture.statement("DELETE FROM sim_public_interactions WHERE site_key = ? AND (expires_at <= ? OR observed_at <= ?)");
        verify(purge).setString(1, event.siteKey());
        verify(purge).setTimestamp(2, Timestamp.from(now));
        verify(purge).setTimestamp(3, Timestamp.from(now.minusSeconds(3600)));
    }

    @Test
    void databaseExceptionsDoNotExposePayloadOrCredentials() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("private-payload-and-secret", "08001", 7));
        var failure = assertThrows(SQLException.class, () -> new PublicInteractionJdbcStore(dataSource).insert(event, 10));
        assertEquals("08001", failure.getSQLState());
        assertEquals(7, failure.getErrorCode());
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains("private-payload"));
    }

    private static final class Fixture {
        final Connection connection = mock(Connection.class);
        final DataSource dataSource = mock(DataSource.class);
        final Map<String, PreparedStatement> statements = new HashMap<>();
        final Map<String, ResultSet> results = new HashMap<>();
        final PublicInteractionJdbcStore store = new PublicInteractionJdbcStore(dataSource);
        private boolean autoCommit = true;

        Fixture() throws SQLException {
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenAnswer(call -> autoCommit);
            org.mockito.Mockito.doAnswer(call -> {
                autoCommit = call.getArgument(0);
                return null;
            }).when(connection).setAutoCommit(org.mockito.ArgumentMatchers.anyBoolean());
            when(connection.prepareStatement(anyString())).thenAnswer(call -> statement(call.getArgument(0)));
            when(rows(PublicInteractionJdbcStore.EXISTS_SQL).getBoolean(1)).thenReturn(true);
            when(rows("SELECT pg_try_advisory_xact_lock(?)").getBoolean(1)).thenReturn(true);
            when(rows(PublicInteractionJdbcStore.FIND_SQL).next()).thenReturn(false);
        }

        PreparedStatement statement(String sql) throws SQLException {
            if (!statements.containsKey(sql)) {
                PreparedStatement statement = mock(PreparedStatement.class);
                ResultSet result = mock(ResultSet.class);
                when(result.next()).thenReturn(true);
                when(statement.executeQuery()).thenReturn(result);
                statements.put(sql, statement);
                results.put(sql, result);
            }
            return statements.get(sql);
        }

        ResultSet rows(String sql) throws SQLException {
            statement(sql);
            return results.get(sql);
        }
    }
}