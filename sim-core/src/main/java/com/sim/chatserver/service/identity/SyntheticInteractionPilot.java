package com.sim.chatserver.service.identity;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import com.sim.chatserver.widget.WidgetChatMetadataStore;

public final class SyntheticInteractionPilot {
    public static final String MODE = "synthetic-only";
    public static final String RESOURCE = "/WEB-INF/sim-interaction-pilot.properties";
    public static final String CHAT_ID = "synthetic-pilot-chat";
    private static final String UPSTREAM = "https://synthetic-upstream.example.test/api";
    private static final String EMBED_ID = "00000000-0000-4000-8000-000000000001";
    private static final String SITE_ID = "synthetic-pilot";
    private static final String ORIGIN = "https://synthetic-site.example.test";
    private static final String PAGE_PATH = "page_path";
    private static final String LANGUAGE = "language";
    private static final String SCHEMA_PATTERN = "sim_metadata_pilot_[a-f0-9]{32}";

    private SyntheticInteractionPilot() { }

    public static PublicInteractionService.Site site() {
        var grant = new ScopedIdentity.Grant(
                WidgetChatMetadataStore.upstreamKey(URI.create(UPSTREAM)), EMBED_ID, SITE_ID);
            return new PublicInteractionService.Site(SITE_ID, ORIGIN, grant,
                Set.of(PAGE_PATH, LANGUAGE), Duration.ofDays(1),
                new PublicInteractionService.Limits(8192, Duration.ofMinutes(1), 10, 5, 5, 10));
    }

    public static PublicInteractionService.Policy policy() {
        var site = site();
        return new PublicInteractionService.Policy(true, Map.of(site.id(), site));
    }

    public static boolean validSchema(String schema) {
        return schema != null && schema.matches(SCHEMA_PATTERN);
    }
}