package com.sim.chatserver.web.admin;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class HealthAlertJournalTest {
    @Test
    void operationalMirrorIsEmittedOnlyAfterCommitAndCannotUndoTheClaim() throws Exception {
        for (boolean loggingFails : new boolean[]{false, true}) {
            var dataSource = mock(DataSource.class);
            var connection = mock(Connection.class);
            var statement = mock(PreparedStatement.class);
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeUpdate()).thenReturn(1);
            var emitted = new java.util.concurrent.atomic.AtomicBoolean();
            Instant now = Instant.parse("2026-12-22T12:00:00Z");
            try (var logging = org.mockito.Mockito.mockStatic(com.sim.chatserver.util.ServerDiagnosticsLog.class)) {
                logging.when(() -> com.sim.chatserver.util.ServerDiagnosticsLog.operational(
                        org.mockito.ArgumentMatchers.eq(com.sim.chatserver.util.ServerDiagnosticsLog.Event.REBOOT_CLAIMED),
                        org.mockito.ArgumentMatchers.eq(HealthAlertJournal.incidentId(now)), org.mockito.ArgumentMatchers.any()))
                        .thenAnswer(invocation -> {
                            verify(connection).commit();
                            verify(connection).close();
                            emitted.set(true);
                            if (loggingFails) throw new IllegalStateException("synthetic sink fault");
                            return null;
                        });
                assertNotNull(new HealthAlertJournal(dataSource).claimRestart(now, now));
                assertTrue(emitted.get());
            }
        }
    }

    @Test
    void failedCommitCannotReturnAUsableRestartClaim() throws Exception {
        var dataSource = mock(DataSource.class);
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);
        org.mockito.Mockito.doThrow(new SQLException("synthetic commit failure")).when(connection).commit();
        var journal = new HealthAlertJournal(dataSource);
        Instant now = Instant.parse("2026-12-17T12:00:00Z");
        try (var logging = org.mockito.Mockito.mockStatic(com.sim.chatserver.util.ServerDiagnosticsLog.class)) {
            assertThrows(SQLException.class, () -> journal.claimRestart(now, now));
            logging.verifyNoInteractions();
        }
        verify(connection).rollback();
        verify(statement, org.mockito.Mockito.times(2)).executeUpdate();
    }

    @Test
    void failedNotificationWriteRollsBackAndNeverCommitsAnIntent() throws Exception {
        var dataSource = mock(DataSource.class);
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false, true);
        when(rows.getString("state")).thenReturn("OPEN");
        when(statement.executeUpdate()).thenThrow(new SQLException("synthetic write failure"));
        var journal = new HealthAlertJournal(dataSource);
        Instant now = Instant.parse("2026-12-17T12:00:00Z");
        assertThrows(SQLException.class, () -> journal.enqueue(now, HealthAlertJournal.NoticeKind.OFFLINE,
                "synthetic-config-fingerprint", now, 60));
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(statement).executeUpdate();
        verify(connection).close();
    }
}