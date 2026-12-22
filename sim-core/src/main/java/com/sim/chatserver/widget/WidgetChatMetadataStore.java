package com.sim.chatserver.widget;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

public final class WidgetChatMetadataStore {
    private static final String EMPTY_VALUE = "";
    private static final String HTTP_SCHEME = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTP;
    private static final String HTTPS_SCHEME = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTPS;
    private static final String INVALID_UPSTREAM = "A credential-free HTTP upstream URI is required";
    private static final String EMBED_API_PATH = "/v1/embed/";
    private static final String PATH_SEPARATOR = "/";
    private static final String SCHEME_DELIMITER = "://";
    private static final String PORT_DELIMITER = ":";
    private static final String DIGEST_ALGORITHM = com.sim.chatserver.util.CommonLiteralConstants.DIGEST_SHA_256;
    private static final String DIGEST_UNAVAILABLE = "Required SHA-256 algorithm is unavailable";
    private static final String UPSTREAM_KEY_PATTERN = com.sim.chatserver.util.CommonLiteralConstants.REGEX_SHA256_HEX;
    private static final String INVALID_SCOPE = "Invalid metadata scope";
    private static final String INVALID_ROW = "Invalid bounded metadata row";
    private static final String UPSTREAM_UNVERIFIED = "upstream_observed_unverified";
    private static final String UNAVAILABLE = com.sim.chatserver.util.CommonLiteralConstants.VALUE_UNAVAILABLE;
    private static final String CREATE_SQL = """
            CREATE TABLE IF NOT EXISTS widget_chat_metadata (
                upstream_key CHAR(64) NOT NULL,
                embed_id VARCHAR(256) NOT NULL,
                widget_chat_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                metadata_status VARCHAR(32) NOT NULL,
                metadata_format VARCHAR(16) NOT NULL,
                origin TEXT NOT NULL,
                username TEXT NOT NULL,
                username_conflict BOOLEAN NOT NULL,
                ip_present BOOLEAN NOT NULL,
                ip_provenance VARCHAR(32) NOT NULL,
                invalid_fields BOOLEAN NOT NULL,
                observed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                PRIMARY KEY (upstream_key, embed_id, widget_chat_id)
            )
            """;
    private static final String INSERT_SQL = """
            INSERT INTO widget_chat_metadata
                (upstream_key, embed_id, widget_chat_id, session_id, metadata_status,
                 metadata_format, origin, username, username_conflict, ip_present,
                 ip_provenance, invalid_fields)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (upstream_key, embed_id, widget_chat_id) DO NOTHING
            """;

    private WidgetChatMetadataStore() {
    }

    public record Row(String chatId, String sessionId, String status, String format,
            String origin, String username, boolean usernameConflict, boolean ipPresent, boolean invalidFields) {
    }

    public static String upstreamKey(URI requestUri) {
        String scheme = requestUri.getScheme() == null ? EMPTY_VALUE : requestUri.getScheme().toLowerCase(Locale.ROOT);
        if ((!scheme.equals(HTTP_SCHEME) && !scheme.equals(HTTPS_SCHEME)) || requestUri.getHost() == null
                || requestUri.getRawUserInfo() != null || requestUri.getRawQuery() != null
                || requestUri.getRawFragment() != null || requestUri.getPort() > 65535 || requestUri.getPort() == 0) {
            throw new IllegalArgumentException(INVALID_UPSTREAM);
        }
        int port = requestUri.getPort();
        if ((scheme.equals(HTTPS_SCHEME) && port == 443) || (scheme.equals(HTTP_SCHEME) && port == 80)) {
            port = -1;
        }
        String path = requestUri.normalize().getRawPath();
        path = path == null ? EMPTY_VALUE : path;
        int embedPath = path.lastIndexOf(EMBED_API_PATH);
        if (embedPath >= 0) {
            path = path.substring(0, embedPath);
        }
        while (path.endsWith(PATH_SEPARATOR)) {
            path = path.substring(0, path.length() - 1);
        }
        String canonical = scheme + SCHEME_DELIMITER + requestUri.getHost().toLowerCase(Locale.ROOT)
            + (port < 0 ? EMPTY_VALUE : PORT_DELIMITER + port) + path;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(DIGEST_ALGORITHM)
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(DIGEST_UNAVAILABLE, error);
        }
    }

    public static void insert(Connection connection, String upstreamKey, String embedId, List<Row> rows) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        if (upstreamKey == null || !upstreamKey.matches(UPSTREAM_KEY_PATTERN)
                || embedId == null || embedId.isBlank() || embedId.length() > 256) {
            throw new IllegalArgumentException(INVALID_SCOPE);
        }
        for (Row row : rows) {
            if (!bounded(row.chatId(), 2048) || row.chatId().isBlank() || !bounded(row.sessionId(), 2048)
                    || !bounded(row.status(), 32) || !bounded(row.format(), 16)
                    || !bounded(row.origin(), 2048) || !bounded(row.username(), 512)) {
                throw new IllegalArgumentException(INVALID_ROW);
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(CREATE_SQL)) {
            statement.execute();
        }
        try (PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            for (Row row : rows) {
                statement.setString(1, upstreamKey);
                statement.setString(2, embedId);
                statement.setString(3, row.chatId());
                statement.setString(4, row.sessionId());
                statement.setString(5, row.status());
                statement.setString(6, row.format());
                statement.setString(7, row.origin());
                statement.setString(8, row.username());
                statement.setBoolean(9, row.usernameConflict());
                statement.setBoolean(10, row.ipPresent());
                statement.setString(11, row.ipPresent() ? UPSTREAM_UNVERIFIED : UNAVAILABLE);
                statement.setBoolean(12, row.invalidFields());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static boolean bounded(String value, int length) {
        return value != null && value.length() <= length;
    }
}