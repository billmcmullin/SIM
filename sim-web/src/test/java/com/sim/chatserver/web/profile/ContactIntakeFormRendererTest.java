package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ContactIntakeFormRendererTest {
    @Test
    void formIsInertWithoutAnExplicitClientMount() {
        String html = ContactIntakeFormRenderer.render("/sim", configuration(false));
        assertTrue(html.contains("<fieldset disabled"));
        assertTrue(html.contains("type=\"submit\" disabled"));
        assertTrue(html.contains("type=\"button\" disabled"));
        assertFalse(html.contains("<script"));
        assertFalse(html.contains("consent_receipt"));
        assertFalse(html.contains("submission_id"));
    }

    @Test
    void fieldsAndMarketingMustBeExplicitlyAllowed() {
        String html = ContactIntakeFormRenderer.render("", configuration(false));
        assertTrue(html.contains("name=\"work_email\""));
        assertFalse(html.contains("name=\"name\""));
        assertFalse(html.contains("name=\"marketing_opt_in\""));
        assertTrue(html.contains("name=\"assistance_opt_in\" required"));
        String marketing = ContactIntakeFormRenderer.render("", configuration(true));
        assertTrue(marketing.contains("name=\"marketing_opt_in\""));
        assertFalse(marketing.contains(" checked"));
    }

    @Test
    void displayTextAndContextAreEscaped() {
        var configuration = new ContactIntakeFormRenderer.Configuration(Set.of(ContactIntakeService.Field.WORK_EMAIL), true,
                "Assistance <script>fixture</script>", "Marketing <fixture>");
        String html = ContactIntakeFormRenderer.render("/sim\"<fixture>", configuration);
        assertTrue(html.contains("Assistance &lt;script&gt;fixture&lt;/script&gt;"));
        assertTrue(html.contains("Marketing &lt;fixture&gt;"));
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("href=\"/sim\"<fixture>"));
    }

    @Test
    void approvedFieldSnapshotAndBoundsComeFromTheIntakeContract() {
        var fields = new HashSet<>(Set.of(ContactIntakeService.Field.WORK_EMAIL, ContactIntakeService.Field.USE_CASE));
        var configuration = new ContactIntakeFormRenderer.Configuration(fields, false, "Assistance", null);
        fields.clear();
        String html = ContactIntakeFormRenderer.render("", configuration);
        var document = org.jsoup.Jsoup.parse(html);
        assertEquals("2048", document.selectFirst("textarea[name=use_case]").attr("data-max-characters"));
        assertTrue(document.selectFirst("textarea[name=use_case]").hasAttr("data-contact-field"));
        assertEquals("254", document.selectFirst("input[name=work_email]").attr("data-max-characters"));
        assertThrows(UnsupportedOperationException.class, () -> configuration.fields().clear());
    }

    @Test
    void countryUsesAnExplicitAccessibleSelector() {
        String html = ContactIntakeFormRenderer.render("", new ContactIntakeFormRenderer.Configuration(
                Set.of(ContactIntakeService.Field.WORK_EMAIL, ContactIntakeService.Field.COMPANY_COUNTRY), false, "Assistance", null));
        assertTrue(html.contains("<select aria-label=\"Company country\""));
        assertTrue(html.contains("<option value=\"US\">"));
        assertFalse(html.contains("type=\"text\" data-contact-field name=\"company_country\""));
    }

    @Test
    void consentDisplayTextIsCanonicalizedBeforeValidation() {
        var configuration = new ContactIntakeFormRenderer.Configuration(Set.of(ContactIntakeService.Field.WORK_EMAIL), true,
                "Cafe\u0301 assistance", "Cafe\u0301 marketing");
        assertEquals("Caf\u00e9 assistance", configuration.assistanceText());
        assertEquals("Caf\u00e9 marketing", configuration.marketingText());
    }

    @Test
    void invalidConfigurationCannotProduceACollectingForm() {
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeFormRenderer.Configuration(Set.of(), false, "Assistance", null));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeFormRenderer.Configuration(Set.of(ContactIntakeService.Field.WORK_EMAIL), false, " ", null));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeFormRenderer.Configuration(Set.of(ContactIntakeService.Field.WORK_EMAIL), true, "Assistance", null));
    }

    private static ContactIntakeFormRenderer.Configuration configuration(boolean marketing) {
        return new ContactIntakeFormRenderer.Configuration(Set.of(ContactIntakeService.Field.WORK_EMAIL), marketing,
                "Use my details for this assistance request", "Contact me about product updates and training");
    }
}