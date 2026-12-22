package com.sim.chatserver.web.interaction;

import java.util.List;
import java.util.Map;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import com.sim.chatserver.service.identity.PublicInteractionViewService;
import com.sim.chatserver.util.CommonLiteralConstants;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

public final class PublicInteractionViewRenderer {
    private static final String TAG_H2 = "h2";
    private static final String TEXT_IMPORTED_CHAT_METADATA = "Imported chat metadata";
    private static final String FIELD_DL = "dl";
    private static final String TEXT_IMPORTED_METADATA = "imported-metadata";
    private static final String TEXT_IMPORTED_AT_UTC = "Imported at (UTC)";
    private static final String TEXT_SOURCE_ORIGIN_UNVERIFIED = "Source origin (unverified)";
    private static final String TEXT_UPSTREAM_SESSION_ID_UNVERIFIED = "Upstream session ID (unverified)";
    private static final String TEXT_METADATA_STATUS = "Metadata status";
    private static final String TEXT_METADATA_FORMAT = "Metadata format";
    private static final String TEXT_CONFLICTING_USERNAME_CLAIMS = "Conflicting username claims";
    private static final String TEXT_IP_SUPPLIED_UNVERIFIED = "IP supplied (unverified)";
    private static final String TEXT_INVALID_METADATA_FIELDS = "Invalid metadata fields";
    private static final String FIELD_DT = "dt";
    private static final String FIELD_DD = "dd";

    private static final String EMPTY = "";
    private static final String STYLESHEET = "link[rel=stylesheet]";
    private static final String CSS_PATH = "/assets/css/app.css";
    private static final String SECTION = "section";
    private static final String PARAGRAPH = "p";
    private static final String ROLE = CommonLiteralConstants.ROLE;
    private static final String STATUS = CommonLiteralConstants.KEY_STATUS;
    private static final String SYNTHETIC_STYLE = "context-evidence";
    private static final String SYNTHETIC_LABEL = "Synthetic sandbox data";
    private static final String WIDGET_STYLE = "widget-source";
    private static final String WIDGET_LABEL = "Registered Widget Name (current): ";
    private static final String STRONG = "strong";
    private static final String NO_OBSERVATIONS = "No retained observations.";
    private static final String TABLE_TAG = "table";
    private static final String BODY_TAG = "tbody";
    private static final String ROW_TAG = "tr";
    private static final String CELL_TAG = "td";
    private static final String TIME_TAG = "time";
    private static final String DATETIME = "datetime";
    private static final String CONTEXT = "Context";
    private static final String NO_FIELDS = "No approved fields";
    private static final String TABLE = """
            <table class="context-table"><thead><tr><th scope="col">Observed (UTC)</th>
            <th scope="col">Field</th><th scope="col">Value</th></tr></thead><tbody></tbody></table>
            """;
    private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Map<String, String> LABELS = Map.of("page_origin", "Page origin", "page_path", "Page path",
            "language", "Language", "timezone", "Timezone", "browser_family", "Browser family", "device_category", "Device category");

    private PublicInteractionViewRenderer() { }

    public static String render(String contextPath, List<PublicInteractionViewService.Observation> observations) {
        return render(contextPath, observations, false);
    }

    public static String render(String contextPath, List<PublicInteractionViewService.Observation> observations, boolean synthetic) {
        return render(contextPath, observations, synthetic, null);
    }

    private static final String TEMPLATE = """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Visitor observations - SIM</title>
                <link rel="stylesheet">
                <style>.interaction-context h1{font-size:1.25rem;letter-spacing:0}
                .context-table{width:100%;table-layout:fixed;border-collapse:collapse}
                .context-table th,.context-table td{text-align:left;vertical-align:top;padding:10px 8px;
                border-bottom:1px solid #d8dde1;overflow-wrap:anywhere}
                .context-table th{font-size:.875rem}.context-table th:first-child{width:30%}
                .context-table th:nth-child(2){width:24%}.context-evidence{font-weight:600}
                .widget-source{overflow-wrap:anywhere}
                .imported-metadata{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,2fr);gap:8px 16px}
                .imported-metadata dt,.imported-metadata dd{margin:0;min-width:0;overflow-wrap:anywhere}
                .imported-metadata dt{font-weight:600}
                @media(max-width:600px){.context-table,.context-table tbody{display:block}
                .context-table thead{display:none}.context-table tr{display:grid;
                grid-template-columns:minmax(0,1fr) minmax(0,2fr);padding:10px 0;border-bottom:1px solid #d8dde1}
                .context-table td{display:block;min-width:0;border:0;padding:3px 0}
                .context-table td:first-child{grid-column:1/-1;font-size:.875rem}
                .context-table td:first-child::before{content:"Observed (UTC): ";font-weight:600}
                .context-table td:nth-child(2){font-weight:600}}</style>
                </head><body><main class="container interaction-context"><section class="section">
                <h1>Visitor observations</h1><p class="context-evidence">Anonymous - Unverified correlation</p>
                <p class="helper-note">Visitor observations may span multiple chats and sessions.</p>
                </section></main></body></html>
                """;

