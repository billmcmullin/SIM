package com.sim.chatserver.service.identity;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.IllformedLocaleException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public record ScopedIdentityPolicy(boolean enabled, Duration retention, Duration verificationMaxAge,
        Set<ScopedIdentity.Grant> grants, Set<String> trustedIssuers, Set<String> fields,
        boolean allowAnonymousLinking) {

    private static final String INVALID_POLICY = "Explicit valid scoped identity policy is required";
    private static final String VALIDATION_ID = "validation";
    private static final String ENABLED_PROPERTY = "sim.identity.scoped.enabled";
    private static final String ENABLED_ENVIRONMENT = "SIM_IDENTITY_SCOPED_ENABLED";
    private static final String RETENTION_PROPERTY = "sim.identity.scoped.retention.seconds";
    private static final String RETENTION_ENVIRONMENT = "SIM_IDENTITY_SCOPED_RETENTION_SECONDS";
    private static final String VERIFICATION_PROPERTY = "sim.identity.scoped.verification.max.age.seconds";
    private static final String VERIFICATION_ENVIRONMENT = "SIM_IDENTITY_SCOPED_VERIFICATION_MAX_AGE_SECONDS";
    private static final String LINKING_PROPERTY = "sim.identity.scoped.allow.anonymous.linking";
    private static final String LINKING_ENVIRONMENT = "SIM_IDENTITY_SCOPED_ALLOW_ANONYMOUS_LINKING";
    private static final String TRUE_VALUE = com.sim.chatserver.util.CommonLiteralConstants.VALUE_TRUE;
    private static final String UNAVAILABLE = "Scoped identity collection/access is disabled or unavailable";
    private static final String GRANT_DENIED = "Scoped identity customer/grant denied";
    private static final String WRITE_DENIED = "Scoped identity write role denied";
    private static final String FIELD_DENIED = "Interaction field is not approved by policy";
    private static final String PAGE_ORIGIN = "page_origin";
    private static final String PAGE_PATH = "page_path";
    private static final String LANGUAGE = "language";
    private static final String TIMEZONE = "timezone";
    private static final String BROWSER_FAMILY = "browser_family";
    private static final String DEVICE_CATEGORY = "device_category";
    private static final String PATH_SEPARATOR = "/";
    private static final String AUTHORITY_PREFIX = "//";
    private static final String BACKSLASH = "\\";
    private static final String QUERY_DELIMITER = "?";
    private static final String FRAGMENT_DELIMITER = "#";
    private static final String INVALID_PATH = "A query-free relative page path is required";
    private static final String CHROMIUM = "chromium";
    private static final String FIREFOX = "firefox";
    private static final String WEBKIT = "webkit";
    private static final String OTHER = "other";
    private static final String UNKNOWN = "unknown";
    private static final String DESKTOP = "desktop";
    private static final String MOBILE = "mobile";
    private static final String TABLET = "tablet";
    private static final String INVALID_BROWSER = "A coarse browser category is required";
    private static final String INVALID_DEVICE = "A coarse device category is required";
    private static final String UNSUPPORTED_FIELD = "Unsupported interaction field";
    private static final String INVALID_CONTEXT = "Invalid interaction context field";
    private static final String HTTPS_SCHEME = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTPS;
    private static final String HTTP_SCHEME = com.sim.chatserver.util.CommonLiteralConstants.SCHEME_HTTP;
    private static final String INVALID_ORIGIN = "A credential/query-free page origin is required";
    private static final String SECONDS_PATTERN = "[1-9][0-9]{0,8}";
    private static final String INVALID_SECONDS = "Explicit bounded policy seconds are required";

    public ScopedIdentityPolicy(boolean enabled, Duration retention, Duration verificationMaxAge,
            Set<ScopedIdentity.Grant> grants, Set<String> trustedIssuers, Set<String> fields, boolean allowAnonymousLinking) {
        this.grants = Set.copyOf(grants);
        Set<String> issuerSnapshot = Set.copyOf(trustedIssuers);
        this.fields = Set.copyOf(fields);
        if (retention == null || verificationMaxAge == null || retention.isNegative() || verificationMaxAge.isNegative()
                || (enabled && (retention.isZero() || retention.getNano() != 0))
                || !ScopedIdentity.CONTEXT_FIELDS.containsAll(this.fields)
                || (!issuerSnapshot.isEmpty() && verificationMaxAge.isZero())) {
            throw new IllegalArgumentException(INVALID_POLICY);
        }
        this.trustedIssuers = Set.copyOf(issuerSnapshot.stream()
            .map(issuer -> new ScopedIdentity.Subject(issuer, VALIDATION_ID, VALIDATION_ID).issuer()).toList());
        this.enabled = enabled; this.retention = retention; this.verificationMaxAge = verificationMaxAge;
        this.allowAnonymousLinking = allowAnonymousLinking;
    }

    public static ScopedIdentityPolicy disabled() {
        return new ScopedIdentityPolicy(false, Duration.ZERO, Duration.ZERO, Set.of(), Set.of(), Set.of(), false);
    }

    public static ScopedIdentityPolicy configured(Set<ScopedIdentity.Grant> approvedGrants,
            Set<String> approvedIssuers, Set<String> approvedFields) {
        String enabled = setting(ENABLED_PROPERTY, ENABLED_ENVIRONMENT);
        if (!TRUE_VALUE.equalsIgnoreCase(enabled)) {
            return disabled();
        }
        Duration retention = seconds(setting(RETENTION_PROPERTY, RETENTION_ENVIRONMENT));
        Duration verification = approvedIssuers.isEmpty() ? Duration.ZERO
            : seconds(setting(VERIFICATION_PROPERTY, VERIFICATION_ENVIRONMENT));
        boolean allowLink = TRUE_VALUE.equalsIgnoreCase(setting(LINKING_PROPERTY, LINKING_ENVIRONMENT));
        return new ScopedIdentityPolicy(true, retention, verification, approvedGrants, approvedIssuers, approvedFields, allowLink);
    }

    void authorize(ScopedIdentity.Access access, ScopedIdentity.Scope scope, boolean write) {
        if (!enabled || access == null || scope == null) throw new SecurityException(UNAVAILABLE);
        if (!access.customerId().equals(scope.customerId()) || !grants.contains(scope.grant())) {
            throw new SecurityException(GRANT_DENIED);
        }
        if (write && access.role() == ScopedIdentity.Role.ANALYST) {
            throw new SecurityException(WRITE_DENIED);
        }
    }

    void validateContext(Map<String, String> context) {
        Map<String, String> snapshot = ScopedIdentity.contextSnapshot(context);
        if (!fields.containsAll(snapshot.keySet())) throw new SecurityException(FIELD_DENIED);
        for (var entry : snapshot.entrySet()) {
            String value = entry.getValue();
            try {
            switch (entry.getKey()) {
                case PAGE_ORIGIN -> origin(value);
                case PAGE_PATH -> {
                    URI path = URI.create(value);
                    if (value.isEmpty() || value.charAt(0) != '/' || value.contains(BACKSLASH) || path.getRawAuthority() != null
                            || path.getRawQuery() != null || path.getRawFragment() != null
                            || path.getPath().startsWith(AUTHORITY_PREFIX) || path.getPath().contains(QUERY_DELIMITER)
                            || path.getPath().contains(FRAGMENT_DELIMITER) || path.getPath().contains(BACKSLASH)) {
                        throw new IllegalArgumentException(INVALID_PATH);
                    }
                }
                case LANGUAGE -> new Locale.Builder().setLanguageTag(value).build();
                case TIMEZONE -> ZoneId.of(value);
                case BROWSER_FAMILY -> {
                    if (!Set.of(CHROMIUM, FIREFOX, WEBKIT, OTHER, UNKNOWN).contains(value)) {
                        throw new IllegalArgumentException(INVALID_BROWSER);
                    }
                }
                case DEVICE_CATEGORY -> {
                    if (!Set.of(DESKTOP, MOBILE, TABLET, OTHER, UNKNOWN).contains(value)) {
                        throw new IllegalArgumentException(INVALID_DEVICE);
                    }
                }
                default -> throw new IllegalArgumentException(UNSUPPORTED_FIELD);
            }
            } catch (IllegalArgumentException | DateTimeException | IllformedLocaleException error) {
                throw new IllegalArgumentException(INVALID_CONTEXT);
            }
        }
    }

    private static void origin(String value) {
        URI uri = URI.create(value);
        if (!(HTTPS_SCHEME.equalsIgnoreCase(uri.getScheme()) || HTTP_SCHEME.equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || (uri.getPath() != null && !uri.getPath().isEmpty() && !uri.getPath().equals(PATH_SEPARATOR))) {
            throw new IllegalArgumentException(INVALID_ORIGIN);
        }
    }

    private static String setting(String property, String environment) {
        String value = System.getProperty(property);
        if (value == null) value = System.getenv(environment);
        return value == null ? null : value.strip();
    }

    private static Duration seconds(String value) {
        if (value == null || !value.matches(SECONDS_PATTERN)) {
            throw new IllegalArgumentException(INVALID_SECONDS);
        }
        return Duration.ofSeconds(Long.parseLong(value));
    }
}