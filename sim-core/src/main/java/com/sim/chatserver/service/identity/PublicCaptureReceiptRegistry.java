package com.sim.chatserver.service.identity;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;

public final class PublicCaptureReceiptRegistry implements PublicInteractionService.TransactionalCaptureVerifier {
    private static final String TEXT_INVALID_CAPTURE_VISITOR = "Invalid capture visitor";
    private static final String TEXT_CAPTUREVISITOR_ANONYMOUS_REDACTED = "CaptureVisitor[anonymous,redacted]";
    private static final String FIELD_SIM_CAPTURE_VISITORS = "sim_capture_visitors";
    private static final String SQL_INSERT_INTO_SIM_CAPTURE_VISITORS_SITE_KEY_VISITOR_ID_ISSUED_AT_E = "INSERT INTO sim_capture_visitors(site_key,visitor_id,issued_at,expires_at) VALUES(?,?,?,?)";
    private static final String FIELD_SIM_CAPTURE_RECEIPTS = "sim_capture_receipts";
    private static final String SQL_INSERT_INTO_SIM_CAPTURE_RECEIPTS_SITE_KEY_EVENT_ID_VISITOR_ID_TO = "INSERT INTO sim_capture_receipts(site_key,event_id,visitor_id,token_hash,binding,issued_at,expires_at) VALUES(?,?,?,?,?,?,?)";
    private static final String SQL_UPDATE_SIM_CAPTURE_VISITORS_SET_REVOKED_TRUE_WHERE_SITE_KEY_AND = "UPDATE sim_capture_visitors SET revoked=TRUE WHERE site_key=? AND visitor_id=?";
    private static final String SQL_DELETE_FROM_SIM_CAPTURE_RECEIPTS_WHERE_SITE_KEY_AND_VISITOR_ID = "DELETE FROM sim_capture_receipts WHERE site_key=? AND visitor_id=?";
    private static final String DIGEST_PATTERN = com.sim.chatserver.util.CommonLiteralConstants.REGEX_SHA256_HEX;
    private static final String TEXT_SIM_CAPTURE_SITE = "sim-capture-site:";
    private static final String SQL_INSERT_INTO_SIM_CAPTURE_CLOCKS_SITE_KEY_HIGH_WATER_VALUES_ON_CON = "INSERT INTO sim_capture_clocks(site_key,high_water) VALUES(?,?) ON CONFLICT DO NOTHING";
    private static final String SQL_UPDATE_SIM_CAPTURE_CLOCKS_SET_HIGH_WATER_WHERE_SITE_KEY = "UPDATE sim_capture_clocks SET high_water=? WHERE site_key=?";
    private static final String SQL_DELETE_FROM_SIM_CAPTURE_VISITORS_WHERE_SITE_KEY_AND_EXPIRES_AT = "DELETE FROM sim_capture_visitors WHERE site_key=? AND expires_at<=?";
    private static final String TEXT_CAPTURE_RECEIPT_STORAGE_UNAVAILABLE = "Capture receipt storage unavailable";
    private static final String SQL_SELECT_COUNT_FROM_SIM_CAPTURE_VISITORS_WHERE_SITE_KEY = "SELECT count(*) FROM sim_capture_visitors WHERE site_key=?";
    private static final String SQL_SELECT_COUNT_FROM_SIM_CAPTURE_RECEIPTS_WHERE_SITE_KEY = "SELECT count(*) FROM sim_capture_receipts WHERE site_key=?";
    private static final String TEXT_SIM_CAPTURE_SCHEMA_V1 = "sim-capture-schema-v1";
    private static final String TEXT_CAPTURE_RECEIPT_V1 = "capture-receipt-v1";
    private static final String TEXT_PUBLICCAPTURERECEIPTREGISTRY_REDACTED = "PublicCaptureReceiptRegistry[redacted]";

