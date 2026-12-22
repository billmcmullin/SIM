package com.sim.chatserver.web.dashboard.drilldown;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.PrintWriter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.logging.Logger;
import javax.xml.stream.FactoryConfigurationError;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import com.sim.chatserver.startup.AppDataSourceHolder;
import com.sim.chatserver.term.TermsStore;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@WebServlet(name = "ChatSearchServlet", urlPatterns = {"/dashboard/chats"})
public class ChatSearchServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final Logger LOG = Logger.getLogger(ChatSearchServlet.class.getCanonicalName());

    @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(com.sim.chatserver.util.CommonLiteralConstants.HEADER_CACHE_CONTROL, com.sim.chatserver.util.CommonLiteralConstants.CACHE_CONTROL_NO_STORE);
        response.setHeader(com.sim.chatserver.util.CommonLiteralConstants.HEADER_X_CONTENT_TYPE_OPTIONS, com.sim.chatserver.util.CommonLiteralConstants.VALUE_NOSNIFF);
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute("user") instanceof String user) || user.isBlank()) {
            error(response, HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
            return;
        }
        try {
            String start = parameter(request, "start");
            String end = parameter(request, "end");
            boolean searched = !start.isEmpty() || !end.isEmpty();
            if (!searched) {
                end = LocalDate.now(ZoneOffset.UTC).toString();
                start = LocalDate.now(ZoneOffset.UTC).minusDays(7).toString();
            }
            var filter = ChatSearchFilter.parse(start, end, parameter(request, "term"), parameter(request, "session"), parameter(request, "widget"));
            String action = parameter(request, com.sim.chatserver.util.CommonLiteralConstants.KEY_ACTION);
            if (!action.isEmpty() && !List.of("search", "csv").contains(action)) throw new IllegalArgumentException("Invalid action");
            String pageText = parameter(request, "page");
            int page = pageText.isEmpty() ? 1 : Integer.parseInt(pageText);
            if (page < 1 || page > 20000) throw new IllegalArgumentException("Invalid page");
            ChatSearchQueryService service = service();
            if ("csv".equals(action)) {
                download(response, service, filter, start, end);
                return;
            }
            var result = searched ? service.search(filter, page) : new ChatSearchQueryService.Page(List.of(), false);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType("text/html; charset=UTF-8");
            render(response.getWriter(), request.getContextPath(), user, start, end, filter, page, result, service.termNames(), service.widgets());
        } catch (IllegalArgumentException failure) {
            error(response, HttpServletResponse.SC_BAD_REQUEST, "Invalid chat search filters");
        } catch (SQLException | IOException | IllegalStateException failure) {
            LOG.warning(failureDiagnostic(failure));
            error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Chat search/export unavailable");
        }
    }

    static String failureDiagnostic(Exception failure) {
        String kind = failure instanceof SQLException ? "SQL" : failure instanceof IOException ? "IO" : "STATE";
        String state = com.sim.chatserver.util.CommonLiteralConstants.VALUE_UNAVAILABLE;
        int code = 0;
        if (failure instanceof SQLException sql) {
            String candidate = sql.getSQLState();
            if (candidate != null && candidate.matches("[A-Z0-9]{5}")) state = candidate;
            code = sql.getErrorCode();
        }
        String origin = com.sim.chatserver.util.CommonLiteralConstants.VALUE_UNAVAILABLE;
        for (StackTraceElement frame : failure.getStackTrace()) {
            if (frame.getClassName().startsWith("com.sim.chatserver.web.dashboard.drilldown.ChatSearch")) {
                origin = frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1)
                        + '.' + frame.getMethodName() + ':' + frame.getLineNumber();
                break;
            }
        }
        return "Chat search/export failed [kind=" + kind + ",sqlState=" + state + ",code=" + code + ",at=" + origin + ']';
    }

    ChatSearchQueryService service() throws SQLException {
        var cdi = CDI.current();
        return new ChatSearchQueryService(cdi.select(AppDataSourceHolder.class).get().getDataSource(), cdi.select(TermsStore.class).get().listAll());
    }

    private static String parameter(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) return "";
        if (values.length != 1 || values[0] == null || values[0].length() > 512) throw new IllegalArgumentException("Invalid parameter");
        return values[0];
    }

    private static void download(HttpServletResponse response, ChatSearchQueryService service,
            ChatSearchFilter filter, String start, String end) throws IOException, SQLException {
        try (var temporary = new ExportFile(temporaryFile())) {
            Path file = temporary.path();
            long count;
            try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) { count = service.export(filter, writer); }
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType("text/csv; charset=UTF-8");
            response.setHeader("Content-Disposition", "attachment; filename=\"chats-" + start + "-to-" + end + ".csv\"");
            response.setHeader("X-Export-Row-Count", Long.toString(count));
            long length = Files.size(file);
            response.setContentLengthLong(length);
            try (var input = Files.newInputStream(file)) {
                if (input.transferTo(response.getOutputStream()) != length) throw new IOException("Incomplete CSV transfer");
            }
        }
    }

    private record ExportFile(Path path) implements AutoCloseable {
        @Override public void close() throws IOException { Files.deleteIfExists(path); }
    }

    private static void error(HttpServletResponse response, int status, String message) {
        if (response.isCommitted()) return;
        try { response.sendError(status, message); }
        catch (IOException failure) { LOG.fine("Unable to send chat export error"); }
    }

    private static Path temporaryFile() throws IOException {
        try { return Files.createTempFile("sim-chat-export-", ".csv", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException failure) { return Files.createTempFile("sim-chat-export-", ".csv"); }
    }

    static void render(PrintWriter writer, String context, String user, String start, String end, ChatSearchFilter filter,
            int page, ChatSearchQueryService.Page result, List<String> terms, List<ChatSearchQueryService.Widget> widgets) {
        try {
            XMLStreamWriter output = XMLOutputFactory.newFactory().createXMLStreamWriter(writer);
            output.writeDTD("<!doctype html>");
            tag(output, "html", "lang", "en"); tag(output, "head");
            output.writeEmptyElement("meta"); output.writeAttribute("charset", "utf-8");
            output.writeEmptyElement("meta"); output.writeAttribute(com.sim.chatserver.util.CommonLiteralConstants.FIELD_NAME, "viewport"); output.writeAttribute("content", "width=device-width,initial-scale=1");
            element(output, "title", "Chat Search & Export | SIM");
            output.writeEmptyElement("link"); output.writeAttribute("rel", "stylesheet"); output.writeAttribute(com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_HREF, context + "/assets/css/app.css");
            tag(output, "script", "src", context + "/assets/js/navigation.js", "defer", "defer", "data-context-path", context);
            output.writeCharacters(""); output.writeEndElement();
            output.writeEndElement(); tag(output, "body", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "chat-search-page");
            tag(output, "header", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "top-bar"); tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "top-bar-inner");
            tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "brand"); element(output, "strong", "SIM"); output.writeEndElement();
            tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "button-row"); tag(output, "span"); output.writeCharacters("Signed in as ");
            element(output, "strong", user); output.writeEndElement();
            element(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_BUTTON, "Back", "type", com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_BUTTON, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "ghost-btn", "data-sim-back", "", "onclick", "window.SimNavigation.back()");
            navigationButton(output, "Review Sessions", context + "/dashboard/sessions");
            navigationButton(output, "Dashboard", context + "/dashboard");
            navigationButton(output, "Profile", context + "/profile");
            navigationButton(output, "Logout", context + "/logout");
            output.writeEndElement(); output.writeEndElement(); output.writeEndElement();
            tag(output, "main", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "container"); tag(output, "section", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "section chat-search-panel");
            element(output, "h1", "Chat Search & Export");
            tag(output, "form", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "form-grid chat-search-form", "method", "get", com.sim.chatserver.util.CommonLiteralConstants.KEY_ACTION, context + "/dashboard/chats");
            input(output, "From (UTC)", "date", "start", start); input(output, "Through (UTC)", "date", "end", end);
            tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "form-group"); element(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_LABEL, "Term", "for", "chat-search-term");
            tag(output, "select", "id", "chat-search-term", com.sim.chatserver.util.CommonLiteralConstants.FIELD_NAME, "term", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_ARIA_LABEL, "Term");
            option(output, "", "All terms", filter.term());
            for (String term : terms) option(output, term, term, filter.term());
            output.writeEndElement(); output.writeEndElement();
            input(output, "Session ID or name", "search", "session", filter.session());
            tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "form-group"); element(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_LABEL, "Widget", "for", "chat-search-widget");
            tag(output, "select", "id", "chat-search-widget", com.sim.chatserver.util.CommonLiteralConstants.FIELD_NAME, "widget", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_ARIA_LABEL, "Widget");
            option(output, "", "All widgets", filter.widget());
            for (var widget : widgets) option(output, widget.id(), widget.name() + " (" + widget.id() + ')', filter.widget());
            output.writeEndElement(); output.writeEndElement(); tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "actions");
            element(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_BUTTON, "Search", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "ghost-btn", com.sim.chatserver.util.CommonLiteralConstants.FIELD_NAME, com.sim.chatserver.util.CommonLiteralConstants.KEY_ACTION, "value", "search");
            element(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_BUTTON, "Export CSV", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "ghost-btn", com.sim.chatserver.util.CommonLiteralConstants.FIELD_NAME, com.sim.chatserver.util.CommonLiteralConstants.KEY_ACTION, "value", "csv");
            output.writeEndElement(); output.writeEndElement();
            tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "chat-search-results"); tag(output, "table", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "widget-table"); tag(output, "thead"); tag(output, "tr");
            for (String title : List.of("Received (UTC)", "Term", "Widget", "Chat ID", "Session ID", "Session name", "Prompt", "Response")) element(output, "th", title);
            output.writeEndElement(); output.writeEndElement(); tag(output, "tbody");
            for (var row : result.rows()) {
                tag(output, "tr");
                for (String value : new String[] {row.receivedAt().toString(), row.term(), row.widgetName(), row.chatId(), row.sessionId(), row.sessionName()}) element(output, "td", value);
                tag(output, "td"); element(output, "pre", row.prompt()); output.writeEndElement();
                tag(output, "td"); element(output, "pre", row.response()); output.writeEndElement(); output.writeEndElement();
            }
            if (result.rows().isEmpty()) { tag(output, "tr"); element(output, "td", "No results", "colspan", "8", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "empty-row"); output.writeEndElement(); }
            output.writeEndElement(); output.writeEndElement(); output.writeEndElement();
            tag(output, "nav", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "chat-search-pagination", com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_ARIA_LABEL, "Results pages");
            String query = context + "/dashboard/chats?start=" + url(start) + "&end=" + url(end) + "&term=" + url(filter.term())
                    + "&session=" + url(filter.session()) + "&widget=" + url(filter.widget()) + "&page=";
            if (page > 1) navigationButton(output, "Previous", query + (page - 1));
            element(output, "span", "Page " + page);
            if (result.more() && page < 20000) navigationButton(output, "Next", query + (page + 1));
            output.writeEndElement(); output.writeEndElement(); output.writeEndElement(); output.writeEndElement(); output.writeEndElement();
            output.flush(); output.close();
        } catch (XMLStreamException | FactoryConfigurationError failure) { throw new IllegalStateException("Unable to render chat search", failure); }
    }

    private static void tag(XMLStreamWriter output, String name, String... attributes) throws XMLStreamException {
        output.writeStartElement(name);
        for (int index = 0; index < attributes.length; index += 2) output.writeAttribute(attributes[index], attributes[index + 1]);
    }
    private static void element(XMLStreamWriter output, String name, String value, String... attributes) throws XMLStreamException {
        tag(output, name, attributes); output.writeCharacters(value == null ? "" : value); output.writeEndElement();
    }
    private static void input(XMLStreamWriter output, String label, String type, String name, String value) throws XMLStreamException {
        tag(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_DIV, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "form-group"); element(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_LABEL, label, "for", "chat-search-" + name);
        output.writeEmptyElement("input"); output.writeAttribute("id", "chat-search-" + name);
        output.writeAttribute("type", type); output.writeAttribute(com.sim.chatserver.util.CommonLiteralConstants.FIELD_NAME, name); output.writeAttribute("value", value); output.writeAttribute(com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_ARIA_LABEL, label);
        if ("date".equals(type)) output.writeAttribute("required", "required"); else output.writeAttribute("maxlength", "512");
        output.writeEndElement();
    }
    private static void option(XMLStreamWriter output, String value, String label, String selected) throws XMLStreamException {
        tag(output, "option", "value", value);
        if (value.equals(selected)) output.writeAttribute(com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_SELECTED, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_SELECTED);
        output.writeCharacters(label); output.writeEndElement();
    }
    private static void navigationButton(XMLStreamWriter output, String label, String target) throws XMLStreamException {
        element(output, com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_BUTTON, label, "type", com.sim.chatserver.util.CommonLiteralConstants.HTML_TAG_BUTTON, com.sim.chatserver.util.CommonLiteralConstants.HTML_ATTR_CLASS, "ghost-btn", "data-chat-search-url", target, "onclick",
                "window.location.href=" + jakarta.json.Json.createValue(target).toString());
    }
    private static String url(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private void readObject(ObjectInputStream input) throws IOException, ClassNotFoundException {
        throw new InvalidObjectException("Deserialization not allowed");
    }
}