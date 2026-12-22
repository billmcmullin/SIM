package com.sim.chatserver.web.profile;

import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.text.Normalizer;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import com.sim.chatserver.util.CommonLiteralConstants;

public final class ContactIntakeFormRenderer {
    private static final String EMPTY = "";
    private static final String INPUTS = ".contact-inputs";
    private static final String CONSENTS = ".contact-consents";
    private static final String STYLESHEET = "link[rel=stylesheet]";
    private static final String CSS_PATH = "/assets/css/app.css";
    private static final String HREF = CommonLiteralConstants.HTML_ATTR_HREF;
    private static final String LABEL = CommonLiteralConstants.HTML_TAG_LABEL;
    private static final String SELECT = "select";
    private static final String TEXTAREA = "textarea";
    private static final String INPUT = "input";
    private static final String OPTION = "option";
    private static final String SPAN = "span";
    private static final String TYPE = CommonLiteralConstants.KEY_TYPE;
    private static final String NAME = CommonLiteralConstants.FIELD_NAME;
    private static final String EMAIL = "email";
    private static final String TEXT = "text";
    private static final String CHECKBOX = "checkbox";
    private static final String REQUIRED = "required";
    private static final String AUTOCOMPLETE = "autocomplete";
    private static final String OFF = CommonLiteralConstants.VALUE_OFF;
    private static final String MAX_LENGTH = "maxlength";
    private static final String DATA_FIELD = "data-contact-field";
    private static final String MAX_CHARACTERS = "data-max-characters";
    private static final String ARIA_LABEL = "aria-label";
    private static final String COUNTRY_LABEL = "Company country";
    private static final String NOT_SPECIFIED = "Not specified";
    private static final String ASSISTANCE_OPT_IN = "assistance_opt_in";
    private static final String FOLLOW_UP_REQUESTED = "follow_up_requested";
    private static final String FOLLOW_UP_LABEL = "Support follow-up requested";
    private static final String MARKETING_OPT_IN = "marketing_opt_in";
    private static final String EMAIL_REQUIRED = "Work email field required";
    private static final String INVALID_DISPLAY_TEXT = "Invalid consent display text";
    private static final Map<String, String> LABELS = Map.of(CommonLiteralConstants.FIELD_NAME, "Name", "work_email", "Work email",
            "company", "Company", "company_country", "Company country", "company_region", "Company region",
            "product_interest", "Product interest", "use_case", "Stated use case", "assistance_interest", "Assistance / training interest");

    public record Configuration(Set<ContactIntakeService.Field> fields, boolean marketingAllowed,
            String assistanceText, String marketingText) {
        public Configuration(Set<ContactIntakeService.Field> fields, boolean marketingAllowed, String assistanceText, String marketingText) {
            this.fields = Set.copyOf(fields);
            if (!this.fields.contains(ContactIntakeService.Field.WORK_EMAIL)) throw new IllegalArgumentException(EMAIL_REQUIRED);
            String canonicalAssistance = canonicalize(assistanceText);
            validateText(canonicalAssistance);
            this.assistanceText = canonicalAssistance;
            this.marketingAllowed = marketingAllowed;
            if (marketingAllowed) {
                String canonicalMarketing = canonicalize(marketingText);
                validateText(canonicalMarketing);
                this.marketingText = canonicalMarketing;
            } else this.marketingText = marketingText;
        }
    }

    private ContactIntakeFormRenderer() { }

