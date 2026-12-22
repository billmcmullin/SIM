package com.sim.chatserver.web.interaction;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import java.time.format.DateTimeFormatter;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.sim.chatserver.service.identity.PublicInteractionService;
import com.sim.chatserver.util.CommonLiteralConstants;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@WebServlet(name = "PublicInteractionServlet", urlPatterns = "/public/interactions/*")
public final class PublicInteractionServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final Logger LOG = Logger.getLogger(PublicInteractionServlet.class.getCanonicalName());
    private static final String IO_FAILURE = "Unable to complete public interaction response";
    public static final String SERVICE_ATTRIBUTE = "com.sim.chatserver.publicInteractions";
    private static final String ORIGIN = "Origin";
    private static final String COOKIE = "Cookie";
    private static final String AUTHORIZATION = "Authorization";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String REQUEST_METHOD = "Access-Control-Request-Method";
    private static final String REQUEST_HEADERS = "Access-Control-Request-Headers";
    private static final String ALLOW_ORIGIN = "Access-Control-Allow-Origin";
    private static final String ALLOW_METHODS = "Access-Control-Allow-Methods";
    private static final String ALLOW_HEADERS = "Access-Control-Allow-Headers";
    private static final String VARY = "Vary";
    private static final String VARY_VALUES = "Origin, Access-Control-Request-Method, Access-Control-Request-Headers";
    private static final String CACHE_CONTROL = CommonLiteralConstants.HEADER_CACHE_CONTROL;
    private static final String NO_STORE = CommonLiteralConstants.CACHE_CONTROL_NO_STORE;
    private static final String POST = CommonLiteralConstants.HTTP_METHOD_POST;
    private static final String MEDIA_TYPE = CommonLiteralConstants.CONTENT_TYPE_APPLICATION_JSON;
    private static final String RESPONSE_TYPE = "application/json;charset=UTF-8";
    private static final String SEMICOLON = ";";
    private static final String COMMA = ",";
    private static final String SITE_PATH_PATTERN = "/[A-Za-z0-9._-]{1,64}";
    private static final String EVENT_ID = "event_id";
    private static final String VISITOR_ID = "visitor_id";
    private static final String SESSION_ID = "session_id";
    private static final String CONSENT_RECEIPT = "consent_receipt";
    private static final String CONTEXT = "context";
    private static final String STATUS = CommonLiteralConstants.KEY_STATUS;
    private static final String CODE = CommonLiteralConstants.KEY_CODE;
    private static final String LEVEL = "level";
    private static final String ANONYMOUS = "anonymous";
    private static final String OBSERVED_AT = "observed_at";
    private static final String ACCEPTED = "accepted";
    private static final String DUPLICATE = "duplicate";
    private static final String ERROR = CommonLiteralConstants.KEY_ERROR;
    private static final String DISABLED = CommonLiteralConstants.VALUE_DISABLED;
    private static final String ORIGIN_DENIED = "origin_denied";
    private static final String CREDENTIALS_DENIED = "credentialed_request";
    private static final String INVALID = "invalid_request";
    private static final String TOO_LARGE = "payload_too_large";
    private static final String UNSUPPORTED_MEDIA = "unsupported_media_type";
    private static final String UNAVAILABLE = CommonLiteralConstants.VALUE_UNAVAILABLE;
    private static final String SERIALIZATION_DISABLED = "Public collector serialization is disabled";
    private static final Set<String> FIELDS = Set.of(EVENT_ID, VISITOR_ID, SESSION_ID, CONSENT_RECEIPT, CONTEXT);
    private static final ObjectReader REQUEST_JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(3)
                    .maxStringLength(4096).maxNumberLength(16).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).reader();
            private static final ObjectWriter RESPONSE_JSON = new ObjectMapper().writer();

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) {
        headers(response);
        PublicInteractionService service = collector();
        String siteId = siteId(request);
        if (service == null || !service.enabledFor(siteId)) {
            error(response, 404, DISABLED);
            return;
        }
        String origin = request.getHeader(ORIGIN);
        String approvedOrigin = service.approvedOrigin(siteId, origin);
        if (approvedOrigin == null) {
            error(response, 403, ORIGIN_DENIED);
            return;
        }
        response.setHeader(ALLOW_ORIGIN, approvedOrigin);
        try {
            var submission = service.begin(siteId, approvedOrigin);
            if (credentialed(request)) {
                error(response, 403, CREDENTIALS_DENIED);
                return;
            }
            String media = request.getContentType();
            String encoding = request.getCharacterEncoding();
            if (media == null || !MEDIA_TYPE.equalsIgnoreCase(media.split(SEMICOLON, 2)[0].trim())
                    || encoding != null && !StandardCharsets.UTF_8.name().equalsIgnoreCase(encoding)) {
                error(response, 415, UNSUPPORTED_MEDIA);
                return;
            }
            int maximumBytes = submission.maximumBodyBytes();
            if (request.getContentLengthLong() > maximumBytes) {
                error(response, 413, TOO_LARGE);
                return;
            }
            byte[] bytes = request.getInputStream().readNBytes(maximumBytes + 1);
            if (bytes.length > maximumBytes) {
                error(response, 413, TOO_LARGE);
                return;
            }
            PublicInteractionService.Request event;
            try {
                event = parse(bytes);
            } catch (RuntimeException invalid) {
                error(response, 400, INVALID);
                return;
            }
            String peer = request.getRemoteAddr();
            var result = submission.accept(event, peer != null && !peer.isBlank());
            write(response, result.duplicate() ? 200 : 202, Map.of(STATUS, result.duplicate() ? DUPLICATE : ACCEPTED,
                    LEVEL, ANONYMOUS, OBSERVED_AT, DateTimeFormatter.ISO_INSTANT.format(result.observedAt())));
        } catch (PublicInteractionService.Rejected rejected) {
            int status = switch (rejected.reason()) {
                case DISABLED -> 404;
                case ORIGIN, CONSENT -> 403;
                case CONTEXT -> 400;
                case CONFLICT -> 409;
                case RATE_LIMIT, CAPACITY -> 429;
            };
            error(response, status, rejected.reason().name().toLowerCase(java.util.Locale.ROOT));
        } catch (IOException | SQLException | RuntimeException unavailable) {
            error(response, 503, UNAVAILABLE);
        }
    }

    @Override
    protected void doOptions(HttpServletRequest request, HttpServletResponse response) {
        headers(response);
        PublicInteractionService service = collector();
        String siteId = siteId(request);
        if (service == null || !service.enabledFor(siteId)) {
            error(response, 404, DISABLED);
            return;
        }
        String origin = request.getHeader(ORIGIN);
        String approvedOrigin = service.approvedOrigin(siteId, origin);
        if (approvedOrigin == null || credentialed(request)
                || !POST.equals(request.getHeader(REQUEST_METHOD)) || !safePreflightHeaders(request.getHeader(REQUEST_HEADERS))) {
            error(response, 403, ORIGIN_DENIED);
            return;
        }
        response.setHeader(ALLOW_ORIGIN, approvedOrigin);
        response.setHeader(ALLOW_METHODS, POST);
        response.setHeader(ALLOW_HEADERS, CONTENT_TYPE);
        response.setStatus(204);
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) {
        headers(response);
        error(response, 404, DISABLED);
    }

    private PublicInteractionService collector() {
        Object service = getServletContext().getAttribute(SERVICE_ATTRIBUTE);
        return service instanceof PublicInteractionService collector ? collector : null;
    }

    private static String siteId(HttpServletRequest request) {
        String path = request.getPathInfo();
        return path != null && path.matches(SITE_PATH_PATTERN) && request.getQueryString() == null
                ? path.substring(1) : null;
    }

    private static boolean credentialed(HttpServletRequest request) {
        return request.getHeader(COOKIE) != null || request.getHeader(AUTHORIZATION) != null;
    }

    private static boolean safePreflightHeaders(String headers) {
        if (headers == null || headers.isBlank()) return true;
        for (String header : headers.split(COMMA, -1)) {
            if (!CONTENT_TYPE.equalsIgnoreCase(header.trim())) return false;
        }
        return true;
    }

    private static PublicInteractionService.Request parse(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode root = REQUEST_JSON.readTree(text);
            if (root == null || !root.isObject() || root.size() != FIELDS.size()) throw new IllegalArgumentException(INVALID);
            var names = root.fieldNames();
            while (names.hasNext()) if (!FIELDS.contains(names.next())) throw new IllegalArgumentException(INVALID);
            JsonNode fields = root.get(CONTEXT);
            if (fields == null || !fields.isObject() || fields.size() > 6) throw new IllegalArgumentException(INVALID);
            Map<String, String> context = new HashMap<>();
            for (var entry : fields.properties()) {
                if (!entry.getValue().isTextual()) throw new IllegalArgumentException(INVALID);
                context.put(entry.getKey(), entry.getValue().textValue());
            }
            return new PublicInteractionService.Request(uuid(root, EVENT_ID), uuid(root, VISITOR_ID), uuid(root, SESSION_ID),
                    text(root, CONSENT_RECEIPT), context);
        } catch (IOException invalid) {
            throw new IllegalArgumentException(INVALID);
        }
    }

    private static UUID uuid(JsonNode root, String name) {
        String value = text(root, name);
        UUID result = UUID.fromString(value);
        if (!result.toString().equals(value)) throw new IllegalArgumentException(INVALID);
        return result;
    }

    private static String text(JsonNode root, String name) {
        JsonNode value = root.get(name);
        if (value == null || !value.isTextual()) throw new IllegalArgumentException(INVALID);
        return value.textValue();
    }

    private static void headers(HttpServletResponse response) {
        response.setHeader(CACHE_CONTROL, NO_STORE);
        response.setHeader(VARY, VARY_VALUES);
    }

    private static void error(HttpServletResponse response, int status, String code) {
        if (!response.isCommitted()) write(response, status, Map.of(STATUS, ERROR, CODE, code));
    }

    private static void write(HttpServletResponse response, int status, Map<String, String> body) {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(RESPONSE_TYPE);
        try {
            var writer = response.getWriter();
            writer.write(RESPONSE_JSON.writeValueAsString(body));
            writer.flush();
        } catch (IOException failure) {
            LOG.warning(IO_FAILURE);
            if (!response.isCommitted()) response.setStatus(status >= HttpServletResponse.SC_BAD_REQUEST ? status : HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        }
    }

    private void readObject(ObjectInputStream input) throws IOException {
        throw new InvalidObjectException(SERIALIZATION_DISABLED);
    }
}