    public static String render(String contextPath, List<PublicInteractionViewService.Observation> observations, boolean synthetic, String widgetName) {
        return render(contextPath, observations, synthetic, widgetName, null);
        }

        public static String render(String contextPath, List<PublicInteractionViewService.Observation> observations,
            boolean synthetic, String widgetName, PublicInteractionViewService.ImportedMetadata metadata) {
        var document = Jsoup.parse(TEMPLATE);
        document.outputSettings().prettyPrint(false);
        document.selectFirst(STYLESHEET).attr(CommonLiteralConstants.HTML_ATTR_HREF, (contextPath == null ? EMPTY : contextPath) + CSS_PATH);
        Element section = document.selectFirst(SECTION);
        if (synthetic) section.prependElement(PARAGRAPH).addClass(SYNTHETIC_STYLE).attr(ROLE, STATUS).text(SYNTHETIC_LABEL);
        if (widgetName != null && !widgetName.isBlank()) {
            section.appendElement(PARAGRAPH).addClass(WIDGET_STYLE).appendText(WIDGET_LABEL).appendElement(STRONG).text(widgetName);
        }
        if (metadata != null) {
            section.appendElement(TAG_H2).text(TEXT_IMPORTED_CHAT_METADATA);
            Element details = section.appendElement(FIELD_DL).addClass(TEXT_IMPORTED_METADATA);
            detail(details, TEXT_IMPORTED_AT_UTC, DISPLAY_TIME.format(metadata.importedAt()));
            detail(details, TEXT_SOURCE_ORIGIN_UNVERIFIED, metadata.origin());
            detail(details, TEXT_UPSTREAM_SESSION_ID_UNVERIFIED, metadata.sessionId());
            detail(details, TEXT_METADATA_STATUS, metadata.status());
            detail(details, TEXT_METADATA_FORMAT, metadata.format());
            detail(details, TEXT_CONFLICTING_USERNAME_CLAIMS, Boolean.toString(metadata.usernameConflict()));
            detail(details, TEXT_IP_SUPPLIED_UNVERIFIED, Boolean.toString(metadata.ipPresent()));
            detail(details, TEXT_INVALID_METADATA_FIELDS, Boolean.toString(metadata.invalidFields()));
        }
        if (observations.isEmpty()) {
            section.appendElement(PARAGRAPH).attr(ROLE, STATUS).text(NO_OBSERVATIONS);
        } else {
            Element table = Jsoup.parseBodyFragment(TABLE).selectFirst(TABLE_TAG);
            section.appendChild(table);
            Element body = table.selectFirst(BODY_TAG);
            for (var observation : observations) {
                var visible = observation.context().entrySet().stream().filter(entry -> LABELS.containsKey(entry.getKey()))
                        .sorted(Map.Entry.comparingByKey()).toList();
                if (visible.isEmpty()) {
                    row(body, observation.observedAt(), CONTEXT, NO_FIELDS);
                } else {
                    for (var entry : visible) row(body, observation.observedAt(), LABELS.get(entry.getKey()), entry.getValue());
                }
            }
        }
        return document.outerHtml();
    }

    private static void detail(Element details, String label, String value) {
        details.appendElement(FIELD_DT).text(label);
        details.appendElement(FIELD_DD).text(value);
    }

    private static void row(Element body, Instant at, String field, String value) {
        Element row = body.appendElement(ROW_TAG);
        row.appendElement(CELL_TAG).appendElement(TIME_TAG).attr(DATETIME, at.toString()).text(DISPLAY_TIME.format(at));
        row.appendElement(CELL_TAG).text(field);
        row.appendElement(CELL_TAG).text(value);
    }
}