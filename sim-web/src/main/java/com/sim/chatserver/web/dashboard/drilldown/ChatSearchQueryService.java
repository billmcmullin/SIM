package com.sim.chatserver.web.dashboard.drilldown;

import java.io.IOException;
import java.io.Writer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import com.sim.chatserver.term.ChatTermClassifier;
import com.sim.chatserver.term.TermDefinition;
import com.sim.chatserver.term.TermsStore;
import com.sim.chatserver.util.DashboardDbUtil;
import com.sim.chatserver.util.SqlTimeUtil;

final class ChatSearchQueryService {
    private static final String EMPTY = "";
    private static final String INVALID_PAGE = "Invalid page";
    private static final String UNKNOWN_TERM = "Unknown term";
    private static final String UNKNOWN_WIDGET = "Unknown widget";
    private static final String INDEPENDENT_CONNECTION = "Chat search requires an independent connection";
    private static final String SET_UTC_SQL = "SET LOCAL TIME ZONE 'UTC'";
    private static final String LABELS_TABLE = "session_labels";
    private static final String SESSION_NAME = "session_name";
    private static final String SESSION_ID = "session_id";
    private static final String CHAT_ID = "widget_chat_id";
    private static final String CREATED_AT = "created_at";
    private static final String PROMPT = "prompt";
    private static final String RESPONSE = "response_text";
    private static final String WIDGET_ID = "widget_id";
    private static final String DISPLAY_NAME = "display_name";
    private static final String CSV_LINE_END = "\r\n";
    private static final String CSV_HEADER = "\ufeffterm,widgetId,widgetName,chatId,sessionId,sessionName,receivedAtUtc,prompt,response";
    private static final String LABEL_EXPRESSION = "COALESCE(l.display_name,'')";
    private static final String EMPTY_SQL_TEXT = "''";
    private static final String SELECT_CHATS = "SELECT c.widget_chat_id,c.session_id,c.created_at,c.prompt,c.response_text,";
    private static final String SELECT_NAME_FROM = " AS session_name FROM ";
    private static final String CHAT_ALIAS = " c";
    private static final String JOIN_LABELS = " LEFT JOIN session_labels l ON l.session_id=c.session_id";
    private static final String DATE_WHERE = " WHERE c.created_at>=? AND c.created_at<?";
    private static final String LEGACY_WHERE = " WHERE 1=1";
    private static final String SESSION_WHERE = " AND (strpos(lower(COALESCE(c.session_id,'')),lower(?))>0 OR strpos(lower(";
    private static final String SESSION_WHERE_END = "),lower(?))>0)";
    private static final String CHAT_ORDER = " ORDER BY c.created_at,c.widget_chat_id";
    private static final String LEGACY_ORDER = " ORDER BY c.widget_chat_id";
    private static final String TIMESTAMP_METADATA_SELECT = "SELECT created_at FROM ";
    private static final String TIMESTAMP_METADATA_WHERE = " WHERE 1=0";
    private static final String SELECT_WIDGETS = "SELECT widget_id,display_name FROM widget_entries ORDER BY widget_id";
    private static final String INVALID_WIDGET = "Invalid widget registry";
    private static final String AMBIGUOUS_WIDGET = "Ambiguous widget registry";
    private static final String TABLE_EXISTS = "SELECT to_regclass(?) IS NOT NULL";
    private static final String FORMULA_PREFIXES = "=+-@";
    private static final String QUOTE = "\"";
    private static final String ESCAPED_QUOTE = "\"\"";
    record Widget(String id, String name) { }
    record Row(String term, String widgetId, String widgetName, String chatId, String sessionId,
            String sessionName, Instant receivedAt, String prompt, String response) { }
    record Page(List<Row> rows, boolean more) {
        Page(List<Row> rows, boolean more) { this.rows = List.copyOf(rows); this.more = more; }
    }
    @FunctionalInterface
    private interface Visitor { boolean accept(Row row) throws IOException; }

    private final DataSource dataSource;
    private final List<TermDefinition> terms;
    private final ChatTermClassifier classifier;

