package com.sim.chatserver.web.profile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.util.CommonLiteralConstants;

public final class ContactProfileJdbcStore {
    private static final String SCHEMA_PATTERN = "sim_contact_[a-f0-9]{32}";
    private static final String PROFILE_TABLE_SUFFIX = ".profiles";
    private static final String WRITE_TABLE_SUFFIX = ".writes";
    private static final String PRIVACY_CONTROL_TABLE_SUFFIX = ".privacy_controls";
    private static final String RECEIPT_TABLE_SUFFIX = ".receipts";
    private static final String RECEIPT_CLOCK_TABLE_SUFFIX = ".receipt_clocks";
    private static final String SQL_CREATE_SCHEMA = "CREATE SCHEMA ";
    private static final String SQL_PROFILE_TABLE_COLUMNS = " (scope_key CHAR(64) COLLATE \"C\" NOT NULL,profile_id UUID NOT NULL,submission_id UUID NOT NULL,"
                    + "received_at TIMESTAMPTZ NOT NULL,expires_at TIMESTAMPTZ NOT NULL CHECK(expires_at>received_at),"
                    + "payload_enc TEXT NOT NULL CHECK(octet_length(payload_enc) BETWEEN 1 AND 87500),PRIMARY KEY";
    private static final String SQL_CREATE_TABLE = "CREATE TABLE ";
    private static final String SQL_PROFILE_PRIMARY_KEY = "(scope_key,profile_id))";
    private static final String SQL_SUBMISSION_PRIMARY_KEY = "(scope_key,submission_id))";
    private static final String SQL_RECEIPT_TABLE_COLUMNS = " (scope_key CHAR(64) COLLATE \"C\" NOT NULL,profile_id UUID NOT NULL,"
                    + "submission_id UUID NOT NULL,expires_at TIMESTAMPTZ NOT NULL,payload_enc TEXT NOT NULL "
                    + "CHECK(octet_length(payload_enc) BETWEEN 1 AND 87500),PRIMARY KEY(scope_key,submission_id))";
    private static final String SQL_CONTROL_TABLE_COLUMNS = " (scope_key CHAR(64) COLLATE \"C\" PRIMARY KEY,"
                    + "payload_enc TEXT NOT NULL CHECK(octet_length(payload_enc) BETWEEN 1 AND 87500))";
    private static final String FIELD_DIGEST = "digest";
    private static final String FIELD_CONSENT_VERSION = "consent_version";
    private static final String FIELD_PURPOSES = "purposes";
    private static final String RECEIPT_TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
    private static final String DIGEST_PATTERN = CommonLiteralConstants.REGEX_SHA256_HEX;
    private static final String TEXT_CONTACTPROFILE_STORED_REDACTED = "ContactProfile.Stored[redacted]";
    private static final String FIELD_FIELDS = "fields";
    private static final String FIELD_FOLLOW_UP_REQUESTED = "follow_up_requested";
    private static final String FIELD_CUTOFF = "cutoff";
    private static final String SCOPE_HASH_DOMAIN = "sim-contact-storage-scope-v1";
    private static final String LOCK_BUSY_SQL_STATE = "55P03";
    private static final String FIELD_OBSERVED_AT = "observed_at";
    private static final String STORE_REDACTED = "ContactProfileJdbcStore[redacted]";

