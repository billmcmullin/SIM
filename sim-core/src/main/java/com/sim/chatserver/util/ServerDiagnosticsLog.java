package com.sim.chatserver.util;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.time.Clock;
import java.util.UUID;

/**
 * Separately enabled bounded file sinks for detailed diagnostics and redacted operational events.
 */
public final class ServerDiagnosticsLog {

    private static final Logger log = Logger.getLogger(ServerDiagnosticsLog.class.getCanonicalName());

    private static final String EMPTY = "";
    private static final String DEFAULT_COMPONENT = "server";
    private static final String DEFAULT_EVENT = "event";
    private static final String ENTRY_SEPARATOR = "================================================================================";
    private static final String ENTRY_TIMESTAMP = "Timestamp : ";
    private static final String ENTRY_COMPONENT = "Component : ";
    private static final String ENTRY_REQUEST_ID = "RequestId : ";
    private static final String ENTRY_NO_REQUEST = "(none)";
    private static final String ENTRY_EVENT = "Event     : ";
    private static final String ENTRY_DETAILS = "Details:";
    private static final String ENTRY_ERROR = "Error:";
    private static final String ENTRY_COLON_SPACE = ": ";
    private static final String ENTRY_STACK_TRACE = "Stack Trace:";
    private static final String TRUTHY_TRUE = com.sim.chatserver.util.CommonLiteralConstants.VALUE_TRUE;
    private static final String TRUTHY_ONE = "1";
    private static final String TRUTHY_YES = com.sim.chatserver.util.CommonLiteralConstants.VALUE_YES;
    private static final String TRUTHY_Y = "y";
    private static final String TRUTHY_ON = "on";

    private static final String ENV_ENABLED = "SIM_SERVER_DIAGNOSTIC_LOG_ENABLED";
    private static final String ENV_DIR = "SIM_SERVER_DIAGNOSTIC_LOG_DIR";

    private static final String DEFAULT_DIR_NAME = "sim-diagnostics";
    private static final int MAX_CONFIG_VALUE_LEN = 512;
    private static final Pattern SAFE_BOOL_TEXT = Pattern.compile("^(?i:true|false|1|0|yes|no|y|n|on|off)$");
    private static final Pattern SAFE_DIR_TOKEN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Map<String, String> ENV_VALUES = new ProcessBuilder().environment();
    private static final String ENABLED_ENV_VALUE = readValidatedEnvValue(ENV_ENABLED, SAFE_BOOL_TEXT,
            "Ignoring unsafe diagnostics config from env {0}");
    private static final String DIR_ENV_VALUE = ENV_VALUES.get(ENV_DIR);

    public record SinkStatus(boolean enabled, String state, long failureCount, long writeCount,
                             Instant lastWriteAt, Instant lastFailureAt, String errorType) { }
    public record LoggingStatus(SinkStatus diagnostics, SinkStatus operational) { }
    public enum Event {
        SCHEDULER_STARTED, SCHEDULER_STOPPED, TICK_COMPLETED, TICK_FAILED, TICK_ABORTED, LOCK_NOT_ACQUIRED,
        OPERATION_FAILED, OBSERVED_UP, OBSERVED_DOWN, OBSERVED_DISABLED, OBSERVED_UNKNOWN, OBSERVED_CONFIG_ERROR,
        STALE_OFFLINE_CANCELLED, NOTICE_QUEUED_OFFLINE, NOTICE_QUEUED_RECOVERY, NOTICE_INTERRUPTED_UNKNOWN,
        NOTICE_CONFIG_CHANGED, NOTICE_SEND_CLAIMED, NOTICE_ACCEPTED, NOTICE_RETRY, NOTICE_EXHAUSTED, NOTICE_UNKNOWN,
        REBOOT_CLAIMED, REBOOT_SUBMITTED, REBOOT_SKIPPED_CONFIG, REBOOT_FAILED_CONFIG, REBOOT_UNKNOWN
    }

    private static final RetainedLogSink DEBUG_SINK = new RetainedLogSink(isEnabled(), DIR_ENV_VALUE,
            RetainedLogSink.Kind.DEBUG, retentionSettings(), Clock.systemUTC());
    private static final RetainedLogSink OPERATIONAL_SINK = new RetainedLogSink(
            isTruthy(ENV_VALUES.get("SIM_SERVER_OPERATIONAL_LOG_ENABLED")), DIR_ENV_VALUE,
            RetainedLogSink.Kind.OPERATIONS, retentionSettings(), Clock.systemUTC());

    public static void initialize() {
        DEBUG_SINK.initialize();
        OPERATIONAL_SINK.initialize();
    }

    public static LoggingStatus status() { return new LoggingStatus(DEBUG_SINK.status(), OPERATIONAL_SINK.status()); }

    public static void operational(Event event, UUID incident, UUID subject) { operational(event, incident, subject, null); }

    public static void operational(Event event, UUID incident, UUID subject, Class<? extends Throwable> failureType) {
        if (!OPERATIONAL_SINK.status().enabled()) return;
        try { OPERATIONAL_SINK.write(operationalEntry(event, incident, subject, failureType)); }
        catch (RuntimeException failure) { OPERATIONAL_SINK.recordFailure(failure); }
    }

    static String operationalEntry(Event event, UUID incident, UUID subject, Class<? extends Throwable> failureType) {
        String type = failureType == null ? "" : failureType.getSimpleName();
        if (!type.matches("[A-Za-z0-9_$]{0,96}")) type = "OtherException";
        return "{\"timestamp\":\"" + Instant.now() + "\",\"event\":\"" + event.name()
                + "\",\"incidentId\":\"" + (incident == null ? "" : incident)
                + "\",\"subjectId\":\"" + (subject == null ? "" : subject)
                + "\",\"errorType\":\"" + type + "\"}\n";
    }

