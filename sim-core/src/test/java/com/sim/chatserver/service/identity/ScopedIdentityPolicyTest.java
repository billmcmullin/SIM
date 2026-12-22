package com.sim.chatserver.service.identity;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class ScopedIdentityPolicyTest {
    private final ScopedIdentity.Scope scope = new ScopedIdentity.Scope("a".repeat(64), "embed", "customer", "session");
    private final ScopedIdentity.Access admin = new ScopedIdentity.Access("actor", "customer", ScopedIdentity.Role.ADMIN);

    @Test
    void disabledPolicyDeniesWithoutRequiringAnyCollectionConfiguration() {
        var policy = ScopedIdentityPolicy.disabled();
        assertFalse(policy.enabled());
        assertThrows(SecurityException.class, () -> policy.authorize(admin, scope, false));
        assertThrows(SecurityException.class, () -> policy.authorize(admin, scope, true));
    }

    @Test
    void scopesCustomersAndWriteRolesAreExplicit() {
        var policy = policy(Set.of("language"));
        assertDoesNotThrow(() -> policy.authorize(admin, scope, true));
        var analyst = new ScopedIdentity.Access("analyst", "customer", ScopedIdentity.Role.ANALYST);
        assertDoesNotThrow(() -> policy.authorize(analyst, scope, false));
        assertThrows(SecurityException.class, () -> policy.authorize(analyst, scope, true));
        assertThrows(SecurityException.class, () -> policy.authorize(
                new ScopedIdentity.Access("actor", "other-customer", ScopedIdentity.Role.ADMIN), scope, false));
        assertThrows(SecurityException.class, () -> policy.authorize(admin,
                new ScopedIdentity.Scope("b".repeat(64), "embed", "customer", "session"), false));
    }

    @Test
    void contextRequiresBothFixedAndPolicyAllowlistsAndSafeFieldShapes() {
        var limited = policy(Set.of("language"));
        assertDoesNotThrow(() -> limited.validateContext(Map.of("language", "en-US")));
        assertThrows(SecurityException.class, () -> limited.validateContext(Map.of("timezone", "UTC")));
        var policy = policy(ScopedIdentity.CONTEXT_FIELDS);
        for (Map<String, String> context : java.util.List.of(
                Map.of("page_origin", "https://user:secret@example.test"),
                Map.of("page_origin", "https://example.test/path?token=secret"),
                Map.of("page_path", "/path?token=secret"), Map.of("page_path", "/%2Foutside.test"),
                Map.of("timezone", "Not/AZone"), Map.of("language", "not_a_tag"),
                Map.of("browser_family", "arbitrary-raw-agent"), Map.of("device_category", "fingerprint"))) {
            assertThrows(IllegalArgumentException.class, () -> policy.validateContext(context));
        }
        assertDoesNotThrow(() -> policy.validateContext(Map.of("page_origin", "https://example.test",
                "page_path", "/docs", "timezone", "UTC", "language", "en", "browser_family", "chromium", "device_category", "desktop")));
    }

    @Test
    void enabledPolicyNeedsExplicitPositiveRetentionAndCannotApproveRawFields() {
        assertThrows(IllegalArgumentException.class, () -> new ScopedIdentityPolicy(true, Duration.ZERO,
                Duration.ZERO, Set.of(scope.grant()), Set.of(), Set.of(), false));
        assertThrows(IllegalArgumentException.class, () -> policy(Set.of("ip")));
    }

    @Test
    void configuredFeatureIsOffUnlessExplicitlyEnabledAndRetentionIsProvided() {
        String oldEnabled = System.getProperty("sim.identity.scoped.enabled");
        String oldRetention = System.getProperty("sim.identity.scoped.retention.seconds");
        try {
            System.setProperty("sim.identity.scoped.enabled", "false");
            assertFalse(ScopedIdentityPolicy.configured(Set.of(), Set.of(), Set.of()).enabled());
            System.setProperty("sim.identity.scoped.enabled", "true");
            System.setProperty("sim.identity.scoped.retention.seconds", "invalid");
            assertThrows(IllegalArgumentException.class,
                    () -> ScopedIdentityPolicy.configured(Set.of(scope.grant()), Set.of(), Set.of()));
            System.setProperty("sim.identity.scoped.retention.seconds", "3600");
            assertDoesNotThrow(() -> ScopedIdentityPolicy.configured(Set.of(scope.grant()), Set.of(), Set.of()));
        } finally {
            restore("sim.identity.scoped.enabled", oldEnabled);
            restore("sim.identity.scoped.retention.seconds", oldRetention);
        }
    }

    private ScopedIdentityPolicy policy(Set<String> fields) {
        return new ScopedIdentityPolicy(true, Duration.ofHours(1), Duration.ZERO,
                Set.of(scope.grant()), Set.of(), fields, false);
    }

    private static void restore(String property, String previous) {
        if (previous == null) System.clearProperty(property);
        else System.setProperty(property, previous);
    }
}