package com.sim.chatserver.web.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.sim.chatserver.service.identity.PublicInteractionService;
import com.sun.net.httpserver.HttpServer;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ReadListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

class PublicInteractionServletTest {
    private static final String ORIGIN = "https://public.example.test";

    @Test
    void unboundAndDisabledEndpointsDoNotReadBodiesOrCreateSessions() throws Exception {
        for (boolean installed : new boolean[]{false, true}) {
            var fixture = new Fixture();
            if (!installed) when(fixture.context.getAttribute(PublicInteractionServlet.SERVICE_ATTRIBUTE)).thenReturn(null);
            else when(fixture.service.enabledFor("synthetic")).thenReturn(false);
            var request = request(body());
            fixture.servlet.doPost(request, fixture.response);
            verify(fixture.response).setStatus(404);
            verify(request, never()).getInputStream();
            verify(request, never()).getSession();
            verify(request, never()).getSession(anyBoolean());
        }
    }

    @Test
    void acceptedJsonIsAnonymousAndUsesOnlyServerPeerPresence() throws Exception {
        var fixture = new Fixture();
        var request = request(body());
        when(request.getRemoteAddr()).thenReturn("192.0.2.15");
        when(request.getHeader("X-Forwarded-For")).thenReturn("forged-client");
        fixture.servlet.doPost(request, fixture.response);
        verify(fixture.response).setStatus(202);
        verify(fixture.response).setHeader("Access-Control-Allow-Origin", ORIGIN);
        verify(fixture.response, never()).setHeader("Access-Control-Allow-Credentials", "true");
        ArgumentCaptor<PublicInteractionService.Request> event = ArgumentCaptor.forClass(PublicInteractionService.Request.class);
        verify(fixture.submission).accept(event.capture(), org.mockito.ArgumentMatchers.eq(true));
        assertEquals("/docs", event.getValue().context().get("page_path"));
        assertTrue(fixture.body.toString().contains("anonymous"));
        assertFalse(fixture.body.toString().contains("192.0.2.15"));
        assertFalse(fixture.body.toString().contains("synthetic-receipt"));
        verify(request, never()).getHeader("X-Forwarded-For");
        verify(request, never()).getHeader("X-Real-IP");
        verify(request, never()).getSession(anyBoolean());
    }

    @Test
    void changedOriginAndAmbientCredentialsAreRejectedBeforeParsing() throws Exception {
        for (String header : new String[]{"Origin", "Cookie", "Authorization"}) {
            var fixture = new Fixture();
            var request = request(body());
            when(request.getHeader(header)).thenReturn("untrusted-value");
            fixture.servlet.doPost(request, fixture.response);
            verify(fixture.response).setStatus(403);
            verify(request, never()).getInputStream();
            verify(fixture.submission, never()).accept(any(), anyBoolean());
        }
    }

    @Test
    void malformedDuplicateAndIdentityClaimPayloadsAreRejected() throws Exception {
        for (String body : new String[]{"{broken", "[]", body() + " {}",
                body().replace("\"context\":", "\"username\":\"forged\",\"context\":"),
                body().replace("\"context\":", "\"event_id\":\"duplicate\",\"context\":"),
                body().replace("\"/docs\"", "{\"nested\":{\"too\":\"deep\"}}"),
                body().replace("\"/docs\"", "5")}) {
            var fixture = new Fixture();
            fixture.servlet.doPost(request(body), fixture.response);
            verify(fixture.response).setStatus(400);
            verify(fixture.submission, never()).accept(any(), anyBoolean());
            assertFalse(fixture.body.toString().contains("synthetic-receipt"));
        }
    }

    @Test
    void declaredAndStreamingBodyLimitsAreEnforced() throws Exception {
        var declared = new Fixture();
        var request = request(body());
        when(request.getContentLengthLong()).thenReturn(4097L);
        declared.servlet.doPost(request, declared.response);
        verify(declared.response).setStatus(413);
        verify(request, never()).getInputStream();
        var streamed = new Fixture();
        var chunked = request("x".repeat(4097));
        when(chunked.getContentLengthLong()).thenReturn(-1L);
        streamed.servlet.doPost(chunked, streamed.response);
        verify(streamed.response).setStatus(413);
        verify(streamed.submission, never()).accept(any(), anyBoolean());
    }

