package com.sim.chatserver.service.identity;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import jakarta.json.Json;

final class ScopedIdentityJdbcStore implements ScopedIdentityService.Repository {
        private static final String GRANT_LOCK_PREFIX = "sim-scoped-grant:";
        private static final String SESSION_LOCK_PREFIX = "sim-scoped-session:";
        private static final String SCHEMA_LOCK = "sim-scoped-identity-schema-v1";
        private static final String LOCK_SQL = "SELECT pg_try_advisory_xact_lock(?)";
        private static final String EVENT_ID = "event_id";
        private static final String ACTION = com.sim.chatserver.util.CommonLiteralConstants.KEY_ACTION;
        private static final String ACTOR_REF = "actor_ref";
        private static final String REASON_CODE = "reason_code";
        private static final String RECORDED_AT = "recorded_at";
        private static final String EXPIRES_AT = "expires_at";
        private static final String PREVIOUS_EVENT_ID = "previous_event_id";
        private static final String UPSTREAM_KEY = "upstream_key";
        private static final String EMBED_ID = "embed_id";
        private static final String CUSTOMER_ID = "customer_id";
        private static final String SESSION_ID = com.sim.chatserver.util.CommonLiteralConstants.SQL_COL_SESSION_ID;
        private static final String SUBJECT_KEY = "subject_key";
        private static final String ISSUER = "issuer";
        private static final String SUBJECT_CUSTOMER_ID = "subject_customer_id";
        private static final String SUBJECT_ID = "subject_id";
        private static final String CONTEXT_JSON = "context_json";
        private static final String VERIFIED_AT = "verified_at";
        private static final String EVIDENCE_LEVEL = "evidence_level";
        private static final String SOURCE = "source";
        private static final String OBSERVED_AT = "observed_at";
        private static final String INCONSISTENT_RECORD = "Inconsistent scoped identity record";
        private static final String INVALID_RECORD = "Invalid scoped identity record";
        private static final String DIGEST_ALGORITHM = com.sim.chatserver.util.CommonLiteralConstants.DIGEST_SHA_256;
        private static final String DIGEST_REQUIRED = "SHA-256 is required";
        private static final String STORAGE_UNAVAILABLE = "Scoped identity storage unavailable";
        private static final String INSERT_SUBJECT_SQL = """
                                                INSERT INTO sim_external_subjects(subject_key,issuer,customer_id,subject_id) VALUES(?,?,?,?)
                                                ON CONFLICT(subject_key) DO NOTHING
                                                """;
        private static final String INSERT_AUDIT_SQL = """
                                        INSERT INTO sim_identity_audit(event_id,scope_key,grant_key,action,actor_ref,reason_code,recorded_at,expires_at,previous_event_id)
                                        VALUES(?,?,?,?,?,?,?,?,?)
                                        """;
        private static final String AUDIT_SQL = """
                                        SELECT event_id,action,actor_ref,reason_code,recorded_at,expires_at,previous_event_id
                                            FROM sim_identity_audit WHERE scope_key = ? AND grant_key = ? AND expires_at > ?
                                         ORDER BY recorded_at DESC, event_id LIMIT ?
                                        """;
        private static final String PURGE_EVENTS_SQL = "DELETE FROM sim_identity_events WHERE grant_key = ? AND (expires_at <= ? OR observed_at <= ?)";
        private static final String PURGE_AUDIT_SQL = "DELETE FROM sim_identity_audit WHERE grant_key = ? AND (expires_at <= ? OR recorded_at <= ?)";
        private static final String PURGE_EVENTS_PREFIX = "DELETE FROM sim_identity_events";
        private static final String PURGE_HEADS_SQL = """
                                                DELETE FROM sim_identity_heads h WHERE grant_key = ? AND (keep_until <= ?
                                                        OR NOT EXISTS (SELECT 1 FROM sim_identity_events e WHERE e.scope_key = h.scope_key))
                                                """;
        private static final String PURGE_SUBJECTS_SQL = """
                                                DELETE FROM sim_external_subjects s WHERE customer_id = ?
                                                    AND NOT EXISTS (SELECT 1 FROM sim_identity_events e WHERE e.subject_key = s.subject_key)
                                                """;
    static final String SCHEMA_EXISTS_SQL = """
            SELECT to_regclass('sim_external_subjects') IS NOT NULL
               AND to_regclass('sim_identity_events') IS NOT NULL
               AND to_regclass('sim_identity_heads') IS NOT NULL
               AND to_regclass('sim_identity_audit') IS NOT NULL
            """;
    private static final List<String> SCHEMA_SQL = List.of("""
            CREATE TABLE IF NOT EXISTS sim_external_subjects (
                subject_key CHAR(64) PRIMARY KEY,
                issuer TEXT COLLATE "C" NOT NULL CHECK (octet_length(issuer) BETWEEN 1 AND 512),
                customer_id TEXT COLLATE "C" NOT NULL CHECK (octet_length(customer_id) BETWEEN 1 AND 128),
                subject_id TEXT COLLATE "C" NOT NULL CHECK (octet_length(subject_id) BETWEEN 1 AND 128),
                UNIQUE (issuer, customer_id, subject_id)
            )
            """, """
            CREATE TABLE IF NOT EXISTS sim_identity_events (
                event_id UUID PRIMARY KEY,
                event_number BIGSERIAL UNIQUE,
                scope_key CHAR(64) NOT NULL,
                grant_key CHAR(64) NOT NULL,
                upstream_key CHAR(64) NOT NULL,
                embed_id TEXT COLLATE "C" NOT NULL CHECK (octet_length(embed_id) BETWEEN 1 AND 128),
                customer_id TEXT COLLATE "C" NOT NULL CHECK (octet_length(customer_id) BETWEEN 1 AND 128),
                session_id TEXT COLLATE "C" NOT NULL CHECK (octet_length(session_id) BETWEEN 1 AND 128),
                evidence_level VARCHAR(20) NOT NULL CHECK (evidence_level IN ('ANONYMOUS','SELF_REPORTED','OBSERVED','INFERRED','AUTHENTICATED')),
                action VARCHAR(12) NOT NULL CHECK (action IN ('OBSERVE','LINK','CORRECT','UNLINK')),
                subject_key CHAR(64) REFERENCES sim_external_subjects(subject_key),
                source VARCHAR(64) NOT NULL,
                verification_method VARCHAR(32) NOT NULL,
                observed_at TIMESTAMPTZ NOT NULL,
                recorded_at TIMESTAMPTZ NOT NULL,
                verified_at TIMESTAMPTZ,
                expires_at TIMESTAMPTZ NOT NULL,
                context_json JSONB NOT NULL CHECK (jsonb_typeof(context_json) = 'object' AND octet_length(context_json::text) <= 8192),
                actor_ref TEXT NOT NULL CHECK (octet_length(actor_ref) BETWEEN 1 AND 128),
                reason_code VARCHAR(64) NOT NULL,
                previous_event_id UUID,
                CHECK (observed_at <= recorded_at AND expires_at > observed_at AND (verified_at IS NULL OR verified_at <= recorded_at)),
                CHECK ((evidence_level = 'AUTHENTICATED' AND subject_key IS NOT NULL AND verified_at IS NOT NULL
                    AND verification_method = 'server_verified_portal' AND action IN ('LINK','CORRECT'))
                    OR (evidence_level <> 'AUTHENTICATED' AND subject_key IS NULL AND verified_at IS NULL
                    AND verification_method = 'none' AND action = 'OBSERVE')
                    OR (evidence_level = 'ANONYMOUS' AND subject_key IS NULL AND verified_at IS NULL
                    AND verification_method = 'none' AND action = 'UNLINK')),
                CHECK ((context_json - ARRAY['page_origin','page_path','language','timezone','browser_family','device_category']::text[]) = '{}'::jsonb)
            )
            """, """
            CREATE TABLE IF NOT EXISTS sim_identity_heads (
                scope_key CHAR(64) PRIMARY KEY,
                grant_key CHAR(64) NOT NULL,
                event_id UUID NOT NULL,
                effective_at TIMESTAMPTZ NOT NULL,
                keep_until TIMESTAMPTZ NOT NULL
            )
            """, """
            CREATE TABLE IF NOT EXISTS sim_identity_audit (
                event_id UUID PRIMARY KEY,
                scope_key CHAR(64) NOT NULL,
                grant_key CHAR(64) NOT NULL,
                action VARCHAR(12) NOT NULL,
                actor_ref TEXT NOT NULL,
                reason_code VARCHAR(64) NOT NULL,
                recorded_at TIMESTAMPTZ NOT NULL,
                expires_at TIMESTAMPTZ NOT NULL,
                previous_event_id UUID
            )
            """,
            "CREATE INDEX IF NOT EXISTS sim_identity_scope_time_idx ON sim_identity_events(scope_key, observed_at DESC, event_number DESC)",
            "CREATE INDEX IF NOT EXISTS sim_identity_grant_expiry_idx ON sim_identity_events(grant_key, expires_at)",
            "CREATE INDEX IF NOT EXISTS sim_identity_audit_scope_idx ON sim_identity_audit(scope_key, recorded_at DESC)");
    private static final String PROJECTION = "SELECT e.*, s.issuer, s.customer_id AS subject_customer_id, s.subject_id ";
    static final String FIND_SQL = PROJECTION + """
              FROM sim_identity_heads h JOIN sim_identity_events e ON e.scope_key = h.scope_key
               AND ((h.effective_at <= ? AND e.event_id = h.event_id)
                    OR (h.effective_at > ? AND e.observed_at <= ?))
              LEFT JOIN sim_external_subjects s ON s.subject_key = e.subject_key
             WHERE h.scope_key = ? AND h.grant_key = ?
             ORDER BY e.observed_at DESC, e.event_number DESC LIMIT 1
            """;
    static final String CURRENT_SQL = PROJECTION + """
              FROM sim_identity_heads h JOIN sim_identity_events e ON e.event_id = h.event_id AND e.scope_key = h.scope_key
              LEFT JOIN sim_external_subjects s ON s.subject_key = e.subject_key
             WHERE h.scope_key = ? AND h.grant_key = ?
            """;
    static final String HEAD_EXISTS_SQL = "SELECT 1 FROM sim_identity_heads WHERE scope_key = ? AND grant_key = ?";
    static final String INSERT_EVENT_SQL = """
            INSERT INTO sim_identity_events
                (event_id,scope_key,grant_key,upstream_key,embed_id,customer_id,session_id,evidence_level,
                 action,subject_key,source,verification_method,observed_at,recorded_at,verified_at,expires_at,
                 context_json,actor_ref,reason_code,previous_event_id)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?,?)
            """;
    private static final String UPSERT_HEAD_SQL = """
            INSERT INTO sim_identity_heads(scope_key,grant_key,event_id,effective_at,keep_until) VALUES(?,?,?,?,?)
            ON CONFLICT(scope_key) DO UPDATE SET
                event_id = CASE WHEN EXCLUDED.effective_at >= sim_identity_heads.effective_at THEN EXCLUDED.event_id ELSE sim_identity_heads.event_id END,
                effective_at = GREATEST(sim_identity_heads.effective_at, EXCLUDED.effective_at),
                keep_until = GREATEST(sim_identity_heads.keep_until, EXCLUDED.keep_until)
            """;
    private final DataSource dataSource;

    ScopedIdentityJdbcStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    @Override
    public ScopedIdentity.Event append(ScopedIdentity.Event event, UUID expected, boolean allowAnonymous) throws SQLException {
        return transaction(connection -> {
            ensureSchema(connection);
            lock(connection, GRANT_LOCK_PREFIX + grantKey(event.scope().grant()));
            lock(connection, SESSION_LOCK_PREFIX + scopeKey(event.scope()));
            Optional<ScopedIdentity.Event> current;
            try (PreparedStatement statement = connection.prepareStatement(CURRENT_SQL)) {
                bindScope(statement, 1, event.scope());
                current = readEvent(statement, event.scope());
            }
            boolean headExists;
            try (PreparedStatement statement = connection.prepareStatement(HEAD_EXISTS_SQL)) {
                bindScope(statement, 1, event.scope());
                try (ResultSet result = statement.executeQuery()) { headExists = result.next(); }
            }
            ScopedIdentityService.validateTransition(current.orElse(null), headExists, event, expected, allowAnonymous);
            String subjectKey = null;
            if (event.subject() != null) {
                var subject = event.subject();
                subjectKey = key(subject.issuer(), subject.customerId(), subject.subjectId());
                try (PreparedStatement statement = connection.prepareStatement(INSERT_SUBJECT_SQL)) {
                    statement.setString(1, subjectKey);
                    statement.setString(2, subject.issuer());
                    statement.setString(3, subject.customerId());
                    statement.setString(4, subject.subjectId());
                    statement.executeUpdate();
                }
            }
            insertEvent(connection, event, subjectKey);
            try (PreparedStatement statement = connection.prepareStatement(UPSERT_HEAD_SQL)) {
                bindScope(statement, 1, event.scope());
                statement.setObject(3, event.id());
                statement.setTimestamp(4, Timestamp.from(event.observedAt()));
                statement.setTimestamp(5, Timestamp.from(event.expiresAt()));
                statement.executeUpdate();
            }
                try (PreparedStatement statement = connection.prepareStatement(INSERT_AUDIT_SQL)) {
                statement.setObject(1, event.id());
                bindScope(statement, 2, event.scope());
                statement.setString(4, event.action().name());
                statement.setString(5, event.actorId());
                statement.setString(6, event.reasonCode());
                statement.setTimestamp(7, Timestamp.from(event.recordedAt()));
                statement.setTimestamp(8, Timestamp.from(event.expiresAt()));
                statement.setObject(9, event.previousEventId());
                statement.executeUpdate();
            }
            return event;
        });
    }