    private static Map<String, String> retentionSettings() {
        return Map.of("bytes", ENV_VALUES.getOrDefault("SIM_SERVER_LOG_MAX_FILE_BYTES", "8388608"),
                "files", ENV_VALUES.getOrDefault("SIM_SERVER_LOG_MAX_FILES", "8"),
                "days", ENV_VALUES.getOrDefault("SIM_SERVER_LOG_RETENTION_DAYS", "14"));
    }

    private ServerDiagnosticsLog() {
    }

    public static void write(String component, String requestId, String event, String details) {
        write(component, requestId, event, details, null);
    }

    public static void write(String component, String requestId, String event, String details, Throwable error) {
        if (!isEnabled()) {
            return;
        }

        String comp = safeToken(component, DEFAULT_COMPONENT);
        String req = safeToken(requestId, EMPTY);
        String evt = safeToken(event, DEFAULT_EVENT);

        try { DEBUG_SINK.write(buildEntry(comp, req, evt, details, error)); }
        catch (RuntimeException failure) { DEBUG_SINK.recordFailure(failure); }
    }

    private static boolean isEnabled() {
        String enabledRaw = ENABLED_ENV_VALUE;
        String dirRaw = DIR_ENV_VALUE;

        if (enabledRaw == null) {
            return dirRaw != null && !dirRaw.isBlank();
        }
        return isTruthy(enabledRaw);
    }

    static Path resolveLogDirectory(String configured) {
        if (configured == null || configured.isBlank()) {
            return Paths.get(DEFAULT_DIR_NAME).toAbsolutePath().normalize();
        }
        if (configured.length() > MAX_CONFIG_VALUE_LEN || configured.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid diagnostics directory configuration");
        }
        String value = configured.trim();
        if (value.startsWith("//") || value.startsWith("\\\\")) {
            throw new IllegalArgumentException("Network diagnostics directories are not supported");
        }
        Path directory = Paths.get(value);
        if (!directory.isAbsolute() && !SAFE_DIR_TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException("Relative diagnostics directory must be a single safe token");
        }
        for (Path part : directory) {
            if ("..".equals(part.toString()) || ".".equals(part.toString())) {
                throw new IllegalArgumentException("Diagnostics directory traversal is not permitted");
            }
        }
        if (directory.getNameCount() == 0) throw new IllegalArgumentException("Diagnostics directory cannot be a filesystem root");
        return directory.toAbsolutePath().normalize();
    }

    private static String buildEntry(String component, String requestId, String event, String details, Throwable error) {
        String lineSep = System.lineSeparator();
        StringBuilder entry = new StringBuilder(1024);
        entry.append(ENTRY_SEPARATOR)
            .append(lineSep)
            .append(ENTRY_TIMESTAMP).append(Instant.now()).append(lineSep)
            .append(ENTRY_COMPONENT).append(component).append(lineSep)
            .append(ENTRY_REQUEST_ID).append(requestId.isBlank() ? ENTRY_NO_REQUEST : requestId).append(lineSep)
            .append(ENTRY_EVENT).append(event).append(lineSep);

        if (details != null && !details.isBlank()) {
            entry.append(ENTRY_DETAILS).append(lineSep)
                .append(details)
                .append(lineSep);
        }

        if (error != null) {
            entry.append(ENTRY_ERROR)
                .append(lineSep)
                .append(error.getClass().getCanonicalName())
                .append(ENTRY_COLON_SPACE)
                .append(safeErrorMessage(error))
                .append(lineSep);

            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            entry.append(ENTRY_STACK_TRACE)
                .append(lineSep)
                .append(sw)
                .append(lineSep);
        }

        entry.append(ENTRY_SEPARATOR)
            .append(lineSep)
            .append(lineSep);
        return entry.toString();
    }

    private static boolean isTruthy(String value) {
    String normalized = value == null ? EMPTY : value.trim().toLowerCase(Locale.ROOT);
    return TRUTHY_TRUE.equals(normalized)
        || TRUTHY_ONE.equals(normalized)
        || TRUTHY_YES.equals(normalized)
        || TRUTHY_Y.equals(normalized)
        || TRUTHY_ON.equals(normalized);
    }

    private static String safeToken(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String cleaned = value.replace('\r', ' ').replace('\n', ' ').trim();
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String readValidatedEnvValue(String name, Pattern pattern, String warningMessage) {
        String sanitized = sanitizeConfigValue(ENV_VALUES.get(name));
        if (sanitized == null) {
            return null;
        }
        if (!pattern.matcher(sanitized).matches()) {
            log.log(Level.WARNING, warningMessage, name);
            return null;
        }
        return sanitized;
    }

    private static String sanitizeConfigValue(String value) {
        if (value == null) {
            return null;
        }

        StringBuilder cleaned = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!Character.isISOControl(c)) {
                cleaned.append(c);
            }
        }

        String trimmed = trimToNull(cleaned.toString());
        if (trimmed == null) {
            return null;
        }
        if (trimmed.length() > MAX_CONFIG_VALUE_LEN) {
            return TextIoSanitizerUtil.safeSlice(trimmed, 0, MAX_CONFIG_VALUE_LEN);
        }
        return trimmed;
    }

    private static String safeErrorMessage(Throwable error) {
        if (error == null) {
            return EMPTY;
        }
        String msg = error.getMessage();
        if (msg == null) {
            return EMPTY;
        }
        return msg.replace('\r', ' ').replace('\n', ' ').trim();
    }
}
