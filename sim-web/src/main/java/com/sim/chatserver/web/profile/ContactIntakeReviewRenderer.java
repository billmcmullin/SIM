package com.sim.chatserver.web.profile;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import com.sim.chatserver.service.identity.ScopedIdentity;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import com.sim.chatserver.util.CommonLiteralConstants;

public final class ContactIntakeReviewRenderer {
        private static final String EMPTY = "";
        private static final String STYLESHEET = "link[rel=stylesheet]";
        private static final String HREF = CommonLiteralConstants.HTML_ATTR_HREF;
        private static final String CSS_PATH = "/assets/css/app.css";
        private static final String TIME_TAG = "time";
        private static final String DATETIME = "datetime";
        private static final String FIELDS = ".intake-fields";
        private static final String PERMISSIONS = ".intake-permissions";
        private static final String TERM = "dt";
        private static final String VALUE = "dd";
        private static final String LABEL = CommonLiteralConstants.HTML_TAG_LABEL;
        private static final String INPUT = "input";
        private static final String TYPE = CommonLiteralConstants.KEY_TYPE;
        private static final String CHECKBOX = "checkbox";
        private static final String DISABLED = CommonLiteralConstants.HTML_ATTR_DISABLED;
        private static final String CHECKED = "checked";
        private static final String FOLLOW_UP = "Support follow-up requested at submission";
        private static final String MARKETING = "Marketing follow-up selected at submission";
        private static final char SPACE = ' ';
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
        private static final Map<String, String> LABELS = Map.of(CommonLiteralConstants.FIELD_NAME, "Name", "work_email", "Work email (unverified)",
            "company", "Company", "company_country", "Company country", "company_region", "Company region",
            "product_interest", "Product interest", "use_case", "Stated use case", "assistance_interest", "Assistance / training interest");

    private ContactIntakeReviewRenderer() { }

        private static final String TEMPLATE = """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Contact intake review - SIM</title>
                                <link rel="stylesheet">
                <style>.intake-review h1{font-size:1.25rem;letter-spacing:0}
                .intake-fields{display:grid;grid-template-columns:minmax(120px,1fr) minmax(0,2fr);gap:10px 16px}
                .intake-fields dt{font-weight:600}.intake-fields dd{margin:0;overflow-wrap:anywhere}
                .intake-permissions{display:flex;flex-direction:column;gap:10px;margin-top:20px}
                .intake-permissions label{display:flex;align-items:flex-start;gap:8px;overflow-wrap:anywhere}
                .intake-permissions input[type=checkbox]{width:16px;height:16px;flex:0 0 16px;margin:3px 0 0;padding:0}
                @media(max-width:600px){.intake-fields{grid-template-columns:minmax(0,1fr);gap:4px}
                .intake-fields dt{border-top:1px solid #d8dde1;padding-top:10px}.intake-fields dd{padding-bottom:6px}}</style>
                </head><body><main class="container intake-review"><section class="section">
                <p role="status">Draft - not saved</p><h1>Contact intake review</h1>
                <p><strong>Self-reported contact details</strong></p><p>Salesforce mode: Review only</p>
                                <dl class="intake-fields"><dt>Received</dt><dd><time></time></dd></dl>
                                <div class="intake-permissions" role="group" aria-label="Selections at submission"></div>
                                </section></main></body></html>
                                """;

        public static String render(String contextPath, ContactIntakeService service, ScopedIdentity.Access reviewer, ContactIntakeService.Draft draft) {
                ContactIntakeService.Draft visible = service.review(reviewer, draft);
                var document = Jsoup.parse(TEMPLATE);
                document.outputSettings().prettyPrint(false);
                document.selectFirst(STYLESHEET).attr(HREF, (contextPath == null ? EMPTY : contextPath) + CSS_PATH);
                document.selectFirst(TIME_TAG).attr(DATETIME, visible.receivedAt().toString()).text(TIME.format(visible.receivedAt()));
                Element fields = document.selectFirst(FIELDS);
        for (ContactIntakeService.Field field : ContactIntakeService.Field.values()) {
            String value = visible.fields().get(field.key());
                        if (value != null) {
                                fields.appendElement(TERM).text(LABELS.get(field.key()));
                                fields.appendElement(VALUE).text(value);
                        }
        }
                Element permissions = document.selectFirst(PERMISSIONS);
                checkbox(permissions, FOLLOW_UP, visible.followUpRequested());
                checkbox(permissions, MARKETING, visible.purposes().contains(ContactIntakeService.Purpose.MARKETING_FOLLOW_UP));
                return document.outerHtml();
    }

        private static void checkbox(Element parent, String text, boolean selected) {
                Element label = parent.appendElement(LABEL);
                label.appendElement(INPUT).attr(TYPE, CHECKBOX).attr(DISABLED, true).attr(CHECKED, selected);
                label.appendText(SPACE + text);
    }
}