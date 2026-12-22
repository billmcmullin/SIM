package com.sim.chatserver.web.admin;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import javax.sql.DataSource;
import com.sim.chatserver.util.ServerDiagnosticsLog;

final class HealthAlertJournal {
    enum NoticeKind { OFFLINE, RECOVERY }
    enum DeliveryOutcome { ACCEPTED, RETRYABLE, UNKNOWN }
    enum RestartOutcome { SUBMITTED, SKIPPED_CONFIG, FAILED_CONFIG, UNKNOWN }
    record Notice(UUID id, UUID incidentId, NoticeKind kind, Instant openedAt, Instant queuedAt,
                  Instant recoveredAt, int attempts, UUID claimToken) { }
    record Summary(long pendingNotifications, long notificationAttention, long rebootAttention, Instant observedAt) { }
    private record OperationalRecord(ServerDiagnosticsLog.Event code, UUID incident, UUID subject) { }

    private final DataSource dataSource;

    HealthAlertJournal(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    Summary summary(Instant now) throws SQLException {
        return transaction((connection, events) -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                      (SELECT count(*) FROM admin_health_notice WHERE state IN ('PENDING', 'RETRY', 'SENDING')) AS pending,
                      (SELECT count(*) FROM admin_health_notice WHERE state IN ('UNKNOWN', 'BLOCKED_CONFIG', 'EXHAUSTED')) AS notice_attention,
                      (SELECT count(*) FROM admin_health_action WHERE state <> 'SUBMITTED') AS reboot_attention
                    """); var rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("Health journal summary is unavailable");
                return new Summary(rows.getLong("pending"), rows.getLong("notice_attention"), rows.getLong("reboot_attention"), now);
            }
        });
    }

    void ensureTable() throws SQLException {
        List<String> definitions = List.of(
                """
                CREATE TABLE IF NOT EXISTS admin_health_incident (
                    id UUID PRIMARY KEY, opened_at TIMESTAMPTZ NOT NULL,
                    recovered_at TIMESTAMPTZ, state VARCHAR(16) NOT NULL,
                    last_status VARCHAR(32) NOT NULL,
                    CHECK (state IN ('OPEN', 'RECOVERED'))
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS admin_health_action (
                    id UUID PRIMARY KEY, incident_id UUID NOT NULL REFERENCES admin_health_incident(id),
                    kind VARCHAR(16) NOT NULL, state VARCHAR(32) NOT NULL,
                    claimed_at TIMESTAMPTZ NOT NULL, finished_at TIMESTAMPTZ,
                    target_region VARCHAR(64), target_instance VARCHAR(128),
                    UNIQUE (incident_id, kind), CHECK (kind = 'REBOOT'),
                    CHECK (state IN ('CLAIMED', 'SUBMITTED', 'SKIPPED_CONFIG', 'FAILED_CONFIG', 'UNKNOWN'))
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS admin_health_notice (
                    id UUID PRIMARY KEY, incident_id UUID NOT NULL REFERENCES admin_health_incident(id),
                    kind VARCHAR(16) NOT NULL, config_hash VARCHAR(64) NOT NULL,
                    state VARCHAR(32) NOT NULL, queued_at TIMESTAMPTZ NOT NULL,
                    next_attempt_at TIMESTAMPTZ NOT NULL, attempts INT NOT NULL DEFAULT 0,
                    claim_token UUID, lease_until TIMESTAMPTZ, accepted_at TIMESTAMPTZ,
                    CHECK (kind IN ('OFFLINE', 'RECOVERY')),
                    CHECK (state IN ('PENDING', 'RETRY', 'SENDING', 'ACCEPTED', 'UNKNOWN',
                                    'BLOCKED_CONFIG', 'EXHAUSTED', 'CANCELLED')),
                    CHECK (attempts BETWEEN 0 AND 5)
                )
                """,
                """
                CREATE INDEX IF NOT EXISTS admin_health_notice_due
                ON admin_health_notice (next_attempt_at) WHERE state IN ('PENDING', 'RETRY', 'SENDING')
                """,
                """
                CREATE TABLE IF NOT EXISTS admin_health_event (
                    id UUID PRIMARY KEY, incident_id UUID NOT NULL REFERENCES admin_health_incident(id),
                    subject_id UUID, occurred_at TIMESTAMPTZ NOT NULL, event_code VARCHAR(64) NOT NULL
                )
                """
        );
        transaction((connection, events) -> {
            for (String definition : definitions) {
                try (var statement = connection.prepareStatement(definition)) { statement.execute(); }
            }
            return null;
        });
    }

    static Instant canonicalTime(Instant value) {
        return value.truncatedTo(ChronoUnit.MICROS);
    }

    static UUID incidentId(Instant openedAt) {
        return UUID.nameUUIDFromBytes(("sim-health:" + canonicalTime(openedAt)).getBytes(StandardCharsets.UTF_8));
    }

    static String fingerprint(AutoEmailAlertConfig config) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : new String[]{config.getHealthRecipients(), config.getHealthSubject(),
                    config.getHealthMessage(), config.getHealthRunbookUrl(), config.getHealthRunbookAttachmentPath(),
                    config.getUpdatedAt() == null ? null : config.getUpdatedAt().toString()}) {
                byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Required notification fingerprint algorithm unavailable", failure);
        }
    }

    void observe(Instant openedAt, String status, Instant now) throws SQLException {
        if (!List.of("UP", "DOWN", "DISABLED", "UNKNOWN", "CONFIG_ERROR").contains(status)) {
            throw new IllegalArgumentException("Unsupported health observation");
        }
        UUID incident = incidentId(openedAt);
        transaction((connection, events) -> {
            execute(connection, """
                    INSERT INTO admin_health_incident(id, opened_at, state, last_status)
                    VALUES (?, ?, 'OPEN', 'UNKNOWN') ON CONFLICT (id) DO NOTHING
                    """, incident, canonicalTime(openedAt));
            try (var statement = connection.prepareStatement("SELECT state, last_status FROM admin_health_incident WHERE id = ? FOR NO KEY UPDATE")) {
                statement.setObject(1, incident);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Health incident is unavailable");
                    if ("RECOVERED".equals(rows.getString("state")) && !"UP".equals(status)) {
                        throw new SQLException("Recovered incident cannot be reopened; reconcile monitor state");
                    }
                    if (!status.equals(rows.getString("last_status"))) {
                        execute(connection, """
                                UPDATE admin_health_incident SET last_status = ?,
                                    state = CASE WHEN ? = 'UP' THEN 'RECOVERED' ELSE state END,
                                    recovered_at = CASE WHEN ? = 'UP' THEN COALESCE(recovered_at, ?) ELSE recovered_at END
                                WHERE id = ?
                                """, status, status, status, now, incident);
                        event(connection, events, incident, null, now, "OBSERVED_" + status);
                    }
                }
            }
            if ("UP".equals(status)) {
                int cancelled = execute(connection, """
                        UPDATE admin_health_notice SET state = 'CANCELLED'
                        WHERE incident_id = ? AND kind = 'OFFLINE' AND state IN ('PENDING', 'RETRY')
                        """, incident);
                if (cancelled > 0) event(connection, events, incident, null, now, "STALE_OFFLINE_CANCELLED");
            }
            return null;
        });
    }

    void enqueue(Instant openedAt, NoticeKind kind, String configHash, Instant now, int resendSeconds) throws SQLException {
        UUID incident = incidentId(openedAt);
        transaction((connection, events) -> {
            try (var statement = connection.prepareStatement("SELECT state FROM admin_health_incident WHERE id = ? FOR NO KEY UPDATE")) {
                statement.setObject(1, incident);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Notification incident is unavailable");
                    String expected = kind == NoticeKind.OFFLINE ? "OPEN" : "RECOVERED";
                    if (!expected.equals(rows.getString("state"))) throw new SQLException("Notification incident state changed");
                }
            }
            try (var statement = connection.prepareStatement("""
                    SELECT state, accepted_at FROM admin_health_notice
                    WHERE incident_id = ? AND kind = ? ORDER BY queued_at DESC, id DESC LIMIT 1
                    """)) {
                statement.setObject(1, incident);
                statement.setString(2, kind.name());
                try (var rows = statement.executeQuery()) {
                    if (rows.next()) {
                        if (kind == NoticeKind.RECOVERY || !"ACCEPTED".equals(rows.getString("state"))) return null;
                        Instant accepted = instant(rows, "accepted_at");
                        if (accepted == null || now.isBefore(accepted.plusSeconds(Math.max(30, resendSeconds)))) return null;
                    }
                }
            }
            try (var statement = connection.prepareStatement("""
                    SELECT count(*) AS total FROM admin_health_notice
                    WHERE state NOT IN ('ACCEPTED', 'CANCELLED')
                    """)) {
                try (var rows = statement.executeQuery()) {
                    if (!rows.next() || rows.getInt("total") >= 1000) throw new SQLException("Health notification backlog requires attention");
                }
            }
            UUID notification = UUID.randomUUID();
            execute(connection, """
                    INSERT INTO admin_health_notice(id, incident_id, kind, config_hash, state, queued_at, next_attempt_at)
                    VALUES (?, ?, ?, ?, 'PENDING', ?, ?)
                    """, notification, incident, kind.name(), configHash, now, now);
            event(connection, events, incident, notification, now, "NOTICE_QUEUED_" + kind.name());
            return null;
        });
    }

    boolean mayNeedRecovery(Instant openedAt) throws SQLException {
        return transaction((connection, events) -> {
            try (var statement = connection.prepareStatement("""
                    SELECT id FROM admin_health_notice WHERE incident_id = ? AND kind = 'OFFLINE'
                    AND state IN ('ACCEPTED', 'SENDING', 'UNKNOWN') LIMIT 1
                    """)) {
                statement.setObject(1, incidentId(openedAt));
                try (var rows = statement.executeQuery()) { return rows.next(); }
            }
        });
    }

    Notice claimNext(String configHash, Instant now) throws SQLException {
        return transaction((connection, events) -> {
            try (var statement = connection.prepareStatement("""
                    SELECT notice.*, incident.opened_at, incident.recovered_at
                    FROM admin_health_notice notice JOIN admin_health_incident incident ON incident.id = notice.incident_id
                    WHERE (notice.state IN ('PENDING', 'RETRY') AND notice.next_attempt_at <= ?)
                       OR (notice.state = 'SENDING' AND notice.lease_until <= ?)
                    ORDER BY notice.queued_at, notice.id LIMIT 1 FOR UPDATE OF notice SKIP LOCKED
                    """)) {
                statement.setObject(1, utc(now));
                statement.setObject(2, utc(now));
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return null;
                    UUID notification = rows.getObject("id", UUID.class);
                    UUID incident = rows.getObject("incident_id", UUID.class);
                    if ("SENDING".equals(rows.getString("state"))) {
                        execute(connection, "UPDATE admin_health_notice SET state = 'UNKNOWN' WHERE id = ?", notification);
                        event(connection, events, incident, notification, now, "NOTICE_INTERRUPTED_UNKNOWN");
                        return null;
                    }
                    if (!configHash.equals(rows.getString("config_hash"))) {
                        execute(connection, "UPDATE admin_health_notice SET state = 'BLOCKED_CONFIG' WHERE id = ?", notification);
                        event(connection, events, incident, notification, now, "NOTICE_CONFIG_CHANGED");
                        return null;
                    }
                    int attempts = rows.getInt("attempts") + 1;
                    UUID token = UUID.randomUUID();
                    execute(connection, """
                            UPDATE admin_health_notice SET state = 'SENDING', attempts = ?, claim_token = ?, lease_until = ? WHERE id = ?
                            """, attempts, token, now.plusSeconds(600), notification);
                    event(connection, events, incident, notification, now, "NOTICE_SEND_CLAIMED");
                    return new Notice(notification, incident, NoticeKind.valueOf(rows.getString("kind")),
                            instant(rows, "opened_at"), instant(rows, "queued_at"), instant(rows, "recovered_at"), attempts, token);
                }
            }
        });
    }

    void completeNotice(Notice notice, DeliveryOutcome outcome, Instant now) throws SQLException {
        transaction((connection, events) -> {
            String state = outcome == DeliveryOutcome.RETRYABLE
                    ? notice.attempts() >= 5 ? "EXHAUSTED" : "RETRY" : outcome.name();
            Instant next = now.plusSeconds(Math.min(3600L, 60L << Math.min(4, notice.attempts() - 1)));
            int changed = execute(connection, """
                    UPDATE admin_health_notice SET state = ?, next_attempt_at = ?,
                        accepted_at = CASE WHEN ? = 'ACCEPTED' THEN ? ELSE accepted_at END, lease_until = NULL
                    WHERE id = ? AND state = 'SENDING' AND claim_token = ?
                    """, state, next, state, now, notice.id(), notice.claimToken());
            if (changed != 1) throw new SQLException("Notification claim is no longer owned");
            event(connection, events, notice.incidentId(), notice.id(), now, "NOTICE_" + state);
            return null;
        });
    }

    UUID claimRestart(Instant openedAt, Instant now) throws SQLException {
        return transaction((connection, events) -> {
            UUID action = UUID.randomUUID();
            int changed = execute(connection, """
                    INSERT INTO admin_health_action(id, incident_id, kind, state, claimed_at)
                    SELECT ?, id, 'REBOOT', 'CLAIMED', ? FROM admin_health_incident
                    WHERE id = ? AND state = 'OPEN' FOR NO KEY UPDATE
                    ON CONFLICT (incident_id, kind) DO NOTHING
                    """, action, now, incidentId(openedAt));
            if (changed == 0) return null;
            event(connection, events, incidentId(openedAt), action, now, "REBOOT_CLAIMED");
            return action;
        });
    }

    void recordRestartTarget(UUID action, String region, String instance, Instant now) throws SQLException {
        transaction((connection, events) -> {
            if (region.length() > 64 || instance.length() > 128) throw new SQLException("Invalid reboot target metadata");
            if (execute(connection, "UPDATE admin_health_action SET target_region = ?, target_instance = ? WHERE id = ? AND state = 'CLAIMED'",
                    region, instance, action) != 1) throw new SQLException("Reboot claim is unavailable");
            return null;
        });
    }

    void completeRestart(UUID action, RestartOutcome outcome, Instant now) throws SQLException {
        transaction((connection, events) -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE admin_health_action SET state = ?, finished_at = ?
                    WHERE id = ? AND state = 'CLAIMED' RETURNING incident_id
                    """)) {
                statement.setString(1, outcome.name());
                statement.setObject(2, utc(now));
                statement.setObject(3, action);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Reboot claim is no longer owned");
                    event(connection, events, rows.getObject("incident_id", UUID.class), action, now, "REBOOT_" + outcome.name());
                }
            }
            return null;
        });
    }

    private static void event(Connection connection, List<OperationalRecord> events,
                              UUID incident, UUID subject, Instant now, String code) throws SQLException {
        execute(connection, """
                INSERT INTO admin_health_event(id, incident_id, subject_id, occurred_at, event_code) VALUES (?, ?, ?, ?, ?)
                """, UUID.randomUUID(), incident, subject, now, code);
            events.add(new OperationalRecord(ServerDiagnosticsLog.Event.valueOf(code), incident, subject));
    }

    private static int execute(Connection connection, String sql, Object... parameters) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                Object value = parameters[index];
                statement.setObject(index + 1, value instanceof Instant instant ? utc(instant) : value);
            }
            return statement.executeUpdate();
        }
    }

    private static OffsetDateTime utc(Instant value) { return value.atOffset(ZoneOffset.UTC); }

    private static Instant instant(ResultSet rows, String column) throws SQLException {
        OffsetDateTime value = rows.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    @FunctionalInterface
    private interface Transaction<T> { T run(Connection connection, List<OperationalRecord> events) throws SQLException; }

    private <T> T transaction(Transaction<T> work) throws SQLException {
        List<OperationalRecord> events = new ArrayList<>();
        T result;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                result = work.run(connection, events);
                connection.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                try { connection.rollback(); }
                catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            }
        }
        for (OperationalRecord event : events) {
            try { ServerDiagnosticsLog.operational(event.code(), event.incident(), event.subject()); }
            catch (RuntimeException ignored) { }
        }
        return result;
    }
}