package com.sim.chatserver.web.admin;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.json.Json;
import jakarta.json.JsonObject;

record WidgetSyncMetadata(String status, String format, String origin, String username,
        boolean ipPresent, boolean invalidFields) {

    static final String FIELD = "_sim_connection_metadata";
    private static final String ABSENT = "absent";
    private static final String NONE = "none";
    private static final String STRING_FORMAT = "string";
    private static final String OBJECT_FORMAT = "object";
    private static final String OTHER_FORMAT = "other";
    private static final String EMPTY = "empty";
    private static final String OVER_LIMIT = "over_limit";
    private static final String MALFORMED = "malformed";
    private static final String UNSUPPORTED_TYPE = "unsupported_type";
    private static final String PARSED = "parsed";
    private static final String EMPTY_VALUE = "";
    private static final String USERNAME = "username";
    private static final String HOST = "host";
    private static final String IP = "ip";
    private static final String HTTPS_SCHEME = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTPS;
    private static final String HTTP_SCHEME = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTP;
    private static final String ROOT_PATH = "/";
    private static final String SCHEME_DELIMITER = "://";
    private static final String PORT_DELIMITER = ":";
    private static final String IPV6_PATTERN = "[0-9A-Fa-f:.]+";
    private static final String IPV6_ORIGIN_PREFIX = "http://[";
    private static final String IPV6_ORIGIN_SUFFIX = "]/";
    private static final String IPV4_DELIMITER_PATTERN = "\\.";
    private static final String IPV4_OCTET_PATTERN = "0|[1-9][0-9]{0,2}";
    private static final String STATUS = "status";
    static final String FORMAT = com.sim.chatserver.util.CommonLiteralConstants.PARAM_FORMAT;
    private static final String ORIGIN = "origin";
    private static final String IP_PRESENT = "ip_present";
    private static final String IP_PROVENANCE = "ip_provenance";
    private static final String UPSTREAM_UNVERIFIED = "upstream_observed_unverified";
    private static final String UNAVAILABLE = com.sim.chatserver.util.CommonLiteralConstants.VALUE_UNAVAILABLE;
    private static final String INVALID_FIELDS = "invalid_fields";
    private static final String USERNAME_CONFLICT = "username_conflict";
    private static final int MAX_BYTES = 16384;
    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(4).maxStringLength(MAX_BYTES).maxNumberLength(128).build())
            .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static WidgetSyncMetadata parse(JsonNode input) {
        if (input == null || input.isNull()) {
            return empty(ABSENT, NONE);
        }
        String format = input.isTextual() ? STRING_FORMAT : input.isObject() ? OBJECT_FORMAT : OTHER_FORMAT;
        JsonNode object = input;
        if (input.isTextual()) {
            String text = input.textValue();
            if (text.isBlank()) {
                return empty(EMPTY, format);
            }
            if (overLimit(text, MAX_BYTES)) {
                return empty(OVER_LIMIT, format);
            }
            try {
                object = MAPPER.readTree(text);
            } catch (com.fasterxml.jackson.core.exc.StreamConstraintsException error) {
                return empty(OVER_LIMIT, format);
            } catch (IOException error) {
                return empty(MALFORMED, format);
            }
        }
        if (object == null || !object.isObject()) {
            return empty(UNSUPPORTED_TYPE, format);
        }
        if (!withinObjectLimit(object)) {
            return empty(OVER_LIMIT, format);
        }
        if (object.isEmpty()) {
            return empty(EMPTY, format);
        }
        String username = safeText(object.get(USERNAME), 256);
        String host = safeText(object.get(HOST), 2048);
        String origin = canonicalOrigin(host);
        String ip = safeText(object.get(IP), 64);
        boolean validIp = ip != null && validIpLiteral(ip);
        boolean invalid = invalidValue(object.get(USERNAME), username)
            || invalidValue(object.get(HOST), origin)
            || invalidValue(object.get(IP), validIp ? ip : null);
        return new WidgetSyncMetadata(PARSED, format, origin == null ? EMPTY_VALUE : origin,
            username == null ? EMPTY_VALUE : username, validIp, invalid);
    }

    private static WidgetSyncMetadata empty(String status, String format) {
        return new WidgetSyncMetadata(status, format, EMPTY_VALUE, EMPTY_VALUE, false, false);
    }

    private static boolean withinObjectLimit(JsonNode object) {
        int depth = 0;
        int estimatedBytes = 0;
        try (JsonParser parser = object.traverse()) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                estimatedBytes += 2;
                if (token.isStructStart() && ++depth > 4) {
                    return false;
                }
                if (token.isStructEnd()) {
                    depth--;
                }
                if (token == JsonToken.FIELD_NAME || token.isScalarValue()) {
                    String text = parser.getText();
                    if (overLimit(text, MAX_BYTES)) {
                        return false;
                    }
                    estimatedBytes += text.getBytes(StandardCharsets.UTF_8).length;
                }
                if (estimatedBytes > MAX_BYTES) {
                    return false;
                }
            }
            return !overLimit(object.toString(), MAX_BYTES);
        } catch (IOException error) {
            return false;
        }
    }

    private static boolean overLimit(String text, int bytes) {
        return text.length() > bytes || text.getBytes(StandardCharsets.UTF_8).length > bytes;
    }

    private static String safeText(JsonNode value, int limit) {
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        String text = value.textValue();
        if (text.isBlank() || text.length() > limit * 2 || text.codePointCount(0, text.length()) > limit
                || text.codePoints().anyMatch(Character::isISOControl)) {
            return null;
        }
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (Character.isHighSurrogate(character)) {
                if (++index >= text.length() || !Character.isLowSurrogate(text.charAt(index))) {
                    return null;
                }
            } else if (Character.isLowSurrogate(character)) {
                return null;
            }
        }
        return text;
    }

    private static boolean invalidValue(JsonNode value, String normalized) {
        return value != null && !value.isNull() && !(value.isTextual() && value.textValue().isBlank())
                && normalized == null;
    }

    private static String canonicalOrigin(String host) {
        if (host == null || overLimit(host, 2048)) {
            return null;
        }
        try {
            URI uri = URI.create(host);
            String scheme = uri.getScheme() == null ? EMPTY_VALUE : uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            if ((!scheme.equals(HTTPS_SCHEME) && !scheme.equals(HTTP_SCHEME)) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !uri.getRawPath().equals(ROOT_PATH))
                    || port > 65535) {
                return null;
            }
            if ((scheme.equals(HTTPS_SCHEME) && port == 443) || (scheme.equals(HTTP_SCHEME) && port == 80)) {
                port = -1;
            }
            return scheme + SCHEME_DELIMITER + uri.getHost().toLowerCase(Locale.ROOT) + (port < 0 ? EMPTY_VALUE : PORT_DELIMITER + port);
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    private static boolean validIpLiteral(String ip) {
        if (ip.indexOf(':') >= 0) {
            if (!ip.matches(IPV6_PATTERN)) {
                return false;
            }
            try {
                return URI.create(IPV6_ORIGIN_PREFIX + ip + IPV6_ORIGIN_SUFFIX).getHost() != null;
            } catch (IllegalArgumentException error) {
                return false;
            }
        }
        String[] parts = ip.split(IPV4_DELIMITER_PATTERN, -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (!part.matches(IPV4_OCTET_PATTERN) || Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    JsonObject toJson(String legacyUsername) {
        return Json.createObjectBuilder().add(STATUS, status).add(FORMAT, format)
            .add(ORIGIN, origin).add(USERNAME, username).add(IP_PRESENT, ipPresent)
            .add(IP_PROVENANCE, ipPresent ? UPSTREAM_UNVERIFIED : UNAVAILABLE)
            .add(INVALID_FIELDS, invalidFields)
            .add(USERNAME_CONFLICT, legacyUsername != null && !legacyUsername.isBlank()
                        && !username.isEmpty() && !legacyUsername.equals(username))
                .build();
    }
}