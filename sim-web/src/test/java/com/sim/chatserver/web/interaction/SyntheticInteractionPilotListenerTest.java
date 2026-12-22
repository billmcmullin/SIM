package com.sim.chatserver.web.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.sim.chatserver.service.identity.SyntheticInteractionPilot;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

class SyntheticInteractionPilotListenerTest {
    @Test
    void explicitServerOptInNeedsNoPackagedManifest() throws Exception {
        ServletContext context = mock(ServletContext.class);
        String schema = "sim_metadata_pilot_" + "a".repeat(32);
        assertEquals(schema, configured(context, "synthetic-only", schema));
        verifyNoInteractions(context);
    }

    @Test
    void explicitOffOverridesEvenAPackagedManifest() throws Exception {
        ServletContext context = mock(ServletContext.class);
        when(context.getResourceAsStream(SyntheticInteractionPilot.RESOURCE))
                .thenReturn(new ByteArrayInputStream(("mode=synthetic-only\nschema=sim_metadata_pilot_" + "a".repeat(32))
                        .getBytes(StandardCharsets.UTF_8)));
        assertNull(configured(context, "off", "public"));
        verify(context, never()).getResourceAsStream(anyString());
    }

    @Test
    void partialOrInvalidServerSettingsNeverFallBackToTheManifest() {
        ServletContext context = mock(ServletContext.class);
        String schema = "sim_metadata_pilot_" + "a".repeat(32);
        for (String[] settings : new String[][]{{null, schema}, {"synthetic-only", null}, {"real", schema},
                {"synthetic-only", "public"}, {"synthetic-only", schema + ";SELECT 1"}}) {
            assertThrows(IllegalArgumentException.class, () -> configured(context, settings[0], settings[1]));
        }
        verifyNoInteractions(context);
    }

    @Test
    void absentServerPropertiesPreserveLegacyManifestSupport() throws Exception {
        ServletContext context = mock(ServletContext.class);
        String schema = "sim_metadata_pilot_" + "a".repeat(32);
        when(context.getResourceAsStream(SyntheticInteractionPilot.RESOURCE))
                .thenReturn(new ByteArrayInputStream(("mode=synthetic-only\nschema=" + schema).getBytes(StandardCharsets.UTF_8)));
        assertEquals(schema, configured(context, null, null));
    }

    private static String configured(ServletContext context, String mode, String schema) throws Exception {
        String previousMode = System.getProperty(SyntheticInteractionPilotListener.MODE_PROPERTY);
        String previousSchema = System.getProperty(SyntheticInteractionPilotListener.SCHEMA_PROPERTY);
        try {
            property(SyntheticInteractionPilotListener.MODE_PROPERTY, mode);
            property(SyntheticInteractionPilotListener.SCHEMA_PROPERTY, schema);
            return SyntheticInteractionPilotListener.configuredSchema(context);
        } finally {
            property(SyntheticInteractionPilotListener.MODE_PROPERTY, previousMode);
            property(SyntheticInteractionPilotListener.SCHEMA_PROPERTY, previousSchema);
        }
    }

    private static void property(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }

    @Test
    void absentOrInvalidManifestCannotInstallBinding() {
        for (String manifest : List.of("", "mode=real\nschema=public\n", "mode=synthetic-only\nschema=public\n",
                "mode=synthetic-only\nschema=sim_metadata_pilot_" + "a".repeat(32) + "\nextra=forbidden\n")) {
            ServletContext context = mock(ServletContext.class);
            if (!manifest.isEmpty()) when(context.getResourceAsStream(SyntheticInteractionPilot.RESOURCE))
                    .thenReturn(new ByteArrayInputStream(manifest.getBytes(StandardCharsets.UTF_8)));
            new SyntheticInteractionPilotListener().contextInitialized(new ServletContextEvent(context));
            verify(context, never()).setAttribute(anyString(), any());
        }
    }

