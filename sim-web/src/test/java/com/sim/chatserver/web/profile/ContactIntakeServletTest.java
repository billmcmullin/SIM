package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.io.ByteArrayInputStream;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;

class ContactIntakeServletTest {
    private static final Instant NOW = Instant.parse("2026-11-17T23:00:00Z");
    private static final String CSRF = "c".repeat(43);
    private static final ContactIntakeService.Source SOURCE = new ContactIntakeService.Source("synthetic-site", "https://intake.example.test",
            new ScopedIdentity.Grant("a".repeat(64), "synthetic-embed", "synthetic-customer"));
    private static final ScopedIdentity.Access BACKEND = new ScopedIdentity.Access("fixture-backend", "synthetic-customer", ScopedIdentity.Role.INTEGRATION);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void absentOrDisabledBindingDoesNotReadBodyOrOpenSession() throws Exception {
        var fixture = new Fixture(20, 8);
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(null);
        var call = fixture.call("/receipt", candidate(UUID.randomUUID()));
        assertEquals(404, call.status.get());
        verify(call.request, never()).getSession(anyBoolean());
        verify(call.request, never()).getInputStream();
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.Binding(
                false, fixture.intake, fixture.registry, fixture.sink, fixture.limits, fixture.clock));
        assertEquals(404, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
    }