    @Test
    void onlyUtf8JsonIsAccepted() throws Exception {
        for (boolean wrongEncoding : new boolean[]{false, true}) {
            var fixture = new Fixture();
            var request = request(body());
            if (wrongEncoding) when(request.getCharacterEncoding()).thenReturn("UTF-16");
            else when(request.getContentType()).thenReturn("text/plain");
            fixture.servlet.doPost(request, fixture.response);
            verify(fixture.response).setStatus(415);
            verify(request, never()).getInputStream();
        }
    }

    @Test
    void nonUtf8BytesCannotBypassTheDeclaredUtf8Contract() throws Exception {
        var fixture = new Fixture();
        fixture.servlet.doPost(request(body().getBytes(StandardCharsets.UTF_16LE)), fixture.response);
        verify(fixture.response).setStatus(400);
        verify(fixture.submission, never()).accept(any(), anyBoolean());
    }

    @Test
    void deduplicationConsentAndBackpressureUseExplicitStatuses() throws Exception {
        var duplicate = new Fixture();
        when(duplicate.submission.accept(any(), anyBoolean())).thenReturn(new PublicInteractionService.Result(true,
                Instant.parse("2026-11-16T12:00:00Z")));
        duplicate.servlet.doPost(request(body()), duplicate.response);
        verify(duplicate.response).setStatus(200);
        assertTrue(duplicate.body.toString().contains("duplicate"));
        for (var reason : new PublicInteractionService.Reason[]{PublicInteractionService.Reason.CONSENT,
                PublicInteractionService.Reason.RATE_LIMIT, PublicInteractionService.Reason.CONFLICT,
                PublicInteractionService.Reason.CAPACITY}) {
            var fixture = new Fixture();
            when(fixture.submission.accept(any(), anyBoolean())).thenThrow(new PublicInteractionService.Rejected(reason));
            fixture.servlet.doPost(request(body()), fixture.response);
            verify(fixture.response).setStatus(reason == PublicInteractionService.Reason.CONSENT ? 403
                    : reason == PublicInteractionService.Reason.CONFLICT ? 409 : 429);
        }
    }

    @Test
    void storageFailuresReturnValueFreeUnavailableResponses() throws Exception {
        var fixture = new Fixture();
        when(fixture.submission.accept(any(), anyBoolean())).thenThrow(new SQLException("private-secret"));
        fixture.servlet.doPost(request(body()), fixture.response);
        verify(fixture.response).setStatus(503);
        assertFalse(fixture.body.toString().contains("private-secret"));
    }

    @Test
    void preflightAllowsOnlyApprovedOriginMethodAndContentTypeHeader() throws Exception {
        var fixture = new Fixture();
        var request = request("");
        when(request.getHeader("Access-Control-Request-Method")).thenReturn("POST");
        when(request.getHeader("Access-Control-Request-Headers")).thenReturn("content-type");
        fixture.servlet.doOptions(request, fixture.response);
        verify(fixture.response).setStatus(204);
        verify(fixture.response).setHeader("Access-Control-Allow-Origin", ORIGIN);
        verify(fixture.service, never()).begin(any(), any());
        var denied = new Fixture();
        when(request.getHeader("Access-Control-Request-Headers")).thenReturn("authorization");
        denied.servlet.doOptions(request, denied.response);
        verify(denied.response).setStatus(403);
    }

    @Test
    void invalidPrivateInputIsNeverIncludedInErrorOutput() throws Exception {
        var fixture = new Fixture();
        fixture.servlet.doPost(request("{\"private\":\"SENSITIVE_FIXTURE_ONLY\"}"), fixture.response);
        verify(fixture.response).setStatus(400);
        assertFalse(fixture.body.toString().contains("SENSITIVE_FIXTURE_ONLY"));
        assertFalse(fixture.body.toString().contains("private"));
    }