    @Test
    void applicationSchemaAndExistingBindingsAreRejectedWithoutOpeningStorage() {
        var listener = new SyntheticInteractionPilotListener();
        DataSource source = mock(DataSource.class);
        ServletContext context = mock(ServletContext.class);
        assertThrows(IllegalArgumentException.class, () -> listener.install(context, source, "public"));
        when(context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE)).thenReturn(new Object());
        assertThrows(IllegalStateException.class, () -> listener.install(context, source, "sim_metadata_pilot_" + "a".repeat(32)));
        verifyNoInteractions(source);
    }

    @Test
    void pilotResolverRequiresAdminAndRejectsAllBrowserScopeParameters() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        assertThrows(SecurityException.class, () -> SyntheticInteractionPilotListener.resolve(request));
        HttpSession session = mock(HttpSession.class);
        when(request.getSession(false)).thenReturn(session);
        when(session.getAttribute("user")).thenReturn("synthetic-admin");
        when(session.getAttribute("role")).thenReturn("USER");
        assertThrows(SecurityException.class, () -> SyntheticInteractionPilotListener.resolve(request));
        when(session.getAttribute("role")).thenReturn("ADMIN");
        when(request.getParameterMap()).thenReturn(Map.of("chatId", new String[]{"other-chat"}));
        assertThrows(SecurityException.class, () -> SyntheticInteractionPilotListener.resolve(request));
        when(request.getParameterMap()).thenReturn(Map.of());
        var resolved = SyntheticInteractionPilotListener.resolve(request);
        assertEquals(SyntheticInteractionPilot.CHAT_ID, resolved.chatId());
        assertEquals(SyntheticInteractionPilot.site().grant(), resolved.grant());
        assertEquals("synthetic-admin", resolved.access().actorId());
        verify(request, never()).getSession(true);
    }

    @Test
    void syntheticProvenanceIsVisibleWithoutCustomerIdentityClaims() {
        String html = PublicInteractionViewRenderer.render("/sim", List.of(), true);
        assertTrue(html.contains("Synthetic sandbox data"));
        assertTrue(html.contains("Anonymous - Unverified correlation"));
    }

    @Test
    void validatedMarkerAndFixtureInstallOnlyTheSyntheticReadBinding() throws Exception {
        String schema = "sim_metadata_pilot_" + "a".repeat(32);
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement marker = mock(PreparedStatement.class);
        PreparedStatement exists = mock(PreparedStatement.class);
        PreparedStatement select = mock(PreparedStatement.class);
        ResultSet markerRows = mock(ResultSet.class);
        ResultSet existence = mock(ResultSet.class);
        ResultSet data = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            return sql.contains("sim_metadata_pilot_marker") ? marker : sql.contains("to_regclass") ? exists : select;
        });
        when(marker.executeQuery()).thenReturn(markerRows);
        when(markerRows.next()).thenReturn(true, false);
        when(markerRows.getString("mode")).thenReturn("synthetic-only");
        when(markerRows.getString("namespace")).thenReturn(schema);
        when(exists.executeQuery()).thenReturn(existence);
        when(existence.next()).thenReturn(true);
        when(existence.getBoolean(1)).thenReturn(true);
        when(select.executeQuery()).thenReturn(data);
        when(data.next()).thenReturn(true, false);
        when(data.getTimestamp("observed_at")).thenReturn(Timestamp.from(Instant.now().minusSeconds(1)));
        when(data.getString("context_json")).thenReturn("{\"language\":\"en\"}");
        ServletContext context = mock(ServletContext.class);
        new SyntheticInteractionPilotListener().install(context, source, schema);
        var binding = ArgumentCaptor.forClass(PublicInteractionViewServlet.Binding.class);
        verify(context).setAttribute(org.mockito.ArgumentMatchers.eq(PublicInteractionViewServlet.BINDING_ATTRIBUTE), binding.capture());
        assertTrue(binding.getValue().synthetic());
        verify(context, never()).setAttribute(org.mockito.ArgumentMatchers.eq(PublicInteractionServlet.SERVICE_ATTRIBUTE), any());
        verify(connection, never()).commit();
    }
}