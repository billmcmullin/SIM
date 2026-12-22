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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class PublicInteractionViewServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-17T12:00:00Z");
    private static final ScopedIdentity.Grant GRANT = new ScopedIdentity.Grant("a".repeat(64), "embed-a", "customer-a");
    private static final ScopedIdentity.Access ADMIN = new ScopedIdentity.Access("operator", "customer-a", ScopedIdentity.Role.ADMIN);
    private static final PublicInteractionService.Site SITE = new PublicInteractionService.Site("site-a", "https://site.test",
            GRANT, Set.of("language"), Duration.ofHours(1),
            new PublicInteractionService.Limits(8192, Duration.ofMinutes(1), 100, 10, 10, 100));

    private PublicInteractionViewService service(DataSource source, boolean enabled) {
        return new PublicInteractionViewService(source, new PublicInteractionService.Policy(enabled, Map.of(SITE.id(), SITE)),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

        @Test
        void importedMetadataRequiresAdminAndExactScopeBeforeReadingStorage() {
        DataSource source = mock(DataSource.class);
        assertThrows(SecurityException.class, () -> service(source, false).importedMetadata(ADMIN, SITE.id(), GRANT, "chat"));
        assertThrows(SecurityException.class, () -> service(source, true).importedMetadata(null, SITE.id(), GRANT, "chat"));
        assertThrows(SecurityException.class, () -> service(source, true).importedMetadata(ADMIN, "other-site", GRANT, "chat"));
        assertThrows(SecurityException.class, () -> service(source, true).importedMetadata(ADMIN, SITE.id(),
            new ScopedIdentity.Grant("b".repeat(64), "embed-a", "customer-a"), "chat"));
        assertThrows(SecurityException.class, () -> service(source, true).importedMetadata(
            new ScopedIdentity.Access("actor", "other-customer", ScopedIdentity.Role.ADMIN), SITE.id(), GRANT, "chat"));
        for (ScopedIdentity.Role role : List.of(ScopedIdentity.Role.ANALYST, ScopedIdentity.Role.INTEGRATION)) {
            assertThrows(SecurityException.class, () -> service(source, true).importedMetadata(
                new ScopedIdentity.Access("actor", "customer-a", role), SITE.id(), GRANT, "chat"));
        }
        assertThrows(IllegalArgumentException.class, () -> service(source, true).importedMetadata(ADMIN, SITE.id(), GRANT, "chat\n"));
        verifyNoInteractions(source);
        }

    @Test
    void disabledUnknownOrUnauthorizedCallsNeverOpenStorage() {
        DataSource source = mock(DataSource.class);
        assertThrows(SecurityException.class, () -> service(source, false).observations(ADMIN, SITE.id(), GRANT, "chat", 10));
        assertThrows(SecurityException.class, () -> service(source, true).observations(ADMIN, null, GRANT, "chat", 10));
        assertThrows(SecurityException.class, () -> service(source, true).observations(null, SITE.id(), GRANT, "chat", 10));
        for (ScopedIdentity.Role role : List.of(ScopedIdentity.Role.ANALYST, ScopedIdentity.Role.INTEGRATION)) {
            var access = new ScopedIdentity.Access("actor", "customer-a", role);
            assertThrows(SecurityException.class, () -> service(source, true).observations(access, SITE.id(), GRANT, "chat", 10));
        }
        var wrongCustomer = new ScopedIdentity.Access("actor", "customer-b", ScopedIdentity.Role.ADMIN);
        assertThrows(SecurityException.class, () -> service(source, true).observations(wrongCustomer, SITE.id(), GRANT, "chat", 10));
        var wrongGrant = new ScopedIdentity.Grant("b".repeat(64), "embed-a", "customer-a");
        assertThrows(SecurityException.class, () -> service(source, true).observations(ADMIN, SITE.id(), wrongGrant, "chat", 10));
        verifyNoInteractions(source);
    }

    @Test
    void importedSourceResolutionRequiresAdminBeforeStorage() {
        DataSource source = mock(DataSource.class);
        assertThrows(SecurityException.class, () -> service(source, false).importedChatSite(ADMIN, GRANT.embedId(), "chat"));
        assertThrows(SecurityException.class, () -> service(source, true).importedChatSite(null, GRANT.embedId(), "chat"));
        for (ScopedIdentity.Role role : List.of(ScopedIdentity.Role.ANALYST, ScopedIdentity.Role.INTEGRATION)) {
            assertThrows(SecurityException.class, () -> service(source, true).importedChatSite(
                    new ScopedIdentity.Access("actor", "customer-a", role), GRANT.embedId(), "chat"));
        }
        assertThrows(SecurityException.class, () -> service(source, true).importedChatSite(
                new ScopedIdentity.Access("actor", "other-customer", ScopedIdentity.Role.ADMIN), GRANT.embedId(), "chat"));
        verifyNoInteractions(source);
    }

    @Test
    void importedSourceResolutionUsesStoredProvenanceAndRejectsAmbiguity() throws Exception {
        var fixture = new RegistryFixture();
        when(fixture.rows.next()).thenReturn(true, false);
        when(fixture.rows.getString("upstream_key")).thenReturn(GRANT.upstreamKey());
        when(fixture.rows.getString("origin")).thenReturn(SITE.origin());
        when(fixture.rows.getTimestamp("observed_at")).thenReturn(java.sql.Timestamp.from(NOW.minusSeconds(30)));
        assertEquals(SITE, service(fixture.source, true).importedChatSite(ADMIN, GRANT.embedId(), "chat").orElseThrow());
        verify(fixture.select).setString(1, GRANT.embedId());
        verify(fixture.select).setString(2, "chat");
        verify(fixture.select).setMaxRows(2);
        when(fixture.rows.next()).thenReturn(true, true);
        assertTrue(service(fixture.source, true).importedChatSite(ADMIN, GRANT.embedId(), "chat").isEmpty());
    }

    @Test
    void invalidLimitsAndChatKeysNeverOpenStorage() {
        DataSource source = mock(DataSource.class);
        for (int limit : List.of(0, 101)) {
            assertThrows(IllegalArgumentException.class, () -> service(source, true).observations(ADMIN, SITE.id(), GRANT, "chat", limit));
        }
        assertThrows(IllegalArgumentException.class, () -> service(source, true).observations(ADMIN, SITE.id(), GRANT, "chat\n", 10));
        verifyNoInteractions(source);
    }

    @Test
    void importedMetadataReadsOnlyTheExactChatWithoutCollectorTablesOrWrites() throws Exception {
        var fixture = new RegistryFixture();
        when(fixture.rows.next()).thenReturn(true, false);
        when(fixture.rows.getTimestamp("observed_at")).thenReturn(java.sql.Timestamp.from(NOW.minusSeconds(30)));
        when(fixture.rows.getString("origin")).thenReturn(SITE.origin());
        when(fixture.rows.getString("session_id")).thenReturn("upstream-session");
        when(fixture.rows.getString("metadata_status")).thenReturn("parsed");
        when(fixture.rows.getString("metadata_format")).thenReturn("object");
        when(fixture.rows.getBoolean("ip_present")).thenReturn(true);
        var metadata = service(fixture.source, true).importedMetadata(ADMIN, SITE.id(), GRANT, "chat'; fixture").orElseThrow();
        assertEquals(SITE.origin(), metadata.origin());
        assertEquals("upstream-session", metadata.sessionId());
        assertTrue(metadata.ipPresent());
        assertFalse(metadata.toString().contains("upstream-session"));
        verify(fixture.exists).setString(1, "widget_chat_metadata");
        String sql = fixture.sql.get(1);
        assertTrue(sql.contains("upstream_key = ? AND embed_id = ? AND widget_chat_id = ? AND origin = ?"));
        assertFalse(sql.contains("sim_public_interactions"));
        assertFalse(sql.contains("chat'; fixture"));
        assertFalse(sql.contains("SELECT *"));
        verify(fixture.select).setString(1, GRANT.upstreamKey());
        verify(fixture.select).setString(2, GRANT.embedId());
        verify(fixture.select).setString(3, "chat'; fixture");
        verify(fixture.select).setString(4, SITE.origin());
        verify(fixture.select).setTimestamp(5, java.sql.Timestamp.from(NOW.minus(SITE.retention())));
        verify(fixture.select).setTimestamp(6, java.sql.Timestamp.from(NOW));
        verify(fixture.select).setMaxRows(2);
        verify(fixture.select).setQueryTimeout(2);
        verify(fixture.connection, never()).commit();
        verify(fixture.select, never()).executeUpdate();
    }

    @Test
    void missingImportedMetadataDoesNotInitializeStorage() throws Exception {
        var fixture = new RegistryFixture();
        when(fixture.presence.getBoolean(1)).thenReturn(false);
        assertTrue(service(fixture.source, true).importedMetadata(ADMIN, SITE.id(), GRANT, "chat").isEmpty());
        assertEquals(1, fixture.sql.size());
        verifyNoInteractions(fixture.select);
    }

    @Test
    void importedMetadataFailuresAreSanitized() throws Exception {
        var fixture = new RegistryFixture();
        when(fixture.select.executeQuery()).thenThrow(new SQLException("private payload", "08001"));
        SQLException failure = assertThrows(SQLException.class,
                () -> service(fixture.source, true).importedMetadata(ADMIN, SITE.id(), GRANT, "chat"));
        assertEquals("Interaction context unavailable", failure.getMessage());
        assertEquals("08001", failure.getSQLState());
        assertNull(failure.getCause());
    }

    @Test
    void widgetNameNeedsAuthorizedScopeAndExplicitMatchingRegistryUpstream() throws Exception {
        DataSource source = mock(DataSource.class);
        var reader = service(source, true);
        assertTrue(reader.registeredWidgetName(ADMIN, SITE.id(), GRANT, null).isEmpty());
        assertThrows(SecurityException.class, () -> reader.registeredWidgetName(ADMIN, SITE.id(), GRANT, "b".repeat(64)));
        assertThrows(SecurityException.class, () -> reader.registeredWidgetName(null, SITE.id(), GRANT, GRANT.upstreamKey()));
        assertThrows(SecurityException.class, () -> service(source, false).registeredWidgetName(ADMIN, SITE.id(), GRANT, GRANT.upstreamKey()));
        verifyNoInteractions(source);
    }

    @Test
    void missingWidgetRegistryDoesNotCreateTables() throws Exception {
        var fixture = new RegistryFixture();
        when(fixture.presence.getBoolean(1)).thenReturn(false);
        assertTrue(service(fixture.source, true).registeredWidgetName(ADMIN, SITE.id(), GRANT, GRANT.upstreamKey()).isEmpty());
        assertEquals(1, fixture.sql.size());
        verify(fixture.exists).setString(1, "widget_entries");
        verify(fixture.exists, never()).executeUpdate();
        verify(fixture.connection, never()).commit();
    }

    @Test
    void registeredNameUsesPreparedWidgetIdAndPreservesTheConfiguredLabel() throws Exception {
        var fixture = new RegistryFixture();
        when(fixture.rows.next()).thenReturn(true, false);
        when(fixture.rows.getString(1)).thenReturn("Customer Portal");
        assertEquals("Customer Portal", service(fixture.source, true)
                .registeredWidgetName(ADMIN, SITE.id(), GRANT, GRANT.upstreamKey()).orElseThrow());
        assertEquals("SELECT display_name FROM widget_entries WHERE widget_id = ?", fixture.sql.get(1));
        verify(fixture.select).setString(1, GRANT.embedId());
        verify(fixture.select).setMaxRows(2);
        verify(fixture.select).setQueryTimeout(2);
    }

    @Test
    void ambiguousOrInvalidNamesAreNotGuessedOrExposedInErrors() throws Exception {
        var fixture = new RegistryFixture();
        when(fixture.rows.next()).thenReturn(true, true);
        when(fixture.rows.getString(1)).thenReturn("Portal");
        assertTrue(service(fixture.source, true).registeredWidgetName(ADMIN, SITE.id(), GRANT, GRANT.upstreamKey()).isEmpty());
        when(fixture.rows.next()).thenReturn(true, false);
        when(fixture.rows.getString(1)).thenReturn("private\nfixture");
        SQLException failure = assertThrows(SQLException.class,
                () -> service(fixture.source, true).registeredWidgetName(ADMIN, SITE.id(), GRANT, GRANT.upstreamKey()));
        assertEquals("Interaction context unavailable", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void syntheticNameLookupCannotReadThePublicRegistry() throws Exception {
        var fixture = new RegistryFixture();
        String schema = "sim_metadata_pilot_" + "a".repeat(32);
        var reader = PublicInteractionViewService.forSyntheticSchema(fixture.source,
                new PublicInteractionService.Policy(true, Map.of(SITE.id(), SITE)), Clock.fixed(NOW, ZoneOffset.UTC), schema);
        assertTrue(reader.registeredWidgetName(ADMIN, SITE.id(), GRANT, GRANT.upstreamKey()).isEmpty());
        verify(fixture.exists).setString(1, schema + ".widget_entries");
        assertEquals("SELECT display_name FROM " + schema + ".widget_entries WHERE widget_id = ?", fixture.sql.get(1));
    }

    private static final class RegistryFixture {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final PreparedStatement exists = mock(PreparedStatement.class);
        final PreparedStatement select = mock(PreparedStatement.class);
        final ResultSet presence = mock(ResultSet.class);
        final ResultSet rows = mock(ResultSet.class);
        final List<String> sql = new ArrayList<>();

        RegistryFixture() throws Exception {
            when(source.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenAnswer(call -> {
                String query = call.getArgument(0);
                sql.add(query);
                return query.contains("to_regclass") ? exists : select;
            });
            when(exists.executeQuery()).thenReturn(presence);
            when(presence.next()).thenReturn(true);
            when(presence.getBoolean(1)).thenReturn(true);
            when(select.executeQuery()).thenReturn(rows);
        }
    }

    @Test
    void missingTablesReturnEmptyWithoutSchemaCreation() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement exists = mock(PreparedStatement.class);
        ResultSet result = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(exists);
        when(exists.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(true);
        assertTrue(service(source, true).observations(ADMIN, SITE.id(), GRANT, "chat", 10).isEmpty());
        verify(connection).prepareStatement("SELECT to_regclass(?) IS NOT NULL AND to_regclass(?) IS NOT NULL");
        verify(exists).setString(1, "widget_chat_metadata");
        verify(exists).setString(2, "sim_public_interactions");
        verify(exists, never()).executeUpdate();
        verify(connection, never()).commit();
    }

    @Test
    void queryBindsExactScopeAndReturnsOnlyCurrentlyApprovedAnonymousContext() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement exists = mock(PreparedStatement.class);
        PreparedStatement select = mock(PreparedStatement.class);
        ResultSet presence = mock(ResultSet.class);
        ResultSet rows = mock(ResultSet.class);
        List<String> sql = new ArrayList<>();
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            String query = call.getArgument(0);
            sql.add(query);
            return query.contains("to_regclass") ? exists : select;
        });
        when(exists.executeQuery()).thenReturn(presence);
        when(presence.next()).thenReturn(true);
        when(presence.getBoolean(1)).thenReturn(true);
        when(select.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getTimestamp("observed_at")).thenReturn(java.sql.Timestamp.from(NOW.minusSeconds(30)));
        when(rows.getString("context_json")).thenReturn("{\"language\":\"en\",\"timezone\":\"UTC\"}");
        var observations = service(source, true).observations(ADMIN, SITE.id(), GRANT, "chat'; synthetic", 10);
        assertEquals(1, observations.size());
        assertEquals(ScopedIdentity.Level.ANONYMOUS, observations.getFirst().level());
        assertEquals(Map.of("language", "en"), observations.getFirst().context());
        assertFalse(observations.toString().contains("en"));
        assertFalse(sql.get(1).contains("chat'; synthetic"));
        assertTrue(sql.get(1).contains("e.visitor_id::text = m.username"));
        assertTrue(sql.get(1).contains("NOT m.username_conflict"));
        assertFalse(sql.get(1).contains("m.session_id ="));
        verify(select).setString(1, GRANT.upstreamKey());
        verify(select).setString(2, GRANT.embedId());
        verify(select).setString(3, "chat'; synthetic");
        verify(select).setString(4, SITE.origin());
        verify(select).setString(5, SITE.key());
        verify(select).setString(7, GRANT.customerId());
        verify(select).setTimestamp(9, java.sql.Timestamp.from(NOW.minus(SITE.retention())));
        verify(select).setMaxRows(10);
        verify(select).setQueryTimeout(2);
        for (String invalidContext : List.of("{broken", "[]", "{\"username\":\"forged\"}", "{\"language\":123}")) {
            when(rows.next()).thenReturn(true, false);
            when(rows.getString("context_json")).thenReturn(invalidContext);
            SQLException invalid = assertThrows(SQLException.class,
                () -> service(source, true).observations(ADMIN, SITE.id(), GRANT, "chat", 10));
            assertEquals("Interaction context unavailable", invalid.getMessage());
            assertNull(invalid.getCause());
        }
    }

    @Test
    void storageFailuresDoNotExposeRawDatabaseMessages() throws Exception {
        DataSource source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLException("private fixture connection details", "08001"));
        SQLException failure = assertThrows(SQLException.class,
                () -> service(source, true).observations(ADMIN, SITE.id(), GRANT, "chat", 10));
        assertEquals("Interaction context unavailable", failure.getMessage());
        assertEquals("08001", failure.getSQLState());
        assertNull(failure.getCause());
    }

    @Test
    void syntheticSchemaRejectsApplicationAndInjectedNamespacesBeforeStorage() {
        DataSource source = mock(DataSource.class);
        var policy = new PublicInteractionService.Policy(true, Map.of(SITE.id(), SITE));
        for (String schema : List.of("public", "sim_metadata_pilot_x", "sim_metadata_pilot_" + "a".repeat(32) + ";SELECT 1")) {
            assertThrows(IllegalArgumentException.class, () -> PublicInteractionViewService.forSyntheticSchema(
                    source, policy, Clock.fixed(NOW, ZoneOffset.UTC), schema));
        }
        verifyNoInteractions(source);
    }

    @Test
    void syntheticQueryUsesOnlyItsQualifiedTablesWithoutPublicFallback() throws Exception {
        String schema = "sim_metadata_pilot_" + "a".repeat(32);
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement exists = mock(PreparedStatement.class);
        PreparedStatement select = mock(PreparedStatement.class);
        ResultSet presence = mock(ResultSet.class);
        ResultSet rows = mock(ResultSet.class);
        List<String> sql = new ArrayList<>();
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            String query = call.getArgument(0);
            sql.add(query);
            return query.contains("to_regclass") ? exists : select;
        });
        when(exists.executeQuery()).thenReturn(presence);
        when(presence.next()).thenReturn(true);
        when(presence.getBoolean(1)).thenReturn(true);
        when(select.executeQuery()).thenReturn(rows);
        var reader = PublicInteractionViewService.forSyntheticSchema(source,
                new PublicInteractionService.Policy(true, Map.of(SITE.id(), SITE)), Clock.fixed(NOW, ZoneOffset.UTC), schema);
        assertTrue(reader.observations(ADMIN, SITE.id(), GRANT, "chat", 10).isEmpty());
        verify(exists).setString(1, schema + ".widget_chat_metadata");
        verify(exists).setString(2, schema + ".sim_public_interactions");
        assertTrue(sql.get(1).contains("FROM " + schema + ".widget_chat_metadata m"));
        assertTrue(sql.get(1).contains("JOIN " + schema + ".sim_public_interactions e"));
        assertFalse(sql.get(1).contains("public."));
    }
}