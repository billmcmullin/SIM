package com.sim.chatserver.web.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import com.sim.chatserver.service.identity.SyntheticInteractionPilot;
import com.sim.chatserver.startup.AppDataSourceHolder;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import org.junit.jupiter.api.Test;

class WidgetMetadataViewListenerTest {
    private static final String POLICY = """
            {"version":1,"customerId":"customer-a","retentionSeconds":604800,"sites":[
              {"id":"sandbox","origin":"https://site.test","upstreamKey":"%s",
               "embedId":"embed-a","fields":["timezone","browser_family","device_category"]}]}
            """.formatted("a".repeat(64));

    @Test
    void absentAndOffModesNeverRequirePolicyOrContext() throws Exception {
        assertNull(WidgetMetadataViewListener.configuration(null, null));
        assertNull(WidgetMetadataViewListener.configuration("off", "not-json"));
        assertThrows(IllegalArgumentException.class, () -> WidgetMetadataViewListener.configuration("collector", POLICY));
        assertThrows(IllegalArgumentException.class, () -> WidgetMetadataViewListener.configuration("admin-read-only", null));
    }

    @Test
    void explicitReadOnlyPolicyIsBoundedAndRejectsUnexpectedCollectionFields() throws Exception {
        var configuration = WidgetMetadataViewListener.configuration("admin-read-only", POLICY);
        assertEquals("customer-a", configuration.customerId());
        assertEquals(604800, configuration.policy().sites().get("sandbox").retention().getSeconds());
        for (String invalid : new String[]{POLICY.replace("604800", "604801"), POLICY.replace("604800", "0"),
                POLICY.replace("604800", "\"604800\""), POLICY.replace("\"version\":1", "\"version\":true"),
                POLICY.replace("\"timezone\"", "\"page_path\""),
                POLICY.replace("\"timezone\"", "\"timezone\",\"timezone\""),
                POLICY.replace("https://site.test", "https://user:password@site.test"),
                POLICY.replace("\"version\":1", "\"enabled\":true,\"version\":1"), " ".repeat(16385)}) {
            assertThrows(IllegalArgumentException.class, () -> WidgetMetadataViewListener.configuration("admin-read-only", invalid));
        }
        for (String invalid : new String[]{POLICY.replace("\"version\":1", "\"version\":1,\"version\":1"), POLICY + " {}"}) {
            assertThrows(IOException.class, () -> WidgetMetadataViewListener.configuration("admin-read-only", invalid));
        }
        assertTrue(!configuration.toString().contains("customer-a"));
    }

    @Test
    void bindingConstructionDoesNotOpenOrInitializeStorage() throws Exception {
        DataSource source = mock(DataSource.class);
        ServletContext context = mock(ServletContext.class);
        var configuration = WidgetMetadataViewListener.configuration("admin-read-only", POLICY);
        new WidgetMetadataViewListener().install(context, source, configuration);
        verifyNoInteractions(source);
    }

    @Test
    void defaultOffAndInvalidStartupNeverInspectTheContext() {
        ServletContext context = mock(ServletContext.class);
        for (String mode : new String[]{null, "off", "collector", "admin-read-only"}) {
            initialize(new WidgetMetadataViewListener(), context, mode, "invalid-json");
        }
        verifyNoInteractions(context);
    }

    @Test
    void startupUsesManagedDatasourceAndPreservesRacedBindingsWithoutSql() {
        for (boolean raced : new boolean[]{false, true}) {
            Map<String, Object> attributes = new HashMap<>();
            Object collector = new Object();
            Object replacement = new Object();
            attributes.put(PublicInteractionServlet.SERVICE_ATTRIBUTE, collector);
            ServletContext context = context(attributes);
            DataSource source = mock(DataSource.class);
            var holder = mock(AppDataSourceHolder.class);
            when(holder.getDataSource()).thenAnswer(call -> {
                if (raced) attributes.put(PublicInteractionViewServlet.BINDING_ATTRIBUTE, replacement);
                return source;
            });
            var provider = mock(CDI.class);
            var instance = mock(Instance.class);
            when(provider.select(AppDataSourceHolder.class)).thenReturn(instance);
            when(instance.get()).thenReturn(holder);
            var listener = new WidgetMetadataViewListener();
            try (var cdi = mockStatic(CDI.class)) {
                cdi.when(CDI::current).thenReturn(provider);
                initialize(listener, context, "admin-read-only", POLICY);
            }
            Object binding = attributes.get(PublicInteractionViewServlet.BINDING_ATTRIBUTE);
            if (raced) assertSame(replacement, binding);
            else assertTrue(binding instanceof PublicInteractionViewServlet.Binding);
            assertSame(collector, attributes.get(PublicInteractionServlet.SERVICE_ATTRIBUTE));
            listener.contextDestroyed(new ServletContextEvent(context));
            if (raced) assertSame(replacement, attributes.get(PublicInteractionViewServlet.BINDING_ATTRIBUTE));
            else assertNull(attributes.get(PublicInteractionViewServlet.BINDING_ATTRIBUTE));
            verifyNoInteractions(source);
        }
    }