    private static final String DENIED = "Capture receipt unavailable or not authorized";
    private static final Duration VISITOR_LIFETIME = Duration.ofDays(180);
    private static final Duration RECEIPT_LIFETIME = Duration.ofMinutes(5);
    private static final String TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
    private static final String VISITOR_SQL = "SELECT issued_at,expires_at,revoked FROM sim_capture_visitors WHERE site_key=? AND visitor_id=?";
    private static final String EXISTS_SQL = "SELECT to_regclass('sim_capture_visitors') IS NOT NULL AND to_regclass('sim_capture_receipts') IS NOT NULL AND to_regclass('sim_capture_clocks') IS NOT NULL";
    private static final String CREATE_VISITORS = """
            CREATE TABLE IF NOT EXISTS sim_capture_visitors (
                site_key CHAR(64) NOT NULL, visitor_id UUID NOT NULL,
                issued_at TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ NOT NULL,
                revoked BOOLEAN NOT NULL DEFAULT FALSE,
                PRIMARY KEY(site_key,visitor_id),
                CHECK(expires_at > issued_at AND expires_at <= issued_at + interval '15552000 seconds')
            )
            """;
    private static final String CREATE_RECEIPTS = """
            CREATE TABLE IF NOT EXISTS sim_capture_receipts (
                site_key CHAR(64) NOT NULL, event_id UUID NOT NULL, visitor_id UUID NOT NULL,
                token_hash CHAR(64) NOT NULL UNIQUE, binding CHAR(64) NOT NULL,
                issued_at TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ NOT NULL,
                PRIMARY KEY(site_key,event_id),
                FOREIGN KEY(site_key,visitor_id) REFERENCES sim_capture_visitors(site_key,visitor_id) ON DELETE CASCADE,
                CHECK(expires_at > issued_at AND expires_at <= issued_at + interval '300 seconds')
            )
            """;
    private static final String CREATE_CLOCKS = """
            CREATE TABLE IF NOT EXISTS sim_capture_clocks (
                site_key CHAR(64) PRIMARY KEY, high_water TIMESTAMPTZ NOT NULL
            )
            """;
    private static final List<String> SCHEMA_STATEMENTS = List.of(CREATE_VISITORS, CREATE_RECEIPTS, CREATE_CLOCKS);

    public record Visitor(UUID id, Instant issuedAt, Instant expiresAt) {
        public Visitor {
            id = Objects.requireNonNull(id);
            issuedAt = Objects.requireNonNull(issuedAt);
            expiresAt = Objects.requireNonNull(expiresAt);
            if (id.version() != 4 || id.variant() != 2 || !expiresAt.isAfter(issuedAt)
                    || Duration.between(issuedAt, expiresAt).compareTo(VISITOR_LIFETIME) > 0) {
                throw new IllegalArgumentException(TEXT_INVALID_CAPTURE_VISITOR);
            }
        }
        @Override public String toString() { return TEXT_CAPTUREVISITOR_ANONYMOUS_REDACTED; }
    }

    @FunctionalInterface
    private interface Operation<Result> {
        Result execute(Connection connection, Instant now) throws SQLException;
    }

    private final DataSource dataSource;
    private final PublicInteractionService.Policy policy;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public PublicCaptureReceiptRegistry(DataSource dataSource, PublicInteractionService.Policy policy, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.policy = Objects.requireNonNull(policy);
        this.clock = Objects.requireNonNull(clock);
    }

    public Visitor register(ScopedIdentity.Access backend, String siteId) throws SQLException {
        var site = backendSite(backend, siteId);
        return required(transaction(site, (connection, now) -> {
            if (count(connection, FIELD_SIM_CAPTURE_VISITORS, site.key()) >= site.limits().maximumStoredEvents()) return null;
            var visitor = new Visitor(UUID.randomUUID(), now, now.plus(VISITOR_LIFETIME));
            update(connection, SQL_INSERT_INTO_SIM_CAPTURE_VISITORS_SITE_KEY_VISITOR_ID_ISSUED_AT_E,
                    site.key(), visitor.id(), visitor.issuedAt(), visitor.expiresAt());
            return visitor;
        }));
    }

    public String issue(ScopedIdentity.Access backend, String siteId, PublicInteractionService.Request request) throws SQLException {
        var site = backendSite(backend, siteId);
        if (request == null) throw denied();
        try { site.validate(request.context()); }
        catch (IllegalArgumentException | SecurityException failure) { throw denied(); }
        return required(transaction(site, (connection, now) -> {
            Visitor visitor = visitor(connection, site.key(), request.visitorId(), now);
            if (visitor == null || reserved(connection, site.key(), request.eventId())
                    || count(connection, FIELD_SIM_CAPTURE_RECEIPTS, site.key()) >= site.limits().maximumStoredEvents()) return null;
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            Instant expiry = now.plus(RECEIPT_LIFETIME);
            if (expiry.isAfter(visitor.expiresAt())) expiry = visitor.expiresAt();
            var input = new PublicInteractionService.ConsentInput(site.id(), site.origin(), site.grant(), request.eventId(),
                    request.visitorId(), request.sessionId(), PublicInteractionService.digest(site.key(), request), token, now);
            var approval = PublicInteractionService.CaptureApproval.forInput(input, visitor.issuedAt(), visitor.expiresAt(), now, expiry);
            update(connection, SQL_INSERT_INTO_SIM_CAPTURE_RECEIPTS_SITE_KEY_EVENT_ID_VISITOR_ID_TO,
                    site.key(), request.eventId(), visitor.id(), tokenHash(token), approval.binding(), now, expiry);
            return token;
        }));
    }