    private static final String TEMPLATE = """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Contact request - SIM</title>
                <link rel="stylesheet">
                <style>.contact-intake h1{font-size:1.25rem;letter-spacing:0}
                .contact-intake fieldset{border:0;padding:0;margin:0;min-width:0}
                .contact-inputs{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:16px}
                .contact-inputs label{display:flex;flex-direction:column;gap:6px;min-width:0}
                .contact-inputs input,.contact-inputs textarea,.contact-inputs select{box-sizing:border-box;width:100%;min-width:0;margin:0}
                .contact-inputs textarea{min-height:90px;resize:vertical}
                .contact-consents{display:flex;flex-direction:column;gap:14px;margin-top:24px}
                .contact-consents label{display:flex;align-items:flex-start;gap:8px;overflow-wrap:anywhere}
                .contact-consents input[type=checkbox]{width:16px;height:16px;flex:0 0 16px;margin:3px 0 0;padding:0}
                .contact-actions{display:flex;flex-wrap:wrap;gap:12px;margin-top:24px}
                .contact-actions button{min-height:40px}.contact-status{min-height:24px;overflow-wrap:anywhere}
                @media(max-width:600px){.contact-inputs{grid-template-columns:minmax(0,1fr)}}</style>
                </head><body><main class="container contact-intake"><section class="section">
                <h1>Contact request</h1><form data-sim-contact-intake method="post" novalidate aria-busy="false">
                <fieldset disabled data-intake-controls><div class="contact-inputs"></div>
                <div class="contact-consents"></div></fieldset><div class="contact-actions">
                <button type="submit" disabled data-intake-submit>Review request</button>
                <button type="button" disabled data-intake-clear>Clear</button></div>
                <p class="contact-status" data-intake-status role="status" aria-live="polite">Unavailable</p>
                </form></section></main></body></html>
                """;

    public static String render(String contextPath, Configuration configuration) {
        var document = Jsoup.parse(TEMPLATE);
        document.outputSettings().prettyPrint(false);
        document.selectFirst(STYLESHEET).attr(HREF, (contextPath == null ? EMPTY : contextPath) + CSS_PATH);
        Element inputs = document.selectFirst(INPUTS);
        for (ContactIntakeService.Field field : ContactIntakeService.Field.values()) {
            if (!configuration.fields().contains(field)) continue;
            Element label = inputs.appendElement(LABEL).text(LABELS.get(field.key()));
            boolean multiline = field == ContactIntakeService.Field.USE_CASE || field == ContactIntakeService.Field.ASSISTANCE_INTEREST;
            boolean country = field == ContactIntakeService.Field.COMPANY_COUNTRY;
            Element control = label.appendElement(country ? SELECT : multiline ? TEXTAREA : INPUT);
            if (country) control.attr(ARIA_LABEL, COUNTRY_LABEL);
            else if (!multiline) control.attr(TYPE, field == ContactIntakeService.Field.WORK_EMAIL ? EMAIL : TEXT);
            control.attr(DATA_FIELD, EMPTY).attr(NAME, field.key()).attr(MAX_CHARACTERS, Integer.toString(field.maximumCharacters()))
                    .attr(MAX_LENGTH, Integer.toString(field.maximumCharacters() * 2));
            if (field == ContactIntakeService.Field.WORK_EMAIL) control.attr(REQUIRED, true).attr(AUTOCOMPLETE, EMAIL);
            else control.attr(AUTOCOMPLETE, OFF);
            if (country) {
                control.appendElement(OPTION).val(EMPTY).text(NOT_SPECIFIED);
                for (String code : Locale.getISOCountries()) control.appendElement(OPTION).val(code)
                        .text(Locale.of(EMPTY, code).getDisplayCountry(Locale.ENGLISH));
            }
        }
        Element consents = document.selectFirst(CONSENTS);
        checkbox(consents, ASSISTANCE_OPT_IN, configuration.assistanceText(), true);
        checkbox(consents, FOLLOW_UP_REQUESTED, FOLLOW_UP_LABEL, false);
        if (configuration.marketingAllowed()) checkbox(consents, MARKETING_OPT_IN, configuration.marketingText(), false);
        return document.outerHtml();
    }

    private static void checkbox(Element parent, String name, String text, boolean required) {
        Element label = parent.appendElement(LABEL);
        label.appendElement(INPUT).attr(TYPE, CHECKBOX).attr(NAME, name).attr(REQUIRED, required);
        label.appendElement(SPAN).text(text);
    }

    private static void validateText(String text) {
        if (text == null || text.isBlank() || text.length() > 2048 || text.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(INVALID_DISPLAY_TEXT);
        }
    }

    private static String canonicalize(String value) { return value == null ? null : Normalizer.normalize(value, Normalizer.Form.NFC); }
}