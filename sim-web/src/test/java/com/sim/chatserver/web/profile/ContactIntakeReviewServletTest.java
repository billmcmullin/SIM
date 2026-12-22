package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.io.PrintWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

class ContactIntakeReviewServletTest {
    private static final Instant NOW = Instant.parse("2026-11-17T22:00:00Z");
    private static final ScopedIdentity.Access ADMIN = new ScopedIdentity.Access("operator", "customer-a", ScopedIdentity.Role.ADMIN);
    private static final ContactIntakeService.Source SOURCE = new ContactIntakeService.Source("site-a", "https://intake.example.test",
            new ScopedIdentity.Grant("a".repeat(64), "embed-a", "customer-a"));

    @Test
    void unboundRouteNeverResolvesOrOpensSession() throws Exception {
        var fixture = new Fixture(false);
        fixture.get();
        verify(fixture.response).sendError(404);
        verify(fixture.request, never()).getSession(anyBoolean());
        verifyNoInteractions(fixture.resolver);
    }

    @Test
    void requiresAnExistingNamedAdminSession() throws Exception {
        var absent = new Fixture(true);
        when(absent.request.getSession(false)).thenReturn(null);
        absent.get();
        verify(absent.response).sendError(401);
        verifyNoInteractions(absent.resolver);
        var analyst = new Fixture(true);
        when(analyst.session.getAttribute("role")).thenReturn("ANALYST");
        analyst.get();
        verify(analyst.response).sendError(403);
        verifyNoInteractions(analyst.resolver);
        var invalid = new Fixture(true);
        when(invalid.session.getAttribute("user")).thenReturn(42);
        invalid.get();
        verify(invalid.response).sendError(401);
        verifyNoInteractions(invalid.resolver);
    }

    @Test
    void queryOrBodyCannotSelectOrSupplyADraft() throws Exception {
        var query = new Fixture(true);
        when(query.request.getQueryString()).thenReturn("customer=other&work_email=private");
        query.get();
        verify(query.response).sendError(400);
        verifyNoInteractions(query.resolver);
        var body = new Fixture(true);
        when(body.request.getContentLengthLong()).thenReturn(20L);
        body.get();
        verify(body.response).sendError(400);
        verify(body.request, never()).getReader();
        verifyNoInteractions(body.resolver);
        var chunked = new Fixture(true);
        when(chunked.request.getHeader("Transfer-Encoding")).thenReturn("chunked");
        chunked.get();
        verify(chunked.response).sendError(400);
        verifyNoInteractions(chunked.resolver);
    }