    private void insertEvent(Connection connection, ScopedIdentity.Event event, String subjectKey) throws SQLException {
        var context = Json.createObjectBuilder();
        event.context().forEach((name, value) -> context.add(name, value));
        try (PreparedStatement statement = connection.prepareStatement(INSERT_EVENT_SQL)) {
            statement.setObject(1, event.id());
            bindScope(statement, 2, event.scope());
            statement.setString(4, event.scope().upstreamKey());
            statement.setString(5, event.scope().embedId());
            statement.setString(6, event.scope().customerId());
            statement.setString(7, event.scope().sessionId());
            statement.setString(8, event.level().name());
            statement.setString(9, event.action().name());
            statement.setString(10, subjectKey);
            statement.setString(11, event.source());
            statement.setString(12, event.verificationMethod());
            statement.setTimestamp(13, Timestamp.from(event.observedAt()));
            statement.setTimestamp(14, Timestamp.from(event.recordedAt()));
            statement.setTimestamp(15, event.verifiedAt() == null ? null : Timestamp.from(event.verifiedAt()));
            statement.setTimestamp(16, Timestamp.from(event.expiresAt()));
            statement.setString(17, context.build().toString());
            statement.setString(18, event.actorId());
            statement.setString(19, event.reasonCode());
            statement.setObject(20, event.previousEventId());
            statement.executeUpdate();
        }
    }