    private static final String UNAVAILABLE = "Contact profile storage unavailable";
    private static final String DENIED = "Contact profile storage is disabled or not authorized";
    private static final String INVALID = "Invalid contact profile storage state";
    private static final String VERSION_PATTERN = "[A-Za-z0-9._-]{1,64}";
    private static final String PROFILE_FORMAT = "sim-contact-profile-v2";
    private static final String CONSENT_ISSUED = "consent_issued_at";
    private static final String OUTCOME_FORMAT = "sim-contact-write-v1";
    private static final String PRIVACY_FORMAT = "sim-contact-privacy-cutoff-v1";
    private static final String RECEIPT_FORMAT = "sim-contact-durable-receipt-v1";
    private static final String RECEIPT_CLOCK_FORMAT = "sim-contact-receipt-clock-v1";
    private static final String RECEIPT_STATE = "state";
    private static final String PENDING = "PENDING";
    private static final String CONSUMED = "CONSUMED";
    private static final String REVOKED = "REVOKED";
    private static final String ISSUED = "issued_at";
    private static final String AUTHORIZATION = "authorization_id";
    private static final String TOKEN_HASH = "token_hash";
    private static final UUID CLOCK_PROFILE = UUID.fromString("00000000-0000-4000-8000-000000000004");
    private static final UUID CLOCK_SUBMISSION = UUID.fromString("00000000-0000-4000-8000-000000000005");
    private static final UUID PRIVACY_PROFILE = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final UUID PRIVACY_SUBMISSION = UUID.fromString("00000000-0000-4000-8000-000000000003");
    private static final String RECEIVED = "received_at";
    private static final String EXPIRES = "expires_at";
    private static final String FORMAT = CommonLiteralConstants.PARAM_FORMAT;
    private static final String SCOPE_WHERE = " WHERE scope_key=?";
    private static final String PROFILE_WHERE = SCOPE_WHERE + " AND profile_id=?";
    private static final String SUBMISSION_WHERE = SCOPE_WHERE + " AND submission_id=?";
    private static final ObjectWriter JSON = new ObjectMapper().writer();
    private static final ObjectReader READER = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(3).maxStringLength(8192).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).reader();

    private final DataSource database;
    private final ContactProfileCipher cipher;
    private final ContactIntakeService.Policy policy;
    private final Clock clock;
    private final ContactLifecyclePolicy lifecycle;
    private final String schema;
    private final String profiles;
    private final String writes;
    private final String privacyControls;
    private final String receipts;
    private final String receiptClocks;
    private final SecureRandom random = new SecureRandom();
    private final int capacity;

    public ContactProfileJdbcStore(DataSource database, ContactProfileCipher cipher, ContactIntakeService.Policy policy,
            Clock clock, String schema, int maximumSubmissions) {
        if (schema == null || !schema.matches(SCHEMA_PATTERN) || maximumSubmissions < 1 || maximumSubmissions > 4096) {
            throw new IllegalArgumentException(INVALID);
        }
        this.database = Objects.requireNonNull(database); this.cipher = Objects.requireNonNull(cipher);
        this.policy = Objects.requireNonNull(policy); this.clock = Objects.requireNonNull(clock);
        this.lifecycle = new ContactLifecyclePolicy(clock); this.schema = schema;
        this.profiles = schema + PROFILE_TABLE_SUFFIX; this.writes = schema + WRITE_TABLE_SUFFIX; this.capacity = maximumSubmissions;
        this.privacyControls = schema + PRIVACY_CONTROL_TABLE_SUFFIX;
        this.receipts = schema + RECEIPT_TABLE_SUFFIX; this.receiptClocks = schema + RECEIPT_CLOCK_TABLE_SUFFIX;
    }

    public void initialize(ScopedIdentity.Access backend, ContactIntakeService.Source source) throws SQLException {
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION);
        transaction(connection -> {
            execute(connection, SQL_CREATE_SCHEMA + schema);
            String columns = SQL_PROFILE_TABLE_COLUMNS;
            execute(connection, SQL_CREATE_TABLE + profiles + columns + SQL_PROFILE_PRIMARY_KEY);
            execute(connection, SQL_CREATE_TABLE + writes + columns + SQL_SUBMISSION_PRIMARY_KEY);
                execute(connection, SQL_CREATE_TABLE + receipts + SQL_RECEIPT_TABLE_COLUMNS);
                execute(connection, SQL_CREATE_TABLE + receiptClocks + SQL_CONTROL_TABLE_COLUMNS);
                execute(connection, SQL_CREATE_TABLE + privacyControls + SQL_CONTROL_TABLE_COLUMNS);
            return null;
        });
    }

    public boolean retain(ScopedIdentity.Access backend, UUID profileId, String consentVersion,
            ContactIntakeService.Draft draft) throws SQLException {
        if (draft == null) throw new IllegalArgumentException(INVALID);
        authorize(backend, draft.source(), ScopedIdentity.Role.INTEGRATION);
        identifier(profileId); identifier(draft.submissionId()); version(consentVersion);
        validateDraft(draft);
        return transaction(connection -> persist(connection, profileId, consentVersion, draft));
    }

    private boolean persist(Connection connection, UUID profileId, String consentVersion, ContactIntakeService.Draft draft) throws SQLException {
        Instant expiry = lifecycle.profile(draft.receivedAt(), draft.purposes(), Set.of(), false).expiresAt();
        byte[] payload = profilePayload(draft, consentVersion, expiry);
        byte[] digest = digest(payload);
        try {
                String scope = scope(draft.source());
                lock(connection, scope);
                checkReceiptClock(connection, draft.source(), scope, clock.instant().truncatedTo(ChronoUnit.MICROS));
                Instant cutoff = privacyCutoff(connection, draft.source(), scope);
                if (cutoff != null && (clock.instant().isBefore(cutoff) || !draft.receivedAt().isAfter(cutoff)
                    || !draft.consentIssuedAt().truncatedTo(ChronoUnit.MICROS).isAfter(cutoff))) {
                    throw new SecurityException(DENIED);
                }
                try (var statement = prepare(connection, "SELECT profile_id,received_at,expires_at,payload_enc FROM " + writes + SUBMISSION_WHERE)) {
                    statement.setString(1, scope); statement.setObject(2, draft.submissionId());
                    try (var rows = statement.executeQuery()) {
                        if (rows.next()) {
                            if (!profileId.equals(rows.getObject(1, UUID.class))) throw new SecurityException(DENIED);
                            JsonNode outcome = outcome(rows, draft.source(), profileId, draft.submissionId());
                            if (!MessageDigest.isEqual(digest, HexFormat.of().parseHex(text(outcome, FIELD_DIGEST)))) throw new SecurityException(DENIED);
                            return false;
                        }
                    }
                }
                try (var statement = prepare(connection, "SELECT count(*) FROM " + writes + SCOPE_WHERE)) {
                    statement.setString(1, scope);
                    try (var rows = statement.executeQuery()) {
                        if (!rows.next() || rows.getLong(1) >= capacity) throw new SQLException(UNAVAILABLE);
                    }
                }
                try (var statement = prepare(connection, "SELECT received_at FROM " + profiles + PROFILE_WHERE)) {
                    statement.setString(1, scope); statement.setObject(2, profileId);
                    try (var rows = statement.executeQuery()) {
                        if (rows.next() && draft.receivedAt().isBefore(rows.getTimestamp(1).toInstant())) throw new SecurityException(DENIED);
                    }
                }
                String encrypted = cipher.seal(draft.source(), profileId, draft.submissionId(), payload);
                try (var statement = prepare(connection, "INSERT INTO " + profiles + " VALUES(?,?,?,?,?,?) "
                        + "ON CONFLICT(scope_key,profile_id) DO UPDATE SET submission_id=excluded.submission_id,"
                        + "received_at=excluded.received_at,expires_at=excluded.expires_at,payload_enc=excluded.payload_enc")) {
                    bind(statement, scope, profileId, draft.submissionId(), draft.receivedAt(), expiry, encrypted);
                    statement.executeUpdate();
                }
                byte[] proof = encode(Map.of(FORMAT, OUTCOME_FORMAT, RECEIVED, draft.receivedAt().toString(),
                        EXPIRES, expiry.toString(), FIELD_DIGEST, HexFormat.of().formatHex(digest)));
                try (var statement = prepare(connection, "INSERT INTO " + writes + " VALUES(?,?,?,?,?,?)")) {
                    bind(statement, scope, profileId, draft.submissionId(), draft.receivedAt(), expiry,
                            cipher.seal(draft.source(), profileId, draft.submissionId(), proof));
                    statement.executeUpdate();
                } finally { java.util.Arrays.fill(proof, (byte) 0); }
                return true;
        } finally { java.util.Arrays.fill(payload, (byte) 0); java.util.Arrays.fill(digest, (byte) 0); }
    }

    public String issueReceipt(ScopedIdentity.Access backend, UUID profileId, UUID authorizationId, String consentVersion,
            ContactIntakeService.ConsentChallenge challenge, Duration validity) throws SQLException {
        if (challenge == null) throw new IllegalArgumentException(INVALID);
        var source = challenge.source();
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION);
        identifier(profileId); identifier(authorizationId); identifier(challenge.submissionId()); version(consentVersion);
        if (validity == null || validity.isNegative() || validity.isZero() || validity.getNano() != 0
                || validity.compareTo(policy.receiptMaximumAge()) > 0 || !policy.purposes().containsAll(challenge.purposes())) {
            throw new IllegalArgumentException(INVALID);
        }
        return receiptTransaction(source, connection -> {
            String scope = scope(source);
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            Instant cutoff = privacyCutoff(connection, source, scope);
            if (cutoff != null && !now.isAfter(cutoff)) throw new SecurityException(DENIED);
            try (var statement = prepare(connection, "DELETE FROM " + receipts + SCOPE_WHERE + " AND expires_at<=?")) {
                statement.setString(1, scope); statement.setTimestamp(2, Timestamp.from(now)); statement.executeUpdate();
            }
            try (var statement = prepare(connection, "SELECT 1 FROM " + writes + SUBMISSION_WHERE)) {
                statement.setString(1, scope); statement.setObject(2, challenge.submissionId());
                try (var rows = statement.executeQuery()) { if (rows.next()) throw new SecurityException(DENIED); }
            }
            try (var statement = prepare(connection, "SELECT count(*) FROM " + receipts + SCOPE_WHERE)) {
                statement.setString(1, scope);
                try (var rows = statement.executeQuery()) { if (!rows.next() || rows.getLong(1) >= capacity) throw new SQLException(UNAVAILABLE); }
            }
            byte[] bytes = new byte[32]; random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            java.util.Arrays.fill(bytes, (byte) 0);
            Instant expires = now.plus(validity);
            byte[] payload = encode(Map.of(FORMAT, RECEIPT_FORMAT, TOKEN_HASH, HexFormat.of().formatHex(digest(token.getBytes(StandardCharsets.US_ASCII))),
                    FIELD_DIGEST, challenge.digest(), AUTHORIZATION, authorizationId.toString(), FIELD_CONSENT_VERSION, consentVersion,
                    ISSUED, now.toString(), EXPIRES, expires.toString(), RECEIPT_STATE, PENDING,
                    FIELD_PURPOSES, challenge.purposes().stream().map(Enum::name).sorted().toList()));
            try (var statement = prepare(connection, "INSERT INTO " + receipts + " VALUES(?,?,?,?,?)")) {
                statement.setString(1, scope); statement.setObject(2, profileId); statement.setObject(3, challenge.submissionId());
                statement.setTimestamp(4, Timestamp.from(expires)); statement.setString(5, cipher.seal(source, profileId, challenge.submissionId(), payload));
                statement.executeUpdate();
            } finally { java.util.Arrays.fill(payload, (byte) 0); }
            return token;
        });
    }

    public boolean submitReceipt(ScopedIdentity.Access backend, ContactIntakeService.Source source, UUID profileId,
            UUID authorizationId, String consentVersion, ContactIntakeService.Request request) throws SQLException {
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION);
        identifier(profileId); identifier(authorizationId); version(consentVersion);
        if (request == null || !request.receipt().matches(RECEIPT_TOKEN_PATTERN)) throw new IllegalArgumentException(INVALID);
        return receiptTransaction(source, connection -> {
            JsonNode proof = receipt(connection, source, profileId, authorizationId, consentVersion, request.submissionId());
            if (!PENDING.equals(text(proof, RECEIPT_STATE)) || !MessageDigest.isEqual(HexFormat.of().parseHex(text(proof, TOKEN_HASH)),
                    digest(request.receipt().getBytes(StandardCharsets.US_ASCII)))) throw new SecurityException(DENIED);
            var service = new ContactIntakeService(policy, input -> {
                if (!text(proof, FIELD_DIGEST).equals(input.digest()) || !receiptPurposes(proof).equals(input.purposes())) return null;
                return new ContactIntakeService.Approval(source, request.submissionId(), input.digest(), input.purposes(),
                        Instant.parse(text(proof, ISSUED)), Instant.parse(text(proof, EXPIRES)));
            }, clock);
            var draft = service.prepare(backend, source, request);
            validateDraft(draft);
            if (!persist(connection, profileId, consentVersion, draft)) throw new SecurityException(DENIED);
            updateReceipt(connection, source, profileId, request.submissionId(), proof, CONSUMED);
            return true;
        });
    }

    public void revokeReceipt(ScopedIdentity.Access backend, ContactIntakeService.Source source, UUID profileId,
            UUID authorizationId, String consentVersion, UUID submissionId) throws SQLException {
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION);
        identifier(profileId); identifier(authorizationId); identifier(submissionId); version(consentVersion);
        receiptTransaction(source, connection -> {
            JsonNode proof = receipt(connection, source, profileId, authorizationId, consentVersion, submissionId);
            if (CONSUMED.equals(text(proof, RECEIPT_STATE))) throw new SecurityException(DENIED);
            updateReceipt(connection, source, profileId, submissionId, proof, REVOKED);
            return null;
        });
    }

    private JsonNode receipt(Connection connection, ContactIntakeService.Source source, UUID profileId,
            UUID authorizationId, String consentVersion, UUID submissionId) throws SQLException {
        try (var statement = prepare(connection, "SELECT profile_id,expires_at,payload_enc FROM " + receipts + SUBMISSION_WHERE)) {
            statement.setString(1, scope(source)); statement.setObject(2, submissionId);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || !profileId.equals(rows.getObject(1, UUID.class))) throw new SecurityException(DENIED);
                JsonNode proof = decode(source, profileId, submissionId, rows.getString(3));
                Instant issued = Instant.parse(text(proof, ISSUED));
                Instant expires = Instant.parse(text(proof, EXPIRES));
                Instant now = clock.instant();
                if (proof.size() != 9 || !RECEIPT_FORMAT.equals(text(proof, FORMAT)) || !authorizationId.toString().equals(text(proof, AUTHORIZATION))
                        || !consentVersion.equals(text(proof, FIELD_CONSENT_VERSION)) || !expires.equals(rows.getTimestamp(2).toInstant())
                        || !expires.isAfter(issued) || Duration.between(issued, expires).compareTo(Duration.ofHours(1)) > 0
                        || issued.isAfter(now) || !now.isBefore(expires) || !text(proof, TOKEN_HASH).matches(DIGEST_PATTERN)
                        || !text(proof, FIELD_DIGEST).matches(DIGEST_PATTERN) || !Set.of(PENDING, CONSUMED, REVOKED).contains(text(proof, RECEIPT_STATE))) {
                    throw new SecurityException(DENIED);
                }
                receiptPurposes(proof);
                return proof;
            }
        }
    }

    private static Set<ContactIntakeService.Purpose> receiptPurposes(JsonNode proof) {
        JsonNode values = proof.get(FIELD_PURPOSES);
        if (values == null || !values.isArray() || values.isEmpty() || values.size() > 2) throw new SecurityException(DENIED);
        Set<ContactIntakeService.Purpose> result = new HashSet<>();
        for (var value : values) {
            if (!value.isTextual() || !result.add(ContactIntakeService.Purpose.valueOf(value.textValue()))) throw new SecurityException(DENIED);
        }
        if (!result.contains(ContactIntakeService.Purpose.ASSISTANCE)) throw new SecurityException(DENIED);
        return Set.copyOf(result);
    }

    private void updateReceipt(Connection connection, ContactIntakeService.Source source, UUID profile, UUID submission,
            JsonNode proof, String state) throws SQLException {
        var updated = (com.fasterxml.jackson.databind.node.ObjectNode) proof.deepCopy();
        updated.put(RECEIPT_STATE, state);
        byte[] payload;
        try { payload = JSON.writeValueAsBytes(updated); }
        catch (IOException failure) { throw new SQLException(UNAVAILABLE); }
        try (var statement = prepare(connection, "UPDATE " + receipts + " SET payload_enc=?" + SUBMISSION_WHERE)) {
            statement.setString(1, cipher.seal(source, profile, submission, payload)); statement.setString(2, scope(source)); statement.setObject(3, submission);
            if (statement.executeUpdate() != 1) throw new SQLException(UNAVAILABLE);
        } finally { java.util.Arrays.fill(payload, (byte) 0); }
    }

    public Optional<ContactIntakeService.Draft> load(ScopedIdentity.Access reviewer, ContactIntakeService.Source source,
            UUID profileId) throws SQLException {
        authorize(reviewer, source, ScopedIdentity.Role.ADMIN); identifier(profileId);
        try (var connection = database.getConnection()) {
            StoredProfile stored = stored(connection, source, profileId);
            if (stored == null) return Optional.empty();
            var draft = stored.draft();
            if (!policy.purposes().containsAll(draft.purposes())) throw new SecurityException(DENIED);
            if (lifecycle.profile(draft.receivedAt(), draft.purposes(), Set.of(), false).eraseProfile()) return Optional.empty();
            Map<String, String> claims = new HashMap<>(draft.fields());
            claims.keySet().removeIf(key -> policy.fields().stream().noneMatch(field -> field.key().equals(key)));
            return Optional.of(new ContactIntakeService.Draft(source, draft.submissionId(), claims, draft.purposes(), draft.followUpRequested(), draft.receivedAt(), draft.consentIssuedAt()));
        } catch (SQLException failure) { throw sanitized(failure); }
        catch (IllegalArgumentException failure) { throw new SecurityException(DENIED); }
    }

    private record StoredProfile(ContactIntakeService.Draft draft, String consentVersion, Instant expiresAt) {
        @Override public String toString() { return TEXT_CONTACTPROFILE_STORED_REDACTED; }
    }

    private StoredProfile stored(Connection connection, ContactIntakeService.Source source, UUID profileId) throws SQLException {
        try (var statement = prepare(connection, "SELECT submission_id,received_at,expires_at,payload_enc FROM " + profiles + PROFILE_WHERE)) {
            statement.setString(1, scope(source)); statement.setObject(2, profileId);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                UUID submissionId = rows.getObject(1, UUID.class);
                JsonNode payload = decode(source, profileId, submissionId, rows.getString(4));
                if (payload.size() != 8 || !PROFILE_FORMAT.equals(text(payload, FORMAT))) throw new SecurityException(DENIED);
                Instant received = Instant.parse(text(payload, RECEIVED));
                Instant expires = Instant.parse(text(payload, EXPIRES));
                if (!received.equals(rows.getTimestamp(2).toInstant()) || !expires.equals(rows.getTimestamp(3).toInstant())) {
                    throw new SecurityException(DENIED);
                }
                version(text(payload, FIELD_CONSENT_VERSION));
                Set<ContactIntakeService.Purpose> purposes = new HashSet<>();
                JsonNode approved = payload.get(FIELD_PURPOSES);
                if (approved == null || !approved.isArray() || approved.isEmpty() || approved.size() > 2) throw new SecurityException(DENIED);
                for (var purpose : approved) {
                    if (!purpose.isTextual() || !purposes.add(ContactIntakeService.Purpose.valueOf(purpose.textValue()))) throw new SecurityException(DENIED);
                }
                var decision = lifecycle.profile(received, purposes, Set.of(), false);
                if (!decision.expiresAt().equals(expires)) throw new SecurityException(DENIED);
                JsonNode fields = payload.get(FIELD_FIELDS);
                if (fields == null || !fields.isObject() || fields.size() > ContactIntakeService.Field.values().length) throw new SecurityException(DENIED);
                Map<String, String> claims = new HashMap<>();
                for (var field : fields.properties()) {
                    if (!field.getValue().isTextual()) throw new SecurityException(DENIED);
                    claims.put(field.getKey(), field.getValue().textValue());
                }
                JsonNode followUp = payload.get(FIELD_FOLLOW_UP_REQUESTED);
                if (followUp == null || !followUp.isBoolean()) throw new SecurityException(DENIED);
                var draft = new ContactIntakeService.Draft(source, submissionId, claims, purposes, followUp.booleanValue(), received,
                    Instant.parse(text(payload, CONSENT_ISSUED)));
                validateFields(draft, false);
                return new StoredProfile(draft, text(payload, FIELD_CONSENT_VERSION), expires);
            }
        }
    }

    public void withdraw(ScopedIdentity.Access backend, ContactIntakeService.Source source, UUID profileId,
            ContactIntakeService.Purpose purpose) throws SQLException {
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION); identifier(profileId);
        if (purpose == null) throw new IllegalArgumentException(INVALID);
        privacyChange(source, profileId, purpose);
    }

    public void eraseContact(ScopedIdentity.Access backend, ContactIntakeService.Source source, UUID profileId) throws SQLException {
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION); identifier(profileId);
        privacyChange(source, profileId, null);
    }

    private void privacyChange(ContactIntakeService.Source source, UUID profileId, ContactIntakeService.Purpose withdrawn) throws SQLException {
        transaction(connection -> {
            String scope = scope(source); lock(connection, scope);
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            checkReceiptClock(connection, source, scope, now);
            Instant previous = privacyCutoff(connection, source, scope);
            if (previous != null && now.isBefore(previous)) throw new SecurityException(DENIED);
            StoredProfile stored = withdrawn == null ? null : stored(connection, source, profileId);
            if (stored == null) deleteContact(connection, scope, profileId);
            else {
                var draft = stored.draft();
                Set<ContactIntakeService.Purpose> active = new HashSet<>(draft.purposes());
                active.retainAll(policy.purposes()); active.remove(withdrawn);
                var decision = lifecycle.profile(draft.receivedAt(), active, Set.of(), false);
                if (decision.eraseProfile()) deleteContact(connection, scope, profileId);
                else {
                    var updated = new ContactIntakeService.Draft(source, draft.submissionId(), draft.fields(), active,
                            active.contains(ContactIntakeService.Purpose.ASSISTANCE) && draft.followUpRequested(), draft.receivedAt(), draft.consentIssuedAt());
                    byte[] payload = profilePayload(updated, stored.consentVersion(), stored.expiresAt());
                    try (var statement = prepare(connection, "UPDATE " + profiles + " SET payload_enc=?" + PROFILE_WHERE)) {
                        statement.setString(1, cipher.seal(source, profileId, draft.submissionId(), payload));
                        statement.setString(2, scope); statement.setObject(3, profileId);
                        if (statement.executeUpdate() != 1) throw new SQLException(UNAVAILABLE);
                    } finally { java.util.Arrays.fill(payload, (byte) 0); }
                }
            }
            byte[] control = encode(Map.of(FORMAT, PRIVACY_FORMAT, FIELD_CUTOFF, now.toString()));
            try (var statement = prepare(connection, "INSERT INTO " + privacyControls + " VALUES(?,?) "
                    + "ON CONFLICT(scope_key) DO UPDATE SET payload_enc=excluded.payload_enc")) {
                statement.setString(1, scope); statement.setString(2, cipher.seal(source, PRIVACY_PROFILE, PRIVACY_SUBMISSION, control));
                statement.executeUpdate();
            } finally { java.util.Arrays.fill(control, (byte) 0); }
            return null;
        });
    }

    private Instant privacyCutoff(Connection connection, ContactIntakeService.Source source, String scope) throws SQLException {
        try (var statement = prepare(connection, "SELECT payload_enc FROM " + privacyControls + SCOPE_WHERE)) {
            statement.setString(1, scope);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                JsonNode control = decode(source, PRIVACY_PROFILE, PRIVACY_SUBMISSION, rows.getString(1));
                if (control.size() != 2 || !PRIVACY_FORMAT.equals(text(control, FORMAT))) throw new SecurityException(DENIED);
                Instant cutoff = Instant.parse(text(control, FIELD_CUTOFF));
                if (!cutoff.equals(cutoff.truncatedTo(ChronoUnit.MICROS))) throw new SecurityException(DENIED);
                return cutoff;
            }
        }
    }

    private void deleteContact(Connection connection, String scope, UUID profileId) throws SQLException {
        for (String table : List.of(profiles, writes, receipts)) {
            try (var statement = prepare(connection, "DELETE FROM " + table + PROFILE_WHERE)) {
                statement.setString(1, scope); statement.setObject(2, profileId); statement.executeUpdate();
            }
        }
    }

    public Optional<Instant> recordedAt(ScopedIdentity.Access backend, ContactIntakeService.Source source,
            UUID profileId, UUID submissionId) throws SQLException {
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION); identifier(profileId); identifier(submissionId);
        try (var connection = database.getConnection();
                var statement = prepare(connection, "SELECT profile_id,received_at,expires_at,payload_enc FROM " + writes + SUBMISSION_WHERE)) {
            statement.setString(1, scope(source)); statement.setObject(2, submissionId);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                if (!profileId.equals(rows.getObject(1, UUID.class))) throw new SecurityException(DENIED);
                JsonNode outcome = outcome(rows, source, profileId, submissionId);
                return clock.instant().isBefore(Instant.parse(text(outcome, EXPIRES)))
                        ? Optional.of(Instant.parse(text(outcome, RECEIVED))) : Optional.empty();
            }
        } catch (SQLException failure) { throw sanitized(failure); }
        catch (IllegalArgumentException failure) { throw new SecurityException(DENIED); }
    }

    public void purgeExpired(ScopedIdentity.Access backend, ContactIntakeService.Source source) throws SQLException {
        authorize(backend, source, ScopedIdentity.Role.INTEGRATION);
        transaction(connection -> {
            String scope = scope(source); lock(connection, scope);
            Instant now = clock.instant();
            for (String table : List.of(profiles, writes, receipts)) {
                try (var statement = prepare(connection, "DELETE FROM " + table + SCOPE_WHERE + " AND expires_at<=?")) {
                    statement.setString(1, scope); statement.setTimestamp(2, Timestamp.from(now)); statement.executeUpdate();
                }
            }
            return null;
        });
    }

    private JsonNode outcome(ResultSet rows, ContactIntakeService.Source source, UUID profileId, UUID submissionId) throws SQLException {
        JsonNode proof = decode(source, profileId, submissionId, rows.getString(4));
        Instant received = Instant.parse(text(proof, RECEIVED));
        Instant expires = Instant.parse(text(proof, EXPIRES));
        if (proof.size() != 4 || !OUTCOME_FORMAT.equals(text(proof, FORMAT)) || !text(proof, FIELD_DIGEST).matches(DIGEST_PATTERN)
                || !received.equals(rows.getTimestamp(2).toInstant()) || !expires.equals(rows.getTimestamp(3).toInstant())
                || !lifecycle.profile(received, Set.of(ContactIntakeService.Purpose.ASSISTANCE), Set.of(), false).expiresAt().equals(expires)) {
            throw new SecurityException(DENIED);
        }
        return proof;
    }

    private void validateDraft(ContactIntakeService.Draft draft) {
        Instant received = draft.receivedAt();
        if (draft.consentIssuedAt() == null || !received.equals(received.truncatedTo(ChronoUnit.MICROS)) || !draft.purposes().contains(ContactIntakeService.Purpose.ASSISTANCE)
                || !policy.purposes().containsAll(draft.purposes())
                || lifecycle.profile(received, draft.purposes(), Set.of(), false).eraseProfile()) throw new IllegalArgumentException(INVALID);
        validateFields(draft, true);
    }

    private void validateFields(ContactIntakeService.Draft draft, boolean writing) {
        if (!draft.fields().containsKey(ContactIntakeService.Field.WORK_EMAIL.key())) throw new IllegalArgumentException(INVALID);
        for (var entry : draft.fields().entrySet()) {
            var field = java.util.Arrays.stream(ContactIntakeService.Field.values()).filter(candidate -> candidate.key().equals(entry.getKey()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException(INVALID));
            String value = entry.getValue();
            if (writing && !policy.fields().contains(field) || value.codePointCount(0, value.length()) > field.maximumCharacters()) {
                throw new IllegalArgumentException(INVALID);
            }
        }
    }

    private void authorize(ScopedIdentity.Access access, ContactIntakeService.Source source, ScopedIdentity.Role role) {
        if (!policy.enabled() || access == null || source == null || access.role() != role || !policy.sources().contains(source)
                || !source.grant().customerId().equals(access.customerId())) throw new SecurityException(DENIED);
    }

    private static byte[] profilePayload(ContactIntakeService.Draft draft, String consentVersion, Instant expiry) throws SQLException {
        return encode(Map.of(FORMAT, PROFILE_FORMAT, FIELD_CONSENT_VERSION, consentVersion, RECEIVED, draft.receivedAt().toString(),
                EXPIRES, expiry.toString(), FIELD_FIELDS, new TreeMap<>(draft.fields()), FIELD_FOLLOW_UP_REQUESTED, draft.followUpRequested(),
            FIELD_PURPOSES, draft.purposes().stream().map(Enum::name).sorted().toList(), CONSENT_ISSUED, draft.consentIssuedAt().toString()));
    }

    private static byte[] encode(Map<String, ?> value) throws SQLException {
        try { return JSON.writeValueAsBytes(new TreeMap<>(value)); }
        catch (IOException failure) { throw new SQLException(UNAVAILABLE); }
    }

    private JsonNode decode(ContactIntakeService.Source source, UUID profile, UUID submission, String encrypted) {
        byte[] clear = cipher.open(source, profile, submission, encrypted);
        try {
            JsonNode result = READER.readTree(clear);
            if (result == null || !result.isObject()) throw new SecurityException(DENIED);
            return result;
        } catch (IOException failure) { throw new SecurityException(DENIED); }
        finally { java.util.Arrays.fill(clear, (byte) 0); }
    }

    private static String text(JsonNode value, String name) {
        JsonNode field = value.get(name);
        if (field == null || !field.isTextual()) throw new SecurityException(DENIED);
        return field.textValue();
    }

    private static void identifier(UUID value) {
        if (value == null || value.version() != 4 || value.variant() != 2) throw new IllegalArgumentException(INVALID);
    }

    private static void version(String value) {
        if (value == null || !value.matches(VERSION_PATTERN)) throw new IllegalArgumentException(INVALID);
    }

    private static byte[] digest(byte[] bytes) {
        try { return MessageDigest.getInstance(CommonLiteralConstants.DIGEST_SHA_256).digest(bytes); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(UNAVAILABLE); }
    }

    private static String scope(ContactIntakeService.Source source) {
        try (var output = new java.io.ByteArrayOutputStream()) {
            for (String part : List.of(SCOPE_HASH_DOMAIN, source.siteId(), source.origin(), source.grant().upstreamKey(),
                    source.grant().embedId(), source.grant().customerId())) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                output.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array()); output.writeBytes(bytes);
            }
            return HexFormat.of().formatHex(digest(output.toByteArray()));
        } catch (IOException failure) { throw new IllegalStateException(UNAVAILABLE); }
    }

    private void lock(Connection connection, String scope) throws SQLException {
        try (var statement = prepare(connection, "SELECT pg_try_advisory_xact_lock(?)")) {
            statement.setLong(1, ByteBuffer.wrap(digest((schema + scope).getBytes(StandardCharsets.UTF_8))).getLong());
            try (var rows = statement.executeQuery()) { if (!rows.next() || !rows.getBoolean(1)) throw new SQLException(UNAVAILABLE, LOCK_BUSY_SQL_STATE); }
        }
    }

    private static void bind(PreparedStatement statement, String scope, UUID profile, UUID submission,
            Instant received, Instant expires, String encrypted) throws SQLException {
        statement.setString(1, scope); statement.setObject(2, profile); statement.setObject(3, submission);
        statement.setTimestamp(4, Timestamp.from(received)); statement.setTimestamp(5, Timestamp.from(expires)); statement.setString(6, encrypted);
    }

    private static PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(3);
            return statement;
        } catch (SQLException | RuntimeException failure) {
            try { statement.close(); }
            catch (SQLException | RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = prepare(connection, sql)) { statement.execute(); }
    }

    @FunctionalInterface private interface Work<T> { T run(Connection connection) throws SQLException; }

    private void checkReceiptClock(Connection connection, ContactIntakeService.Source source, String scope, Instant now) throws SQLException {
        try (var statement = prepare(connection, "SELECT payload_enc FROM " + receiptClocks + SCOPE_WHERE)) {
            statement.setString(1, scope);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return;
                JsonNode value = decode(source, CLOCK_PROFILE, CLOCK_SUBMISSION, rows.getString(1));
                if (value.size() != 2 || !RECEIPT_CLOCK_FORMAT.equals(text(value, FORMAT))
                        || now.isBefore(Instant.parse(text(value, FIELD_OBSERVED_AT)))) throw new SecurityException(DENIED);
            }
        }
    }

    private void writeReceiptClock(Connection connection, ContactIntakeService.Source source, String scope, Instant now) throws SQLException {
        byte[] payload = encode(Map.of(FORMAT, RECEIPT_CLOCK_FORMAT, FIELD_OBSERVED_AT, now.toString()));
        try (var statement = prepare(connection, "INSERT INTO " + receiptClocks + " VALUES(?,?) "
                + "ON CONFLICT(scope_key) DO UPDATE SET payload_enc=excluded.payload_enc")) {
            statement.setString(1, scope); statement.setString(2, cipher.seal(source, CLOCK_PROFILE, CLOCK_SUBMISSION, payload)); statement.executeUpdate();
        } finally { java.util.Arrays.fill(payload, (byte) 0); }
    }

    private <T> T receiptTransaction(ContactIntakeService.Source source, Work<T> work) throws SQLException {
        T result = null;
        Exception rejected = null;
        try (var connection = database.getConnection()) {
            if (!connection.getAutoCommit()) throw new SQLException(UNAVAILABLE);
            connection.setAutoCommit(false);
            boolean completed = false;
            try {
                String scope = scope(source); lock(connection, scope);
                Instant start = clock.instant().truncatedTo(ChronoUnit.MICROS);
                checkReceiptClock(connection, source, scope, start);
                writeReceiptClock(connection, source, scope, start);
                var checkpoint = connection.setSavepoint();
                try {
                    result = work.run(connection);
                } catch (SQLException | SecurityException | IllegalArgumentException failure) {
                    connection.rollback(checkpoint); rejected = failure;
                }
                Instant end = clock.instant().truncatedTo(ChronoUnit.MICROS);
                if (!end.isBefore(start)) writeReceiptClock(connection, source, scope, end);
                else { connection.rollback(checkpoint); rejected = new SecurityException(DENIED); }
                connection.releaseSavepoint(checkpoint);
                connection.commit(); completed = true;
            } catch (SQLException | RuntimeException failure) {
                try { connection.rollback(); completed = true; }
                catch (SQLException rollback) { throw new SQLException(UNAVAILABLE); }
                throw failure;
            } finally { if (completed) connection.setAutoCommit(true); }
        } catch (SQLException failure) { throw sanitized(failure); }
        if (rejected instanceof SQLException failure) throw sanitized(failure);
        if (rejected != null) throw new SecurityException(DENIED);
        return result;
    }

    private <T> T transaction(Work<T> work) throws SQLException {
        try (var connection = database.getConnection()) {
            boolean owned = connection.getAutoCommit();
            var checkpoint = owned ? null : connection.setSavepoint();
            if (owned) connection.setAutoCommit(false);
            boolean completed = false;
            try {
                T result = work.run(connection);
                if (owned) connection.commit(); else connection.releaseSavepoint(checkpoint);
                completed = true;
                return result;
            } catch (SQLException | RuntimeException failure) {
                try { if (owned) connection.rollback(); else { connection.rollback(checkpoint); connection.releaseSavepoint(checkpoint); } }
                catch (SQLException rollback) { throw new SQLException(UNAVAILABLE); }
                completed = true;
                throw failure;
            } finally { if (owned && completed) connection.setAutoCommit(true); }
        } catch (SQLException failure) { throw sanitized(failure); }
    }

    private static SQLException sanitized(SQLException failure) {
        return new SQLException(UNAVAILABLE, failure.getSQLState(), failure.getErrorCode());
    }

    @Override public String toString() { return STORE_REDACTED; }
}