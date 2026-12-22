package com.sim.chatserver.web.interaction;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.sql.SQLException;
import java.net.URLEncoder;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import java.nio.charset.StandardCharsets;
import com.sim.chatserver.service.identity.PublicInteractionViewService;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.util.CommonLiteralConstants;
import com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@WebServlet(name = "PublicInteractionViewServlet", urlPatterns = "/dashboard/widgets/interaction-context")
public final class PublicInteractionViewServlet extends HttpServlet {
    private static final String TEXT_GET = CommonLiteralConstants.HTTP_METHOD_GET;
    private static final String TEXT_SELECTIONID = "selectionId";
    private static final String TEXT_CHATID = "chatId";

    private static final long serialVersionUID = 1L;
    private static final Logger LOG = Logger.getLogger(PublicInteractionViewServlet.class.getCanonicalName());
    private static final String IO_FAILURE = "Unable to complete interaction view response";
    private static final String AUTHORIZED_CHAT_REDACTED = "PublicInteraction.AuthorizedChat[redacted]";
    private static final String REGISTRY_KEY_PATTERN = CommonLiteralConstants.REGEX_SHA256_HEX;
    private static final String INVALID_REGISTRY_KEY = "Invalid widget registry upstream binding";
    public static final String BINDING_ATTRIBUTE = "com.sim.chatserver.publicInteractionView";

    public record AuthorizedChat(ScopedIdentity.Access access, String siteId, ScopedIdentity.Grant grant, String chatId) {
        public AuthorizedChat(ScopedIdentity.Access access, String siteId, ScopedIdentity.Grant grant, String chatId) {
            this.access = Objects.requireNonNull(access);
            this.siteId = Objects.requireNonNull(siteId);
            this.grant = Objects.requireNonNull(grant);
            this.chatId = Objects.requireNonNull(chatId);
        }
        @Override public String toString() { return AUTHORIZED_CHAT_REDACTED; }
    }

    @FunctionalInterface
    public interface Resolver { AuthorizedChat resolve(HttpServletRequest request) throws SQLException; }

    public record Binding(PublicInteractionViewService service, Resolver resolver, boolean synthetic, String registryUpstreamKey) {
        public Binding(PublicInteractionViewService service, Resolver resolver) { this(service, resolver, false, null); }
        public Binding(PublicInteractionViewService service, Resolver resolver, boolean synthetic) { this(service, resolver, synthetic, null); }
        public Binding(PublicInteractionViewService service, Resolver resolver, boolean synthetic, String registryUpstreamKey) {
            this.service = Objects.requireNonNull(service);
            this.resolver = Objects.requireNonNull(resolver);
            if (registryUpstreamKey != null && !registryUpstreamKey.matches(REGISTRY_KEY_PATTERN)) {
                throw new IllegalArgumentException(INVALID_REGISTRY_KEY);
            }
            this.synthetic = synthetic;
            this.registryUpstreamKey = registryUpstreamKey;
        }
    }

    public static Binding reviewSelectionBinding(PublicInteractionViewService service, String customerId) {
        validateIdentifier(customerId, 256);
        return new Binding(service, new ReviewSelectionResolver(service, customerId));
    }

    public static Optional<String> reviewLink(HttpServletRequest request, String selectionId, String chatId) {
        return reviewLink(request, selectionId, chatId, null);
    }