    public void revoke(ScopedIdentity.Access backend, String siteId, UUID visitorId) throws SQLException {
        var site = backendSite(backend, siteId);
        if (visitorId == null) throw denied();
        transaction(site, (connection, now) -> {
            update(connection, SQL_UPDATE_SIM_CAPTURE_VISITORS_SET_REVOKED_TRUE_WHERE_SITE_KEY_AND, site.key(), visitorId);
            update(connection, SQL_DELETE_FROM_SIM_CAPTURE_RECEIPTS_WHERE_SITE_KEY_AND_VISITOR_ID, site.key(), visitorId);
            return Boolean.TRUE;
        });
    }

    @Override public PublicInteractionService.CaptureApproval authorize(PublicInteractionService.ConsentInput input) {
        var site = validatedSite(input);
        try {
            return required(transaction(site, (connection, now) -> currentApproval(connection, site, input, now)));
        } catch (SQLException failure) { throw denied(); }
    }

    @Override public PublicInteractionService.Result capture(DataSource expectedDataSource,
            PublicInteractionService.ConsentInput input, PublicInteractionService.CaptureWrite write) throws SQLException {
        if (expectedDataSource != dataSource) throw denied();
        Objects.requireNonNull(write);
        var site = validatedSite(input);
        return required(transaction(site, (connection, now) -> {
            var approval = currentApproval(connection, site, input, now);
            return approval == null ? null : write.insert(connection, approval);
        }));
    }

    private PublicInteractionService.Site validatedSite(PublicInteractionService.ConsentInput input) {
        if (input == null || input.receipt() == null || !input.receipt().matches(TOKEN_PATTERN)
                || input.digest() == null || !input.digest().matches(DIGEST_PATTERN) || input.now() == null) throw denied();
        var site = site(input.siteId());
        if (!site.origin().equals(input.origin()) || !site.grant().equals(input.grant())) throw denied();
        try {
            new PublicInteractionService.Request(input.eventId(), input.visitorId(), input.sessionId(), input.receipt(), Map.of());
        } catch (IllegalArgumentException | NullPointerException failure) { throw denied(); }
        return site;
    }

    private PublicInteractionService.CaptureApproval currentApproval(Connection connection, PublicInteractionService.Site site,
            PublicInteractionService.ConsentInput input, Instant transactionTime) throws SQLException {
        var approval = approval(connection, site, input, transactionTime);
        Instant verifiedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (verifiedAt.isBefore(transactionTime)) return null;
        update(connection, SQL_UPDATE_SIM_CAPTURE_CLOCKS_SET_HIGH_WATER_WHERE_SITE_KEY, verifiedAt, site.key());
        if (approval == null || verifiedAt.isBefore(approval.visitorIssuedAt()) || !verifiedAt.isBefore(approval.visitorExpiresAt())
                || verifiedAt.isBefore(approval.receiptIssuedAt()) || !verifiedAt.isBefore(approval.receiptExpiresAt())) return null;
        return approval;
    }

    private static PublicInteractionService.CaptureApproval approval(Connection connection, PublicInteractionService.Site site,
            PublicInteractionService.ConsentInput input, Instant now) throws SQLException {
        Visitor visitor = visitor(connection, site.key(), input.visitorId(), now);
        if (visitor == null) return null;
        try (var statement = prepare(connection,
                "SELECT binding,issued_at,expires_at FROM sim_capture_receipts WHERE site_key=? AND event_id=? AND visitor_id=? AND token_hash=?",
                site.key(), input.eventId(), visitor.id(), tokenHash(input.receipt())); var rows = statement.executeQuery()) {
            if (!rows.next()) return null;
            Instant issued = rows.getTimestamp(2).toInstant();
            Instant expires = rows.getTimestamp(3).toInstant();
            if (now.isBefore(issued) || !now.isBefore(expires)) return null;
            var approval = PublicInteractionService.CaptureApproval.forInput(input, visitor.issuedAt(), visitor.expiresAt(), issued, expires);
            return approval.binding().equals(rows.getString(1)) ? approval : null;
        }
    }

    private PublicInteractionService.Site backendSite(ScopedIdentity.Access backend, String siteId) {
        var site = site(siteId);
        if (backend == null || backend.role() != ScopedIdentity.Role.INTEGRATION
                || !site.grant().customerId().equals(backend.customerId())) throw denied();
        return site;
    }

    private PublicInteractionService.Site site(String siteId) {
        if (!policy.enabled() || siteId == null) throw denied();
        var site = policy.sites().get(siteId);
        if (site == null) throw denied();
        return site;
    }

