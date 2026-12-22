package com.sim.chatserver.service.widget;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WidgetHealthConfigStoreTest {

    private DataSource dataSource;
    private Connection connection;
    private PreparedStatement statement;

    private WidgetHealthConfigStore underTest;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(PreparedStatement.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);

        underTest = new WidgetHealthConfigStore(dataSource);
    }

    @Test
    void ensureTable_executesCreateAndMigrations() throws Exception {
        underTest.ensureTable();

        verify(connection, times(9)).prepareStatement(anyString());
        verify(statement, times(9)).execute();
    }

    @Test
    void ensureDefaultRow_insertsSingletonDefaults() throws Exception {
        underTest.ensureDefaultRow();

        verify(statement).setInt(1, WidgetHealthConfigStore.SINGLETON_ID);
        verify(statement).setString(2, "http://anythingllm:3001/api/v1/system");
        verify(statement).executeUpdate();
    }

    @Test
    void load_noRow_returnsNull() throws Exception {
        PreparedStatement loadPs = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);

        when(connection.prepareStatement(contains("SELECT id, healthcheck_url"))).thenReturn(loadPs);
        when(loadPs.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        WidgetHealthConfig out = underTest.load();

        assertNull(out);
    }

    @Test
    void loadPreservesPostgresBooleanValuesAndExistingAliases() throws Exception {
        for (String value : new String[]{"t", "true", "1", "yes", "y", "T", "f", "false", "0", "no", "n", " F "}) {
            ResultSet rows = mock(ResultSet.class);
            when(statement.executeQuery()).thenReturn(rows);
            when(rows.next()).thenReturn(true);
            when(rows.getBytes("healthcheck_enabled")).thenReturn(bytes(value));
            when(rows.getString("healthcheck_enabled")).thenReturn(value);
            boolean expected = java.util.Set.of("t", "true", "1", "yes", "y").contains(value.trim().toLowerCase(java.util.Locale.ROOT));
            assertEquals(expected, underTest.load().isHealthcheckEnabled(), "Stored boolean: " + value);
        }
    }

    @Test
    void load_rowPresent_normalizesFields() throws Exception {
        PreparedStatement loadPs = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);

        when(connection.prepareStatement(contains("SELECT id, healthcheck_url"))).thenReturn(loadPs);
        when(loadPs.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);

        when(rs.getInt("id")).thenReturn(1);
        when(rs.wasNull()).thenReturn(false);
        when(rs.getBytes("id")).thenReturn(bytes("1"));
        when(rs.getBytes("healthcheck_url")).thenReturn(bytes("  http://example.com/health  "));
        when(rs.getBytes("method")).thenReturn(bytes("patch"));
        when(rs.getBytes("timeout_ms")).thenReturn(bytes("200000"));
        when(rs.getBytes("healthcheck_enabled")).thenReturn(bytes("true"));
        when(rs.getBytes("check_interval_seconds")).thenReturn(bytes("600"));
        when(rs.getBytes("expect_json_field")).thenReturn(bytes("  status "));
        when(rs.getBytes("expect_json_value")).thenReturn(bytes(" up "));
        when(rs.getBytes("widget_id")).thenReturn(bytes(" wid-1 "));
        when(rs.getBytes("request_origin")).thenReturn(bytes(" https://origin.local "));
        when(rs.getBytes("request_referer")).thenReturn(bytes(" https://origin.local/r "));
        when(rs.getBytes("request_user_agent")).thenReturn(bytes(" test-agent "));
        when(rs.getBytes("request_cookie")).thenReturn(bytes(" session=abc "));
        when(rs.getBytes("api_key_header_name")).thenReturn(null);
        when(rs.getBytes("api_key_value")).thenReturn(bytes(" token "));
        when(rs.getBytes("updated_by")).thenReturn(bytes(" tester "));
        when(rs.getBytes("updated_at")).thenReturn(bytes("2026-01-01T00:00:00Z"));
        when(rs.getString("healthcheck_url")).thenReturn("  http://example.com/health  ");
        when(rs.getString("method")).thenReturn("patch");
        when(rs.getInt("timeout_ms")).thenReturn(200_000);
        when(rs.getString("timeout_ms")).thenReturn("200000");
        when(rs.getString("healthcheck_enabled")).thenReturn("true");
        when(rs.getString("check_interval_seconds")).thenReturn("600");
        when(rs.getObject("id", Integer.class)).thenReturn(1);
        when(rs.getObject("healthcheck_url", String.class)).thenReturn("  http://example.com/health  ");
        when(rs.getObject("method", String.class)).thenReturn("patch");
        when(rs.getObject("timeout_ms", Integer.class)).thenReturn(200_000);
        when(rs.getBoolean("healthcheck_enabled")).thenReturn(true);
        when(rs.getInt("check_interval_seconds")).thenReturn(600);
        when(rs.getString("expect_json_field")).thenReturn("  status ");
        when(rs.getString("expect_json_value")).thenReturn(" up ");
        when(rs.getString("widget_id")).thenReturn(" wid-1 ");
        when(rs.getString("request_origin")).thenReturn(" https://origin.local ");
        when(rs.getString("request_referer")).thenReturn(" https://origin.local/r ");
        when(rs.getString("request_user_agent")).thenReturn(" test-agent ");
        when(rs.getString("request_cookie")).thenReturn(" session=abc ");
        when(rs.getString("api_key_header_name")).thenReturn(null);
        when(rs.getString("api_key_value")).thenReturn(" token ");
        when(rs.getString("updated_by")).thenReturn(" tester ");
        when(rs.getObject("expect_json_field", String.class)).thenReturn("  status ");
        when(rs.getObject("expect_json_value", String.class)).thenReturn(" up ");
        when(rs.getObject("widget_id", String.class)).thenReturn(" wid-1 ");
        when(rs.getObject("request_origin", String.class)).thenReturn(" https://origin.local ");
        when(rs.getObject("request_referer", String.class)).thenReturn(" https://origin.local/r ");
        when(rs.getObject("request_user_agent", String.class)).thenReturn(" test-agent ");
        when(rs.getObject("request_cookie", String.class)).thenReturn(" session=abc ");
        when(rs.getObject("api_key_header_name", String.class)).thenReturn(null);
        when(rs.getObject("api_key_value", String.class)).thenReturn(" token ");
        when(rs.getObject("updated_by", String.class)).thenReturn(" tester ");
        when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")));

        WidgetHealthConfig out = underTest.load();

        assertNotNull(out);
        assertEquals(WidgetHealthConfigStore.SINGLETON_ID, out.getId());
        assertEquals("http://example.com/health", out.getHealthcheckUrl());
        assertTrue(out.isHealthcheckEnabled());
        assertEquals(600, out.getCheckIntervalSeconds());
        assertEquals("GET", out.getMethod());
        assertEquals(120_000, out.getTimeoutMs());
        assertEquals("status", out.getExpectJsonField());
        assertEquals("up", out.getExpectJsonValue());
        assertEquals("wid-1", out.getWidgetId());
        assertEquals("https://origin.local", out.getRequestOrigin());
        assertEquals("https://origin.local/r", out.getRequestReferer());
        assertEquals("test-agent", out.getRequestUserAgent());
        assertEquals("session=abc", out.getRequestCookie());
        assertEquals("Authorization", out.getApiKeyHeaderName());
        assertEquals("token", out.getApiKeyValue());
        assertEquals("tester", out.getUpdatedBy());
    }

    @Test
    void save_nullInput_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> underTest.save(null));
    }

    @Test
    void save_normalizesAndReturnsPersistedConfig() throws Exception {
        PreparedStatement savePs = mock(PreparedStatement.class);
        PreparedStatement loadPs = mock(PreparedStatement.class);
        ResultSet loadRs = mock(ResultSet.class);

        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0, String.class);
            if (sql != null && sql.trim().startsWith("INSERT INTO widget_health_config")) {
                return savePs;
            }
            if (sql != null && sql.contains("SELECT id, healthcheck_url")) {
                return loadPs;
            }
            return statement;
        });

        when(savePs.executeUpdate()).thenReturn(1);
        when(loadPs.executeQuery()).thenReturn(loadRs);
        when(loadRs.next()).thenReturn(true);

        when(loadRs.getInt("id")).thenReturn(1);
        when(loadRs.getBytes("id")).thenReturn(bytes("1"));
        when(loadRs.getBytes("healthcheck_url")).thenReturn(bytes("http://anythingllm:3001/api/v1/system"));
        when(loadRs.getBytes("healthcheck_enabled")).thenReturn(bytes("true"));
        when(loadRs.getBytes("check_interval_seconds")).thenReturn(bytes("300"));
        when(loadRs.getBytes("method")).thenReturn(bytes("GET"));
        when(loadRs.getBytes("timeout_ms")).thenReturn(bytes("8000"));
        when(loadRs.getBytes("updated_by")).thenReturn(bytes("tester"));
        when(loadRs.getBytes("updated_at")).thenReturn(bytes("2026-01-01T00:00:00Z"));
        when(loadRs.getString("id")).thenReturn("1");
        when(loadRs.getString("healthcheck_url")).thenReturn("http://anythingllm:3001/api/v1/system");
        when(loadRs.getString("healthcheck_enabled")).thenReturn("true");
        when(loadRs.getString("check_interval_seconds")).thenReturn("300");
        when(loadRs.getString("method")).thenReturn("GET");
        when(loadRs.getString("timeout_ms")).thenReturn("8000");
        when(loadRs.getBoolean("healthcheck_enabled")).thenReturn(true);
        when(loadRs.getInt("check_interval_seconds")).thenReturn(300);
        when(loadRs.getString("method")).thenReturn("GET");
        when(loadRs.getInt("timeout_ms")).thenReturn(8000);
        when(loadRs.getString("expect_json_field")).thenReturn(null);
        when(loadRs.getString("expect_json_value")).thenReturn(null);
        when(loadRs.getString("widget_id")).thenReturn(null);
        when(loadRs.getString("request_origin")).thenReturn(null);
        when(loadRs.getString("request_referer")).thenReturn(null);
        when(loadRs.getString("request_user_agent")).thenReturn(null);
        when(loadRs.getString("request_cookie")).thenReturn(null);
        when(loadRs.getString("api_key_header_name")).thenReturn(null);
        when(loadRs.getString("api_key_value")).thenReturn(null);
        when(loadRs.getString("updated_by")).thenReturn("tester");
        when(loadRs.getObject("id", Integer.class)).thenReturn(1);
        when(loadRs.getObject("healthcheck_url", String.class)).thenReturn("http://anythingllm:3001/api/v1/system");
        when(loadRs.getBoolean("healthcheck_enabled")).thenReturn(true);
        when(loadRs.getInt("check_interval_seconds")).thenReturn(300);
        when(loadRs.getObject("method", String.class)).thenReturn("GET");
        when(loadRs.getObject("timeout_ms", Integer.class)).thenReturn(8000);
        when(loadRs.getObject("expect_json_field", String.class)).thenReturn(null);
        when(loadRs.getObject("expect_json_value", String.class)).thenReturn(null);
        when(loadRs.getObject("widget_id", String.class)).thenReturn(null);
        when(loadRs.getObject("request_origin", String.class)).thenReturn(null);
        when(loadRs.getObject("request_referer", String.class)).thenReturn(null);
        when(loadRs.getObject("request_user_agent", String.class)).thenReturn(null);
        when(loadRs.getObject("request_cookie", String.class)).thenReturn(null);
        when(loadRs.getObject("api_key_header_name", String.class)).thenReturn(null);
        when(loadRs.getObject("api_key_value", String.class)).thenReturn(null);
        when(loadRs.getObject("updated_by", String.class)).thenReturn("tester");
        when(loadRs.getObject("updated_at", Timestamp.class)).thenReturn(Timestamp.from(Instant.now()));
        when(loadRs.getString("updated_at")).thenReturn(Instant.now().toString());

        WidgetHealthConfig in = new WidgetHealthConfig();
        in.setHealthcheckUrl("   ");
        in.setHealthcheckEnabled(true);
        in.setCheckIntervalSeconds(0);
        in.setMethod("patch");
        in.setTimeoutMs(-1);
        in.setExpectJsonField("  ");
        in.setExpectJsonValue("  ");
        in.setWidgetId(null);
        in.setRequestOrigin(null);
        in.setRequestReferer(null);
        in.setRequestUserAgent(null);
        in.setRequestCookie(null);
        in.setApiKeyHeaderName(null);
        in.setApiKeyValue(null);
        in.setUpdatedBy("tester");
        in.setUpdatedAt(Instant.parse("2026-01-01T00:00:00Z"));

        WidgetHealthConfig out = underTest.save(in);

        verify(savePs).setString(2, "http://anythingllm:3001/api/v1/system");
        verify(savePs).setString(3, "GET");
        verify(savePs).setInt(4, 8000);
        verify(savePs).setBoolean(5, true);
        verify(savePs).setInt(6, 300);
        verify(savePs).setNull(7, Types.VARCHAR);
        verify(savePs).setNull(8, Types.VARCHAR);
        assertNotNull(out);
        assertTrue(out.isHealthcheckEnabled());
        assertEquals(300, out.getCheckIntervalSeconds());
        assertEquals("GET", out.getMethod());
        assertEquals(8000, out.getTimeoutMs());
    }

    @Test
    void load_rowPresent_handlesLegacyTimestampAndBooleanTokens() throws Exception {
        PreparedStatement loadPs = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);

        when(connection.prepareStatement(contains("SELECT id, healthcheck_url"))).thenReturn(loadPs);
        when(loadPs.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);

        when(rs.getInt("id")).thenReturn(1);
        when(rs.getInt("timeout_ms")).thenThrow(new java.sql.SQLException("typed timeout read failed"));
        when(rs.getInt("check_interval_seconds")).thenThrow(new java.sql.SQLException("typed interval read failed"));
        when(rs.getBoolean("healthcheck_enabled")).thenThrow(new java.sql.SQLException("typed boolean read failed"));
        when(rs.getTimestamp("updated_at")).thenThrow(new java.sql.SQLException("typed ts read failed"));
        when(rs.getBytes("healthcheck_url")).thenReturn(bytes("http://example.com/health"));
        when(rs.getBytes("method")).thenReturn(bytes("head"));
        when(rs.getBytes("timeout_ms")).thenReturn(bytes("-5"));
        when(rs.getBytes("healthcheck_enabled")).thenReturn(bytes("0"));
        when(rs.getBytes("check_interval_seconds")).thenReturn(bytes("15"));
        when(rs.getBytes("updated_at")).thenReturn(bytes("2026-01-01 00:00:00"));

        WidgetHealthConfig out = underTest.load();

        assertNotNull(out);
        assertFalse(out.isHealthcheckEnabled());
        assertEquals(30, out.getCheckIntervalSeconds());
        assertEquals("HEAD", out.getMethod());
        assertEquals(1, out.getTimeoutMs());
        assertNotNull(out.getUpdatedAt());
    }

    private static byte[] bytes(String value) {
        return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
    }
}