    @Test
    void annotatedHandlerWorksOverLoopbackHttpWithoutDeployingTheApplication() throws Exception {
        var fixture = new Fixture();
        var failures = new AtomicReference<Throwable>();
        String mapping = PublicInteractionServlet.class.getAnnotation(jakarta.servlet.annotation.WebServlet.class)
                .urlPatterns()[0];
        String prefix = mapping.substring(0, mapping.length() - 2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(prefix, exchange -> {
            try {
                fixture.body.getBuffer().setLength(0);
                byte[] bytes = exchange.getRequestBody().readNBytes(65537);
                var request = request(new String(bytes, StandardCharsets.UTF_8));
                when(request.getMethod()).thenReturn(exchange.getRequestMethod());
                when(request.getPathInfo()).thenReturn(exchange.getRequestURI().getPath().substring(prefix.length()));
                when(request.getQueryString()).thenReturn(exchange.getRequestURI().getRawQuery());
                when(request.getHeader(org.mockito.ArgumentMatchers.anyString()))
                        .thenAnswer(call -> exchange.getRequestHeaders().getFirst(call.getArgument(0)));
                when(request.getContentType()).thenReturn(exchange.getRequestHeaders().getFirst("Content-Type"));
                when(request.getRemoteAddr()).thenReturn("127.0.0.1");
                var status = new AtomicInteger(200);
                org.mockito.Mockito.doAnswer(call -> { status.set(call.getArgument(0)); return null; })
                        .when(fixture.response).setStatus(org.mockito.ArgumentMatchers.anyInt());
                org.mockito.Mockito.doAnswer(call -> {
                    exchange.getResponseHeaders().set(call.getArgument(0), call.getArgument(1));
                    return null;
                }).when(fixture.response).setHeader(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
                fixture.servlet.service((jakarta.servlet.ServletRequest) request, (jakarta.servlet.ServletResponse) fixture.response);
                byte[] output = fixture.body.toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status.get(), output.length == 0 ? -1 : output.length);
                if (output.length > 0) exchange.getResponseBody().write(output);
            } catch (Exception error) {
                failures.set(error);
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + prefix + "/synthetic");
            var accepted = client.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .header("Origin", ORIGIN).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body())).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, accepted.statusCode());
            assertTrue(accepted.body().contains("anonymous"));
            assertEquals(ORIGIN, accepted.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            assertFalse(accepted.headers().firstValue("Access-Control-Allow-Credentials").isPresent());
            var preflight = client.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .header("Origin", ORIGIN).header("Access-Control-Request-Method", "POST")
                    .header("Access-Control-Request-Headers", "content-type")
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(204, preflight.statusCode());
            var denied = client.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .header("Origin", "https://other.example.test").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body())).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, denied.statusCode());
            when(fixture.context.getAttribute(PublicInteractionServlet.SERVICE_ATTRIBUTE)).thenReturn(null);
            var disabled = client.send(HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                    .header("Origin", ORIGIN).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body())).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, disabled.statusCode());
            assertNull(failures.get());
        } finally {
            server.stop(0);
        }
    }

    private String body() {
        return "{\"event_id\":\"" + UUID.randomUUID() + "\",\"visitor_id\":\"" + UUID.randomUUID()
                + "\",\"session_id\":\"" + UUID.randomUUID()
                + "\",\"consent_receipt\":\"synthetic-receipt\",\"context\":{\"page_path\":\"/docs\"}}";
    }

    private HttpServletRequest request(String body) throws IOException {
        return request(body.getBytes(StandardCharsets.UTF_8));
    }

    private HttpServletRequest request(byte[] bytes) throws IOException {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getPathInfo()).thenReturn("/synthetic");
        when(request.getHeader("Origin")).thenReturn(ORIGIN);
        when(request.getContentType()).thenReturn("application/json");
        when(request.getCharacterEncoding()).thenReturn("UTF-8");
        when(request.getContentLengthLong()).thenReturn((long) bytes.length);
        var input = new ByteArrayInputStream(bytes);
        when(request.getInputStream()).thenReturn(new ServletInputStream() {
            @Override public int read() { return input.read(); }
            @Override public boolean isFinished() { return input.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener listener) { }
        });
        return request;
    }

    private static final class Fixture {
        final PublicInteractionServlet servlet = new PublicInteractionServlet();
        final ServletContext context = mock(ServletContext.class);
        final PublicInteractionService service = mock(PublicInteractionService.class);
        final PublicInteractionService.Submission submission = mock(PublicInteractionService.Submission.class);
        final HttpServletResponse response = mock(HttpServletResponse.class);
        final StringWriter body = new StringWriter();

        Fixture() throws Exception {
            ServletConfig config = mock(ServletConfig.class);
            when(config.getServletContext()).thenReturn(context);
            servlet.init(config);
            when(context.getAttribute(PublicInteractionServlet.SERVICE_ATTRIBUTE)).thenReturn(service);
            when(service.enabledFor("synthetic")).thenReturn(true);
            when(service.approvedOrigin("synthetic", ORIGIN)).thenReturn(ORIGIN);
            when(service.begin("synthetic", ORIGIN)).thenReturn(submission);
            when(submission.maximumBodyBytes()).thenReturn(4096);
            when(submission.accept(any(), anyBoolean())).thenReturn(new PublicInteractionService.Result(false,
                    Instant.parse("2026-11-16T12:00:00Z")));
            when(response.getWriter()).thenReturn(new PrintWriter(body));
        }
    }
}