package com.sim.chatserver.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

final class RetainedLogSink {
    enum Kind { DEBUG, OPERATIONS }
    private static final Logger LOG = Logger.getLogger(RetainedLogSink.class.getName());
    private static final int MAX_SEGMENTS = 64;
    private final boolean enabled;
    private final String configuredDirectory;
    private final Kind kind;
    private final Map<String, String> settings;
    private final Clock clock;
    private Path directory;
    private long maxBytes;
    private int maxFiles;
    private int days;
    private String state;
    private long failures;
    private long writes;
    private Instant lastWrite;
    private Instant lastFailure;
    private String errorType = "";
    private volatile ServerDiagnosticsLog.SinkStatus snapshot;

    RetainedLogSink(boolean enabled, String directory, Kind kind, Map<String, String> settings, Clock clock) {
        this.enabled = enabled;
        this.configuredDirectory = directory;
        this.kind = kind;
        this.settings = Map.copyOf(settings);
        this.clock = clock;
        this.state = enabled ? "UNINITIALIZED" : "DISABLED";
        publishStatus();
    }

    ServerDiagnosticsLog.SinkStatus status() { return snapshot; }

    private void publishStatus() {
        snapshot = new ServerDiagnosticsLog.SinkStatus(enabled, state, failures, writes, lastWrite, lastFailure, errorType);
    }

    synchronized void recordFailure(RuntimeException failure) {
        if (enabled) failed(failure);
    }

    synchronized void initialize() {
        if (!enabled || "READY".equals(state)) return;
        try {
            withLock(() -> {
                prune();
                Path probe = directory.resolve(".write-probe");
                requireRegularOrAbsent(probe);
                try (var channel = FileChannel.open(probe, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                    channel.write(ByteBuffer.wrap(new byte[]{0}));
                } finally { Files.deleteIfExists(probe); }
            });
            state = "READY";
            publishStatus();
        } catch (IOException | RuntimeException failure) { failed(failure); }
    }

    synchronized void write(String entry) {
        if (!enabled) return;
        try {
            byte[] encoded = entry.getBytes(StandardCharsets.UTF_8);
            if (encoded.length > 32768) {
                encoded = (new String(encoded, 0, 32000, StandardCharsets.UTF_8) + "\n[truncated]\n").getBytes(StandardCharsets.UTF_8);
            }
            byte[] bytes = encoded;
            withLock(() -> {
                prune();
                Path active = segment(0);
                requireRegularOrAbsent(active);
                if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)
                        && (Files.size(active) + bytes.length > maxBytes
                            || !Files.getLastModifiedTime(active, LinkOption.NOFOLLOW_LINKS).toInstant()
                                .atOffset(ZoneOffset.UTC).toLocalDate().equals(clock.instant().atOffset(ZoneOffset.UTC).toLocalDate()))) {
                    rotate();
                }
                try (var channel = FileChannel.open(active, StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) channel.write(buffer);
                }
                Files.getFileAttributeView(active, java.nio.file.attribute.BasicFileAttributeView.class,
                        LinkOption.NOFOLLOW_LINKS).setTimes(java.nio.file.attribute.FileTime.from(clock.instant()), null, null);
            });
            writes++;
            lastWrite = clock.instant();
            state = "READY";
            publishStatus();
        } catch (IOException | RuntimeException failure) { failed(failure); }
    }

    private void withLock(IoWork work) throws IOException {
        if (directory == null) {
            long configuredBytes = number("bytes", 65536, 67108864);
            int configuredFiles = (int) number("files", 2, MAX_SEGMENTS);
            int configuredDays = (int) number("days", 1, 365);
            Path root = ServerDiagnosticsLog.resolveLogDirectory(configuredDirectory);
            if (kind == Kind.OPERATIONS && (configuredDirectory == null || !Path.of(configuredDirectory.trim()).isAbsolute())) {
                throw new IllegalArgumentException("Operational logging requires an explicit absolute directory");
            }
            maxBytes = configuredBytes;
            maxFiles = configuredFiles;
            days = configuredDays;
            directory = root.resolve(kind == Kind.OPERATIONS ? "sim-operations-v1" : "sim-debug-v1");
        }
        rejectSymbolicAncestors(directory);
        Files.createDirectories(directory);
        rejectSymbolicAncestors(directory);
        Path lock = directory.resolve(".writer.lock");
        requireRegularOrAbsent(lock);
        try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var held = channel.tryLock()) {
            if (held == null) throw new IOException("Retained log writer is busy");
            work.run();
        }
    }

    private long number(String key, long minimum, long maximum) {
        String value = settings.get(key);
        if (value == null || !value.matches("[1-9][0-9]{0,9}")) throw new IllegalArgumentException("Invalid retained log limit");
        long parsed = Long.parseLong(value);
        if (parsed < minimum || parsed > maximum) throw new IllegalArgumentException("Retained log limit is out of range");
        return parsed;
    }

    private void prune() throws IOException {
        Instant cutoff = clock.instant().minus(days, ChronoUnit.DAYS);
        for (int index = 0; index < MAX_SEGMENTS; index++) {
            Path file = segment(index);
            requireRegularOrAbsent(file);
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                    && (index >= maxFiles || Files.size(file) > maxBytes
                        || Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff))) {
                Files.delete(file);
            }
        }
    }

    private void rotate() throws IOException {
        Files.deleteIfExists(segment(maxFiles - 1));
        for (int index = maxFiles - 2; index >= 0; index--) {
            Path source = segment(index);
            if (Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(source, segment(index + 1), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private Path segment(int index) { return directory.resolve("events." + index + ".log"); }

    private static void requireRegularOrAbsent(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe retained log entry");
    }

    private static void rejectSymbolicAncestors(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("Symbolic retained log directories are not permitted");
        }
    }

    private void failed(Exception failure) {
        boolean report = !"FAILED".equals(state);
        failures++;
        lastFailure = clock.instant();
        errorType = failure.getClass().getSimpleName();
        state = "FAILED";
        publishStatus();
        if (report) {
            try { LOG.log(Level.WARNING, "Retained {0} logging unavailable. errorType={1}", new Object[]{kind.name(), errorType}); }
            catch (RuntimeException ignored) { }
        }
    }

    @FunctionalInterface
    private interface IoWork { void run() throws IOException; }
}