    ChatSearchQueryService(DataSource dataSource, List<TermDefinition> terms) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.terms = List.copyOf(terms);
        this.classifier = new ChatTermClassifier(this.terms);
    }

    List<String> termNames() {
        var names = new java.util.TreeSet<String>();
        for (TermDefinition term : terms) names.add(term.getName());
        names.add(TermsStore.OTHER_PARASOFT_LABEL);
        return List.copyOf(names);
    }

    List<Widget> widgets() throws SQLException {
        try (Connection connection = dataSource.getConnection()) { return widgets(connection); }
    }

    Page search(ChatSearchFilter filter, int page) throws SQLException, IOException {
        if (page < 1 || page > 20000) throw new IllegalArgumentException(INVALID_PAGE);
        long offset = (long) (page - 1) * 50;
        long[] matched = {0};
        var rows = new ArrayList<Row>();
        scan(filter, row -> {
            if (matched[0]++ >= offset) rows.add(row);
            return rows.size() <= 50;
        });
        boolean more = rows.size() > 50;
        if (more) rows.remove(rows.size() - 1);
        return new Page(rows, more);
    }

    long export(ChatSearchFilter filter, Writer writer) throws SQLException, IOException {
        writer.write(CSV_HEADER);
        writer.write(CSV_LINE_END);
        long[] count = {0};
        scan(filter, row -> {
            String[] values = {row.term(), row.widgetId(), row.widgetName(), row.chatId(), row.sessionId(),
                    row.sessionName(), row.receivedAt().toString(), row.prompt(), row.response()};
            for (int index = 0; index < values.length; index++) {
                if (index > 0) writer.write(',');
                writer.write(csvCell(values[index]));
            }
            writer.write(CSV_LINE_END);
            count[0]++;
            return true;
        });
        return count[0];
    }

    private void scan(ChatSearchFilter filter, Visitor visitor) throws SQLException, IOException {
        if (!filter.term().isEmpty() && !termNames().contains(filter.term())) throw new IllegalArgumentException(UNKNOWN_TERM);
        try (Connection connection = dataSource.getConnection(); var transaction = new ReadTransaction(connection)) {
                try (var statement = prepare(connection, SET_UTC_SQL)) { statement.execute(); }
                boolean labels = exists(connection, LABELS_TABLE);
                List<Widget> widgets = widgets(connection);
                if (!filter.widget().isEmpty() && widgets.stream().noneMatch(widget -> widget.id().equals(filter.widget()))) {
                    throw new IllegalArgumentException(UNKNOWN_WIDGET);
                }
                for (Widget widget : widgets) {
                    if (!filter.widget().isEmpty() && !filter.widget().equals(widget.id())) continue;
                    String table = DashboardDbUtil.sanitizeWidgetTableName(widget.id());
                    if (!exists(connection, table)) continue;
                    if (!scanWidget(connection, table, widget, labels, filter, visitor)) break;
                }
        }
    }

    private static final class ReadTransaction implements AutoCloseable {
        private final Connection connection;
        private final boolean readOnly;
        private final int isolation;

        private ReadTransaction(Connection connection) throws SQLException {
            this.connection = connection;
            readOnly = connection.isReadOnly();
            isolation = connection.getTransactionIsolation();
            if (!connection.getAutoCommit()) throw new SQLException(INDEPENDENT_CONNECTION);
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
        }

        @Override public void close() throws SQLException {
            try { connection.rollback(); }
            catch (SQLException failure) {
                try { connection.abort(Runnable::run); }
                catch (SQLException abortFailure) { failure.addSuppressed(abortFailure); }
                throw failure;
            }
            connection.setAutoCommit(true);
            connection.setReadOnly(readOnly);
            connection.setTransactionIsolation(isolation);
        }
    }

    private boolean scanWidget(Connection connection, String table, Widget widget, boolean labels,
            ChatSearchFilter filter, Visitor visitor) throws SQLException, IOException {
        boolean nativeTimestamp = hasNativeTimestamp(connection, table);
        String name = labels ? LABEL_EXPRESSION : EMPTY_SQL_TEXT;
        String sql = SELECT_CHATS + name + SELECT_NAME_FROM + DashboardDbUtil.quoteIdentifier(table) + CHAT_ALIAS
            + (labels ? JOIN_LABELS : EMPTY) + (nativeTimestamp ? DATE_WHERE : LEGACY_WHERE)
            + (filter.session().isEmpty() ? EMPTY : SESSION_WHERE + name + SESSION_WHERE_END)
            + (nativeTimestamp ? CHAT_ORDER : LEGACY_ORDER);
        try (var statement = prepare(connection, sql)) {
            int parameter = 1;
            if (nativeTimestamp) {
                statement.setTimestamp(parameter++, Timestamp.from(filter.from()));
                statement.setTimestamp(parameter++, Timestamp.from(filter.until()));
            }
            if (!filter.session().isEmpty()) {
                statement.setString(parameter++, filter.session());
                statement.setString(parameter, filter.session());
            }
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    Timestamp timestamp = SqlTimeUtil.safeTimestamp(rows, CREATED_AT);
                    if (timestamp == null) continue;
                    Instant receivedAt = timestamp.toInstant();
                    if (receivedAt.isBefore(filter.from()) || !receivedAt.isBefore(filter.until())) continue;
                    String prompt = rows.getString(PROMPT);
                    String term = classifier.classify(prompt);
                    if (!filter.term().isEmpty() && !filter.term().equals(term)) continue;
                    var row = new Row(term, widget.id(), widget.name(), rows.getString(CHAT_ID), rows.getString(SESSION_ID),
                            rows.getString(SESSION_NAME), receivedAt, prompt, rows.getString(RESPONSE));
                    if (!visitor.accept(row)) return false;
                }
            }
        }
        return true;
    }

    private static boolean hasNativeTimestamp(Connection connection, String table) throws SQLException {
        String sql = TIMESTAMP_METADATA_SELECT + DashboardDbUtil.quoteIdentifier(table) + TIMESTAMP_METADATA_WHERE;
        try (var statement = prepare(connection, sql); var rows = statement.executeQuery()) {
            int type = rows.getMetaData().getColumnType(1);
            return type == Types.TIMESTAMP || type == Types.TIMESTAMP_WITH_TIMEZONE;
        }
    }

    private static List<Widget> widgets(Connection connection) throws SQLException {
        var widgets = new ArrayList<Widget>();
        Map<String, String> tables = new HashMap<>();
        try (var statement = prepare(connection, SELECT_WIDGETS);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String id = rows.getString(WIDGET_ID);
                if (id == null || id.isBlank()) throw new SQLException(INVALID_WIDGET);
                String previous = tables.putIfAbsent(DashboardDbUtil.sanitizeWidgetTableName(id), id);
                if (previous != null) throw new SQLException(AMBIGUOUS_WIDGET);
                widgets.add(new Widget(id, rows.getString(DISPLAY_NAME)));
            }
        }
        return widgets;
    }

    private static boolean exists(Connection connection, String table) throws SQLException {
        try (var statement = prepare(connection, TABLE_EXISTS)) {
            statement.setString(1, DashboardDbUtil.quoteIdentifier(table));
            try (var rows = statement.executeQuery()) { return rows.next() && rows.getBoolean(1); }
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(120);
            statement.setFetchSize(250);
            return statement;
        } catch (SQLException failure) { statement.close(); throw failure; }
    }

    static String csvCell(String input) {
        String value = input == null ? EMPTY : input;
        int offset = 0;
        while (offset < value.length() && (Character.isWhitespace(value.charAt(offset))
                || Character.isISOControl(value.charAt(offset)) || value.charAt(offset) == '\ufeff')) offset++;
        if (offset < value.length() && FORMULA_PREFIXES.indexOf(value.charAt(offset)) >= 0) value = '\'' + value;
        return '"' + value.replace(QUOTE, ESCAPED_QUOTE) + '"';
    }
}