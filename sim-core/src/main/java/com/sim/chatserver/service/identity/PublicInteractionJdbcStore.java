package com.sim.chatserver.service.identity;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Function;

import javax.sql.DataSource;

import jakarta.json.Json;

final class PublicInteractionJdbcStore implements PublicInteractionService.Repository {
    static final String EXISTS_SQL = "SELECT to_regclass('sim_public_interactions') IS NOT NULL";
    static final String CREATE_SQL = """
            CREATE TABLE IF NOT EXISTS sim_public_interactions (
                site_key CHAR(64) NOT NULL,
                site_id VARCHAR(64) NOT NULL,
                upstream_key CHAR(64) NOT NULL,
                embed_id TEXT COLLATE "C" NOT NULL CHECK (octet_length(embed_id) BETWEEN 1 AND 128),
                customer_id TEXT COLLATE "C" NOT NULL CHECK (octet_length(customer_id) BETWEEN 1 AND 128),
                event_id UUID NOT NULL,
                visitor_id UUID NOT NULL,
                session_id UUID NOT NULL,
                evidence_level VARCHAR(16) NOT NULL CHECK (evidence_level = 'ANONYMOUS'),
                network_provenance VARCHAR(32) NOT NULL CHECK (network_provenance IN ('server_peer_unverified','unavailable')),
                peer_present BOOLEAN NOT NULL,
                observed_at TIMESTAMPTZ NOT NULL,
                expires_at TIMESTAMPTZ NOT NULL CHECK (expires_at > observed_at),
                context_json JSONB NOT NULL CHECK (jsonb_typeof(context_json) = 'object' AND octet_length(context_json::text) <= 16384),
                request_digest CHAR(64) NOT NULL,
                PRIMARY KEY(site_key, event_id),
                CHECK ((context_json - ARRAY['page_origin','page_path','language','timezone','browser_family','device_category']::text[]) = '{}'::jsonb)
            )
            """;
    static final String FIND_SQL = "SELECT request_digest, observed_at FROM sim_public_interactions WHERE site_key = ? AND event_id = ?";
    static final String INSERT_SQL = """
            INSERT INTO sim_public_interactions(site_key,site_id,upstream_key,embed_id,customer_id,event_id,
                visitor_id,session_id,evidence_level,network_provenance,peer_present,observed_at,expires_at,context_json,request_digest)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?)
            """;
    private static final String INDEX_SQL = "CREATE INDEX IF NOT EXISTS sim_public_interaction_expiry_idx ON sim_public_interactions(site_key,expires_at)";
    private static final String PURGE_SQL = "DELETE FROM sim_public_interactions WHERE site_key = ? AND (expires_at <= ? OR observed_at <= ?)";
    private static final String COUNT_SQL = "SELECT count(*) FROM sim_public_interactions WHERE site_key = ?";
    private static final String LOCK_SQL = "SELECT pg_try_advisory_xact_lock(?)";
    private static final String SCHEMA_LOCK = "sim-public-interaction-schema-v1";
    private static final String SITE_LOCK = "sim-public-interaction-site:";
    private static final String PEER_UNVERIFIED = "server_peer_unverified";
    private static final String UNAVAILABLE = com.sim.chatserver.util.CommonLiteralConstants.VALUE_UNAVAILABLE;
    private static final String STORAGE_ERROR = "Public interaction storage unavailable";
    private final DataSource dataSource;

    PublicInteractionJdbcStore(DataSource dataSource) { this.dataSource = Objects.requireNonNull(dataSource); }

    @Override
    public PublicInteractionService.Result capture(PublicInteractionService.TransactionalCaptureVerifier verifier,
            PublicInteractionService.ConsentInput input,
            Function<PublicInteractionService.CaptureApproval, PublicInteractionService.Event> event, int capacity) throws SQLException {
        return verifier.capture(dataSource, input, (connection, approval) -> insert(connection, event.apply(approval), capacity));
    }