    @Test
    void existingSimLoginIsNotAnIntakeAuthorization() throws Exception {
        var fixture = new Fixture(20, 8);
        when(fixture.session.getAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE)).thenReturn(null);
        when(fixture.session.getAttribute("user")).thenReturn("operator");
        when(fixture.session.getAttribute("role")).thenReturn("ADMIN");
        var call = fixture.call("/receipt", candidate(UUID.randomUUID()));
        assertEquals(401, call.status.get());
        verify(call.request, never()).getInputStream();
    }

    @Test
    void csrfOriginVersionAndFetchMetadataAreCheckedBeforeBody() throws Exception {
        for (var header : Map.of("Origin", "https://other.example.test", ContactIntakeServlet.CSRF_HEADER, "d".repeat(43),
                ContactIntakeServlet.CONSENT_VERSION_HEADER, "unapproved", "Sec-Fetch-Site", "cross-site", "Authorization", "not-accepted").entrySet()) {
            var fixture = new Fixture(20, 8);
            fixture.headers.put(header.getKey(), header.getValue());
            var call = fixture.call("/receipt", candidate(UUID.randomUUID()));
            assertEquals(403, call.status.get());
            verify(call.request, never()).getInputStream();
        }
    }

    @Test
    void duplicateSecurityHeadersAndQueryParametersAreDenied() throws Exception {
        var fixture = new Fixture(20, 8);
        var duplicate = fixture.prepare("/receipt", candidate(UUID.randomUUID()));
        when(duplicate.request.getHeaders("Origin")).thenReturn(Collections.enumeration(java.util.List.of(SOURCE.origin(), SOURCE.origin())));
        fixture.dispatch(duplicate);
        assertEquals(403, duplicate.status.get());
        var query = fixture.prepare("/receipt", candidate(UUID.randomUUID()));
        when(query.request.getQueryString()).thenReturn("customer=other"); fixture.dispatch(query);
        assertEquals(400, query.status.get());
        verify(query.request, never()).getInputStream();
    }

    @Test
    void onlyKnownPostRoutesAreAcceptedWithoutCorsOrTraceEcho() throws Exception {
        var fixture = new Fixture(20, 8);
        assertEquals(404, fixture.call("/other", candidate(UUID.randomUUID())).status.get());
        for (String method : Set.of("GET", "HEAD", "PUT", "OPTIONS", "TRACE", "DELETE")) {
            var call = fixture.prepare("/receipt", candidate(UUID.randomUUID()));
            when(call.request.getMethod()).thenReturn(method); fixture.dispatch(call);
            assertEquals(405, call.status.get());
            assertEquals("POST", call.headers.get("Allow"));
            assertFalse(call.headers.containsKey("Access-Control-Allow-Origin"));
            verify(call.request, never()).getHeaderNames();
            verify(call.request, never()).getInputStream();
        }
    }

    @Test
    void receiptAndSubmitUseActualRegistryAndServerOwnedDraftSink() throws Exception {
        var fixture = new Fixture(20, 8);
        Map<String, Object> body = candidate(UUID.randomUUID());
        var receipt = fixture.call("/receipt", body);
        assertEquals(201, receipt.status.get());
        String token = JSON.readTree(receipt.body.toString()).get("receipt").asText();
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
        body.put("consent_receipt", token);
        var submitted = fixture.call("/submit", body);
        assertEquals(202, submitted.status.get());
        assertEquals("prepared", JSON.readTree(submitted.body.toString()).get("status").asText());
        assertEquals(1, fixture.retained.get());
        assertEquals(ScopedIdentity.Level.SELF_REPORTED, fixture.draft.get().level());
        assertEquals(SOURCE, fixture.draft.get().source());
        assertEquals(403, fixture.call("/submit", body).status.get());
        assertEquals(1, fixture.retained.get());
        assertFalse(submitted.body.toString().contains("visitor@example.test"));
        assertEquals("no-store", submitted.headers.get("Cache-Control"));
        assertEquals("nosniff", submitted.headers.get("X-Content-Type-Options"));
    }

    @Test
    void receiptCannotMoveToAnotherSessionOrConsentVersion() throws Exception {
        var fixture = new Fixture(20, 8);
        Map<String, Object> body = candidate(UUID.randomUUID());
        body.put("consent_receipt", JSON.readTree(fixture.call("/receipt", body).body.toString()).get("receipt").asText());
        var original = fixture.authorization;
        fixture.authorization = authorization("v2");
        fixture.headers.put(ContactIntakeServlet.CONSENT_VERSION_HEADER, "v2");
        assertEquals(403, fixture.call("/submit", body).status.get());
        fixture.authorization = original; fixture.headers.put(ContactIntakeServlet.CONSENT_VERSION_HEADER, "v1");
        assertEquals(202, fixture.call("/submit", body).status.get());
    }

    @Test
    void rotatedOrReusedSessionIdCannotCarryAnOutstandingReceipt() throws Exception {
        var fixture = new Fixture(20, 8);
        var body = candidate(UUID.randomUUID());
        body.put("consent_receipt", JSON.readTree(fixture.call("/receipt", body).body.toString()).get("receipt").asText());
        when(fixture.session.getId()).thenReturn("different-container-session");
        assertEquals(403, fixture.call("/submit", body).status.get());
        assertEquals(0, fixture.retained.get());
    }

    @Test
    void changedClaimsCannotConsumeTheOriginalMatchingProof() throws Exception {
        var fixture = new Fixture(20, 8);
        Map<String, Object> body = candidate(UUID.randomUUID());
        body.put("consent_receipt", JSON.readTree(fixture.call("/receipt", body).body.toString()).get("receipt").asText());
        body.put("fields", Map.of("work_email", "changed@example.test"));
        assertEquals(403, fixture.call("/submit", body).status.get());
        body.put("fields", Map.of("work_email", "visitor@example.test"));
        assertEquals(202, fixture.call("/submit", body).status.get());
    }

    @Test
    void invalidPrivateInputCannotAffectLaterResponseSerialization() throws Exception {
        var fixture = new Fixture(20, 8);
        var invalid = fixture.callBytes("/receipt", "{\"private\":\"SENSITIVE_FIXTURE_ONLY\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(400, invalid.status.get());
        assertFalse(invalid.body.toString().contains("SENSITIVE_FIXTURE_ONLY"));
        var body = candidate(UUID.randomUUID());
        var receipt = fixture.call("/receipt", body);
        assertEquals(201, receipt.status.get());
        assertFalse(receipt.body.toString().contains("SENSITIVE_FIXTURE_ONLY"));
        body.put("consent_receipt", JSON.readTree(receipt.body.toString()).get("receipt").asText());
        var prepared = fixture.call("/submit", body);
        assertEquals(202, prepared.status.get());
        assertFalse(prepared.body.toString().contains("SENSITIVE_FIXTURE_ONLY"));
        assertFalse(prepared.body.toString().contains("visitor@example.test"));
    }

    @Test
    void strictJsonRejectsDuplicatesTypesIdentityClaimsAndTrailingTokens() throws Exception {
        var fixture = new Fixture(50, 8);
        String valid = JSON.writeValueAsString(candidate(UUID.randomUUID()));
        for (String body : java.util.List.of(valid + " {}", valid.replace("\"assistance_opt_in\":true", "\"assistance_opt_in\":\"true\""),
                valid.replace("\"fields\":{", "\"fields\":{\"username\":\"forged\","),
                valid.replace("\"fields\":{", "\"fields\":{\"work_email\":\"duplicate@example.test\","),
                valid.substring(0, valid.length() - 1) + ",\"customer_id\":\"forged\"}", "[]")) {
            assertEquals(400, fixture.callBytes("/receipt", body.getBytes(StandardCharsets.UTF_8)).status.get());
        }
        assertEquals(0, fixture.retained.get());
    }

    @Test
    void malformedUtf8Utf16AndNoncanonicalIdsAreRejected() throws Exception {
        var fixture = new Fixture(20, 8);
        assertEquals(400, fixture.callBytes("/receipt", new byte[]{(byte) 0xc3, 0x28}).status.get());
        assertEquals(400, fixture.callBytes("/receipt", JSON.writeValueAsString(candidate(UUID.randomUUID())).getBytes(StandardCharsets.UTF_16LE)).status.get());
        var body = candidate(UUID.randomUUID()); body.put("submission_id", "1-1-1-1-1");
        assertEquals(400, fixture.call("/receipt", body).status.get());
    }

    @Test
    void mediaEncodingAndPayloadLimitsAreEnforcedBeforeParsing() throws Exception {
        var fixture = new Fixture(20, 8);
        var media = fixture.prepare("/receipt", candidate(UUID.randomUUID())); when(media.request.getContentType()).thenReturn("text/plain");
        fixture.dispatch(media); assertEquals(415, media.status.get()); verify(media.request, never()).getInputStream();
        var encoding = fixture.prepare("/receipt", candidate(UUID.randomUUID())); when(encoding.request.getCharacterEncoding()).thenReturn("UTF-16");
        fixture.dispatch(encoding); assertEquals(415, encoding.status.get());
        var compressed = fixture.prepare("/receipt", candidate(UUID.randomUUID()));
        when(compressed.request.getHeader("Content-Encoding")).thenReturn("gzip"); fixture.dispatch(compressed); assertEquals(415, compressed.status.get());
        var tooLarge = fixture.prepare("/receipt", candidate(UUID.randomUUID())); when(tooLarge.request.getContentLengthLong()).thenReturn(32769L);
        fixture.dispatch(tooLarge); assertEquals(413, tooLarge.status.get()); verify(tooLarge.request, never()).getInputStream();
        var unknownLength = fixture.prepareBytes("/receipt", new byte[32769]); when(unknownLength.request.getContentLengthLong()).thenReturn(-1L);
        fixture.dispatch(unknownLength); assertEquals(413, unknownLength.status.get());
    }

    @Test
    void malformedBodiesChargeAdmissionAndClockRollbackDoesNotResetIt() throws Exception {
        var fixture = new Fixture(1, 8);
        assertEquals(400, fixture.callBytes("/receipt", new byte[]{'{'}).status.get());
        assertEquals(429, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        fixture.clock.now = NOW.minusSeconds(1);
        assertEquals(403, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        fixture.clock.now = NOW.plusSeconds(60);
        assertEquals(201, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
    }

    @Test
    void pendingProofCapacityIsBoundedAndExpiryReleasesIt() throws Exception {
        var fixture = new Fixture(20, 1);
        assertEquals(201, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        assertEquals(429, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        fixture.clock.now = NOW.plusSeconds(60);
        assertEquals(201, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
    }

    @Test
    void invalidatedExpiredOrReplacedAuthorizationCannotIssueOrSubmit() throws Exception {
        var fixture = new Fixture(20, 8);
        fixture.authorization.invalidate();
        assertEquals(403, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        fixture.authorization = authorization("v1"); fixture.clock.now = NOW.plusSeconds(600);
        assertEquals(403, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        fixture.clock.now = NOW;
        fixture.authorization = authorization("v1");
        var call = fixture.prepare("/receipt", candidate(UUID.randomUUID()));
        when(fixture.session.getAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE)).thenReturn(fixture.authorization, authorization("v1"));
        fixture.dispatch(call); assertEquals(403, call.status.get());
    }

    @Test
    void sinkFailureIsSanitizedAndConsumedProofIsNotRetried() throws Exception {
        var fixture = new Fixture(20, 8);
        fixture.failSink = true;
        var body = candidate(UUID.randomUUID());
        body.put("consent_receipt", JSON.readTree(fixture.call("/receipt", body).body.toString()).get("receipt").asText());
        var failure = fixture.call("/submit", body);
        assertEquals(503, failure.status.get());
        assertFalse(failure.body.toString().contains("private"));
        assertEquals(403, fixture.call("/submit", body).status.get());
        assertEquals(1, fixture.retained.get());
    }

    @Test
    void responseFailureAfterPreparationDoesNotRetryOrLeakDetails() throws Exception {
        for (boolean committed : new boolean[]{false, true}) {
            var fixture = new Fixture(20, 8);
            var body = candidate(UUID.randomUUID());
            body.put("consent_receipt", JSON.readTree(fixture.call("/receipt", body).body.toString()).get("receipt").asText());
            var call = fixture.prepare("/submit", body);
            when(call.response.isCommitted()).thenReturn(committed);
            when(call.response.getWriter()).thenThrow(new IOException("private writer details"));
            assertDoesNotThrow(() -> fixture.dispatch(call));
            assertEquals(committed ? 202 : 503, call.status.get());
            assertTrue(call.body.toString().isEmpty());
            assertEquals(403, fixture.call("/submit", body).status.get());
            assertEquals(1, fixture.retained.get());
        }
    }

    @Test
    void invalidConfigurationCannotGrantSessionAuthority() {
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeServlet.Limits(32769, 1, Duration.ofMinutes(1), 1));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeServlet.Authorization(UUID.randomUUID(), BACKEND, SOURCE,
                "invalid", "v1", NOW, NOW.plusSeconds(60)));
        assertThrows(IllegalArgumentException.class, () -> new ContactIntakeServlet.Authorization(UUID.randomUUID(), BACKEND, SOURCE,
                CSRF, "v1", NOW, NOW.plusSeconds(3601)));
        assertFalse(authorization("v1").toString().contains(CSRF));
    }

    @Test
    void actualServletWorksOverLoopbackHttpWithoutLiveBindings() throws Exception {
        var fixture = new Fixture(20, 8);
        var failure = new AtomicReference<Throwable>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/contact/intake", exchange -> {
            try {
                var call = fixture.prepareBytes(exchange.getRequestURI().getPath().substring("/contact/intake".length()), exchange.getRequestBody().readNBytes(32769));
                when(call.request.getMethod()).thenReturn(exchange.getRequestMethod());
                when(call.request.getQueryString()).thenReturn(exchange.getRequestURI().getRawQuery());
                when(call.request.getHeaders(anyString())).thenAnswer(invocation -> Collections.enumeration(
                        exchange.getRequestHeaders().getOrDefault(invocation.getArgument(0), java.util.List.of())));
                when(call.request.getHeader(anyString())).thenAnswer(invocation -> exchange.getRequestHeaders().getFirst(invocation.getArgument(0)));
                fixture.dispatch(call);
                call.headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
                byte[] output = call.body.toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(call.status.get(), output.length);
                exchange.getResponseBody().write(output);
            } catch (Exception error) { failure.set(error); exchange.sendResponseHeaders(500, -1); }
            finally { exchange.close(); }
        });
        server.start();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/contact/intake";
            var body = candidate(UUID.randomUUID());
            var receipt = client.send(http(base + "/receipt", body), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, receipt.statusCode());
            body.put("consent_receipt", JSON.readTree(receipt.body()).get("receipt").asText());
            var submitted = client.send(http(base + "/submit", body), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, submitted.statusCode());
            assertEquals("no-store", submitted.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(403, client.send(http(base + "/submit", body), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(1, fixture.retained.get());
            assertEquals(null, failure.get());
        } finally { server.stop(0); }
    }

        @Test
        void durableBindingKeepsDisabledAndCsrfGuardsBeforeStorage() throws Exception {
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
            false, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1)));
        var disabled = fixture.call("/receipt", candidate(UUID.randomUUID()));
        assertEquals(404, disabled.status.get());
        verify(disabled.request, never()).getSession(anyBoolean());
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
            true, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1)));
        fixture.headers.put(ContactIntakeServlet.CSRF_HEADER, "d".repeat(43));
        var denied = fixture.call("/receipt", candidate(UUID.randomUUID()));
        assertEquals(403, denied.status.get());
        verify(denied.request, never()).getInputStream();
        verifyNoInteractions(store);
        }

        @Test
        void durableBindingDelegatesSubmissionToTheAtomicStoreOnlyOnce() throws Exception {
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
            true, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1)));
        var owner = fixture.authorization;
        String token = "r".repeat(43);
        when(store.issueReceipt(eq(BACKEND), eq(owner.ownerId()), eq(owner.receiptAuthorizationId()), eq("v1"),
            any(ContactIntakeService.ConsentChallenge.class), eq(Duration.ofMinutes(1)))).thenReturn(token);
        when(store.submitReceipt(eq(BACKEND), eq(SOURCE), eq(owner.ownerId()), eq(owner.receiptAuthorizationId()), eq("v1"),
            any(ContactIntakeService.Request.class))).thenReturn(true);
        var body = candidate(UUID.randomUUID());
        var issued = fixture.call("/receipt", body);
        assertEquals(201, issued.status.get());
        assertEquals(token, JSON.readTree(issued.body.toString()).get("receipt").asText());
        body.put("consent_receipt", token);
        var submitted = fixture.call("/submit", body);
        assertEquals(202, submitted.status.get());
        assertEquals("prepared", JSON.readTree(submitted.body.toString()).get("status").asText());
        assertEquals(403, fixture.call("/submit", body).status.get());
        verify(store, times(1)).submitReceipt(eq(BACKEND), eq(SOURCE), eq(owner.ownerId()), eq(owner.receiptAuthorizationId()), eq("v1"),
            any(ContactIntakeService.Request.class));
        assertEquals(0, fixture.retained.get());
        assertFalse(issued.body.toString().contains(owner.receiptAuthorizationId().toString()));
        assertFalse(submitted.body.toString().contains("visitor@example.test"));
        }

        @Test
        void durableStoreFailureDoesNotAutomaticallyRetryOrUseTheLegacySink() throws Exception {
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
            true, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1)));
        when(store.issueReceipt(any(), any(), any(), anyString(), any(), any())).thenReturn("r".repeat(43));
        when(store.submitReceipt(any(), any(), any(), any(), anyString(), any())).thenThrow(new SQLException("private receipt fixture"));
        var body = candidate(UUID.randomUUID());
        assertEquals(201, fixture.call("/receipt", body).status.get());
        body.put("consent_receipt", "r".repeat(43));
        var failed = fixture.call("/submit", body);
        assertEquals(503, failed.status.get());
        assertFalse(failed.body.toString().contains("private receipt fixture"));
        verify(store, times(1)).submitReceipt(any(), any(), any(), any(), anyString(), any());
        assertEquals(0, fixture.retained.get());
        }

        @Test
        void durableReceiptLifetimeIsCappedByTheAuthorizationEnvelope() throws Exception {
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        fixture.authorization = new ContactIntakeServlet.Authorization(UUID.randomUUID(), BACKEND, SOURCE, CSRF, "v1", NOW, NOW.plusSeconds(15));
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
            true, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1)));
        when(store.issueReceipt(any(), any(), any(), anyString(), any(), eq(Duration.ofSeconds(15)))).thenReturn("r".repeat(43));
        assertEquals(201, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        verify(store).issueReceipt(any(), any(), any(), anyString(), any(), eq(Duration.ofSeconds(15)));
        fixture.clock.now = NOW.plusSeconds(14).plusMillis(500);
        assertEquals(403, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        verify(store, times(1)).issueReceipt(any(), any(), any(), anyString(), any(), any());
        }

        @Test
        void receiptAuthorizationIdsAreEnvelopeSpecificAndDurableLimitsAreExplicit() throws Exception {
        var original = authorization("v1");
        var replacement = new ContactIntakeServlet.Authorization(original.ownerId(), BACKEND, SOURCE, CSRF, "v1", NOW, NOW.plusSeconds(600));
        assertNotEquals(original.receiptAuthorizationId(), replacement.receiptAuthorizationId());
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        for (Duration invalid : new Duration[] {Duration.ZERO, Duration.ofMillis(1), Duration.ofMinutes(3), Duration.ofHours(2)}) {
            assertThrows(IllegalArgumentException.class, () -> new ContactIntakeServlet.DurableBinding(
                true, fixture.intake, store, fixture.limits, fixture.clock, invalid));
        }
        }

    @Test
    void durableIssuanceCannotReleaseATokenAfterTheAuthorizationExpires() throws Exception {
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
                true, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1)));
        when(store.issueReceipt(any(), any(), any(), anyString(), any(), any())).thenAnswer(invocation -> {
            fixture.clock.now = NOW.plusSeconds(601);
            return "r".repeat(43);
        });
        var expired = fixture.call("/receipt", candidate(UUID.randomUUID()));
        assertEquals(403, expired.status.get());
        assertFalse(expired.body.toString().contains("r".repeat(43)));
        assertEquals(0, fixture.retained.get());
    }

    @Test
    void durableSubmissionRequiresAConfirmedStoreResult() throws Exception {
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
                true, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1)));
        when(store.issueReceipt(any(), any(), any(), anyString(), any(), any())).thenReturn("r".repeat(43));
        when(store.submitReceipt(any(), any(), any(), any(), anyString(), any())).thenReturn(false);
        var body = candidate(UUID.randomUUID());
        assertEquals(201, fixture.call("/receipt", body).status.get());
        body.put("consent_receipt", "r".repeat(43));
        assertEquals(503, fixture.call("/submit", body).status.get());
        verify(store, times(1)).submitReceipt(any(), any(), any(), any(), anyString(), any());
        assertEquals(0, fixture.retained.get());
    }

    @Test
    void serverSubmissionGuardRejectsNonFixtureValuesBeforeIssuanceOrStorage() throws Exception {
        var fixture = new Fixture(20, 8);
        var store = mock(ContactProfileJdbcStore.class);
        when(fixture.context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.DurableBinding(
                true, fixture.intake, store, fixture.limits, fixture.clock, Duration.ofMinutes(1),
                (request, authorization, submission) -> {
                    if (!submission.fields().equals(Map.of("work_email", "sandbox.visitor@example.test"))) throw new SecurityException();
                }));
        assertEquals(403, fixture.call("/receipt", candidate(UUID.randomUUID())).status.get());
        var changed = candidate(UUID.randomUUID()); changed.put("consent_receipt", "r".repeat(43));
        assertEquals(403, fixture.call("/submit", changed).status.get());
        verifyNoInteractions(store);
    }

        private static HttpRequest http(String url, Map<String, Object> body) throws Exception {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).header("Origin", SOURCE.origin())
                .header(ContactIntakeServlet.CSRF_HEADER, CSRF).header(ContactIntakeServlet.CONSENT_VERSION_HEADER, "v1")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
    }

    private static ContactIntakeServlet.Authorization authorization(String version) {
        return new ContactIntakeServlet.Authorization(UUID.randomUUID(), BACKEND, SOURCE, CSRF, version, NOW, NOW.plusSeconds(600));
    }

    private static Map<String, Object> candidate(UUID submission) {
        var body = new HashMap<String, Object>();
        body.put("submission_id", submission.toString()); body.put("fields", Map.of("work_email", "visitor@example.test"));
        body.put("assistance_opt_in", true); body.put("marketing_opt_in", false); body.put("follow_up_requested", true);
        return body;
    }

    private record Call(HttpServletRequest request, HttpServletResponse response, StringWriter body,
            AtomicInteger status, Map<String, String> headers) { }

    private static final class Fixture {
        final MutableClock clock = new MutableClock();
        final ContactIntakeServlet servlet = new ContactIntakeServlet();
        final ServletContext context = mock(ServletContext.class);
        final HttpSession session = mock(HttpSession.class);
        final Map<String, String> headers = new HashMap<>(Map.of("Origin", SOURCE.origin(), ContactIntakeServlet.CSRF_HEADER, CSRF,
                ContactIntakeServlet.CONSENT_VERSION_HEADER, "v1"));
        final AtomicInteger retained = new AtomicInteger();
        final AtomicReference<ContactIntakeService.Draft> draft = new AtomicReference<>();
        final ContactConsentReceiptRegistry registry;
        final ContactIntakeService intake;
        final ContactIntakeServlet.DraftSink sink;
        final ContactIntakeServlet.Limits limits;
        ContactIntakeServlet.Authorization authorization = authorization("v1");
        boolean failSink;

        Fixture(int requests, int pending) throws Exception {
            registry = new ContactConsentReceiptRegistry(new ContactConsentReceiptRegistry.Configuration(true, Set.of(SOURCE), 128, Duration.ofMinutes(1)), clock);
            intake = new ContactIntakeService(new ContactIntakeService.Policy(true, Set.of(SOURCE), Set.of(ContactIntakeService.Field.values()),
                    Set.of(ContactIntakeService.Purpose.values()), Duration.ofMinutes(2)), registry, clock);
            sink = (owner, prepared) -> { retained.incrementAndGet(); if (failSink) throw new SQLException("private fixture failure"); draft.set(prepared); };
            limits = new ContactIntakeServlet.Limits(32768, requests, Duration.ofMinutes(1), pending);
            when(context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE)).thenReturn(new ContactIntakeServlet.Binding(true, intake, registry, sink, limits, clock));
            when(session.getAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE)).thenAnswer(invocation -> authorization);
            when(session.getId()).thenReturn(UUID.randomUUID().toString());
            ServletConfig config = mock(ServletConfig.class); when(config.getServletContext()).thenReturn(context); servlet.init(config);
        }

        Call call(String path, Map<String, Object> body) throws Exception { var call = prepare(path, body); dispatch(call); return call; }
        Call callBytes(String path, byte[] body) throws Exception { var call = prepareBytes(path, body); dispatch(call); return call; }
        Call prepare(String path, Map<String, Object> body) throws Exception { return prepareBytes(path, JSON.writeValueAsBytes(body)); }
        void dispatch(Call call) throws Exception { servlet.service((jakarta.servlet.ServletRequest) call.request, (jakarta.servlet.ServletResponse) call.response); }

        Call prepareBytes(String path, byte[] bytes) throws Exception {
            HttpServletRequest request = mock(HttpServletRequest.class); HttpServletResponse response = mock(HttpServletResponse.class);
            StringWriter body = new StringWriter(); AtomicInteger status = new AtomicInteger(200); Map<String, String> outputHeaders = new HashMap<>();
            when(request.getMethod()).thenReturn("POST"); when(request.getPathInfo()).thenReturn(path); when(request.getSession(false)).thenReturn(session);
            when(request.getHeaders(anyString())).thenAnswer(invocation -> {
                String value = headers.get(invocation.getArgument(0));
                return Collections.enumeration(value == null ? java.util.List.of() : java.util.List.of(value));
            });
            when(request.getHeader(anyString())).thenAnswer(invocation -> headers.get(invocation.getArgument(0)));
            when(request.getContentType()).thenReturn("application/json"); when(request.getCharacterEncoding()).thenReturn("UTF-8");
            when(request.getContentLengthLong()).thenReturn((long) bytes.length);
            var input = new ByteArrayInputStream(bytes);
            when(request.getInputStream()).thenReturn(new ServletInputStream() {
                @Override public int read() { return input.read(); }
                @Override public boolean isFinished() { return input.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { }
            });
            when(response.getWriter()).thenReturn(new PrintWriter(body));
            doAnswer(invocation -> { status.set(invocation.getArgument(0)); return null; }).when(response).setStatus(anyInt());
            doAnswer(invocation -> { outputHeaders.put(invocation.getArgument(0), invocation.getArgument(1)); return null; }).when(response).setHeader(anyString(), anyString());
            return new Call(request, response, body, status, outputHeaders);
        }
    }

    private static final class MutableClock extends Clock {
        Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException(); return this; }
        @Override public Instant instant() { return now; }
    }
}