    @Test
    void existingViewAndLegacyPilotCannotBeReplaced() throws Exception {
        DataSource source = mock(DataSource.class);
        var configured = WidgetMetadataViewListener.configuration("admin-read-only", POLICY);
        Map<String, Object> attributes = new HashMap<>();
        Object existing = new Object();
        attributes.put(PublicInteractionViewServlet.BINDING_ATTRIBUTE, existing);
        ServletContext context = context(attributes);
        assertThrows(IllegalStateException.class, () -> new WidgetMetadataViewListener().install(context, source, configured));
        assertSame(existing, attributes.get(PublicInteractionViewServlet.BINDING_ATTRIBUTE));
        attributes.clear();
        String previousPilot = System.getProperty(SyntheticInteractionPilotListener.MODE_PROPERTY);
        try {
            System.setProperty(SyntheticInteractionPilotListener.MODE_PROPERTY, "synthetic-only");
            assertThrows(IllegalStateException.class, () -> new WidgetMetadataViewListener().install(context, source, configured));
            System.clearProperty(SyntheticInteractionPilotListener.MODE_PROPERTY);
            when(context.getResourceAsStream(SyntheticInteractionPilot.RESOURCE)).thenReturn(new ByteArrayInputStream(new byte[0]));
            assertThrows(IllegalStateException.class, () -> new WidgetMetadataViewListener().install(context, source, configured));
        } finally {
            property(SyntheticInteractionPilotListener.MODE_PROPERTY, previousPilot);
        }
        verifyNoInteractions(source);
    }

    @Test
    void shutdownRemovesOnlyTheOwnedBinding() throws Exception {
        Map<String, Object> attributes = new HashMap<>();
        ServletContext context = context(attributes);
        DataSource source = mock(DataSource.class);
        var listener = new WidgetMetadataViewListener();
        listener.install(context, source, WidgetMetadataViewListener.configuration("admin-read-only", POLICY));
        Object replacement = new Object();
        attributes.put(PublicInteractionViewServlet.BINDING_ATTRIBUTE, replacement);
        listener.contextDestroyed(new ServletContextEvent(context));
        assertSame(replacement, attributes.get(PublicInteractionViewServlet.BINDING_ATTRIBUTE));
        verifyNoInteractions(source);
    }

    private static ServletContext context(Map<String, Object> attributes) {
        ServletContext context = mock(ServletContext.class);
        when(context.getAttribute(anyString())).thenAnswer(call -> attributes.get(call.getArgument(0)));
        doAnswer(call -> { attributes.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(context).setAttribute(anyString(), org.mockito.ArgumentMatchers.any());
        doAnswer(call -> { attributes.remove(call.getArgument(0)); return null; }).when(context).removeAttribute(anyString());
        return context;
    }

    private static void initialize(WidgetMetadataViewListener listener, ServletContext context, String mode, String policy) {
        String previousMode = System.getProperty(WidgetMetadataViewListener.MODE_PROPERTY);
        String previousPolicy = System.getProperty(WidgetMetadataViewListener.POLICY_PROPERTY);
        try {
            property(WidgetMetadataViewListener.MODE_PROPERTY, mode);
            property(WidgetMetadataViewListener.POLICY_PROPERTY, policy);
            listener.contextInitialized(new ServletContextEvent(context));
        } finally {
            property(WidgetMetadataViewListener.MODE_PROPERTY, previousMode);
            property(WidgetMetadataViewListener.POLICY_PROPERTY, previousPolicy);
        }
    }

    private static void property(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }
}