    public static Optional<String> reviewLink(HttpServletRequest request, String selectionId, String chatId, String widgetId) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(CommonLiteralConstants.VALUE_USER) instanceof String actor)
                || actor.isBlank() || !CommonLiteralConstants.ROLE_ADMIN.equals(session.getAttribute(CommonLiteralConstants.ROLE))) {
            return Optional.empty();
        }
        var context = request.getServletContext();
        if (context == null || !(context.getAttribute(BINDING_ATTRIBUTE) instanceof Binding binding)
                || !(binding.resolver() instanceof ReviewSelectionResolver)) return Optional.empty();
        try {
            validateIdentifier(selectionId, 128);
            validateIdentifier(chatId, 2048);
            if (widgetId != null) validateIdentifier(widgetId, 256);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        return Optional.of(request.getContextPath() + "/dashboard/widgets/interaction-context?selectionId="
                + URLEncoder.encode(selectionId, StandardCharsets.UTF_8) + "&chatId="
                + URLEncoder.encode(chatId, StandardCharsets.UTF_8)
                + (widgetId == null ? "" : "&" + CommonLiteralConstants.KEY_WIDGET_ID + "=" + URLEncoder.encode(widgetId, StandardCharsets.UTF_8)));
    }

    private static final class ReviewSelectionResolver implements Resolver {
        private final PublicInteractionViewService service;
        private final String customerId;

        private ReviewSelectionResolver(PublicInteractionViewService service, String customerId) {
            this.service = Objects.requireNonNull(service);
            this.customerId = customerId;
        }

        @Override public AuthorizedChat resolve(HttpServletRequest request) throws SQLException {
            var session = request.getSession(false);
            if (session == null || !(session.getAttribute(CommonLiteralConstants.VALUE_USER) instanceof String actor)
                    || actor.isBlank() || !CommonLiteralConstants.ROLE_ADMIN.equals(session.getAttribute(CommonLiteralConstants.ROLE))
                    || !TEXT_GET.equals(request.getMethod())) throw new SecurityException();
            Map<String, String[]> parameters = request.getParameterMap();
            if (!parameters.keySet().equals(Set.of(TEXT_SELECTIONID, TEXT_CHATID))
                    && !parameters.keySet().equals(Set.of(TEXT_SELECTIONID, TEXT_CHATID, CommonLiteralConstants.KEY_WIDGET_ID))) {
                throw new SecurityException();
            }
            String selectionId = parameter(parameters, TEXT_SELECTIONID, 128);
            String chatId = parameter(parameters, TEXT_CHATID, 2048);
            var selection = WidgetReviewStartServlet.fetchSelection(session, selectionId);
            if (selection == null) return null;
                String widgetId;
                if (selection.hasSnapshots()) {
                if (!parameters.containsKey(CommonLiteralConstants.KEY_WIDGET_ID)) throw new SecurityException();
                widgetId = parameter(parameters, CommonLiteralConstants.KEY_WIDGET_ID, 256);
                long matches = selection.snapshots.stream()
                    .filter(snapshot -> snapshot != null && widgetId.equals(snapshot.getWidgetId()) && chatId.equals(snapshot.getChatId()))
                    .limit(2).count();
                if (matches != 1) throw new SecurityException();
                } else {
                if (parameters.containsKey(CommonLiteralConstants.KEY_WIDGET_ID) || selection.widgetId == null || selection.chatIds == null
                    || !selection.chatIds.contains(chatId)) throw new SecurityException();
                widgetId = selection.widgetId;
                }
            var access = new ScopedIdentity.Access(actor, customerId, ScopedIdentity.Role.ADMIN);
                var site = service.importedChatSite(access, widgetId, chatId);
            return site.map(value -> new AuthorizedChat(access, value.id(), value.grant(), chatId)).orElse(null);
        }

        private static String parameter(Map<String, String[]> parameters, String name, int maximum) {
            String[] values = parameters.get(name);
            if (values == null || values.length != 1) throw new SecurityException();
            validateIdentifier(values[0], maximum);
            return values[0];
        }
    }

    private static void validateIdentifier(String value, int maximum) {
        if (value == null || value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > maximum
                || value.codePoints().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new IllegalArgumentException();
    }

    private void readObject(ObjectInputStream input) throws IOException {
        throw new InvalidObjectException("Interaction view serialization is disabled");
    }

    @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(CommonLiteralConstants.HEADER_CACHE_CONTROL, CommonLiteralConstants.CACHE_CONTROL_NO_STORE);
        response.setHeader(CommonLiteralConstants.HEADER_X_CONTENT_TYPE_OPTIONS, CommonLiteralConstants.VALUE_NOSNIFF);
        response.setHeader(CommonLiteralConstants.HEADER_REFERRER_POLICY, CommonLiteralConstants.REFERRER_POLICY_NO_REFERRER);
        response.setHeader(CommonLiteralConstants.HEADER_CONTENT_SECURITY_POLICY, "default-src 'none'; style-src 'self' 'unsafe-inline'; base-uri 'none'; frame-ancestors 'self'");
        Object configured = getServletContext().getAttribute(BINDING_ATTRIBUTE);
        if (!(configured instanceof Binding binding)) {
            sendError(response, 404, null);
            return;
        }
        var session = request.getSession(false);
        if (session == null || session.getAttribute(CommonLiteralConstants.VALUE_USER) == null) {
            sendError(response, 401, null);
            return;
        }
        if (!CommonLiteralConstants.ROLE_ADMIN.equals(session.getAttribute(CommonLiteralConstants.ROLE))) {
            sendError(response, 403, null);
            return;
        }
        try {
            AuthorizedChat chat = binding.resolver().resolve(request);
            if (chat == null) {
                sendError(response, 404, null);
                return;
            }
            var observations = binding.service().observations(chat.access(), chat.siteId(), chat.grant(), chat.chatId(), 50);
            var metadata = binding.service().importedMetadata(chat.access(), chat.siteId(), chat.grant(), chat.chatId());
                String widgetName = binding.registryUpstreamKey() == null ? null
                    : binding.service().registeredWidgetName(chat.access(), chat.siteId(), chat.grant(), binding.registryUpstreamKey()).orElse(null);
                String html = PublicInteractionViewRenderer.render(request.getContextPath(), observations, binding.synthetic(), widgetName,
                    metadata.orElse(null));
            response.setContentType(CommonLiteralConstants.CONTENT_TYPE_HTML_UTF8);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(html);
        } catch (SecurityException error) {
            sendError(response, 403, null);
        } catch (IllegalArgumentException error) {
            sendError(response, 400, null);
        } catch (SQLException | IllegalStateException error) {
            sendError(response, 503, "Interaction context unavailable");
        } catch (IOException error) {
            ioFailure(response);
        }
    }

    @Override protected void doTrace(HttpServletRequest request, HttpServletResponse response) {
        sendError(response, 405, null);
    }

    private static void sendError(HttpServletResponse response, int status, String message) {
        if (response.isCommitted()) return;
        try {
            if (message == null) response.sendError(status);
            else response.sendError(status, message);
        } catch (IOException error) {
            ioFailure(response);
        }
    }

    private static void ioFailure(HttpServletResponse response) {
        LOG.warning(IO_FAILURE);
        if (!response.isCommitted()) response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
    }
}