    @Override
    public PublicInteractionService.Result insert(PublicInteractionService.Event event, int capacity) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            boolean owned = connection.getAutoCommit();
            Savepoint checkpoint = owned ? null : connection.setSavepoint();
            if (owned) connection.setAutoCommit(false);
            try {
                PublicInteractionService.Result result = insert(connection, event, capacity);
                if (owned) connection.commit(); else connection.releaseSavepoint(checkpoint);
                return result;
            } catch (SQLException | RuntimeException error) {
                try {
                    if (owned) connection.rollback();
                    else { connection.rollback(checkpoint); connection.releaseSavepoint(checkpoint); }
                } catch (SQLException rollback) { error.addSuppressed(rollback); }
                throw error;
            } finally {
                if (owned) connection.setAutoCommit(true);
            }
        } catch (SQLException error) {
            throw new SQLException(STORAGE_ERROR, error.getSQLState(), error.getErrorCode());
        }
    }

    PublicInteractionService.Result insert(Connection connection, PublicInteractionService.Event event, int capacity) throws SQLException {
        if (connection.getAutoCommit()) throw new IllegalStateException(STORAGE_ERROR);
        ensureSchema(connection);
        lock(connection, SITE_LOCK + event.siteKey());
        try (PreparedStatement statement = connection.prepareStatement(PURGE_SQL)) {
            statement.setString(1, event.siteKey());
            statement.setTimestamp(2, Timestamp.from(event.observedAt()));
            statement.setTimestamp(3, Timestamp.from(event.observedAt().minus(
                    java.time.Duration.between(event.observedAt(), event.expiresAt()))));
            statement.executeUpdate();
        }
        PublicInteractionService.Result result = existing(connection, event);
        if (result != null) return result;
        try (PreparedStatement statement = connection.prepareStatement(COUNT_SQL)) {
            statement.setString(1, event.siteKey());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || rows.getLong(1) >= capacity) {
                    throw new PublicInteractionService.Rejected(PublicInteractionService.Reason.CAPACITY);
                }
            }
        }
        write(connection, event);
        return new PublicInteractionService.Result(false, event.observedAt());
    }

    private static PublicInteractionService.Result existing(Connection connection, PublicInteractionService.Event event) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(FIND_SQL)) {
            statement.setString(1, event.siteKey());
            statement.setObject(2, event.eventId());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                if (!event.digest().equals(rows.getString(1))) {
                    throw new PublicInteractionService.Rejected(PublicInteractionService.Reason.CONFLICT);
                }
                return new PublicInteractionService.Result(true, rows.getTimestamp(2).toInstant());
            }
        }
    }

    private static void write(Connection connection, PublicInteractionService.Event event) throws SQLException {
        var context = Json.createObjectBuilder();
        event.context().forEach((name, value) -> context.add(name, value));
        try (PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            statement.setString(1, event.siteKey());
            statement.setString(2, event.siteId());
            statement.setString(3, event.grant().upstreamKey());
            statement.setString(4, event.grant().embedId());
            statement.setString(5, event.grant().customerId());
            statement.setObject(6, event.eventId());
            statement.setObject(7, event.visitorId());
            statement.setObject(8, event.sessionId());
            statement.setString(9, event.level().name());
            statement.setString(10, event.peerPresent() ? PEER_UNVERIFIED : UNAVAILABLE);
            statement.setBoolean(11, event.peerPresent());
            statement.setTimestamp(12, Timestamp.from(event.observedAt()));
            statement.setTimestamp(13, Timestamp.from(event.expiresAt()));
            statement.setString(14, context.build().toString());
            statement.setString(15, event.digest());
            statement.executeUpdate();
        }
    }

    private static void ensureSchema(Connection connection) throws SQLException {
        if (exists(connection)) return;
        lock(connection, SCHEMA_LOCK);
        if (exists(connection)) return;
        try (PreparedStatement statement = connection.prepareStatement(CREATE_SQL)) { statement.execute(); }
        try (PreparedStatement statement = connection.prepareStatement(INDEX_SQL)) { statement.execute(); }
    }

    private static boolean exists(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(EXISTS_SQL); ResultSet rows = statement.executeQuery()) {
            return rows.next() && rows.getBoolean(1);
        }
    }

    private static void lock(Connection connection, String key) throws SQLException {
        long value = ByteBuffer.wrap(HexFormat.of().parseHex(ScopedIdentityJdbcStore.key(key))).getLong();
        try (PreparedStatement statement = connection.prepareStatement(LOCK_SQL)) {
            statement.setLong(1, value);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new PublicInteractionService.Rejected(PublicInteractionService.Reason.RATE_LIMIT);
                }
            }
        }
    }
}