package com.sim.chatserver.web.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;

class WidgetSyncJdbcStoreTest {

    @Test
    void normalizeSummaryPrompt_trimsNormalizesAndTruncates() throws Exception {
        WidgetSyncJdbcStore store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 10);

        String normalized = (String) invoke(store, "normalizeSummaryPrompt", new Class[]{String.class}, "\r\n  hello\rworld\n  ");
        assertEquals("hello\nworl", normalized);
    }

    @Test
    void quoteIdentifier_allowsSafeNamesAndRejectsUnsafeOnes() throws Exception {
        WidgetSyncJdbcStore store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 5000);

        assertEquals("\"safe_name\"", invoke(store, "quoteIdentifier", new Class[]{String.class}, "safe_name"));

        Exception ex = assertThrows(Exception.class,
                () -> invoke(store, "quoteIdentifier", new Class[]{String.class}, "bad-name"));
        assertEquals(IllegalArgumentException.class, ex.getCause().getClass());
    }

    @Test
    void persistedValueReaders_applyValidationAndFallbacks() throws Exception {
        WidgetSyncJdbcStore store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 5000);
        ResultSet rs = mock(ResultSet.class);

        when(rs.getCharacterStream("interval")).thenReturn(null);
        when(rs.getBytes("interval")).thenReturn(null);
        when(rs.getString("interval")).thenReturn("600");

        when(rs.getCharacterStream("badInterval")).thenReturn(null);
        when(rs.getBytes("badInterval")).thenReturn(null);
        when(rs.getString("badInterval")).thenReturn("abc");

        when(rs.getCharacterStream("enabled")).thenReturn(null);
        when(rs.getBytes("enabled")).thenReturn(null);
        when(rs.getString("enabled")).thenReturn("t");

        when(rs.getCharacterStream("badBool")).thenReturn(null);
        when(rs.getBytes("badBool")).thenReturn(null);
        when(rs.getString("badBool")).thenReturn("maybe");

        long interval = (long) invoke(store, "readPersistedIntervalSeconds", new Class[]{ResultSet.class, String.class, long.class}, rs, "interval", 300L);
        long badInterval = (long) invoke(store, "readPersistedIntervalSeconds", new Class[]{ResultSet.class, String.class, long.class}, rs, "badInterval", 300L);
        boolean enabled = (boolean) invoke(store, "readPersistedBoolean", new Class[]{ResultSet.class, String.class, boolean.class}, rs, "enabled", false);
        boolean fallbackBool = (boolean) invoke(store, "readPersistedBoolean", new Class[]{ResultSet.class, String.class, boolean.class}, rs, "badBool", true);

        assertEquals(600L, interval);
        assertEquals(300L, badInterval);
        assertEquals(true, enabled);
        assertEquals(true, fallbackBool);
    }

    @Test
    void readDbText_returnsEmptyWhenResultSetReadFails() throws Exception {
        WidgetSyncJdbcStore store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 5000);
        ResultSet rs = mock(ResultSet.class);

        when(rs.getCharacterStream("c")).thenThrow(new SQLException("boom"));
        when(rs.getBytes("c")).thenThrow(new SQLException("boom"));
        when(rs.getString("c")).thenThrow(new SQLException("boom"));
        when(rs.getObject("c")).thenThrow(new SQLException("boom"));

        String value = (String) invoke(store, "readDbText", new Class[]{ResultSet.class, String.class, int.class}, rs, "c", 10);
        assertEquals("", value);
    }

    private static Object invoke(Object target, String methodName, Class<?>[] types, Object... args) throws Exception {
        Method method = target.getClass().getDeclaredMethod(methodName, types);
        method.setAccessible(true);
        return method.invoke(target, args);
    }

    @Test
    void metadataOnlyPersistsForNewRowsAndDoesNotBackfillConflicts() throws Exception {
        ConnectionFixture fixture = new ConnectionFixture(new int[]{1, 0});
        var store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 5000);
        var metadata = new WidgetSyncMetadata("parsed", "string", "https://local.test", "nested", true, false).toJson("legacy");
        var first = new ChatUpsertRow("new-chat", "prompt", "response", null, "session", "legacy", metadata);
        var known = new ChatUpsertRow("known-chat", "prompt", "response", null, "session", "legacy", metadata);
        Object inserted = invoke(store, "insertWidgetChats", new Class<?>[]{java.sql.Connection.class, String.class,
                java.util.List.class, String.class, String.class}, fixture.connection, "local_widget",
                java.util.List.of(first, known), "a".repeat(64), "embed-a");
        assertEquals(1, inserted);
        org.mockito.Mockito.verify(fixture.metadataInsert).setString(3, "new-chat");
        org.mockito.Mockito.verify(fixture.metadataInsert, org.mockito.Mockito.never()).setString(3, "known-chat");
        org.mockito.Mockito.verify(fixture.connection).commit();
        org.mockito.Mockito.verify(fixture.connection).releaseSavepoint(fixture.checkpoint);
    }

    @Test
    void disabledScopeDoesNotCreateMetadataTablesOrSavepoints() throws Exception {
        ConnectionFixture fixture = new ConnectionFixture(new int[]{1});
        var store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 5000);
        var row = new ChatUpsertRow("new-chat", "prompt", "response", null, "session", "legacy");
        assertEquals(1, invoke(store, "insertWidgetChats", new Class<?>[]{java.sql.Connection.class, String.class,
                java.util.List.class}, fixture.connection, "local_widget", java.util.List.of(row)));
        org.mockito.Mockito.verify(fixture.connection, org.mockito.Mockito.never()).setSavepoint();
        org.mockito.Mockito.verifyNoInteractions(fixture.metadataCreate, fixture.metadataInsert);
        org.mockito.Mockito.verify(fixture.connection).commit();
    }

    @Test
    void unknownBatchRowCountPreservesLegacyCountWithoutGuessingMetadataBackfill() throws Exception {
        ConnectionFixture fixture = new ConnectionFixture(new int[]{java.sql.Statement.SUCCESS_NO_INFO});
        var store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 5000);
        var metadata = new WidgetSyncMetadata("absent", "none", "", "", false, false).toJson("");
        var row = new ChatUpsertRow("possibly-known-chat", "prompt", "response", null, "session", "", metadata);
        assertEquals(1, invoke(store, "insertWidgetChats", new Class<?>[]{java.sql.Connection.class, String.class,
                java.util.List.class, String.class, String.class}, fixture.connection, "local_widget",
                java.util.List.of(row), "a".repeat(64), "embed-a"));
        org.mockito.Mockito.verify(fixture.connection, org.mockito.Mockito.never()).setSavepoint();
        org.mockito.Mockito.verifyNoInteractions(fixture.metadataCreate, fixture.metadataInsert);
        org.mockito.Mockito.verify(fixture.connection).commit();
    }

    @Test
    void metadataSqlFailureRollsBackOnlyOptionalMetadataAndCommitsChats() throws Exception {
        ConnectionFixture fixture = new ConnectionFixture(new int[]{1});
        org.mockito.Mockito.doThrow(new SQLException("synthetic metadata failure")).when(fixture.metadataCreate).execute();
        var store = new WidgetSyncJdbcStore(300, true, 200, 200, 2000, 200000, 5000);
        var metadata = new WidgetSyncMetadata("absent", "none", "", "", false, false).toJson("");
        var row = new ChatUpsertRow("new-chat", "prompt", "response", null, "session", "", metadata);
        assertEquals(1, invoke(store, "insertWidgetChats", new Class<?>[]{java.sql.Connection.class, String.class,
                java.util.List.class, String.class, String.class}, fixture.connection, "local_widget",
                java.util.List.of(row), "a".repeat(64), "embed-a"));
        org.mockito.Mockito.verify(fixture.connection).rollback(fixture.checkpoint);
        org.mockito.Mockito.verify(fixture.connection, org.mockito.Mockito.never()).rollback();
        org.mockito.Mockito.verify(fixture.connection).commit();
    }

    private static final class ConnectionFixture {
        final java.sql.Connection connection = mock(java.sql.Connection.class);
        final java.sql.PreparedStatement chats = mock(java.sql.PreparedStatement.class);
        final java.sql.PreparedStatement metadataCreate = mock(java.sql.PreparedStatement.class);
        final java.sql.PreparedStatement metadataInsert = mock(java.sql.PreparedStatement.class);
        final java.sql.Savepoint checkpoint = mock(java.sql.Savepoint.class);

        ConnectionFixture(int[] batchResult) throws Exception {
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.setSavepoint()).thenReturn(checkpoint);
            when(chats.executeBatch()).thenReturn(batchResult);
            when(connection.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                if (sql.startsWith("CREATE TABLE IF NOT EXISTS widget_chat_metadata")) return metadataCreate;
                if (sql.startsWith("INSERT INTO widget_chat_metadata")) return metadataInsert;
                return chats;
            });
        }
    }
}
