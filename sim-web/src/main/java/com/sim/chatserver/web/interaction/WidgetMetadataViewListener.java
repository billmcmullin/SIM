package com.sim.chatserver.web.interaction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import javax.sql.DataSource;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sim.chatserver.service.identity.PublicInteractionService;
import com.sim.chatserver.service.identity.PublicInteractionViewService;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.service.identity.SyntheticInteractionPilot;
import com.sim.chatserver.startup.AppDataSourceHolder;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;

@WebListener
public final class WidgetMetadataViewListener implements ServletContextListener {
    private static final String FIELD_ID = "id";
    private static final String FIELD_ORIGIN = "origin";
    private static final String TEXT_UPSTREAMKEY = "upstreamKey";
    private static final String TEXT_EMBEDID = "embedId";
    private static final String FIELD_FIELDS = "fields";
    private static final String TEXT_WIDGETMETADATAVIEW_CONFIGURATION_REDACTED = "WidgetMetadataView.Configuration[redacted]";
    private static final String DISABLED_MODE = "off";
    private static final String ADMIN_READ_ONLY_MODE = "admin-read-only";
    private static final String FIELD_VERSION = "version";
    private static final String TEXT_CUSTOMERID = "customerId";
    private static final String TEXT_RETENTIONSECONDS = "retentionSeconds";
    private static final String FIELD_SITES = "sites";
    private static final String TEXT_ADMIN_WIDGET_METADATA_VIEW_CONFIGURED_PUBLIC_COLLECTION_REMAINS = "Admin widget metadata view configured; public collection remains unchanged";
    private static final String TEXT_ADMIN_WIDGET_METADATA_VIEW_NOT_CONFIGURED_NO_FALLBACK_OR_COLLECT = "Admin widget metadata view not configured; no fallback or collection binding installed";