    @Override
    public Optional<ScopedIdentity.Event> find(ScopedIdentity.Scope scope, Instant asOf) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            if (!schemaExists(connection)) return Optional.empty();
            try (PreparedStatement statement = connection.prepareStatement(FIND_SQL)) {
                for (int index = 1; index <= 3; index++) statement.setTimestamp(index, Timestamp.from(asOf));
                bindScope(statement, 4, scope);
                return readEvent(statement, scope);
            }
        } catch (SQLException error) { throw unavailable(error); }
    }

    private Optional<ScopedIdentity.Event> readEvent(PreparedStatement statement, ScopedIdentity.Scope scope) throws SQLException {
        try (ResultSet result = statement.executeQuery()) {
            if (!result.next()) return Optional.empty();
            ScopedIdentity.Event event = event(result);
            if (!event.scope().equals(scope)) throw new SQLException(INCONSISTENT_RECORD);
            return Optional.of(event);
        }
    }

    @Override
    public List<ScopedIdentity.Audit> audit(ScopedIdentity.Scope scope, int limit, Instant now) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            if (!schemaExists(connection)) return List.of();
                        try (PreparedStatement statement = connection.prepareStatement(AUDIT_SQL)) {
                bindScope(statement, 1, scope);
                statement.setTimestamp(3, Timestamp.from(now));
                statement.setInt(4, limit);
                List<ScopedIdentity.Audit> rows = new ArrayList<>();
                try (ResultSet result = statement.executeQuery()) {
                        while (result.next()) rows.add(new ScopedIdentity.Audit(UUID.fromString(result.getString(EVENT_ID)),
                            ScopedIdentity.Action.valueOf(result.getString(ACTION)), result.getString(ACTOR_REF),
                            result.getString(REASON_CODE), result.getTimestamp(RECORDED_AT).toInstant(),
                            result.getTimestamp(EXPIRES_AT).toInstant(), nullableUuid(result.getString(PREVIOUS_EVENT_ID))));
                }
                return List.copyOf(rows);
            }
        } catch (SQLException error) { throw unavailable(error); }
    }

    @Override
    public int purge(Set<ScopedIdentity.Grant> grants, Instant now, Instant cutoff) throws SQLException {
        return transaction(connection -> {
            if (!schemaExists(connection)) return 0;
            int removed = 0;
            for (var grant : grants.stream().sorted(Comparator.comparing(ScopedIdentityJdbcStore::grantKey)).toList()) {
                lock(connection, GRANT_LOCK_PREFIX + grantKey(grant));
                for (String sql : List.of(PURGE_EVENTS_SQL, PURGE_AUDIT_SQL)) {
                    try (PreparedStatement statement = connection.prepareStatement(sql)) {
                        statement.setString(1, grantKey(grant));
                        statement.setTimestamp(2, Timestamp.from(now));
                        statement.setTimestamp(3, Timestamp.from(cutoff));
                        int affected = statement.executeUpdate();
                        if (sql.startsWith(PURGE_EVENTS_PREFIX)) removed += affected;
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(PURGE_HEADS_SQL)) {
                    statement.setString(1, grantKey(grant));
                    statement.setTimestamp(2, Timestamp.from(now));
                    statement.executeUpdate();
                }
                                try (PreparedStatement statement = connection.prepareStatement(PURGE_SUBJECTS_SQL)) {
                    statement.setString(1, grant.customerId());
                    statement.executeUpdate();
                }
            }
            return removed;
        });
    }

    private static ScopedIdentity.Event event(ResultSet result) throws SQLException {
        try {
                var scope = new ScopedIdentity.Scope(result.getString(UPSTREAM_KEY), result.getString(EMBED_ID),
                    result.getString(CUSTOMER_ID), result.getString(SESSION_ID));
                ScopedIdentity.Subject subject = result.getString(SUBJECT_KEY) == null ? null
                    : new ScopedIdentity.Subject(result.getString(ISSUER), result.getString(SUBJECT_CUSTOMER_ID), result.getString(SUBJECT_ID));
            Map<String, String> context = new HashMap<>();
            try (var reader = Json.createReader(new StringReader(result.getString(CONTEXT_JSON)))) {
                var object = reader.readObject();
                for (String name : object.keySet()) context.put(name, object.getString(name));
            }
                Timestamp verified = result.getTimestamp(VERIFIED_AT);
                return new ScopedIdentity.Event(UUID.fromString(result.getString(EVENT_ID)), scope,
                    ScopedIdentity.Level.valueOf(result.getString(EVIDENCE_LEVEL)),
                    ScopedIdentity.Action.valueOf(result.getString(ACTION)), subject, result.getString(SOURCE),
                    result.getTimestamp(OBSERVED_AT).toInstant(), result.getTimestamp(RECORDED_AT).toInstant(),
                    verified == null ? null : verified.toInstant(), result.getTimestamp(EXPIRES_AT).toInstant(),
                    context, result.getString(ACTOR_REF), result.getString(REASON_CODE), nullableUuid(result.getString(PREVIOUS_EVENT_ID)));
            } catch (RuntimeException error) { throw new SQLException(INVALID_RECORD); }
    }

    private static UUID nullableUuid(String value) { return value == null ? null : UUID.fromString(value); }

    private static boolean schemaExists(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SCHEMA_EXISTS_SQL); ResultSet result = statement.executeQuery()) {
            return result.next() && result.getBoolean(1);
        }
    }

    private static void ensureSchema(Connection connection) throws SQLException {
        if (schemaExists(connection)) return;
        lock(connection, SCHEMA_LOCK);
        if (schemaExists(connection)) return;
        for (String sql : SCHEMA_SQL) {
            try (PreparedStatement statement = connection.prepareStatement(sql)) { statement.execute(); }
        }
    }

    private static void lock(Connection connection, String name) throws SQLException {
        long value = ByteBuffer.wrap(HexFormat.of().parseHex(key(name))).getLong();
        try (PreparedStatement statement = connection.prepareStatement(LOCK_SQL)) {
            statement.setLong(1, value);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) throw new ScopedIdentityService.BusyException();
            }
        }
    }

    private interface Work<Result> { Result run(Connection connection) throws SQLException; }

    private <Result> Result transaction(Work<Result> work) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            boolean owned = connection.getAutoCommit();
            Savepoint checkpoint = owned ? null : connection.setSavepoint();
            if (owned) connection.setAutoCommit(false);
            try {
                Result result = work.run(connection);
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
        } catch (SQLException error) { throw unavailable(error); }
    }

    private static void bindScope(PreparedStatement statement, int index, ScopedIdentity.Scope scope) throws SQLException {
        statement.setString(index, scopeKey(scope));
        statement.setString(index + 1, grantKey(scope.grant()));
    }

    static String scopeKey(ScopedIdentity.Scope scope) {
        return key(scope.upstreamKey(), scope.embedId(), scope.customerId(), scope.sessionId());
    }

    static String grantKey(ScopedIdentity.Grant grant) { return key(grant.upstreamKey(), grant.embedId(), grant.customerId()); }

    static String key(String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance(DIGEST_ALGORITHM);
            for (String value : values) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(DIGEST_REQUIRED); }
    }

    private static SQLException unavailable(SQLException error) {
        return new SQLException(STORAGE_UNAVAILABLE, error.getSQLState(), error.getErrorCode());
    }
}