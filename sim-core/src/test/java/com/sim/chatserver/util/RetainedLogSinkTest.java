package com.sim.chatserver.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.nio.file.AccessDeniedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetainedLogSinkTest {
    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");
    private static final Map<String, String> LIMITS = Map.of("bytes", "65536", "files", "2", "days", "2");

    @Test
    void rotationIsBoundedAndDoesNotTouchLegacyOrUnrelatedFiles(@TempDir Path root) throws Exception {
        Path legacy = root.resolve("server-2026-12-01.log");
        Files.writeString(legacy, "legacy evidence");
        var sink = sink(root);
        for (int index = 0; index < 15; index++) sink.write("x".repeat(20000) + "\n");
        Path directory = root.resolve("sim-operations-v1");
        long total = 0;
        try (var files = Files.list(directory)) {
            var segments = files.filter(path -> path.getFileName().toString().matches("events\\.[0-9]+\\.log")).toList();
            assertEquals(2, segments.size());
            for (Path segment : segments) { assertTrue(Files.size(segment) <= 65536); total += Files.size(segment); }
        }
        assertTrue(total <= 131072);
        assertEquals("legacy evidence", Files.readString(legacy));
        assertEquals("READY", sink.status().state());
    }

    @Test
    void ageCleanupOnlyRemovesOwnedSegments(@TempDir Path root) throws Exception {
        var sink = sink(root);
        sink.write("old event\n");
        Path directory = root.resolve("sim-operations-v1");
        Files.setLastModifiedTime(directory.resolve("events.0.log"), FileTime.from(NOW.minusSeconds(3 * 86400)));
        Files.writeString(directory.resolve("notes.txt"), "keep");
        sink.write("new event\n");
        assertEquals("new event\n", Files.readString(directory.resolve("events.0.log")));
        assertEquals("keep", Files.readString(directory.resolve("notes.txt")));
    }

    @Test
    void disabledSinkDoesNotCreateDirectories(@TempDir Path root) {
        Path missing = root.resolve("must-not-exist");
        var sink = new RetainedLogSink(false, missing.toString(), RetainedLogSink.Kind.OPERATIONS, LIMITS, Clock.systemUTC());
        sink.initialize();
        sink.write("event\n");
        assertEquals("DISABLED", sink.status().state());
        assertFalse(Files.exists(missing));
    }

    @Test
    void invalidLimitsAndBlockedPathsAreVisibleWithoutEscaping(@TempDir Path root) throws Exception {
        var invalid = new RetainedLogSink(true, root.resolve("unused").toString(), RetainedLogSink.Kind.OPERATIONS,
                Map.of("bytes", "secret-value", "files", "2", "days", "2"), Clock.systemUTC());
        invalid.initialize();
        assertEquals("FAILED", invalid.status().state());
        assertFalse(invalid.status().toString().contains("secret-value"));
        assertFalse(Files.exists(root.resolve("unused")));
        Path blocked = root.resolve("file-not-directory");
        Files.writeString(blocked, "keep");
        var sink = sink(blocked);
        sink.initialize();
        sink.write("must not escape\n");
        assertEquals("FAILED", sink.status().state());
        assertEquals(2, sink.status().failureCount());
        assertEquals("keep", Files.readString(blocked));
    }

    private RetainedLogSink sink(Path root) {
        return new RetainedLogSink(true, root.toString(), RetainedLogSink.Kind.OPERATIONS, LIMITS,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void cachedStatusDoesNotWaitForAStalledWriter(@TempDir Path root) throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var clock = org.mockito.Mockito.mock(Clock.class);
        org.mockito.Mockito.when(clock.instant()).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Synthetic writer timeout");
            return NOW;
        });
        var sink = new RetainedLogSink(true, root.toString(), RetainedLogSink.Kind.OPERATIONS, LIMITS, clock);
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var writer = executor.submit(() -> sink.write("event\n"));
            try {
                assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
                var status = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofMillis(250), sink::status);
                assertEquals("UNINITIALIZED", status.state());
            } finally { release.countDown(); writer.get(5, java.util.concurrent.TimeUnit.SECONDS); }
        }
    }

    @Test
    void newWriterInstanceReusesRetainedEvidence(@TempDir Path root) throws Exception {
        sink(root).write("before restart\n");
        var restarted = sink(root);
        restarted.initialize();
        restarted.write("after restart\n");
        assertEquals("before restart\nafter restart\n", Files.readString(root.resolve("sim-operations-v1/events.0.log")));
    }

    @Test
    void newUtcDayRollsOverEvenWhenTheActiveFileIsSmall(@TempDir Path root) throws Exception {
        var sink = sink(root);
        sink.write("previous day\n");
        Path directory = root.resolve("sim-operations-v1");
        Files.setLastModifiedTime(directory.resolve("events.0.log"), FileTime.from(NOW.minusSeconds(86400)));
        sink.write("current day\n");
        assertEquals("current day\n", Files.readString(directory.resolve("events.0.log")));
        assertEquals("previous day\n", Files.readString(directory.resolve("events.1.log")));
    }

    @Test
    void rolloverAndFileAgeUseTheSameInjectedClock(@TempDir Path root) throws Exception {
        Instant logicalTime = Instant.parse("2000-01-02T12:00:00Z");
        var sink = new RetainedLogSink(true, root.toString(), RetainedLogSink.Kind.OPERATIONS, LIMITS,
                Clock.fixed(logicalTime, ZoneOffset.UTC));
        sink.write("first\n");
        sink.write("second\n");
        Path active = root.resolve("sim-operations-v1/events.0.log");
        assertEquals("first\nsecond\n", Files.readString(active));
        assertEquals(logicalTime, Files.getLastModifiedTime(active).toInstant());
    }

    @Test
    void reducedLimitsAlsoBoundExistingOwnedSegments(@TempDir Path root) throws Exception {
        var larger = new RetainedLogSink(true, root.toString(), RetainedLogSink.Kind.OPERATIONS,
                Map.of("bytes", "131072", "files", "4", "days", "2"), Clock.fixed(NOW, ZoneOffset.UTC));
        for (int index = 0; index < 5; index++) larger.write("x".repeat(20000));
        assertTrue(Files.size(root.resolve("sim-operations-v1/events.0.log")) > 65536);
        var smaller = sink(root);
        smaller.initialize();
        smaller.write("new bounded event\n");
        assertTrue(Files.size(root.resolve("sim-operations-v1/events.0.log")) <= 65536);
    }

    @Test
    void competingWriterFailsWithoutWaitingAndRecoversAfterRelease(@TempDir Path root) throws Exception {
        var sink = sink(root);
        sink.initialize();
        try (var channel = FileChannel.open(root.resolve("sim-operations-v1/.writer.lock"), StandardOpenOption.WRITE);
             var held = channel.lock()) {
            sink.write("busy\n");
            assertEquals("FAILED", sink.status().state());
        }
        sink.write("recovered\n");
        assertEquals("READY", sink.status().state());
        assertEquals(1, sink.status().failureCount());
        assertEquals(1, sink.status().writeCount());
    }

    @Test
    void permissionErrorsDoNotEscapeOrExposePrivateMessages(@TempDir Path root) throws Exception {
        var sink = sink(root);
        try (var files = org.mockito.Mockito.mockStatic(Files.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            files.when(() -> Files.createDirectories(root.resolve("sim-operations-v1")))
                    .thenThrow(new AccessDeniedException("private-path-and-token"));
            sink.initialize();
            sink.write("event\n");
            assertEquals("FAILED", sink.status().state());
            assertEquals("AccessDeniedException", sink.status().errorType());
            assertFalse(sink.status().toString().contains("private-path-and-token"));
            assertEquals(2, sink.status().failureCount());
        }
    }

    @Test
    void symbolicDirectoryIsRefusedWithoutWritingThroughIt(@TempDir Path root) throws Exception {
        var sink = sink(root);
        try (var files = org.mockito.Mockito.mockStatic(Files.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            files.when(() -> Files.isSymbolicLink(root.resolve("sim-operations-v1"))).thenReturn(true);
            sink.initialize();
            assertEquals("FAILED", sink.status().state());
            assertFalse(Files.exists(root.resolve("sim-operations-v1")));
        }
    }

    @Test
    void oversizedUnicodeDiagnosticIsBoundedAndRemainsUtf8(@TempDir Path root) throws Exception {
        var sink = sink(root);
        sink.write("\u20ac".repeat(50000));
        Path active = root.resolve("sim-operations-v1/events.0.log");
        assertTrue(Files.size(active) <= 32768);
        assertTrue(Files.readString(active).endsWith("[truncated]\n"));
    }

    @Test
    void diskFullDuringAppendIsContainedAndReported(@TempDir Path root) throws Exception {
        var sink = sink(root);
        var lockChannel = org.mockito.Mockito.mock(FileChannel.class);
        var appendChannel = org.mockito.Mockito.mock(FileChannel.class);
        var held = org.mockito.Mockito.mock(java.nio.channels.FileLock.class);
        org.mockito.Mockito.when(lockChannel.tryLock()).thenReturn(held);
        org.mockito.Mockito.when(appendChannel.write(org.mockito.ArgumentMatchers.any(java.nio.ByteBuffer.class)))
                .thenThrow(new java.nio.file.FileSystemException("private-path", null, "synthetic disk full"));
        try (var channels = org.mockito.Mockito.mockStatic(FileChannel.class)) {
            channels.when(() -> FileChannel.open(root.resolve("sim-operations-v1/.writer.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .thenReturn(lockChannel);
            channels.when(() -> FileChannel.open(root.resolve("sim-operations-v1/events.0.log"),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)).thenReturn(appendChannel);
            sink.write("event\n");
            assertEquals("FAILED", sink.status().state());
            assertEquals("FileSystemException", sink.status().errorType());
            assertFalse(sink.status().toString().contains("private-path"));
            org.mockito.Mockito.verify(appendChannel).close();
            org.mockito.Mockito.verify(lockChannel).close();
        }
    }
}