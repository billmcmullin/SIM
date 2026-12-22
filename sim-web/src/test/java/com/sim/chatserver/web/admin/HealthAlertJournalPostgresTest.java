package com.sim.chatserver.web.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HealthAlertJournalPostgresTest {
    private static final Instant NOW = Instant.parse("2026-12-17T12:00:00Z");
    private static final String HASH = "a".repeat(64);
    private String schema;
    private String url;
    private String user;
    private String password;
    private DataSource dataSource;
    private HealthAlertJournal journal;

    @BeforeEach
    void createOwnedSchemaOnlyInADisposableDatabase() throws Exception {
        String database = System.getenv("DB_NAME");
        Assumptions.assumeTrue(database != null && database.matches("sim_(?:phase3|ida)_[0-9a-f]{32}"),
                "Requires the owned disposable database validation runner");
        assertEquals("127.0.0.1", System.getenv("DB_HOST"));
        String port = System.getenv("DB_PORT");
        assertTrue(port != null && port.matches("[0-9]{1,5}"));
        url = "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
        user = System.getenv("DB_USER");
        password = System.getenv("DB_PASSWORD");
        schema = "ida_health_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenAnswer(invocation -> open());
        journal = new HealthAlertJournal(dataSource);
        journal.ensureTable();
        journal.observe(NOW, "DOWN", NOW);
    }

    @AfterEach
    void removeOnlyTheOwnedSchema() throws Exception {
        if (schema == null) return;
        assertTrue(schema.matches("ida_health_[0-9a-f]{32}"));
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    void committedRebootClaimSurvivesAFileSinkFaultWithoutReplay() throws Exception {
        try (var logging = org.mockito.Mockito.mockStatic(com.sim.chatserver.util.ServerDiagnosticsLog.class)) {
            logging.when(() -> com.sim.chatserver.util.ServerDiagnosticsLog.operational(
                    org.mockito.ArgumentMatchers.any(com.sim.chatserver.util.ServerDiagnosticsLog.Event.class),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new IllegalStateException("synthetic file sink failure"));
            assertNotNull(journal.claimRestart(NOW, NOW));
            assertNull(new HealthAlertJournal(dataSource).claimRestart(NOW, NOW.plusSeconds(1)));
            assertEquals(1, count("admin_health_action"));
        }
    }

    @Test
    void durableOutageAnchorSurvivesStoreRestartAndTimestampPrecisionRoundTrip() throws Exception {
        try (var connection = open(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE admin_auto_email_alert_config(id INT PRIMARY KEY, health_enabled BOOLEAN,
                        health_offline_since TIMESTAMP, health_last_status VARCHAR(32), health_last_checked_at TIMESTAMP)
                    """);
            statement.execute("INSERT INTO admin_auto_email_alert_config(id, health_enabled) VALUES (1, TRUE)");
        }
        var store = new AutoEmailAlertConfigStore(dataSource);
        Instant observed = NOW.plusNanos(123456789);
        Instant anchored = store.beginHealthIncident(observed);
        assertEquals(HealthAlertJournal.canonicalTime(observed), anchored);
        assertEquals(anchored, new AutoEmailAlertConfigStore(dataSource).beginHealthIncident(NOW.plusSeconds(60)));
        try (var connection = open(); var statement = connection.createStatement()) {
            statement.execute("UPDATE admin_auto_email_alert_config SET health_enabled = FALSE");
        }
        assertThrows(SQLException.class, () -> store.beginHealthIncident(NOW.plusSeconds(120)));
    }

    @Test
    void acceptedOutageIsDeduplicatedAcrossStoreInstancesAndRespectsResendSpacing() throws Exception {
        journal.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW, 60);
        var restarted = new HealthAlertJournal(dataSource);
        restarted.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW.plusSeconds(1), 60);
        assertEquals(1, count("admin_health_notice"));
        var notice = restarted.claimNext(HASH, NOW);
        assertNotNull(notice);
        restarted.completeNotice(notice, HealthAlertJournal.DeliveryOutcome.ACCEPTED, NOW);
        restarted.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW.plusSeconds(59), 60);
        assertEquals(1, count("admin_health_notice"));
        restarted.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW.plusSeconds(60), 60);
        assertEquals(2, count("admin_health_notice"));
    }

    @Test
    void auditFailureRollsBackTheOutboxInsert() throws Exception {
        try (var connection = open(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION reject_health_event() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'synthetic audit failure'; END $$
                    """);
            statement.execute("CREATE TRIGGER reject_health_event BEFORE INSERT ON admin_health_event FOR EACH ROW EXECUTE FUNCTION reject_health_event()");
        }
        assertThrows(SQLException.class, () -> journal.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW, 60));
        assertEquals(0, count("admin_health_notice"));
    }

    @Test
    void concurrentWorkersCanClaimOnlyOneRebootPerIncident() throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { assertTrue(start.await(3, TimeUnit.SECONDS)); return journal.claimRestart(NOW, NOW); });
            var second = executor.submit(() -> { assertTrue(start.await(3, TimeUnit.SECONDS)); return new HealthAlertJournal(dataSource).claimRestart(NOW, NOW); });
            start.countDown();
            UUID firstClaim = first.get(5, TimeUnit.SECONDS);
            UUID secondClaim = second.get(5, TimeUnit.SECONDS);
            assertNotEquals(firstClaim == null, secondClaim == null);
        }
        assertEquals(1, count("admin_health_action"));
        assertEquals("CLAIMED", text("SELECT state FROM admin_health_action"));
    }

    @Test
    void interruptedSendIsUnknownAndIsNeverAutomaticallyReplayed() throws Exception {
        journal.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW, 60);
        var interrupted = journal.claimNext(HASH, NOW);
        assertNotNull(interrupted);
        var restarted = new HealthAlertJournal(dataSource);
        assertNull(restarted.claimNext(HASH, NOW.plusSeconds(601)));
        assertEquals("UNKNOWN", text("SELECT state FROM admin_health_notice"));
        assertEquals(1, restarted.summary(NOW.plusSeconds(601)).notificationAttention());
        assertNull(restarted.claimNext(HASH, NOW.plusSeconds(1200)));
        restarted.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW.plusSeconds(1200), 60);
        assertEquals(1, count("admin_health_notice"));
        assertThrows(SQLException.class, () -> restarted.completeNotice(interrupted, HealthAlertJournal.DeliveryOutcome.ACCEPTED, NOW.plusSeconds(1201)));
    }

    @Test
    void definitelyUnsentNotificationsRetryWithBackoffAndStopAfterFiveClaims() throws Exception {
        journal.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW, 60);
        Instant due = NOW;
        for (int attempt = 1; attempt <= 5; attempt++) {
            var notice = journal.claimNext(HASH, due);
            assertNotNull(notice);
            assertEquals(attempt, notice.attempts());
            journal.completeNotice(notice, HealthAlertJournal.DeliveryOutcome.RETRYABLE, due);
            if (attempt < 5) {
                Instant next = due.plusSeconds(60L << (attempt - 1));
                assertNull(journal.claimNext(HASH, next.minusSeconds(1)));
                due = next;
            }
        }
        assertEquals("EXHAUSTED", text("SELECT state FROM admin_health_notice"));
        assertNull(journal.claimNext(HASH, due.plusSeconds(86400)));
    }

    @Test
    void changedNotificationConfigurationIsBlockedBeforeSending() throws Exception {
        journal.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW, 60);
        assertNull(journal.claimNext("b".repeat(64), NOW));
        assertEquals("BLOCKED_CONFIG", text("SELECT state FROM admin_health_notice"));
        assertNull(journal.claimNext(HASH, NOW.plusSeconds(60)));
    }

    @Test
    void recoveryCancelsStaleOfflineMailAndItsOwnRetrySurvivesStateClearing() throws Exception {
        journal.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW, 60);
        var offline = journal.claimNext(HASH, NOW);
        journal.completeNotice(offline, HealthAlertJournal.DeliveryOutcome.ACCEPTED, NOW);
        journal.enqueue(NOW, HealthAlertJournal.NoticeKind.OFFLINE, HASH, NOW.plusSeconds(60), 60);
        journal.observe(NOW, "UP", NOW.plusSeconds(120));
        assertEquals("CANCELLED", text("SELECT state FROM admin_health_notice WHERE state <> 'ACCEPTED'"));
        journal.enqueue(NOW, HealthAlertJournal.NoticeKind.RECOVERY, HASH, NOW.plusSeconds(120), 60);
        var recovery = journal.claimNext(HASH, NOW.plusSeconds(120));
        assertEquals(HealthAlertJournal.NoticeKind.RECOVERY, recovery.kind());
        assertEquals(NOW.plusSeconds(120), recovery.recoveredAt());
        journal.completeNotice(recovery, HealthAlertJournal.DeliveryOutcome.RETRYABLE, NOW.plusSeconds(120));
        var restarted = new HealthAlertJournal(dataSource);
        var retried = restarted.claimNext(HASH, NOW.plusSeconds(180));
        assertEquals(recovery.id(), retried.id());
        restarted.completeNotice(retried, HealthAlertJournal.DeliveryOutcome.ACCEPTED, NOW.plusSeconds(180));
        assertEquals(1, count("admin_health_incident"));
        assertEquals("RECOVERED", text("SELECT state FROM admin_health_incident"));
    }

    @Test
    void nonProbeStatesPreserveTheEpisodeAndRecoveredEpisodesCannotClaimAReboot() throws Exception {
        journal.observe(NOW, "DISABLED", NOW.plusSeconds(1));
        journal.observe(NOW, "UNKNOWN", NOW.plusSeconds(2));
        assertEquals("OPEN", text("SELECT state FROM admin_health_incident"));
        journal.observe(NOW, "UP", NOW.plusSeconds(3));
        assertNull(journal.claimRestart(NOW, NOW.plusSeconds(4)));
        assertEquals(0, count("admin_health_action"));
    }

    private Connection open() throws SQLException {
        Connection connection = DriverManager.getConnection(url, user, password);
        try { connection.setSchema(schema); return connection; }
        catch (SQLException failure) { connection.close(); throw failure; }
    }

    private long count(String table) throws SQLException {
        try (var connection = open(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM " + table)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    private String text(String sql) throws SQLException {
        try (var connection = open(); var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }
}