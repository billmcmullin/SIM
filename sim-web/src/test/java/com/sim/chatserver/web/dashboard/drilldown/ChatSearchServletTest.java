package com.sim.chatserver.web.dashboard.drilldown;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

class ChatSearchServletTest {
    @Test
    void anonymousRequestsNeverReachStorage() throws Exception {
        var service = mock(ChatSearchQueryService.class);
        var request = mock(HttpServletRequest.class);
        var response = mock(HttpServletResponse.class);
        servlet(service).doGet(request, response);
        verify(response).sendError(401, "Authentication required");
        verifyNoInteractions(service);
    }

    @Test
    void invalidAndDuplicateDatesNeverReachStorage() throws Exception {
        var service = mock(ChatSearchQueryService.class);
        var request = authenticated();
        var response = mock(HttpServletResponse.class);
        when(request.getParameterValues("start")).thenReturn(new String[] {"2026-12-01", "2026-12-02"});
        servlet(service).doGet(request, response);
        verify(response).sendError(400, "Invalid chat search filters");
        verifyNoInteractions(service);
    }

    @Test
    void renderingEscapesContentAndPreservesFiltersOnPagination() {
        var filter = ChatSearchFilter.parse("2026-12-01", "2026-12-01", "<term>", "a&b", "widget");
        var row = new ChatSearchQueryService.Row("<term>", "widget", "<widget>", "chat", "session", "<name>",
                Instant.EPOCH, "<script>alert(1)</script>", "a,b\nresponse");
        var output = new StringWriter();
        ChatSearchServlet.render(new PrintWriter(output), "/sim", "<user>", "2026-12-01", "2026-12-01", filter, 2,
                new ChatSearchQueryService.Page(List.of(row), true), List.of("<term>"), List.of(new ChatSearchQueryService.Widget("widget", "<widget>")));
        String html = output.toString();
        assertFalse(html.contains("<script>"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertTrue(html.contains("&amp;session=a%26b"));
        assertTrue(html.contains("&amp;page=3"));
        assertTrue(html.contains("value=\"csv\""));
        assertTrue(html.contains("&lt;user&gt;"));
        assertTrue(html.contains("<main class=\"container\">"));
        assertTrue(html.contains("<section class=\"section chat-search-panel\">"));
        assertTrue(html.contains("class=\"brand\""));
        assertTrue(html.contains("class=\"button-row\""));
        assertTrue(html.contains("data-sim-back="));
        assertTrue(html.contains("/assets/js/navigation.js"));
        assertTrue(html.contains("class=\"form-grid chat-search-form\""));
        assertTrue(html.contains("class=\"widget-table\""));
        assertTrue(html.contains("data-chat-search-url=\"/sim/dashboard/chats?start="));
        assertFalse(html.contains("<style"));
    }

    @Test
    void failedExportNeverStartsACsvDownload() throws Exception {
        var service = mock(ChatSearchQueryService.class);
        var request = authenticated();
        var response = mock(HttpServletResponse.class);
        when(request.getParameterValues("start")).thenReturn(new String[] {"2026-12-01"});
        when(request.getParameterValues("end")).thenReturn(new String[] {"2026-12-02"});
        when(request.getParameterValues("action")).thenReturn(new String[] {"csv"});
        when(service.export(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenThrow(new java.sql.SQLException("private data"));
        servlet(service).doGet(request, response);
        verify(response).sendError(500, "Chat search/export unavailable");
        verify(response, never()).getOutputStream();
        verify(response, never()).setHeader(org.mockito.ArgumentMatchers.eq("Content-Disposition"), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void xmlProviderFailureReturnsOnlyTheGenericServerError() throws Exception {
        var service = mock(ChatSearchQueryService.class);
        var request = authenticated();
        var response = mock(HttpServletResponse.class);
        var output = new StringWriter();
        when(request.getContextPath()).thenReturn("/sim");
        when(response.getWriter()).thenReturn(new PrintWriter(output));
        try (var factory = org.mockito.Mockito.mockStatic(javax.xml.stream.XMLOutputFactory.class)) {
            factory.when(javax.xml.stream.XMLOutputFactory::newFactory)
                    .thenThrow(new javax.xml.stream.FactoryConfigurationError("private provider path"));
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> servlet(service).doGet(request, response));
        }
        verify(response).sendError(500, "Chat search/export unavailable");
        assertFalse(output.toString().contains("private provider path"));
    }

    @Test
    void csvDownloadUsesAllMatchesAndReportsItsCompletedRowCount() throws Exception {
        var service = mock(ChatSearchQueryService.class);
        var request = authenticated();
        var response = mock(HttpServletResponse.class);
        when(request.getParameterValues("start")).thenReturn(new String[] {"2026-12-01"});
        when(request.getParameterValues("end")).thenReturn(new String[] {"2026-12-02"});
        when(request.getParameterValues("action")).thenReturn(new String[] {"csv"});
        var bytes = new java.io.ByteArrayOutputStream();
        when(response.getOutputStream()).thenReturn(new jakarta.servlet.ServletOutputStream() {
            @Override public boolean isReady() { return true; }
            @Override public void setWriteListener(jakarta.servlet.WriteListener listener) { throw new UnsupportedOperationException(); }
            @Override public void write(int value) { bytes.write(value); }
        });
        when(service.export(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
            java.io.Writer writer = invocation.getArgument(1);
            writer.write("complete CSV");
            return 70L;
        });
        servlet(service).doGet(request, response);
        org.junit.jupiter.api.Assertions.assertEquals("complete CSV", bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
        verify(response).setHeader("X-Export-Row-Count", "70");
        verify(response).setHeader("Content-Disposition", "attachment; filename=\"chats-2026-12-01-to-2026-12-02.csv\"");
        verify(service, never()).search(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
    }

    private ChatSearchServlet servlet(ChatSearchQueryService service) {
        return new ChatSearchServlet() {
            @Override ChatSearchQueryService service() { return service; }
        };
    }

    @Test
    void failureDiagnosticContainsOnlySafeFailureMetadata() {
        var failure = new java.sql.SQLException("private chat email cookie SQL text\n", "42P01", 7);
        failure.setStackTrace(new StackTraceElement[] {new StackTraceElement(
                "com.sim.chatserver.web.dashboard.drilldown.ChatSearchQueryService", "scanWidget", "ChatSearchQueryService.java", 184)});
        String diagnostic = ChatSearchServlet.failureDiagnostic(failure);
        assertTrue(diagnostic.contains("kind=SQL,sqlState=42P01,code=7"));
        assertTrue(diagnostic.contains("ChatSearchQueryService.scanWidget:184"));
        assertFalse(diagnostic.contains("private"));
        assertFalse(diagnostic.contains("\n"));
        var malformed = new java.sql.SQLException("private", "unsafe\nstate");
        assertTrue(ChatSearchServlet.failureDiagnostic(malformed).contains("sqlState=unavailable"));
    }

    private HttpServletRequest authenticated() {
        var request = mock(HttpServletRequest.class);
        var session = mock(HttpSession.class);
        when(request.getSession(false)).thenReturn(session);
        when(session.getAttribute("user")).thenReturn("analyst");
        return request;
    }
}