    static final String MODE_PROPERTY = "sim.widget.metadata.view.mode";
    static final String POLICY_PROPERTY = "sim.widget.metadata.view.policy";
    private static final String INVALID = "Invalid admin metadata view configuration";
    private static final Set<String> ROOT_FIELDS = Set.of("version", "customerId", "retentionSeconds", "sites");
    private static final Set<String> SITE_FIELDS = Set.of(FIELD_ID, FIELD_ORIGIN, TEXT_UPSTREAMKEY, TEXT_EMBEDID, FIELD_FIELDS);
    private static final Set<String> CONTEXT_FIELDS = Set.of("timezone", "browser_family", "device_category");
    private static final Logger LOG = Logger.getLogger(WidgetMetadataViewListener.class.getCanonicalName());
    private static final ObjectReader JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(6)
                    .maxStringLength(2048).maxNumberLength(19).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).reader();
    private PublicInteractionViewServlet.Binding installed;

    record Configuration(String customerId, PublicInteractionService.Policy policy) {
        @Override public String toString() { return TEXT_WIDGETMETADATAVIEW_CONFIGURATION_REDACTED; }
    }

    static Configuration configuration(String mode, String policyJson) throws IOException {
        if (mode == null || DISABLED_MODE.equals(mode)) return null;
        if (!ADMIN_READ_ONLY_MODE.equals(mode) || policyJson == null
                || policyJson.getBytes(StandardCharsets.UTF_8).length > 16384
                || !StandardCharsets.UTF_8.newEncoder().canEncode(policyJson)) throw new IllegalArgumentException(INVALID);
        JsonNode root = JSON.readTree(policyJson);
        exactFields(root, ROOT_FIELDS);
        if (!root.get(FIELD_VERSION).isIntegralNumber() || !root.get(FIELD_VERSION).canConvertToInt()
                || root.get(FIELD_VERSION).intValue() != 1) throw new IllegalArgumentException(INVALID);
        String customer = text(root, TEXT_CUSTOMERID);
        if (customer.getBytes(StandardCharsets.UTF_8).length > 256) throw new IllegalArgumentException(INVALID);
        JsonNode seconds = root.get(TEXT_RETENTIONSECONDS);
        if (!seconds.isIntegralNumber() || !seconds.canConvertToLong() || seconds.longValue() < 1
                || seconds.longValue() > 604800) throw new IllegalArgumentException(INVALID);
        JsonNode entries = root.get(FIELD_SITES);
        if (!entries.isArray() || entries.isEmpty() || entries.size() > 128) throw new IllegalArgumentException(INVALID);
        Map<String, PublicInteractionService.Site> sites = new LinkedHashMap<>();
        for (JsonNode entry : entries) {
            exactFields(entry, SITE_FIELDS);
            var grant = new ScopedIdentity.Grant(text(entry, TEXT_UPSTREAMKEY), text(entry, TEXT_EMBEDID), customer);
            JsonNode requested = entry.get(FIELD_FIELDS);
            if (!requested.isArray() || requested.size() > CONTEXT_FIELDS.size()) throw new IllegalArgumentException(INVALID);
            Set<String> fields = new HashSet<>();
            for (JsonNode field : requested) {
                if (!field.isTextual() || !CONTEXT_FIELDS.contains(field.textValue()) || !fields.add(field.textValue())) {
                    throw new IllegalArgumentException(INVALID);
                }
            }
            var site = new PublicInteractionService.Site(text(entry, FIELD_ID), text(entry, FIELD_ORIGIN), grant, fields,
                    Duration.ofSeconds(seconds.longValue()),
                    new PublicInteractionService.Limits(8192, Duration.ofMinutes(1), 100, 10, 10, 100));
            if (sites.values().stream().anyMatch(previous -> previous.grant().equals(grant) && previous.origin().equals(site.origin()))
                    || sites.putIfAbsent(site.id(), site) != null) throw new IllegalArgumentException(INVALID);
        }
        return new Configuration(customer, new PublicInteractionService.Policy(true, sites));
    }

    private static void exactFields(JsonNode node, Set<String> expected) {
        if (node == null || !node.isObject() || node.size() != expected.size()
                || node.properties().stream().anyMatch(entry -> !expected.contains(entry.getKey()))) {
            throw new IllegalArgumentException(INVALID);
        }
    }

    private static String text(JsonNode parent, String name) {
        JsonNode value = parent.get(name);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) throw new IllegalArgumentException(INVALID);
        return value.textValue();
    }

    @Override public void contextInitialized(ServletContextEvent event) {
        try {
            String mode = System.getProperty(MODE_PROPERTY);
            if (mode == null || DISABLED_MODE.equals(mode)) return;
            var configured = configuration(mode, System.getProperty(POLICY_PROPERTY));
            ServletContext context = event.getServletContext();
            synchronized (context) { available(context); }
            DataSource source = CDI.current().select(AppDataSourceHolder.class).get().getDataSource();
            install(context, source, configured);
            LOG.info(TEXT_ADMIN_WIDGET_METADATA_VIEW_CONFIGURED_PUBLIC_COLLECTION_REMAINS);
        } catch (IOException | RuntimeException failure) {
            if (installed != null) contextDestroyed(event);
            LOG.warning(TEXT_ADMIN_WIDGET_METADATA_VIEW_NOT_CONFIGURED_NO_FALLBACK_OR_COLLECT);
        }
    }

    void install(ServletContext context, DataSource source, Configuration configured) throws IOException {
        synchronized (context) {
            available(context);
            var service = new PublicInteractionViewService(source, configured.policy(), Clock.systemUTC());
            installed = PublicInteractionViewServlet.reviewSelectionBinding(service, configured.customerId());
            context.setAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE, installed);
        }
    }

    private static void available(ServletContext context) throws IOException {
        if (context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE) != null) throw new IllegalStateException(INVALID);
        String pilotMode = System.getProperty(SyntheticInteractionPilotListener.MODE_PROPERTY);
        if (pilotMode != null) {
            if (!DISABLED_MODE.equals(pilotMode)) throw new IllegalStateException(INVALID);
        } else {
            try (var manifest = context.getResourceAsStream(SyntheticInteractionPilot.RESOURCE)) {
                if (manifest != null) throw new IllegalStateException(INVALID);
            }
        }
    }

    @Override public void contextDestroyed(ServletContextEvent event) {
        if (installed == null) return;
        ServletContext context = event.getServletContext();
        synchronized (context) {
            if (context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE) == installed) {
                context.removeAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE);
            }
            installed = null;
        }
    }
}