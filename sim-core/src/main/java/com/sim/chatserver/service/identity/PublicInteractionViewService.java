package com.sim.chatserver.service.identity;

import java.io.StringReader;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import jakarta.json.Json;
import jakarta.json.JsonString;

public final class PublicInteractionViewService {
    private static final String TEXT_PUBLICINTERACTION_IMPORTEDMETADATA_UNVERIFIED_REDACTED = "PublicInteraction.ImportedMetadata[unverified,redacted]";
    private static final String FIELD_UPSTREAM_KEY = "upstream_key";
    private static final String FIELD_ORIGIN = "origin";
    private static final String FIELD_SESSION_ID = com.sim.chatserver.util.CommonLiteralConstants.SQL_COL_SESSION_ID;
    private static final String FIELD_METADATA_STATUS = "metadata_status";
    private static final String FIELD_METADATA_FORMAT = "metadata_format";
    private static final String FIELD_USERNAME_CONFLICT = "username_conflict";
    private static final String FIELD_IP_PRESENT = "ip_present";
    private static final String FIELD_INVALID_FIELDS = "invalid_fields";

    private static final String DENIED = "Interaction context access denied";
    private static final String UNAVAILABLE = "Interaction context unavailable";
    private static final String REDACTED_OBSERVATION = "PublicInteraction.Observation[anonymous,redacted]";
    private static final String EMPTY = "";
    private static final String METADATA_TABLE = "widget_chat_metadata";
    private static final String INTERACTION_TABLE = "sim_public_interactions";
    private static final String REGISTRY_TABLE = "widget_entries";
    private static final String INVALID_SCHEMA = "Invalid synthetic pilot schema";
    private static final String INVALID_LIMIT = "Interaction limit must be between 1 and 100";
    private static final String OBSERVED_AT = "observed_at";
    private static final String CONTEXT_JSON = "context_json";
    private static final String EXISTS_SQL = "SELECT to_regclass(?) IS NOT NULL AND to_regclass(?) IS NOT NULL";
        private static final String IMPORTED_METADATA_SQL = """
                        SELECT observed_at, origin, session_id, metadata_status, metadata_format,
                                     username_conflict, ip_present, invalid_fields
                        FROM %s
                        WHERE upstream_key = ? AND embed_id = ? AND widget_chat_id = ? AND origin = ?
                            AND observed_at > ? AND observed_at <= ?
                        """;
    private static final String SELECT_SQL = """
            SELECT e.observed_at, e.context_json::text AS context_json
            FROM %s m
            JOIN %s e
              ON e.upstream_key = m.upstream_key AND e.embed_id = m.embed_id
             AND e.visitor_id::text = m.username
            WHERE m.upstream_key = ? AND m.embed_id = ? AND m.widget_chat_id = ?
              AND m.origin = ? AND m.metadata_status = 'parsed'
              AND NOT m.username_conflict AND NOT m.invalid_fields
              AND e.site_key = ? AND e.site_id = ? AND e.customer_id = ?
              AND e.evidence_level = 'ANONYMOUS' AND e.expires_at > ?
              AND e.observed_at > ? AND e.observed_at <= ?
            ORDER BY e.observed_at DESC, e.event_id
            LIMIT ?
            """;

    public record Observation(Instant observedAt, Map<String, String> context) {
        public Observation(Instant observedAt, Map<String, String> context) {
            this.observedAt = Objects.requireNonNull(observedAt);
            this.context = Map.copyOf(context);
        }

        public ScopedIdentity.Level level() { return ScopedIdentity.Level.ANONYMOUS; }
        @Override public String toString() { return REDACTED_OBSERVATION; }
    }

    public record ImportedMetadata(Instant importedAt, String origin, String sessionId,
            String status, String format, boolean usernameConflict, boolean ipPresent, boolean invalidFields) {
        public ImportedMetadata(Instant importedAt, String origin, String sessionId,
                String status, String format, boolean usernameConflict, boolean ipPresent, boolean invalidFields) {
            this.importedAt = Objects.requireNonNull(importedAt);
            ScopedIdentity.identifier(origin, 2048);
            this.sessionId = Objects.requireNonNull(sessionId);
            if (!sessionId.isEmpty()) ScopedIdentity.identifier(sessionId, 2048);
            ScopedIdentity.identifier(status, 32);
            ScopedIdentity.identifier(format, 16);
            this.origin = origin;
            this.status = status;
            this.format = format;
            this.usernameConflict = usernameConflict;
            this.ipPresent = ipPresent;
            this.invalidFields = invalidFields;
        }

        @Override public String toString() { return TEXT_PUBLICINTERACTION_IMPORTEDMETADATA_UNVERIFIED_REDACTED; }
    }

    private final DataSource dataSource;
    private final PublicInteractionService.Policy policy;
    private final Clock clock;
    private final String metadataTable;
    private final String interactionTable;
    private final String widgetRegistryTable;

    public PublicInteractionViewService(DataSource dataSource, PublicInteractionService.Policy policy, Clock clock) {
        this(dataSource, policy, clock, null);
    }

