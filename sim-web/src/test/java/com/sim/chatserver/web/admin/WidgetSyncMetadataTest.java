package com.sim.chatserver.web.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class WidgetSyncMetadataTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void stringAndObjectMetadataHaveEquivalentAllowlistedValues() throws Exception {
        JsonNode object = mapper.readTree("""
                {"host":"HTTPS://EXAMPLE.TEST:443/","username":"synthetic-user","ip":"192.0.2.50","unknown":"discard"}
                """);
        WidgetSyncMetadata parsed = WidgetSyncMetadata.parse(object);
        WidgetSyncMetadata encoded = WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode(object.toString()));
        assertEquals("parsed", parsed.status());
        assertEquals("https://example.test", parsed.origin());
        assertEquals(parsed.username(), encoded.username());
        assertEquals(parsed.origin(), encoded.origin());
        assertTrue(parsed.ipPresent());
        assertFalse(parsed.invalidFields());
        String normalized = parsed.toJson("").toString();
        assertFalse(normalized.contains("192.0.2.50"));
        assertFalse(normalized.contains("discard"));
        assertTrue(normalized.contains("upstream_observed_unverified"));
    }

    @Test
    void missingEmptyMalformedAndUnsupportedHaveExplicitStates() throws Exception {
        assertEquals("absent", WidgetSyncMetadata.parse(null).status());
        assertEquals("absent", WidgetSyncMetadata.parse(mapper.nullNode()).status());
        assertEquals("empty", WidgetSyncMetadata.parse(mapper.readTree("{}")).status());
        assertEquals("empty", WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode(" ")).status());
        assertEquals("malformed", WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode("{broken")).status());
        assertEquals("unsupported_type", WidgetSyncMetadata.parse(mapper.readTree("[]")).status());
        assertEquals("unsupported_type", WidgetSyncMetadata.parse(mapper.readTree("42")).status());
        assertEquals("unsupported_type", WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode("\"{}\"")).status());
        assertEquals("malformed", WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode("{} {} ")).status());
    }

    @Test
    void metadataByteDepthAndFieldBoundsAreEnforced() throws Exception {
        assertEquals("over_limit", WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode("x".repeat(16385))).status());
        assertEquals("over_limit", WidgetSyncMetadata.parse(mapper.createObjectNode().put("value", "x".repeat(16385))).status());
        assertEquals("over_limit", WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode("\u00e9".repeat(9000))).status());
        JsonNode deep = mapper.readTree("{\"a\":{\"b\":{\"c\":{\"d\":{}}}}}");
        assertEquals("over_limit", WidgetSyncMetadata.parse(deep).status());
        assertEquals("over_limit", WidgetSyncMetadata.parse(mapper.getNodeFactory().textNode(deep.toString())).status());
        WidgetSyncMetadata invalid = WidgetSyncMetadata.parse(mapper.createObjectNode()
                .put("username", "x".repeat(257)).put("ip", "999.1.1.1"));
        assertTrue(invalid.invalidFields());
        assertEquals("", invalid.username());
        assertFalse(invalid.ipPresent());
    }

    @Test
    void unsafeOriginsAndControlCharactersAreRejectedWithoutRawRetention() {
        for (String host : new String[]{"javascript:alert(1)", "https://user:secret@example.test",
                "https://example.test/path?token=secret", "https://example.test/#secret", "https://example.test:99999"}) {
            WidgetSyncMetadata parsed = WidgetSyncMetadata.parse(mapper.createObjectNode().put("host", host));
            assertEquals("", parsed.origin());
            assertTrue(parsed.invalidFields());
            assertFalse(parsed.toJson("").toString().contains("secret"));
        }
        WidgetSyncMetadata parsed = WidgetSyncMetadata.parse(mapper.createObjectNode().put("username", "user\nforged"));
        assertTrue(parsed.invalidFields());
        assertEquals("", parsed.username());
    }

    @Test
    void literalIpIsOnlyAProvenanceFlagAndUsernameConflictIsExplicit() {
        for (String ip : new String[]{"192.0.2.50", "::1", "2001:db8::1", "::ffff:192.0.2.50"}) {
            WidgetSyncMetadata parsed = WidgetSyncMetadata.parse(mapper.createObjectNode().put("ip", ip).put("username", "nested"));
            assertTrue(parsed.ipPresent(), ip);
            assertTrue(parsed.toJson("legacy").getBoolean("username_conflict"));
            assertFalse(parsed.toJson("nested").getBoolean("username_conflict"));
            assertFalse(parsed.toJson("").toString().contains(ip));
        }
        assertFalse(WidgetSyncMetadata.parse(mapper.createObjectNode().put("ip", "lookup.example.test")).ipPresent());
    }
}