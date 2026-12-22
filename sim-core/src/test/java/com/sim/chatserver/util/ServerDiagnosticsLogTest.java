package com.sim.chatserver.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerDiagnosticsLogTest {

    @Test
    void operationalEntryContainsOnlyTypedMetadata() {
        var incident = java.util.UUID.randomUUID();
        String value = ServerDiagnosticsLog.operationalEntry(ServerDiagnosticsLog.Event.NOTICE_UNKNOWN,
                incident, null, IllegalStateException.class);
        try (var reader = jakarta.json.Json.createReader(new java.io.StringReader(value))) {
            var entry = reader.readObject();
            assertEquals("NOTICE_UNKNOWN", entry.getString("event"));
            assertEquals(incident.toString(), entry.getString("incidentId"));
            assertEquals("IllegalStateException", entry.getString("errorType"));
            assertEquals(5, entry.size());
        }
    }

    @Test
    void cachedLoggingStatusDoesNotAccessTheFilesystem() {
        try (var files = org.mockito.Mockito.mockStatic(java.nio.file.Files.class)) {
            ServerDiagnosticsLog.status();
            files.verifyNoInteractions();
        }
    }

    @Test
    void publicOperationalSinkWorksIndependentlyOfVerboseDiagnostics(@TempDir Path root) throws Exception {
        String executable = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("win") ? "java.exe" : "java";
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-cp", System.getProperty("java.class.path"), LoggingProbe.class.getName());
        builder.redirectErrorStream(true);
        builder.environment().put("SIM_SERVER_DIAGNOSTIC_LOG_ENABLED", "false");
        builder.environment().put("SIM_SERVER_OPERATIONAL_LOG_ENABLED", "true");
        builder.environment().put("SIM_SERVER_DIAGNOSTIC_LOG_DIR", root.toString());
        builder.environment().put("SIM_SERVER_LOG_MAX_FILE_BYTES", "65536");
        builder.environment().put("SIM_SERVER_LOG_MAX_FILES", "2");
        builder.environment().put("SIM_SERVER_LOG_RETENTION_DAYS", "2");
        Process child = builder.start();
        try {
            assertTrue(child.waitFor(15, java.util.concurrent.TimeUnit.SECONDS), "Logging probe must finish");
            assertEquals(0, child.exitValue());
            String entry = java.nio.file.Files.readString(root.resolve("sim-operations-v1/events.0.log"));
            try (var reader = jakarta.json.Json.createReader(new java.io.StringReader(entry))) {
                assertEquals("REBOOT_CLAIMED", reader.readObject().getString("event"));
            }
            assertEquals(false, java.nio.file.Files.exists(root.resolve("sim-debug-v1")));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS));
            }
        }
    }

    public static class LoggingProbe {
        public static void main(String[] arguments) {
            ServerDiagnosticsLog.initialize();
            ServerDiagnosticsLog.operational(ServerDiagnosticsLog.Event.REBOOT_CLAIMED,
                    java.util.UUID.randomUUID(), java.util.UUID.randomUUID());
            if (!"READY".equals(ServerDiagnosticsLog.status().operational().state())) {
                throw new IllegalStateException("Logging probe did not become ready");
            }
        }
    }

    @Test
    void configuredAbsoluteDirectoryIsPreserved(@TempDir Path temporary) throws Exception {
        Path expected = temporary.resolve("retained logs").toAbsolutePath().normalize();
        assertEquals(expected, invokeStatic("resolveLogDirectory", new Class[]{String.class}, expected.toString()));
    }

    @Test
    void unsafeDirectoryIsRejectedInsteadOfRedirected() {
        for (String value : new String[]{"../elsewhere", "relative/nested", "bad\npath", "x".repeat(513), "//server/share"}) {
            InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                    () -> invokeStatic("resolveLogDirectory", new Class[]{String.class}, value));
            assertTrue(failure.getCause() instanceof IllegalArgumentException);
        }
    }

    @Test
    void isTruthy_acceptsExpectedTokens() throws Exception {
        assertTrue((boolean) invokeStatic("isTruthy", new Class[]{String.class}, "true"));
        assertTrue((boolean) invokeStatic("isTruthy", new Class[]{String.class}, " YES "));
        assertTrue((boolean) invokeStatic("isTruthy", new Class[]{String.class}, "1"));
        assertTrue((boolean) invokeStatic("isTruthy", new Class[]{String.class}, "on"));
        assertEquals(false, invokeStatic("isTruthy", new Class[]{String.class}, "off"));
    }

    @Test
    void safeToken_stripsLineBreaksAndFallsBack() throws Exception {
        assertEquals("abc def", invokeStatic("safeToken", new Class[]{String.class, String.class}, "abc\ndef", "x"));
        assertEquals("fallback", invokeStatic("safeToken", new Class[]{String.class, String.class}, "   ", "fallback"));
        assertEquals("fallback", invokeStatic("safeToken", new Class[]{String.class, String.class}, null, "fallback"));
    }

    @Test
    void sanitizeConfigValue_stripsControlCharsAndTruncates() throws Exception {
        String cleaned = (String) invokeStatic("sanitizeConfigValue", new Class[]{String.class}, "ab\u0000c\r\nd");
        assertEquals("abcd", cleaned);

        String longInput = "x".repeat(700);
        String truncated = (String) invokeStatic("sanitizeConfigValue", new Class[]{String.class}, longInput);
        assertEquals(512, truncated.length());
    }

    @Test
    void safeErrorMessage_flattensMultilineMessages() throws Exception {
        RuntimeException error = new RuntimeException("line1\nline2\rline3");
        String value = (String) invokeStatic("safeErrorMessage", new Class[]{Throwable.class}, error);
        assertEquals("line1 line2 line3", value);
    }

    private static Object invokeStatic(String methodName, Class<?>[] types, Object... args) throws Exception {
        Method method = ServerDiagnosticsLog.class.getDeclaredMethod(methodName, types);
        method.setAccessible(true);
        return method.invoke(null, args);
    }
}