    @Test
    void missingServerDraftIsNotFound() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.resolver.resolve("operator")).thenReturn(null);
        fixture.get();
        verify(fixture.response).sendError(404);
        assertTrue(fixture.body.toString().isEmpty());
    }

    @Test
    void trustedDraftUsesActualCurrentPolicyAndEscapedRenderer() throws Exception {
        var fixture = new Fixture(true);
        fixture.get();
        verify(fixture.resolver).resolve("operator");
        String html = fixture.body.toString();
        assertTrue(html.contains("Draft - not saved"));
        assertTrue(html.contains("Sandbox &lt;review&gt;"));
        assertFalse(html.contains("private-company"));
        assertFalse(html.contains("customer-a"));
        assertFalse(html.contains("<script"));
        verify(fixture.response).setHeader("Cache-Control", "no-store");
        verify(fixture.response).setHeader("Referrer-Policy", "no-referrer");
        verify(fixture.response).setCharacterEncoding("UTF-8");
        verify(fixture.request, never()).getParameter("draft");
        verify(fixture.request, never()).getParameter("customer");
    }

    @Test
    void resolverCannotBypassCustomerOrRoleAuthorization() throws Exception {
        for (var reviewer : Set.of(new ScopedIdentity.Access("operator", "other", ScopedIdentity.Role.ADMIN),
                new ScopedIdentity.Access("operator", "customer-a", ScopedIdentity.Role.ANALYST),
                new ScopedIdentity.Access("different-operator", "customer-a", ScopedIdentity.Role.ADMIN))) {
            var fixture = new Fixture(true);
            when(fixture.resolver.resolve("operator")).thenReturn(new ContactIntakeReviewServlet.AuthorizedDraft(reviewer, fixture.draft));
            fixture.get();
            verify(fixture.response).sendError(403);
            assertTrue(fixture.body.toString().isEmpty());
        }
    }

    @Test
    void resolverFailuresHaveNoPrivateErrorDetails() throws Exception {
        var fixture = new Fixture(true);
        when(fixture.resolver.resolve("operator")).thenThrow(new SQLException("private database details"));
        fixture.get();
        verify(fixture.response).sendError(503, "Contact review unavailable");
        assertTrue(fixture.body.toString().isEmpty());
    }

    @Test
    void nonGetMethodsNeverResolveOrEchoRequestHeaders() throws Exception {
        for (String method : Set.of("HEAD", "POST", "PUT", "DELETE", "OPTIONS", "TRACE")) {
            var fixture = new Fixture(true);
            when(fixture.request.getMethod()).thenReturn(method);
            fixture.get();
            verify(fixture.response).sendError(405);
            verify(fixture.response).setHeader("Allow", "GET");
            verify(fixture.request, never()).getHeaderNames();
            verifyNoInteractions(fixture.resolver);
        }
    }

    @Test
    void responseIoFailuresStaySanitizedAndRespectCommittedResponses() throws Exception {
        for (boolean committed : new boolean[]{false, true}) {
            var fixture = new Fixture(true);
            when(fixture.response.isCommitted()).thenReturn(committed);
            when(fixture.response.getWriter()).thenThrow(new IOException("private review details"));
            assertDoesNotThrow(fixture::get);
            if (committed) verify(fixture.response, never()).setStatus(500);
            else verify(fixture.response).setStatus(500);
            assertTrue(fixture.body.toString().isEmpty());
        }
        var unbound = new Fixture(false);
        org.mockito.Mockito.doThrow(new IOException("private error-page details")).when(unbound.response).sendError(404);
        assertDoesNotThrow(unbound::get);
        verify(unbound.response).setStatus(500);
    }

    @Test
    void loopbackHttpExercisesActualServletWithoutInstallingABindingInSim() throws Exception {
        var mode = new AtomicInteger();
        var failure = new AtomicReference<Throwable>();
        String mapping = ContactIntakeReviewServlet.class.getAnnotation(jakarta.servlet.annotation.WebServlet.class).urlPatterns()[0];
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(mapping, exchange -> {
            try {
                var fixture = new Fixture(mode.get() > 0);
                if (mode.get() == 1) when(fixture.request.getSession(false)).thenReturn(null);
                if (mode.get() == 2) when(fixture.session.getAttribute("role")).thenReturn("ANALYST");
                when(fixture.request.getMethod()).thenReturn(exchange.getRequestMethod());
                when(fixture.request.getQueryString()).thenReturn(exchange.getRequestURI().getRawQuery());
                when(fixture.request.getHeader(anyString())).thenAnswer(call -> exchange.getRequestHeaders().getFirst(call.getArgument(0)));
                var status = new AtomicInteger(200);
                doAnswer(call -> { status.set(call.getArgument(0)); return null; }).when(fixture.response).sendError(anyInt());
                doAnswer(call -> {
                    exchange.getResponseHeaders().set(call.getArgument(0), call.getArgument(1));
                    return null;
                }).when(fixture.response).setHeader(anyString(), anyString());
                doAnswer(call -> {
                    exchange.getResponseHeaders().set("Content-Type", call.getArgument(0));
                    return null;
                }).when(fixture.response).setContentType(anyString());
                fixture.servlet.service((jakarta.servlet.ServletRequest) fixture.request,
                        (jakarta.servlet.ServletResponse) fixture.response);
                byte[] output = fixture.body.toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status.get(), output.length == 0 ? -1 : output.length);
                if (output.length > 0) exchange.getResponseBody().write(output);
            } catch (Exception error) {
                failure.set(error);
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + mapping);
            for (int state = 0; state < 4; state++) {
                mode.set(state);
                var result = client.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(new int[]{404, 401, 403, 200}[state], result.statusCode());
                assertEquals("no-store", result.headers().firstValue("Cache-Control").orElseThrow());
                assertEquals("no-referrer", result.headers().firstValue("Referrer-Policy").orElseThrow());
                assertTrue(result.headers().firstValue("Content-Security-Policy").orElseThrow().contains("form-action 'none'"));
                if (state == 3) {
                    assertTrue(result.body().contains("Sandbox &lt;review&gt;"));
                    assertFalse(result.body().contains("private-company"));
                } else assertTrue(result.body().isEmpty());
            }
            var query = client.send(HttpRequest.newBuilder(URI.create(endpoint + "?customer=other"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, query.statusCode());
            var post = client.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString("untrusted-draft")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, post.statusCode());
            assertEquals("GET", post.headers().firstValue("Allow").orElseThrow());
            assertNull(failure.get());
        } finally {
            server.stop(0);
        }
    }

    private static final class Fixture {
        final ContactIntakeReviewServlet servlet = new ContactIntakeReviewServlet();
        final ContactIntakeReviewServlet.Resolver resolver = mock(ContactIntakeReviewServlet.Resolver.class);
        final HttpServletRequest request = mock(HttpServletRequest.class);
        final HttpServletResponse response = mock(HttpServletResponse.class);
        final HttpSession session = mock(HttpSession.class);
        final StringWriter body = new StringWriter();
        final ContactIntakeService.Draft draft = new ContactIntakeService.Draft(SOURCE, UUID.randomUUID(),
                Map.of("name", "Sandbox <review>", "work_email", "visitor@example.test", "company", "private-company"),
                Set.of(ContactIntakeService.Purpose.ASSISTANCE), true, NOW);

        Fixture(boolean installed) throws Exception {
            var service = new ContactIntakeService(new ContactIntakeService.Policy(true, Set.of(SOURCE),
                    Set.of(ContactIntakeService.Field.NAME, ContactIntakeService.Field.WORK_EMAIL),
                    Set.of(ContactIntakeService.Purpose.ASSISTANCE), Duration.ofMinutes(2)), null,
                    Clock.fixed(NOW, ZoneOffset.UTC));
            ServletContext context = mock(ServletContext.class);
            ServletConfig config = mock(ServletConfig.class);
            when(config.getServletContext()).thenReturn(context);
            if (installed) when(context.getAttribute(ContactIntakeReviewServlet.BINDING_ATTRIBUTE))
                    .thenReturn(new ContactIntakeReviewServlet.Binding(service, resolver));
            servlet.init(config);
            when(request.getMethod()).thenReturn("GET");
            when(request.getSession(false)).thenReturn(session);
            when(session.getAttribute("user")).thenReturn("operator");
            when(session.getAttribute("role")).thenReturn("ADMIN");
            when(request.getContextPath()).thenReturn("/sim");
            when(response.getWriter()).thenReturn(new PrintWriter(body));
            when(resolver.resolve("operator")).thenReturn(new ContactIntakeReviewServlet.AuthorizedDraft(ADMIN, draft));
        }

        void get() throws Exception { servlet.service(request, response); }
    }
}