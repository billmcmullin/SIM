package com.sim.chatserver.web.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.sim.chatserver.config.ServerConfig;
import com.sim.chatserver.email.DbEmailConfigProvider;
import com.sim.chatserver.service.widget.WidgetAvailabilityChecker;
import com.sim.chatserver.service.widget.WidgetAvailabilityResult;
import com.sim.chatserver.term.TermsStore;
import com.sim.chatserver.web.admin.AutoEmailAlertConfig;
 class AutoEmailAlertSchedulerTest {

    private final List<AutoEmailAlertScheduler> schedulers = new ArrayList<>();
    private org.mockito.MockedStatic<com.sim.chatserver.email.EmailConfigResolver> emailGuard;

    @org.junit.jupiter.api.BeforeEach
    void preventRealEmailConfigurationInUnitTests() {
        var invalid = mock(com.sim.chatserver.email.ResolvedEmailConfig.class);
        emailGuard = org.mockito.Mockito.mockStatic(com.sim.chatserver.email.EmailConfigResolver.class);
        emailGuard.when(() -> com.sim.chatserver.email.EmailConfigResolver.resolveEffectiveConfig(any(DbEmailConfigProvider.class)))
                .thenReturn(invalid);
    }

    @org.junit.jupiter.api.AfterEach
    void releaseUnitResources() throws Exception {
        emailGuard.close();
        for (var scheduler : schedulers) {
            var field = AutoEmailAlertScheduler.class.getDeclaredField("scheduler");
            field.setAccessible(true);
            ((java.util.concurrent.ScheduledExecutorService) field.get(scheduler)).shutdownNow();
        }
    }

    @Test
    void wrappedAwsFailureIsContainedAndAttemptStateIsPersisted() throws Exception {
        var store = mock(AutoEmailAlertConfigStore.class);
        var checker = mock(WidgetAvailabilityChecker.class);
        var attempts = new AtomicInteger();
        var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                (region, key, secret, instance) -> {
                    attempts.incrementAndGet();
                    throw new Ec2RebootFailureException(software.amazon.awssdk.core.exception.SdkClientException.create("synthetic failure"));
                });
        var cfg = new AutoEmailAlertConfig();
        cfg.setHealthOfflineDelaySeconds(0);
        when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 1L, "synthetic"));
        Instant now = Instant.parse("2026-12-17T12:00:00Z");
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> invokePrivate(scheduler, "evaluateHealthAlert",
                new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now));
        verify(store).updateHealthState(now, "DOWN", now, null, now);
        assertEquals(1, attempts.get());
    }

    @Test
    void periodicWorkerContinuesAfterAnUnexpectedRuntimeFailure() throws Exception {
        var store = mock(AutoEmailAlertConfigStore.class);
        var checker = mock(WidgetAvailabilityChecker.class);
        var cfg = new AutoEmailAlertConfig();
        cfg.setHealthEnabled(true);
        when(store.load()).thenReturn(cfg);
        var calls = new AtomicInteger();
        when(checker.checkNow()).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) throw new NullPointerException("synthetic unexpected failure");
            return new WidgetAvailabilityResult(true, "UP", "", 1L, "synthetic");
        });
        var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                mock(DbEmailConfigProvider.class), ServerConfig::new, (region, key, secret, instance) -> {
                    throw new AssertionError("Healthy worker must not reboot anything");
                });
        var completed = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> { completed.countDown(); return null; }).when(store)
                .updateHealthState(any(), eq("UP"), any(), any(), any());
        try (var executor = Executors.newSingleThreadScheduledExecutor()) {
            var future = executor.scheduleWithFixedDelay(() -> {
                try (var workflow = org.mockito.Mockito.mockStatic(com.sim.chatserver.service.WorkflowRuntime.class)) {
                    workflow.when(() -> com.sim.chatserver.service.WorkflowRuntime.tryTaskLock(any(), eq("automatic-alerts")))
                            .thenReturn(mock(com.sim.chatserver.service.DatabaseTaskLock.class));
                    try { invokePrivate(scheduler, "runTickSafely", new Class<?>[]{}); }
                    catch (Exception failure) { throw new IllegalStateException(failure); }
                }
            }, 0, 1, TimeUnit.MILLISECONDS);
            try {
                assertTrue(completed.await(3, TimeUnit.SECONDS), "A later tick must survive the failed probe");
                assertFalse(future.isDone(), "Recoverable errors must not terminate periodic execution");
                assertTrue(calls.get() >= 2);
                Object status = invokePrivate(scheduler, "monitorStatus", new Class<?>[]{});
                assertNotNull(invokePrivate(status, "lastTickFailedAt", new Class<?>[]{}));
                assertEquals("NullPointerException", invokePrivate(status, "lastTickFailureType", new Class<?>[]{}));
                assertFalse(status.toString().contains("synthetic unexpected failure"));
            } finally { future.cancel(true); executor.shutdownNow(); }
        }
    }

    @Test
    void disabledUnknownAndContradictoryResultsPreserveTheOpenIncidentWithoutActions() throws Exception {
        var results = new WidgetAvailabilityResult[]{
                new WidgetAvailabilityResult(true, "DISABLED", "", 0L, "synthetic"),
                new WidgetAvailabilityResult(false, "UNKNOWN", "", 0L, "synthetic"),
                new WidgetAvailabilityResult(false, "CONFIG_ERROR", "", 0L, "synthetic"),
                new WidgetAvailabilityResult(false, "UP", "", 0L, "synthetic"), null};
        for (var result : results) {
            var store = mock(AutoEmailAlertConfigStore.class);
            var checker = mock(WidgetAvailabilityChecker.class);
            var actions = new AtomicInteger();
            var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                    mock(DbEmailConfigProvider.class), () -> { actions.incrementAndGet(); return syntheticAwsConfig(); },
                    (region, key, secret, instance) -> actions.incrementAndGet());
            var cfg = new AutoEmailAlertConfig();
            Instant offline = Instant.parse("2026-12-17T10:00:00Z");
            Instant alerted = offline.plusSeconds(300);
            Instant attempted = offline.plusSeconds(301);
            setPrivateField(cfg, "healthLastStatus", "DOWN");
            setPrivateField(cfg, "healthOfflineSince", offline);
            setPrivateField(cfg, "healthLastAlertAt", alerted);
            setPrivateField(cfg, "healthLastRestartAttemptAt", attempted);
            when(checker.checkNow()).thenReturn(result);
            Instant now = offline.plusSeconds(600);
            invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now);
            String expected = result == null || "UP".equals(result.status()) ? "UNKNOWN" : result.status();
            verify(store).updateHealthState(now, expected, offline, alerted, attempted);
            assertEquals(0, actions.get());
        }
    }

    private ServerConfig syntheticAwsConfig() {
        var cfg = new ServerConfig();
        cfg.setAwsRegion("us-east-1");
        cfg.setAwsInstanceId("i-00000000000000000");
        cfg.setAwsAccessKeyId("synthetic-key");
        cfg.setAwsSecretAccessKey("synthetic-secret");
        return cfg;
    }

    @Test
    void monitorStatusIsCachedAndNeverProbesOrResolvesExternalConfiguration() throws Exception {
        var store = mock(AutoEmailAlertConfigStore.class);
        var dataSource = mock(DataSource.class);
        var checker = mock(WidgetAvailabilityChecker.class);
        var terms = mock(TermsStore.class);
        var email = mock(DbEmailConfigProvider.class);
        var scheduler = newScheduler(store, dataSource, checker, terms, email,
                () -> { throw new AssertionError("Status must not load AWS configuration"); },
                (region, key, secret, instance) -> { throw new AssertionError("Status must not reboot"); });
        Object status = invokePrivate(scheduler, "monitorStatus", new Class<?>[]{});
        assertEquals(false, invokePrivate(status, "started", new Class<?>[]{}));
        assertEquals(false, invokePrivate(status, "stale", new Class<?>[]{}));
        assertEquals("NOT_STARTED", invokePrivate(status, "lastTickOutcome", new Class<?>[]{}));
        org.mockito.Mockito.verifyNoInteractions(store, dataSource, checker, terms, email);
        emailGuard.verifyNoInteractions();
    }

    @Test
    void monitorStatusDetectsAStaleWorkerAndAnExceptionallyCompletedPeriodicTask() throws Exception {
        var scheduler = newScheduler();
        Field started = AutoEmailAlertScheduler.class.getDeclaredField("started");
        started.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicBoolean) started.get(scheduler)).set(true);
        setPrivateField(scheduler, "scheduledAt", Instant.now().minusSeconds(180));
        var failedTask = mock(java.util.concurrent.ScheduledFuture.class);
        when(failedTask.isDone()).thenReturn(true);
        setPrivateField(scheduler, "future", failedTask);
        var status = scheduler.monitorStatus();
        assertTrue(status.started());
        assertTrue(status.stale());
        assertTrue(status.periodicTaskFailed());
        assertFalse(status.tickInProgress());
    }

    @Test
    void recoveryAfterADisabledObservationStillUsesThePreservedIncident() throws Exception {
        var operations = new ArrayList<String>();
        try (var fakeMail = interceptEmail(operations, false)) {
            var store = mock(AutoEmailAlertConfigStore.class);
            var checker = mock(WidgetAvailabilityChecker.class);
            var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                    mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                    (region, key, secret, instance) -> operations.add("reboot"));
            var cfg = new AutoEmailAlertConfig();
            cfg.setHealthRecipients("ops@example.invalid");
            Instant now = Instant.parse("2026-12-17T12:00:00Z");
            setPrivateField(cfg, "healthLastStatus", "DISABLED");
            setPrivateField(cfg, "healthOfflineSince", now.minusSeconds(600));
            setPrivateField(cfg, "healthLastAlertAt", now.minusSeconds(300));
            setPrivateField(cfg, "healthLastRestartAttemptAt", now.minusSeconds(299));
            when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(true, "UP", "", 1L, "synthetic"));
            invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now);
            assertEquals(List.of("email"), operations);
            verify(store).updateHealthState(now, "UP", null, null, null);
        }
    }

    @Test
    void persistedRestartClaimIsNotRepeatedAndEmailResendIntervalIsPreserved() throws Exception {
        var operations = new ArrayList<String>();
        try (var fakeMail = interceptEmail(operations, false)) {
            var store = mock(AutoEmailAlertConfigStore.class);
            var checker = mock(WidgetAvailabilityChecker.class);
            var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                    mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                    (region, key, secret, instance) -> operations.add("reboot"));
            var cfg = new AutoEmailAlertConfig();
            cfg.setHealthRecipients("ops@example.invalid");
            cfg.setHealthOfflineDelaySeconds(0);
            cfg.setHealthResendIntervalSeconds(60);
            org.mockito.Mockito.doAnswer(invocation -> {
                setPrivateField(cfg, "healthOfflineSince", invocation.getArgument(2));
                setPrivateField(cfg, "healthLastAlertAt", invocation.getArgument(3));
                setPrivateField(cfg, "healthLastRestartAttemptAt", invocation.getArgument(4));
                return null;
            }).when(store).updateHealthState(any(), any(), any(), any(), any());
            when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 1L, "synthetic"));
            Instant now = Instant.parse("2026-12-17T12:00:00Z");
            for (int elapsed : new int[]{0, 30, 60}) {
                invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class},
                        cfg, now.plusSeconds(elapsed));
            }
            assertEquals(List.of("email", "reboot", "email"), operations);
        }
    }

    @Test
    void offlineEmailIsIndependentOfRestartFailureAndMailFailureDoesNotBlockRestart() throws Exception {
        for (boolean mailFails : new boolean[]{false, true}) {
            var operations = new ArrayList<String>();
            try (var fakeMail = interceptEmail(operations, mailFails)) {
                var store = mock(AutoEmailAlertConfigStore.class);
                var checker = mock(WidgetAvailabilityChecker.class);
                var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                        mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                        (region, key, secret, instance) -> {
                            operations.add("reboot");
                            throw new Ec2RebootFailureException(new IllegalStateException("synthetic failure"));
                        });
                var cfg = new AutoEmailAlertConfig();
                cfg.setHealthRecipients("ops@example.invalid");
                cfg.setHealthOfflineDelaySeconds(300);
                Instant now = Instant.parse("2026-12-17T12:00:00Z");
                Instant offline = now.minusSeconds(300);
                setPrivateField(cfg, "healthOfflineSince", offline);
                when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 1L, "synthetic"));
                invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now);
                assertEquals(List.of("email", "reboot"), operations);
                verify(store).updateHealthState(now, "DOWN", offline, mailFails ? null : now, now);
                verify(store.healthJournal()).completeNotice(any(), eq(mailFails
                    ? HealthAlertJournal.DeliveryOutcome.UNKNOWN : HealthAlertJournal.DeliveryOutcome.ACCEPTED), eq(now));
                verify(store.healthJournal()).completeRestart(any(), eq(HealthAlertJournal.RestartOutcome.UNKNOWN), any());
            }
        }
    }

    @Test
    void firstEmailDoesNotWaitForAnotherDelayAfterAnExistingRestart() throws Exception {
        var operations = new ArrayList<String>();
        try (var fakeMail = interceptEmail(operations, false)) {
            var store = mock(AutoEmailAlertConfigStore.class);
            var checker = mock(WidgetAvailabilityChecker.class);
            var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                    mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                    (region, key, secret, instance) -> operations.add("reboot"));
            var cfg = new AutoEmailAlertConfig();
            cfg.setHealthRecipients("ops@example.invalid");
            cfg.setHealthOfflineDelaySeconds(300);
            Instant now = Instant.parse("2026-12-17T12:00:00Z");
            Instant offline = now.minusSeconds(600);
            Instant attempted = now.minusSeconds(60);
            setPrivateField(cfg, "healthOfflineSince", offline);
            setPrivateField(cfg, "healthLastRestartAttemptAt", attempted);
            when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 1L, "synthetic"));
            invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now);
            assertEquals(List.of("email"), operations);
            verify(store).updateHealthState(now, "DOWN", offline, now, attempted);
        }
    }

    @Test
    void restartIsNotInvokedUnlessItsAttemptClaimWasPersisted() throws Exception {
        var store = mock(AutoEmailAlertConfigStore.class);
        var checker = mock(WidgetAvailabilityChecker.class);
        var operations = new ArrayList<String>();
        var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                (region, key, secret, instance) -> operations.add("reboot"));
        org.mockito.Mockito.doThrow(new java.sql.SQLException("synthetic persistence failure"))
                .when(store).updateHealthState(any(), any(), any(), any(), any());
        var cfg = new AutoEmailAlertConfig();
        cfg.setHealthOfflineDelaySeconds(0);
        when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 1L, "synthetic"));
        invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class},
                cfg, Instant.parse("2026-12-17T12:00:00Z"));
        assertTrue(operations.isEmpty(), "An unrecorded claim must never reach the rebooter");
    }

    private org.mockito.MockedStatic<com.sim.chatserver.email.EmailFactory> interceptEmail(
            List<String> operations, boolean fail) throws Exception {
        var valid = mock(com.sim.chatserver.email.ResolvedEmailConfig.class);
        when(valid.valid()).thenReturn(true);
        emailGuard.when(() -> com.sim.chatserver.email.EmailConfigResolver.resolveEffectiveConfig(any(DbEmailConfigProvider.class)))
                .thenReturn(valid);
        var service = mock(com.sim.chatserver.email.EmailService.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            operations.add("email");
            if (fail) throw new IllegalStateException("synthetic mail failure");
            return null;
        }).when(service).send(any());
        var factory = org.mockito.Mockito.mockStatic(com.sim.chatserver.email.EmailFactory.class);
        factory.when(() -> com.sim.chatserver.email.EmailFactory.createForProvider(valid)).thenReturn(service);
        return factory;
    }

        @Test
        void failedOutboxWritePreventsBothMailAndReboot() throws Exception {
        var operations = new ArrayList<String>();
        try (var fakeMail = interceptEmail(operations, false)) {
            var store = mock(AutoEmailAlertConfigStore.class);
            var checker = mock(WidgetAvailabilityChecker.class);
            var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                (region, key, secret, instance) -> operations.add("reboot"));
            var journal = store.healthJournal();
            org.mockito.Mockito.doThrow(new java.sql.SQLException("synthetic outbox failure")).when(journal)
                .enqueue(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
            var cfg = new AutoEmailAlertConfig();
            cfg.setHealthRecipients("ops@example.invalid");
            cfg.setHealthOfflineDelaySeconds(0);
            when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 1L, "synthetic"));
            invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class},
                cfg, Instant.parse("2026-12-17T12:00:00Z"));
            assertTrue(operations.isEmpty());
        }
        }

        @Test
        void queuedRecoveryIsDeliveredAfterSingletonOutageStateWasCleared() throws Exception {
        var operations = new ArrayList<String>();
        try (var fakeMail = interceptEmail(operations, false)) {
            var store = mock(AutoEmailAlertConfigStore.class);
            var checker = mock(WidgetAvailabilityChecker.class);
            var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
                mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
                (region, key, secret, instance) -> operations.add("reboot"));
            Instant now = Instant.parse("2026-12-17T12:00:00Z");
            Instant opened = now.minusSeconds(600);
            var recovery = new HealthAlertJournal.Notice(java.util.UUID.randomUUID(), HealthAlertJournal.incidentId(opened),
                HealthAlertJournal.NoticeKind.RECOVERY, opened, now.minusSeconds(60), now.minusSeconds(60), 2, java.util.UUID.randomUUID());
            when(store.healthJournal().claimNext(any(), any())).thenReturn(recovery, null);
            var cfg = new AutoEmailAlertConfig();
            cfg.setHealthRecipients("ops@example.invalid");
            when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(true, "UP", "", 1L, "synthetic"));
            invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now);
            assertEquals(List.of("email"), operations);
            verify(store.healthJournal()).completeNotice(recovery, HealthAlertJournal.DeliveryOutcome.ACCEPTED, now);
        }
        }

        @Test
        void unrecordableRebootTargetPreventsTheRemoteAction() throws Exception {
        var store = mock(AutoEmailAlertConfigStore.class);
        var checker = mock(WidgetAvailabilityChecker.class);
        var operations = new ArrayList<String>();
        var scheduler = newScheduler(store, mock(DataSource.class), checker, mock(TermsStore.class),
            mock(DbEmailConfigProvider.class), this::syntheticAwsConfig,
            (region, key, secret, instance) -> operations.add("reboot"));
        var journal = store.healthJournal();
        org.mockito.Mockito.doThrow(new java.sql.SQLException("synthetic target audit failure"))
            .when(journal).recordRestartTarget(any(), any(), any(), any());
        var cfg = new AutoEmailAlertConfig();
        cfg.setHealthOfflineDelaySeconds(0);
        when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 1L, "synthetic"));
        invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class},
            cfg, Instant.parse("2026-12-17T12:00:00Z"));
        assertTrue(operations.isEmpty());
        verify(store.healthJournal()).completeRestart(any(), eq(HealthAlertJournal.RestartOutcome.FAILED_CONFIG), any());
        }

    @Test
    void sendHealthTestEmail_coversNullConfigAndFailurePaths() {
        AutoEmailAlertConfigStore store = mock(AutoEmailAlertConfigStore.class);
        WidgetAvailabilityChecker checker = mock(WidgetAvailabilityChecker.class);
        AutoEmailAlertScheduler scheduler = newScheduler(
                store,
                mock(DataSource.class),
                checker,
                mock(TermsStore.class),
                mock(DbEmailConfigProvider.class),
                ServerConfig::new,
                (region, accessKeyId, secretAccessKey, instanceId) -> {
                });

        AutoEmailAlertScheduler.TestEmailResult missingCfg = scheduler.sendHealthTestEmail(null);
        assertFalse(missingCfg.sent());

        AutoEmailAlertConfig noRecipients = new AutoEmailAlertConfig();
        AutoEmailAlertScheduler.TestEmailResult missingRecipients = scheduler.sendHealthTestEmail(noRecipients);
        assertFalse(missingRecipients.sent());

        AutoEmailAlertConfig withRecipients = new AutoEmailAlertConfig();
        withRecipients.setHealthRecipients("ops@example.com");
        when(checker.checkNow()).thenThrow(new IllegalStateException("checker unavailable"));

        AutoEmailAlertScheduler.TestEmailResult failedSend = scheduler.sendHealthTestEmail(withRecipients);
        assertFalse(failedSend.sent());
        assertTrue(failedSend.message().toLowerCase().contains("failed"));
    }

    @Test
    void evaluateHealthAlert_downAndUpPaths_updateState() throws Exception {
        AutoEmailAlertConfigStore store = mock(AutoEmailAlertConfigStore.class);
        WidgetAvailabilityChecker checker = mock(WidgetAvailabilityChecker.class);
        AutoEmailAlertScheduler scheduler = newScheduler(
                store,
                mock(DataSource.class),
                checker,
                mock(TermsStore.class),
                mock(DbEmailConfigProvider.class),
                ServerConfig::new,
                (region, accessKeyId, secretAccessKey, instanceId) -> {
                });

        AutoEmailAlertConfig cfg = new AutoEmailAlertConfig();
        cfg.setHealthRecipients("ops@example.com");
        cfg.setHealthOfflineDelaySeconds(0);
        cfg.setHealthResendIntervalSeconds(30);
        cfg.setHealthSubject("Offline alert");

        when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 10L, "d"));
        Instant firstCheck = Instant.parse("2026-08-07T12:00:00Z");
        invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, firstCheck);

        ArgumentCaptor<Instant> firstOfflineSince = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> firstLastAlert = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> firstRestartAttempt = ArgumentCaptor.forClass(Instant.class);
        verify(store).updateHealthState(eq(firstCheck), eq("DOWN"), firstOfflineSince.capture(), firstLastAlert.capture(), firstRestartAttempt.capture());
        assertNotNull(firstOfflineSince.getValue());
        assertNull(firstLastAlert.getValue());
        assertNotNull(firstRestartAttempt.getValue());

        setPrivateField(cfg, "healthLastStatus", "DOWN");
        setPrivateField(cfg, "healthOfflineSince", Instant.parse("2026-08-07T11:50:00Z"));
        setPrivateField(cfg, "healthLastAlertAt", Instant.parse("2026-08-07T11:55:00Z"));
        setPrivateField(cfg, "healthLastRestartAttemptAt", Instant.parse("2026-08-07T11:56:00Z"));
        when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(true, "UP", "", 5L, "ok"));
        invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, Instant.parse("2026-08-07T12:01:00Z"));
        verify(store).updateHealthState(any(), eq("UP"), eq(null), eq(null), eq(null));
    }

    @Test
    void evaluateHealthAlert_downBeforeOfflineDelay_doesNotAttemptRestart() throws Exception {
        AutoEmailAlertConfigStore store = mock(AutoEmailAlertConfigStore.class);
        WidgetAvailabilityChecker checker = mock(WidgetAvailabilityChecker.class);
        AtomicReference<String> rebootCapture = new AtomicReference<>();

        AutoEmailAlertScheduler scheduler = newScheduler(
                store,
                mock(DataSource.class),
                checker,
                mock(TermsStore.class),
                mock(DbEmailConfigProvider.class),
                () -> {
                    ServerConfig cfg = new ServerConfig();
                    cfg.setAwsRegion("us-east-1");
                    cfg.setAwsInstanceId("i-123");
                    cfg.setAwsAccessKeyId("AKIA");
                    cfg.setAwsSecretAccessKey("secret");
                    return cfg;
                },
                (region, accessKeyId, secretAccessKey, instanceId) -> rebootCapture.set(region + ":" + instanceId));

        AutoEmailAlertConfig cfg = new AutoEmailAlertConfig();
        cfg.setHealthRecipients("ops@example.com");
        cfg.setHealthOfflineDelaySeconds(300);
        cfg.setHealthResendIntervalSeconds(30);

        when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 10L, "d"));
        Instant now = Instant.parse("2026-08-07T12:00:00Z");
        invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now);

        ArgumentCaptor<Instant> offlineSince = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> lastAlert = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> restartAttempt = ArgumentCaptor.forClass(Instant.class);
        verify(store).updateHealthState(eq(now), eq("DOWN"), offlineSince.capture(), lastAlert.capture(), restartAttempt.capture());

        assertEquals(now, offlineSince.getValue());
        assertNull(lastAlert.getValue());
        assertNull(restartAttempt.getValue());
        assertNull(rebootCapture.get());
    }

    @Test
    void attemptAutomaticAwsRestart_withValidAwsConfig_rebootsInstance() throws Exception {
        AtomicReference<String> capture = new AtomicReference<>();

        AutoEmailAlertScheduler scheduler = newScheduler(
                mock(AutoEmailAlertConfigStore.class),
                mock(DataSource.class),
                mock(WidgetAvailabilityChecker.class),
                mock(TermsStore.class),
                mock(DbEmailConfigProvider.class),
                () -> {
                    ServerConfig cfg = new ServerConfig();
                    cfg.setAwsRegion("us-west-2");
                    cfg.setAwsInstanceId("i-0123456789abcdef0");
                    cfg.setAwsAccessKeyId("AKIATEST123");
                    cfg.setAwsSecretAccessKey("secret");
                    return cfg;
                },
                (region, accessKeyId, secretAccessKey, instanceId) ->
                        capture.set(region + ":" + instanceId + ":" + accessKeyId + ":" + secretAccessKey));

        AutoEmailAlertConfig cfg = new AutoEmailAlertConfig();
                Object result = new WidgetAvailabilityResult(false, "DOWN", "", 12L, "offline");
        boolean restarted = (boolean) invokePrivate(
                scheduler,
                "attemptAutomaticAwsRestart",
                    new Class<?>[]{AutoEmailAlertConfig.class, Instant.class, Instant.class, WidgetAvailabilityResult.class},
                cfg,
                Instant.parse("2026-08-07T12:00:00Z"),
                Instant.parse("2026-08-07T11:50:00Z"),
                result);

        assertTrue(restarted);
        assertEquals("us-west-2:i-0123456789abcdef0:AKIATEST123:secret", capture.get());
    }

    @Test
    void evaluateHealthAlert_afterRestartWithInvalidEmailConfiguration_keepsAlertUnsent() throws Exception {
        AutoEmailAlertConfigStore store = mock(AutoEmailAlertConfigStore.class);
        WidgetAvailabilityChecker checker = mock(WidgetAvailabilityChecker.class);

        AutoEmailAlertScheduler scheduler = newScheduler(
                store,
                mock(DataSource.class),
                checker,
                mock(TermsStore.class),
                mock(DbEmailConfigProvider.class),
                () -> {
                    ServerConfig cfg = new ServerConfig();
                    cfg.setAwsRegion("us-east-1");
                    cfg.setAwsInstanceId("i-xyz");
                    cfg.setAwsAccessKeyId("AKIA");
                    cfg.setAwsSecretAccessKey("secret");
                    return cfg;
                },
                (region, accessKeyId, secretAccessKey, instanceId) -> {
                });

        AutoEmailAlertConfig cfg = new AutoEmailAlertConfig();
        cfg.setHealthRecipients("ops@example.com");
        cfg.setHealthOfflineDelaySeconds(300);
        cfg.setHealthResendIntervalSeconds(60);
        setPrivateField(cfg, "healthLastStatus", "DOWN");
        setPrivateField(cfg, "healthOfflineSince", Instant.parse("2026-08-07T11:50:00Z"));
        Instant priorRestartAttempt = Instant.parse("2026-08-07T11:59:00Z");
        setPrivateField(cfg, "healthLastRestartAttemptAt", priorRestartAttempt);

        when(checker.checkNow()).thenReturn(new WidgetAvailabilityResult(false, "DOWN", "", 10L, "d"));
        Instant now = Instant.parse("2026-08-07T12:00:00Z");
        invokePrivate(scheduler, "evaluateHealthAlert", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class}, cfg, now);

        ArgumentCaptor<Instant> lastAlert = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> restartAttempt = ArgumentCaptor.forClass(Instant.class);
        verify(store).updateHealthState(eq(now), eq("DOWN"), any(), lastAlert.capture(), restartAttempt.capture());
        assertNull(lastAlert.getValue());
        assertEquals(priorRestartAttempt, restartAttempt.getValue());
    }

    @Test
    void parseRecipients_andHasRecipients_handleInvalidAndDuplicates() throws Exception {
        AutoEmailAlertScheduler scheduler = newScheduler();

        @SuppressWarnings("unchecked")
        List<String> recipients = (List<String>) invokePrivate(
                scheduler,
                "parseRecipients",
                new Class<?>[]{String.class},
                "a@example.com;bad;A@example.com\n b@example.com , a@example.com");

        assertEquals(3, recipients.size());
        assertTrue(recipients.contains("a@example.com"));
        assertTrue(recipients.contains("A@example.com"));
        assertTrue(recipients.contains("b@example.com"));

        assertTrue((boolean) invokePrivate(scheduler, "hasRecipients", new Class<?>[]{String.class}, "a@example.com"));
        assertFalse((boolean) invokePrivate(scheduler, "hasRecipients", new Class<?>[]{String.class}, " , ; \n"));
    }

    @Test
    void normalizeRunbookUrl_acceptsHttpHttps_only() throws Exception {
        AutoEmailAlertScheduler scheduler = newScheduler();
        assertEquals("https://example.test/a", invokePrivate(scheduler, "normalizeRunbookUrl", new Class<?>[]{String.class}, "https://example.test/a"));
        assertNull(invokePrivate(scheduler, "normalizeRunbookUrl", new Class<?>[]{String.class}, "ftp://example.test"));
        assertNull(invokePrivate(scheduler, "normalizeRunbookUrl", new Class<?>[]{String.class}, "not a url"));
    }

    @Test
    void resolveHealthAttachments_negativePaths_returnEmpty() throws Exception {
        AutoEmailAlertScheduler scheduler = newScheduler();
        AutoEmailAlertConfig cfg = new AutoEmailAlertConfig();

        cfg.setHealthRunbookAttachmentPath("C:/definitely/missing/file.txt");
        @SuppressWarnings("unchecked")
        List<Object> missingResult = (List<Object>) invokePrivate(scheduler, "resolveHealthAttachments", new Class<?>[]{AutoEmailAlertConfig.class}, cfg);
        assertTrue(missingResult.isEmpty());

        cfg.setHealthRunbookAttachmentPath("\u0000badpath");
        @SuppressWarnings("unchecked")
        List<Object> invalidPathResult = (List<Object>) invokePrivate(scheduler, "resolveHealthAttachments", new Class<?>[]{AutoEmailAlertConfig.class}, cfg);
        assertTrue(invalidPathResult.isEmpty());

        cfg.setHealthRunbookAttachmentPath(" ");
        @SuppressWarnings("unchecked")
        List<Object> blankResult = (List<Object>) invokePrivate(scheduler, "resolveHealthAttachments", new Class<?>[]{AutoEmailAlertConfig.class}, cfg);
        assertTrue(blankResult.isEmpty());
    }

    @Test
    void resolveHealthAttachments_validFile_returnsAttachment() throws Exception {
        AutoEmailAlertScheduler scheduler = newScheduler();
        AutoEmailAlertConfig cfg = new AutoEmailAlertConfig();

        Path tmp = Files.createTempFile("runbook-", ".txt");
        try {
            Files.writeString(tmp, "hello");
            cfg.setHealthRunbookAttachmentPath(tmp.toAbsolutePath().toString());
            @SuppressWarnings("unchecked")
            List<Object> attachments = (List<Object>) invokePrivate(scheduler, "resolveHealthAttachments", new Class<?>[]{AutoEmailAlertConfig.class}, cfg);
            assertEquals(1, attachments.size());
            assertNotNull(attachments.get(0));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    void timeAndFormattingHelpers_coverBoundaries() throws Exception {
        AutoEmailAlertScheduler scheduler = newScheduler();
        Instant now = Instant.parse("2026-08-07T11:00:00Z");
        Instant before = now.minusSeconds(65);

        assertTrue((boolean) invokePrivate(scheduler, "isDue", new Class<?>[]{Instant.class, int.class, Instant.class}, null, 10, now));
        assertTrue((boolean) invokePrivate(scheduler, "isDue", new Class<?>[]{Instant.class, int.class, Instant.class}, before, 30, now));
        assertFalse((boolean) invokePrivate(scheduler, "isDue", new Class<?>[]{Instant.class, int.class, Instant.class}, now.minusSeconds(10), 60, now));

        assertEquals(65L, invokePrivate(scheduler, "secondsBetween", new Class<?>[]{Instant.class, Instant.class}, before, now));
        assertEquals(Long.MAX_VALUE, invokePrivate(scheduler, "secondsBetween", new Class<?>[]{Instant.class, Instant.class}, null, now));
        assertEquals("01h 01m 01s", invokePrivate(scheduler, "formatDuration", new Class<?>[]{Instant.class, Instant.class}, now, now.minusSeconds(3661)));
        assertEquals("09", invokePrivate(scheduler, "twoDigit", new Class<?>[]{long.class}, 9L));
        assertEquals("12", invokePrivate(scheduler, "twoDigit", new Class<?>[]{long.class}, 12L));
        assertEquals("", invokePrivate(scheduler, "formatInstant", new Class<?>[]{Instant.class}, new Object[]{null}));
        assertNotNull(invokePrivate(scheduler, "formatInstant", new Class<?>[]{Instant.class}, now));
    }

    @Test
    void bodyBuilders_includeExpectedSections() throws Exception {
        AutoEmailAlertScheduler scheduler = newScheduler();
        AutoEmailAlertConfig cfg = new AutoEmailAlertConfig();
        cfg.setHealthMessage("custom note");
        cfg.setHealthRunbookUrl("https://runbook.local/doc");
        cfg.setHealthRunbookAttachmentPath("C:/x/runbook.pdf");
        cfg.setHealthSubject("Offline");
        cfg.setTermName("term-A");
        cfg.setTermMessage("term note");
        setPrivateField(cfg, "healthLastRestartAttemptAt", Instant.parse("2026-08-07T10:59:00Z"));

        Object result = new WidgetAvailabilityResult(false, "DOWN", "2026-08-07T11:00:00Z", -5L, "details");
        Instant now = Instant.parse("2026-08-07T11:00:00Z");

        String healthBody = (String) invokePrivate(scheduler, "buildHealthBody", new Class<?>[]{AutoEmailAlertConfig.class, WidgetAvailabilityResult.class, Instant.class, Instant.class}, cfg, result, now, now.minusSeconds(30));
        assertTrue(healthBody.contains("OFFLINE"));
        assertTrue(healthBody.contains("custom note"));
        assertTrue(healthBody.contains("Automatic EC2 restart attempted at"));

        String healthHtml = (String) invokePrivate(scheduler, "buildHealthHtmlBody", new Class<?>[]{AutoEmailAlertConfig.class, WidgetAvailabilityResult.class, Instant.class, Instant.class}, cfg, result, now, now.minusSeconds(30));
        assertTrue(healthHtml.contains("<html"));
        assertTrue(healthHtml.contains("Runbook"));
        assertTrue(healthHtml.contains("Automatic EC2 restart attempted at"));

        String recoverySubject = (String) invokePrivate(scheduler, "buildHealthRecoverySubject", new Class<?>[]{AutoEmailAlertConfig.class}, cfg);
        assertTrue(recoverySubject.toLowerCase().contains("back online"));

        String recoveryBody = (String) invokePrivate(scheduler, "buildHealthRecoveryBody", new Class<?>[]{AutoEmailAlertConfig.class, WidgetAvailabilityResult.class, Instant.class, Instant.class}, cfg, result, now, now.minusSeconds(120));
        assertTrue(recoveryBody.contains("ONLINE"));

        String recoveryHtml = (String) invokePrivate(scheduler, "buildHealthRecoveryHtmlBody", new Class<?>[]{AutoEmailAlertConfig.class, WidgetAvailabilityResult.class, Instant.class, Instant.class}, cfg, result, now, now.minusSeconds(120));
        assertTrue(recoveryHtml.contains("recovery"));

        String termBody = (String) invokePrivate(scheduler, "buildTermBody", new Class<?>[]{AutoEmailAlertConfig.class, Instant.class, long.class, long.class, long.class}, cfg, now, 10L, 20L, 10L);
        assertTrue(termBody.contains("term-A"));
        assertTrue(termBody.contains("Increase: 10"));
    }

    private AutoEmailAlertScheduler newScheduler(
            AutoEmailAlertConfigStore store,
            DataSource dataSource,
            WidgetAvailabilityChecker checker,
            TermsStore termsStore,
            DbEmailConfigProvider dbEmailConfigProvider,
            AutoEmailAlertScheduler.AwsConfigLoader awsConfigLoader,
            AutoEmailAlertScheduler.Ec2RestartInvoker ec2RestartInvoker
    ) {
        try {
            var journal = mock(HealthAlertJournal.class);
            when(store.healthJournal()).thenReturn(journal);
            when(store.beginHealthIncident(any())).thenAnswer(invocation -> HealthAlertJournal.canonicalTime(invocation.getArgument(0)));
            var notices = new java.util.ArrayDeque<HealthAlertJournal.Notice>();
            org.mockito.Mockito.doAnswer(invocation -> {
                Instant opened = invocation.getArgument(0);
                HealthAlertJournal.NoticeKind kind = invocation.getArgument(1);
                Instant queued = invocation.getArgument(3);
                notices.add(new HealthAlertJournal.Notice(java.util.UUID.randomUUID(), HealthAlertJournal.incidentId(opened),
                        kind, opened, queued, kind == HealthAlertJournal.NoticeKind.RECOVERY ? queued : null,
                        1, java.util.UUID.randomUUID()));
                return null;
            }).when(journal).enqueue(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
            when(journal.claimNext(any(), any())).thenAnswer(invocation -> notices.poll());
            when(journal.claimRestart(any(), any())).thenAnswer(invocation -> java.util.UUID.randomUUID());
            Constructor<AutoEmailAlertScheduler> ctor = AutoEmailAlertScheduler.class.getDeclaredConstructor(
                    AutoEmailAlertConfigStore.class,
                    DataSource.class,
                    WidgetAvailabilityChecker.class,
                    TermsStore.class,
                    DbEmailConfigProvider.class,
                    AutoEmailAlertScheduler.AwsConfigLoader.class,
                    AutoEmailAlertScheduler.Ec2RestartInvoker.class
            );
            ctor.setAccessible(true);
            var created = ctor.newInstance(
                    store,
                    dataSource,
                    checker,
                    termsStore,
                    dbEmailConfigProvider,
                    awsConfigLoader,
                    ec2RestartInvoker
            );
                    schedulers.add(created);
                    return created;
        } catch (ReflectiveOperationException | java.sql.SQLException ex) {
            throw new AssertionError("Unable to instantiate AutoEmailAlertScheduler for test", ex);
        }
    }

    private AutoEmailAlertScheduler newScheduler() {
        return newScheduler(
                mock(AutoEmailAlertConfigStore.class),
                mock(DataSource.class),
                mock(WidgetAvailabilityChecker.class),
                mock(TermsStore.class),
                mock(DbEmailConfigProvider.class),
                ServerConfig::new,
                (region, accessKeyId, secretAccessKey, instanceId) -> {
                });
    }

    private void setPrivateField(Object target, String fieldName, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }

    private Object invokePrivate(Object target, String method, Class<?>[] paramTypes, Object... args) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Method m = type.getDeclaredMethod(method, paramTypes);
                m.setAccessible(true);
                return m.invoke(target, args);
            } catch (NoSuchMethodException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchMethodException(method);
    }
}