    private PublicInteractionViewService(DataSource dataSource, PublicInteractionService.Policy policy, Clock clock, String schema) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.policy = Objects.requireNonNull(policy);
        this.clock = Objects.requireNonNull(clock);
        String prefix = schema == null ? EMPTY : schema + '.';
        this.metadataTable = prefix + METADATA_TABLE;
        this.interactionTable = prefix + INTERACTION_TABLE;
        this.widgetRegistryTable = prefix + REGISTRY_TABLE;
    }

    public static PublicInteractionViewService forSyntheticSchema(DataSource dataSource,
            PublicInteractionService.Policy policy, Clock clock, String schema) {
        if (!SyntheticInteractionPilot.validSchema(schema)) {
            throw new IllegalArgumentException(INVALID_SCHEMA);
        }
        return new PublicInteractionViewService(dataSource, policy, clock, schema);
    }

    public List<Observation> observations(ScopedIdentity.Access access, String siteId,
            ScopedIdentity.Grant grant, String chatId, int limit) throws SQLException {
        PublicInteractionService.Site site = authorize(access, siteId, grant);
        ScopedIdentity.identifier(chatId, 2048);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException(INVALID_LIMIT);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try (var connection = dataSource.getConnection()) {
            try (var exists = connection.prepareStatement(EXISTS_SQL)) {
                exists.setQueryTimeout(2);
                exists.setString(1, metadataTable);
                exists.setString(2, interactionTable);
                try (var result = exists.executeQuery()) {
                    if (!result.next() || !result.getBoolean(1)) return List.of();
                }
            }
            try (var statement = connection.prepareStatement(SELECT_SQL.formatted(metadataTable, interactionTable))) {
                bind(statement, site, grant, chatId, now, limit);
                List<Observation> observations = new ArrayList<>();
                try (var rows = statement.executeQuery()) {
                    while (rows.next() && observations.size() < limit) {
                        Instant at = rows.getTimestamp(OBSERVED_AT).toInstant();
                        observations.add(new Observation(at, context(rows.getString(CONTEXT_JSON), site)));
                    }
                }
                return List.copyOf(observations);
            }
        } catch (SQLException error) {
            throw new SQLException(UNAVAILABLE, error.getSQLState(), error.getErrorCode());
        } catch (RuntimeException error) {
            throw new SQLException(UNAVAILABLE);
        }
    }

    public Optional<PublicInteractionService.Site> importedChatSite(ScopedIdentity.Access access,
            String embedId, String chatId) throws SQLException {
        if (!policy.enabled() || access == null || access.role() != ScopedIdentity.Role.ADMIN
                || policy.sites().values().stream().noneMatch(site -> site.grant().customerId().equals(access.customerId()))) {
            throw new SecurityException(DENIED);
        }
        ScopedIdentity.identifier(embedId, 256);
        ScopedIdentity.identifier(chatId, 2048);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try (var connection = dataSource.getConnection()) {
            try (var exists = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
                exists.setQueryTimeout(2);
                exists.setString(1, metadataTable);
                try (var result = exists.executeQuery()) {
                    if (!result.next() || !result.getBoolean(1)) return Optional.empty();
                }
            }
            try (var statement = connection.prepareStatement("SELECT upstream_key, origin, observed_at FROM "
                    + metadataTable + " WHERE embed_id = ? AND widget_chat_id = ?")) {
                statement.setQueryTimeout(2);
                statement.setMaxRows(2);
                statement.setString(1, embedId);
                statement.setString(2, chatId);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    String upstream = rows.getString(FIELD_UPSTREAM_KEY);
                    String origin = rows.getString(FIELD_ORIGIN);
                    Instant importedAt = rows.getTimestamp(OBSERVED_AT).toInstant();
                    if (rows.next() || importedAt.isAfter(now)) return Optional.empty();
                    var matches = policy.sites().values().stream()
                            .filter(site -> site.grant().customerId().equals(access.customerId())
                                    && site.grant().embedId().equals(embedId) && site.grant().upstreamKey().equals(upstream)
                                    && site.origin().equals(origin) && importedAt.isAfter(now.minus(site.retention())))
                            .limit(2).toList();
                    return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
                }
            }
        } catch (SQLException error) {
            throw new SQLException(UNAVAILABLE, error.getSQLState(), error.getErrorCode());
        } catch (RuntimeException error) {
            throw new SQLException(UNAVAILABLE);
        }
    }

    public Optional<ImportedMetadata> importedMetadata(ScopedIdentity.Access access, String siteId,
            ScopedIdentity.Grant grant, String chatId) throws SQLException {
        PublicInteractionService.Site site = authorize(access, siteId, grant);
        ScopedIdentity.identifier(chatId, 2048);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try (var connection = dataSource.getConnection()) {
            try (var exists = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
                exists.setQueryTimeout(2);
                exists.setString(1, metadataTable);
                try (var result = exists.executeQuery()) {
                    if (!result.next() || !result.getBoolean(1)) return Optional.empty();
                }
            }
            try (var statement = connection.prepareStatement(IMPORTED_METADATA_SQL.formatted(metadataTable))) {
                statement.setQueryTimeout(2);
                statement.setMaxRows(2);
                statement.setString(1, grant.upstreamKey());
                statement.setString(2, grant.embedId());
                statement.setString(3, chatId);
                statement.setString(4, site.origin());
                statement.setTimestamp(5, Timestamp.from(now.minus(site.retention())));
                statement.setTimestamp(6, Timestamp.from(now));
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    var metadata = new ImportedMetadata(rows.getTimestamp(OBSERVED_AT).toInstant(),
                            rows.getString(FIELD_ORIGIN), rows.getString(FIELD_SESSION_ID), rows.getString(FIELD_METADATA_STATUS),
                            rows.getString(FIELD_METADATA_FORMAT), rows.getBoolean(FIELD_USERNAME_CONFLICT),
                            rows.getBoolean(FIELD_IP_PRESENT), rows.getBoolean(FIELD_INVALID_FIELDS));
                    if (rows.next() || !site.origin().equals(metadata.origin())
                            || !metadata.importedAt().isAfter(now.minus(site.retention()))
                            || metadata.importedAt().isAfter(now)) throw new IllegalArgumentException();
                    return Optional.of(metadata);
                }
            }
        } catch (SQLException error) {
            throw new SQLException(UNAVAILABLE, error.getSQLState(), error.getErrorCode());
        } catch (RuntimeException error) {
            throw new SQLException(UNAVAILABLE);
        }
    }

    public Optional<String> registeredWidgetName(ScopedIdentity.Access access, String siteId,
            ScopedIdentity.Grant grant, String registryUpstreamKey) throws SQLException {
        PublicInteractionService.Site site = authorize(access, siteId, grant);
        if (registryUpstreamKey == null) return Optional.empty();
        if (!site.grant().upstreamKey().equals(registryUpstreamKey)) throw new SecurityException(DENIED);
        try (var connection = dataSource.getConnection()) {
            try (var exists = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
                exists.setQueryTimeout(2);
                exists.setString(1, widgetRegistryTable);
                try (var result = exists.executeQuery()) {
                    if (!result.next() || !result.getBoolean(1)) return Optional.empty();
                }
            }
            try (var statement = connection.prepareStatement("SELECT display_name FROM " + widgetRegistryTable + " WHERE widget_id = ?")) {
                statement.setQueryTimeout(2);
                statement.setMaxRows(2);
                statement.setString(1, grant.embedId());
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    String name = rows.getString(1);
                    if (rows.next() || name == null || name.isBlank()) return Optional.empty();
                    ScopedIdentity.identifier(name, 1024);
                    if (name.codePointCount(0, name.length()) > 256) throw new IllegalArgumentException();
                    return Optional.of(name);
                }
            }
        } catch (SQLException error) {
            throw new SQLException(UNAVAILABLE, error.getSQLState(), error.getErrorCode());
        } catch (RuntimeException error) {
            throw new SQLException(UNAVAILABLE);
        }
    }

    private PublicInteractionService.Site authorize(ScopedIdentity.Access access, String siteId, ScopedIdentity.Grant grant) {
        PublicInteractionService.Site site = siteId == null ? null : policy.sites().get(siteId);
        if (!policy.enabled() || site == null || access == null || access.role() != ScopedIdentity.Role.ADMIN
                || grant == null || !site.grant().equals(grant) || !grant.customerId().equals(access.customerId())) {
            throw new SecurityException(DENIED);
        }
        return site;
    }

    private static void bind(PreparedStatement statement, PublicInteractionService.Site site,
            ScopedIdentity.Grant grant, String chatId, Instant now, int limit) throws SQLException {
        statement.setQueryTimeout(2);
        statement.setMaxRows(limit);
        statement.setString(1, grant.upstreamKey());
        statement.setString(2, grant.embedId());
        statement.setString(3, chatId);
        statement.setString(4, site.origin());
        statement.setString(5, site.key());
        statement.setString(6, site.id());
        statement.setString(7, grant.customerId());
        statement.setTimestamp(8, Timestamp.from(now));
        statement.setTimestamp(9, Timestamp.from(now.minus(site.retention())));
        statement.setTimestamp(10, Timestamp.from(now));
        statement.setInt(11, limit);
    }

    private static Map<String, String> context(String value, PublicInteractionService.Site site) {
        if (value == null || value.length() > 16384) throw new IllegalArgumentException();
        Map<String, String> visible = new HashMap<>();
        try (var reader = Json.createReader(new StringReader(value))) {
            var object = reader.readObject();
            if (object.size() > ScopedIdentity.CONTEXT_FIELDS.size()) throw new IllegalArgumentException();
            object.forEach((key, item) -> {
                if (!ScopedIdentity.CONTEXT_FIELDS.contains(key) || !(item instanceof JsonString text)) {
                    throw new IllegalArgumentException();
                }
                if (site.fields().contains(key)) visible.put(key, text.getString());
            });
        }
        site.validate(visible);
        return Map.copyOf(visible);
    }
}