    private <Result> Result transaction(PublicInteractionService.Site site, Operation<Result> operation) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.getAutoCommit()) throw denied();
            connection.setAutoCommit(false);
            boolean completed = false;
            try {
                ensureSchema(connection);
                lock(connection, TEXT_SIM_CAPTURE_SITE + site.key());
                Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
                update(connection, SQL_INSERT_INTO_SIM_CAPTURE_CLOCKS_SITE_KEY_HIGH_WATER_VALUES_ON_CON, site.key(), now);
                try (var statement = prepare(connection, "SELECT high_water FROM sim_capture_clocks WHERE site_key=?", site.key());
                        var rows = statement.executeQuery()) {
                    if (!rows.next() || now.isBefore(rows.getTimestamp(1).toInstant())) throw denied();
                }
                update(connection, SQL_UPDATE_SIM_CAPTURE_CLOCKS_SET_HIGH_WATER_WHERE_SITE_KEY, now, site.key());
                update(connection, SQL_DELETE_FROM_SIM_CAPTURE_VISITORS_WHERE_SITE_KEY_AND_EXPIRES_AT, site.key(), now);
                Result result = operation.execute(connection, now);
                connection.commit();
                completed = true;
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                    completed = true;
                } catch (SQLException rollbackFailure) {
                    connection.abort(Runnable::run);
                    throw rollbackFailure;
                }
                throw failure;
            } finally { if (completed) connection.setAutoCommit(true); }
        } catch (SQLException failure) {
            throw new SQLException(TEXT_CAPTURE_RECEIPT_STORAGE_UNAVAILABLE, failure.getSQLState(), failure.getErrorCode());
        }
    }

    private static Visitor visitor(Connection connection, String siteKey, UUID visitorId, Instant now) throws SQLException {
        try (var statement = prepare(connection, VISITOR_SQL, siteKey, visitorId); var rows = statement.executeQuery()) {
            if (!rows.next() || rows.getBoolean(3)) return null;
            Instant issued = rows.getTimestamp(1).toInstant();
            Instant expires = rows.getTimestamp(2).toInstant();
            return now.isBefore(issued) || !now.isBefore(expires) ? null : new Visitor(visitorId, issued, expires);
        }
    }

    private static boolean reserved(Connection connection, String siteKey, UUID eventId) throws SQLException {
        try (var statement = prepare(connection, "SELECT 1 FROM sim_capture_receipts WHERE site_key=? AND event_id=?", siteKey, eventId);
                var rows = statement.executeQuery()) { return rows.next(); }
    }

    private static long count(Connection connection, String table, String siteKey) throws SQLException {
        String sql = FIELD_SIM_CAPTURE_VISITORS.equals(table) ? SQL_SELECT_COUNT_FROM_SIM_CAPTURE_VISITORS_WHERE_SITE_KEY
                : SQL_SELECT_COUNT_FROM_SIM_CAPTURE_RECEIPTS_WHERE_SITE_KEY;
        try (var statement = prepare(connection, sql, siteKey); var rows = statement.executeQuery()) {
            if (!rows.next()) throw denied();
            return rows.getLong(1);
        }
    }

    private static void ensureSchema(Connection connection) throws SQLException {
        if (exists(connection)) return;
        lock(connection, TEXT_SIM_CAPTURE_SCHEMA_V1);
        if (exists(connection)) return;
        for (String sql : SCHEMA_STATEMENTS) {
            try (var statement = prepare(connection, sql)) { statement.execute(); }
        }
    }

    private static boolean exists(Connection connection) throws SQLException {
        try (var statement = prepare(connection, EXISTS_SQL); var rows = statement.executeQuery()) {
            return rows.next() && rows.getBoolean(1);
        }
    }

    private static void lock(Connection connection, String key) throws SQLException {
        long lockKey = ByteBuffer.wrap(HexFormat.of().parseHex(ScopedIdentityJdbcStore.key(key))).getLong();
        try (var statement = prepare(connection, "SELECT pg_try_advisory_xact_lock(?)", lockKey); var rows = statement.executeQuery()) {
            if (!rows.next() || !rows.getBoolean(1)) throw denied();
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(3);
            for (int index = 0; index < values.length; index++) {
                Object value = values[index];
                statement.setObject(index + 1, value instanceof Instant instant ? Timestamp.from(instant) : value);
            }
            return statement;
        } catch (SQLException | RuntimeException failure) {
            statement.close();
            throw failure;
        }
    }

    private static void update(Connection connection, String sql, Object... values) throws SQLException {
        try (var statement = prepare(connection, sql, values)) { statement.executeUpdate(); }
    }

    private static String tokenHash(String token) { return ScopedIdentityJdbcStore.key(TEXT_CAPTURE_RECEIPT_V1, token); }
    private static <Result> Result required(Result result) { if (result == null) throw denied(); return result; }
    private static SecurityException denied() { return new SecurityException(DENIED); }
    @Override public String toString() { return TEXT_PUBLICCAPTURERECEIPTREGISTRY_REDACTED; }
}