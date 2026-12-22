package com.sim.chatserver.web.interaction;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.io.PrintWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import com.sim.chatserver.service.identity.PublicInteractionViewService;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.term.TermChatSnapshot;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

class PublicInteractionViewServletTest {
    private static final ScopedIdentity.Access ADMIN = new ScopedIdentity.Access("operator", "customer-a", ScopedIdentity.Role.ADMIN);
    private static final ScopedIdentity.Grant GRANT = new ScopedIdentity.Grant("a".repeat(64), "embed-a", "customer-a");
    private static final PublicInteractionViewServlet.AuthorizedChat CHAT =
            new PublicInteractionViewServlet.AuthorizedChat(ADMIN, "site-a", GRANT, "chat-a");

        @Test
        void reviewSelectionResolvesStoredSourceOnlyForTheOwnedSelectedChat() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE))
            .thenReturn(PublicInteractionViewServlet.reviewSelectionBinding(fixture.service, "customer-a"));
        when(fixture.request.getMethod()).thenReturn("GET");
        when(fixture.request.getParameterMap()).thenReturn(Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"chat-a"}));
        var site = mock(com.sim.chatserver.service.identity.PublicInteractionService.Site.class);
        when(site.id()).thenReturn("site-a");
        when(site.grant()).thenReturn(GRANT);
        when(fixture.service.importedChatSite(ADMIN, "embed-a", "chat-a")).thenReturn(Optional.of(site));
        try (var selections = org.mockito.Mockito.mockStatic(com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.class)) {
            selections.when(() -> com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.fetchSelection(fixture.session, "selection-1"))
                .thenReturn(widgetSelection());
            fixture.servlet.doGet(fixture.request, fixture.response);
            verify(fixture.service).importedChatSite(ADMIN, "embed-a", "chat-a");
            verify(fixture.service).importedMetadata(ADMIN, "site-a", GRANT, "chat-a");
        }
        assertTrue(PublicInteractionViewServlet.reviewLink(fixture.request, "selection-1", "chat-a").orElseThrow()
            .equals("/sim/dashboard/widgets/interaction-context?selectionId=selection-1&chatId=chat-a"));
        when(fixture.session.getAttribute("role")).thenReturn("USER");
        assertTrue(PublicInteractionViewServlet.reviewLink(fixture.request, "selection-1", "chat-a").isEmpty());
        when(fixture.session.getAttribute("role")).thenReturn("ADMIN");
        assertTrue(PublicInteractionViewServlet.reviewLink(fixture.request, "selection-1", "x".repeat(2049)).isEmpty());
        assertTrue(PublicInteractionViewServlet.reviewLink(fixture.request, "selection-1", "chat\n").isEmpty());
        }

        @Test
        void reviewSelectionRejectsUnselectedChatsAndClientScopeOverridesBeforeMetadataReads() throws Exception {
        for (boolean override : new boolean[]{false, true}) {
            var fixture = new Fixture(true);
            when(fixture.context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE))
                .thenReturn(PublicInteractionViewServlet.reviewSelectionBinding(fixture.service, "customer-a"));
            when(fixture.request.getMethod()).thenReturn("GET");
            when(fixture.request.getParameterMap()).thenReturn(override
                ? Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"chat-a"}, "upstreamKey", new String[]{"forged"})
                : Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"not-selected"}));
            try (var selections = org.mockito.Mockito.mockStatic(com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.class)) {
            selections.when(() -> com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.fetchSelection(fixture.session, "selection-1"))
                .thenReturn(widgetSelection());
            fixture.servlet.doGet(fixture.request, fixture.response);
            }
            verify(fixture.response).sendError(403);
            verifyNoInteractions(fixture.service);
        }
        var legacy = new Fixture(true);
        assertTrue(PublicInteractionViewServlet.reviewLink(legacy.request, "selection-1", "chat-a").isEmpty());
        }

        @Test
        void snapshotSelectionResolvesTheExactChatAndWidgetRatherThanItsDisplayName() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE))
            .thenReturn(PublicInteractionViewServlet.reviewSelectionBinding(fixture.service, "customer-a"));
        when(fixture.request.getMethod()).thenReturn("GET");
        when(fixture.request.getParameterMap()).thenReturn(Map.of("selectionId", new String[]{"selection-1"},
            "chatId", new String[]{"chat-a"}, "widgetId", new String[]{"embed-b"}));
        var grant = new ScopedIdentity.Grant("b".repeat(64), "embed-b", "customer-a");
        var site = mock(com.sim.chatserver.service.identity.PublicInteractionService.Site.class);
        when(site.id()).thenReturn("site-b");
        when(site.grant()).thenReturn(grant);
        when(fixture.service.importedChatSite(ADMIN, "embed-b", "chat-a")).thenReturn(Optional.of(site));
        try (var selections = org.mockito.Mockito.mockStatic(com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.class)) {
            selections.when(() -> com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.fetchSelection(fixture.session, "selection-1"))
                .thenReturn(snapshotSelection(List.of(snapshot("embed-a", "chat-a"), snapshot("embed-b", "chat-a"))));
            fixture.servlet.doGet(fixture.request, fixture.response);
        }
        verify(fixture.service).importedChatSite(ADMIN, "embed-b", "chat-a");
        verify(fixture.service, never()).importedChatSite(ADMIN, "embed-a", "chat-a");
        verify(fixture.service).observations(ADMIN, "site-b", grant, "chat-a", 50);
        verify(fixture.service).importedMetadata(ADMIN, "site-b", grant, "chat-a");
        assertTrue(fixture.body.toString().contains("Visitor observations"));
        }

        @Test
        void snapshotSelectionRejectsMissingForgedDuplicateAndOverriddenScopeBeforeReads() throws Exception {
        for (var parameters : List.<Map<String, String[]>>of(
            Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"chat-a"}),
            Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"chat-a"}, "widgetId", new String[]{"other"}),
            Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"other"}, "widgetId", new String[]{"embed-a"}),
            Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"chat-a"}, "widgetId", new String[]{"embed-a", "embed-a"}),
            Map.of("selectionId", new String[]{"selection-1"}, "chatId", new String[]{"chat-a"}, "widgetId", new String[]{"embed-a"},
                "customerId", new String[]{"other-customer"}))) {
            var fixture = new Fixture(true);
            when(fixture.context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE))
                .thenReturn(PublicInteractionViewServlet.reviewSelectionBinding(fixture.service, "customer-a"));
            when(fixture.request.getMethod()).thenReturn("GET");
            when(fixture.request.getParameterMap()).thenReturn(parameters);
            try (var selections = org.mockito.Mockito.mockStatic(com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.class)) {
            selections.when(() -> com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.fetchSelection(fixture.session, "selection-1"))
                .thenReturn(snapshotSelection(List.of(snapshot("embed-a", "chat-a"))));
            fixture.servlet.doGet(fixture.request, fixture.response);
            }
            verify(fixture.response).sendError(403);
            verifyNoInteractions(fixture.service);
        }
        }

        @Test
        void duplicateSnapshotPairIsRejectedRatherThanChoosingArbitraryEvidence() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE))
            .thenReturn(PublicInteractionViewServlet.reviewSelectionBinding(fixture.service, "customer-a"));
        when(fixture.request.getMethod()).thenReturn("GET");
        when(fixture.request.getParameterMap()).thenReturn(Map.of("selectionId", new String[]{"selection-1"},
            "chatId", new String[]{"chat-a"}, "widgetId", new String[]{"embed-a"}));
        try (var selections = org.mockito.Mockito.mockStatic(com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.class)) {
            selections.when(() -> com.sim.chatserver.web.dashboard.widgets.WidgetReviewStartServlet.fetchSelection(fixture.session, "selection-1"))
                .thenReturn(snapshotSelection(List.of(snapshot("embed-a", "chat-a"), snapshot("embed-a", "chat-a"))));
            fixture.servlet.doGet(fixture.request, fixture.response);
        }
        verify(fixture.response).sendError(403);
        verifyNoInteractions(fixture.service);
        }

        private static TermChatSnapshot snapshot(String widgetId, String chatId) {
        return new TermChatSnapshot("Session", widgetId, chatId, "Question", "Answer", null, "native-session");
        }

        private static com.sim.chatserver.web.dashboard.widgets.Selection snapshotSelection(List<TermChatSnapshot> snapshots) throws Exception {
        var constructor = java.util.Arrays.stream(com.sim.chatserver.web.dashboard.widgets.Selection.class.getDeclaredConstructors())
            .filter(value -> value.getParameterCount() == 7).findFirst().orElseThrow();
        constructor.setAccessible(true);
        return (com.sim.chatserver.web.dashboard.widgets.Selection) constructor.newInstance("Session display label", "Session display label", null,
            snapshots.stream().map(TermChatSnapshot::getChatId).distinct().toList(), snapshots, null, null);
        }

        private static com.sim.chatserver.web.dashboard.widgets.Selection widgetSelection() throws Exception {
        var constructor = java.util.Arrays.stream(com.sim.chatserver.web.dashboard.widgets.Selection.class.getDeclaredConstructors())
            .filter(value -> value.getParameterCount() == 7).findFirst().orElseThrow();
        constructor.setAccessible(true);
        return (com.sim.chatserver.web.dashboard.widgets.Selection) constructor.newInstance("embed-a", "Widget", null,
            List.of("chat-a"), null, null, null);
        }

    @Test
    void unboundViewIsClosedWithoutSessionOrDataAccess() throws Exception {
        var fixture = new Fixture(false);
        fixture.servlet.doGet(fixture.request, fixture.response);
        verify(fixture.response).sendError(404);
        verify(fixture.request, never()).getSession(anyBoolean());
        verifyNoInteractions(fixture.service, fixture.resolver);
    }

    @Test
    void boundViewRequiresAnExistingAdminSession() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.request.getSession(false)).thenReturn(null);
        fixture.servlet.doGet(fixture.request, fixture.response);
        verify(fixture.response).sendError(401);
        verifyNoInteractions(fixture.service, fixture.resolver);
        var other = new Fixture(true);
        when(other.session.getAttribute("role")).thenReturn("USER");
        other.servlet.doGet(other.request, other.response);
        verify(other.response).sendError(403);
        verifyNoInteractions(other.service, other.resolver);
    }

    @Test
    void unresolvedChatNeverReadsStorage() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.resolver.resolve(fixture.request)).thenReturn(null);
        fixture.servlet.doGet(fixture.request, fixture.response);
        verify(fixture.response).sendError(404);
        verifyNoInteractions(fixture.service);
    }

    @Test
    void trustedScopeRendersOnlyEscapedAnonymousContext() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenReturn(List.of(
                new PublicInteractionViewService.Observation(Instant.parse("2026-11-17T12:00:00Z"),
                        Map.of("page_path", "/<script>alert('fixture')</script>", "username", "must-not-render"))));
        fixture.servlet.doGet(fixture.request, fixture.response);
        verify(fixture.service).observations(ADMIN, "site-a", GRANT, "chat-a", 50);
        String html = fixture.body.toString();
        assertTrue(html.contains("Anonymous - Unverified correlation"));
        assertTrue(html.contains("&lt;script&gt;"));
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("must-not-render"));
        assertFalse(html.contains("customer-a"));
        verify(fixture.response).setHeader("Cache-Control", "no-store");
        verify(fixture.request, never()).getParameter("username");
        verify(fixture.request, never()).getParameter("siteId");
    }

    @Test
    void importedChatMetadataIsVisibleWithoutBrowserObservationsAndEscaped() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenReturn(List.of());
        when(fixture.service.importedMetadata(ADMIN, "site-a", GRANT, "chat-a")).thenReturn(Optional.of(
                new PublicInteractionViewService.ImportedMetadata(Instant.parse("2026-11-19T20:00:00Z"),
                        "https://site.test", "session-<script>fixture</script>", "parsed", "object", true, true, false)));
        fixture.servlet.doGet(fixture.request, fixture.response);
        String html = fixture.body.toString();
        assertTrue(html.contains("Imported chat metadata"));
        assertTrue(html.contains("2026-11-19 20:00:00"));
        assertTrue(html.contains("Upstream session ID (unverified)"));
        assertTrue(html.contains("session-&lt;script&gt;fixture&lt;/script&gt;"));
        assertTrue(html.contains("No retained observations."));
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("customer-a"));
        verify(fixture.service).importedMetadata(ADMIN, "site-a", GRANT, "chat-a");
        verify(fixture.request, never()).getParameter("upstreamKey");
        verify(fixture.response).setHeader("Cache-Control", "no-store");
    }

    @Test
    void importedMetadataDenialCannotRenderAPartialView() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenReturn(List.of());
        when(fixture.service.importedMetadata(ADMIN, "site-a", GRANT, "chat-a")).thenThrow(new SecurityException());
        fixture.servlet.doGet(fixture.request, fixture.response);
        verify(fixture.response).sendError(403);
        assertTrue(fixture.body.toString().isEmpty());
    }

    @Test
    void emptyAndUnavailableViewsDoNotRevealStorageDetails() throws Exception {
        var empty = new Fixture(true);
        when(empty.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenReturn(List.of());
        empty.servlet.doGet(empty.request, empty.response);
        assertTrue(empty.body.toString().contains("No retained observations."));
        var unavailable = new Fixture(true);
        when(unavailable.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50))
                .thenThrow(new SQLException("private fixture connection details"));
        unavailable.servlet.doGet(unavailable.request, unavailable.response);
        verify(unavailable.response).sendError(503, "Interaction context unavailable");
        assertFalse(unavailable.body.toString().contains("private"));
    }

    @Test
    void responseIoFailuresDoNotEscapeOrOverwriteCommittedResponses() throws Exception {
        for (boolean committed : new boolean[]{false, true}) {
            var fixture = new Fixture(true);
            when(fixture.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenReturn(List.of());
            when(fixture.response.isCommitted()).thenReturn(committed);
            when(fixture.response.getWriter()).thenThrow(new IOException("private response details"));
            assertDoesNotThrow(() -> fixture.servlet.doGet(fixture.request, fixture.response));
            if (committed) verify(fixture.response, never()).setStatus(500);
            else verify(fixture.response).setStatus(500);
            assertTrue(fixture.body.toString().isEmpty());
        }
        var unbound = new Fixture(false);
        org.mockito.Mockito.doThrow(new IOException("private error-page details")).when(unbound.response).sendError(404);
        assertDoesNotThrow(() -> unbound.servlet.doGet(unbound.request, unbound.response));
        verify(unbound.response).setStatus(500);
    }

    @Test
    void registeredLabelUsesOnlyTrustedBindingAndIsEscaped() throws Exception {
        var fixture = new Fixture(true, GRANT.upstreamKey());
        when(fixture.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenReturn(List.of());
        when(fixture.service.registeredWidgetName(ADMIN, "site-a", GRANT, GRANT.upstreamKey()))
                .thenReturn(Optional.of("Portal <script>fixture</script>"));
        fixture.servlet.doGet(fixture.request, fixture.response);
        String html = fixture.body.toString();
        assertTrue(html.contains("Registered Widget Name (current)"));
        assertTrue(html.contains("Portal &lt;script&gt;fixture&lt;/script&gt;"));
        assertFalse(html.contains("<script>"));
        verify(fixture.service).registeredWidgetName(ADMIN, "site-a", GRANT, GRANT.upstreamKey());
        verify(fixture.request, never()).getParameter("widgetName");
        verify(fixture.request, never()).getParameter("registryUpstreamKey");
    }

    @Test
    void legacyBindingDoesNotReadOrChangeWidgetRegistry() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenReturn(List.of());
        fixture.servlet.doGet(fixture.request, fixture.response);
        verify(fixture.service, never()).registeredWidgetName(any(), any(), any(), any());
        assertFalse(fixture.body.toString().contains("Registered Widget Name (current)"));
    }

    @Test
    void invalidRegistryBindingIsRejectedBeforeUse() {
        var service = mock(PublicInteractionViewService.class);
        var resolver = mock(PublicInteractionViewServlet.Resolver.class);
        assertThrows(IllegalArgumentException.class,
                () -> new PublicInteractionViewServlet.Binding(service, resolver, false, "browser-supplied-host"));
        verifyNoInteractions(service, resolver);
    }

    @Test
    void deniedScopeIsForbiddenAndTraceDoesNotEchoRequestHeaders() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.service.observations(ADMIN, "site-a", GRANT, "chat-a", 50)).thenThrow(new SecurityException());
        fixture.servlet.doGet(fixture.request, fixture.response);
        verify(fixture.response).sendError(403);
        fixture.servlet.doTrace(fixture.request, fixture.response);
        verify(fixture.response).sendError(405);
        verify(fixture.request, never()).getHeaderNames();
    }

    private static final class Fixture {
        final PublicInteractionViewService service = mock(PublicInteractionViewService.class);
        final PublicInteractionViewServlet.Resolver resolver = mock(PublicInteractionViewServlet.Resolver.class);
        final HttpServletRequest request = mock(HttpServletRequest.class);
        final HttpServletResponse response = mock(HttpServletResponse.class);
        final HttpSession session = mock(HttpSession.class);
        final ServletContext context = mock(ServletContext.class);
        final StringWriter body = new StringWriter();
        final PublicInteractionViewServlet servlet = new PublicInteractionViewServlet();

        Fixture(boolean installed) throws Exception { this(installed, null); }

        Fixture(boolean installed, String registryUpstreamKey) throws Exception {
            ServletConfig config = mock(ServletConfig.class);
            when(config.getServletContext()).thenReturn(context);
            if (installed) when(context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE))
                    .thenReturn(new PublicInteractionViewServlet.Binding(service, resolver, false, registryUpstreamKey));
            servlet.init(config);
            when(request.getSession(false)).thenReturn(session);
            when(request.getServletContext()).thenReturn(context);
            when(session.getAttribute("user")).thenReturn("operator");
            when(session.getAttribute("role")).thenReturn("ADMIN");
            when(request.getContextPath()).thenReturn("/sim");
            when(response.getWriter()).thenReturn(new PrintWriter(body));
            when(resolver.resolve(request)).thenReturn(CHAT);
        }
    }
}