package com.sim.chatserver.web.profile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.util.CommonLiteralConstants;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.jsoup.Jsoup;

public final class SyntheticContactDemo implements AutoCloseable {
    private static final String DEMO_DATABASE_PATTERN = "sim_contact_demo_[a-f0-9]{32}";
    private static final String PROFILE_SCHEMA_PREFIX = "sim_contact_";
    private static final String DEMO_DATABASE_PREFIX = "sim_contact_demo_";
    private static final String DEMO_OWNERSHIP_MARKER_PREFIX = "sim-contact-demo:";
    private static final String DISABLED_MODE = "off";
    private static final String SYNTHETIC_MODE = "synthetic-only";
    private static final String TEXT_SYNTHETIC_DEMO = "synthetic-demo";
    private static final String KEY_ALGORITHM = CommonLiteralConstants.CRYPTO_KEY_ALGORITHM_AES;
    private static final String SYNTHETIC_ORIGIN = "https://heavyarms";
    private static final String SYNTHETIC_WIDGET_EMBED_ID = "39cdec00-bdaa-4bb5-b722-78e7784cd09a";
    private static final String TEXT_SYNTHETICCONTACT_OWNER_REDACTED = "SyntheticContact.Owner[redacted]";
    private static final String TEXT_CSRF = ".csrf";
    private static final String TEXT_A_ZA_Z0_9 = "(?:/[a-zA-Z0-9_-]+)*";
    private static final String TEXT_I_AGREE_TO_SUBMIT_THESE_FICTIONAL_DETAILS_TO_THIS_LOCAL_SYNTHETI = "I agree to submit these fictional details to this local synthetic test only.";
    private static final String TEXT_SYNTHETIC_CONTACT_DEMO_SIM = "Synthetic contact demo - SIM";
    private static final String TAG_H1 = "h1";
    private static final String TEXT_SYNTHETIC_CONTACT_DEMO = "Synthetic contact demo";
    private static final String TAG_FORM = "form";
    private static final String TEXT_DATA_SYNTHETIC_DEMO = "data-synthetic-demo";
    private static final String FIELD_TRUE = CommonLiteralConstants.VALUE_TRUE;
    private static final String TEXT_DATA_ENDPOINT = "data-endpoint";
    private static final String PATH_CONTACT_INTAKE = "/contact/intake";
    private static final String TEXT_DATA_CSRF = "data-csrf";
    private static final String TEXT_DATA_CONSENT_VERSION = "data-consent-version";
    private static final String TEXT_DATA_EXPIRES_AT = "data-expires-at";
    private static final String TEXT_DATA_CONTACT_FIELD_NAME = "[data-contact-field][name=";
    private static final String CLOSING_BRACKET = "]";
    private static final String FIELD_READONLY = "readonly";
    private static final String TAG_SECTION = "section";
    private static final String TEXT_INTAKE_REVIEW = "intake-review";
    private static final String TEXT_DATA_SYNTHETIC_SAVED = "data-synthetic-saved";
    private static final String TEXT_ROLE_STATUS = "[role=status]";
    private static final String TEXT_SYNTHETIC_PROFILE_SAVED = "Synthetic profile saved";
    private static final String TAG_H2 = "h2";
    private static final String TEXT_SAVED_FICTIONAL_CONTACT = "Saved fictional contact";
    private static final String TAG_STYLE = "style";
    private static final String TAG_MAIN = "main";
    private static final String TAG_SCRIPT = "script";
    private static final String FIELD_SRC = "src";
    private static final String PATH_ASSETS_JS_CONTACT_INTAKE_FORM_JS = "/assets/js/contact-intake-form.js";
    private static final String FIELD_DEFER = "defer";
    private static final String PATH_ASSETS_JS_SYNTHETIC_CONTACT_DEMO_JS = "/assets/js/synthetic-contact-demo.js";
    private static final String TEXT_SYNTHETICCONTACTDEMO_REDACTED = "SyntheticContactDemo[redacted]";

    public static final String ATTRIBUTE = "com.sim.chatserver.syntheticContactDemo";
    private static final String OWNER_ATTRIBUTE = ATTRIBUTE + ".owner";
    private static final String DENIED = "Synthetic contact demo unavailable or not authorized";
    private static final String CONSENT_VERSION = "synthetic-contact-demo-v1";
    private static final String CUSTOMER = "synthetic-contact-demo";
    private static final ScopedIdentity.Access BACKEND = new ScopedIdentity.Access(CUSTOMER, CUSTOMER, ScopedIdentity.Role.INTEGRATION);
    public static final Map<String, String> FIELDS = Map.of(CommonLiteralConstants.FIELD_NAME, "Sandbox Visitor", "work_email", "sandbox.visitor@example.test", "company", "Sandbox Example Ltd");
    private static final Set<ContactIntakeService.Field> ALLOWED_FIELDS = Set.of(ContactIntakeService.Field.NAME, ContactIntakeService.Field.WORK_EMAIL, ContactIntakeService.Field.COMPANY);
    private final Configuration configuration;
    private final ContactProfileJdbcStore store;
    private final ContactIntakeService intake;
    private final Clock clock;
    private final Instant expiresAt;
    private final ContactIntakeService.Source source;
    private final ContactIntakeServlet.DurableBinding binding;
    private final SecureRandom random = new SecureRandom();
    private final AtomicInteger owners = new AtomicInteger();
    private Instant lastSeen;
    private boolean closed;

    public record Configuration(String database) {
        public Configuration {
            if (database == null || !database.matches(DEMO_DATABASE_PATTERN)) throw new IllegalArgumentException(DENIED);
        }
        public String schema() { return PROFILE_SCHEMA_PREFIX + database.substring(DEMO_DATABASE_PREFIX.length()); }
        public String marker() { return DEMO_OWNERSHIP_MARKER_PREFIX + database.substring(DEMO_DATABASE_PREFIX.length()); }
    }

    public static Configuration configuration(String mode, String database) {
        if (mode == null && database == null || DISABLED_MODE.equals(mode)) return null;
        if (!SYNTHETIC_MODE.equals(mode)) throw new IllegalArgumentException(DENIED);
        return new Configuration(database);
    }

    public static SyntheticContactDemo start(DataSource database, Configuration configuration, Clock clock) throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.prepareStatement(
            "SELECT current_database(),shobj_description(oid,'pg_database') FROM pg_database WHERE datname=current_database()")) {
            statement.setQueryTimeout(3);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || !configuration.database().equals(rows.getString(1)) || !configuration.marker().equals(rows.getString(2)) || rows.next()) throw new SecurityException(DENIED);
            }
        }
        byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes);
        ContactProfileCipher cipher;
        try { cipher = new ContactProfileCipher(TEXT_SYNTHETIC_DEMO, Map.of(TEXT_SYNTHETIC_DEMO, new SecretKeySpec(bytes, KEY_ALGORITHM))); }
        finally { java.util.Arrays.fill(bytes, (byte) 0); }
        var store = new ContactProfileJdbcStore(database, cipher, policy(configuration), clock, configuration.schema(), 256);
        store.initialize(BACKEND, source(configuration));
        return new SyntheticContactDemo(store, configuration, clock, clock.instant());
    }

    SyntheticContactDemo(ContactProfileJdbcStore store, Configuration configuration, Clock clock, Instant startedAt) {
        this.store = java.util.Objects.requireNonNull(store); this.configuration = configuration; this.clock = clock;
        this.source = source(configuration); this.expiresAt = startedAt.plus(Duration.ofMinutes(30)); this.lastSeen = startedAt;
        this.intake = new ContactIntakeService(policy(configuration),
                new ContactConsentReceiptRegistry(ContactConsentReceiptRegistry.Configuration.disabled(), clock), clock);
        this.binding = new ContactIntakeServlet.DurableBinding(true, intake, store,
                new ContactIntakeServlet.Limits(32768, 30, Duration.ofMinutes(1), 2), clock, Duration.ofSeconds(60), this::check);
    }

    private static ContactIntakeService.Source source(Configuration configuration) {
        return new ContactIntakeService.Source(CUSTOMER, SYNTHETIC_ORIGIN, new ScopedIdentity.Grant(
                HexFormat.of().formatHex(hash(configuration.database())), SYNTHETIC_WIDGET_EMBED_ID, CUSTOMER));
    }

    private static ContactIntakeService.Policy policy(Configuration configuration) {
        return new ContactIntakeService.Policy(true, Set.of(source(configuration)), ALLOWED_FIELDS,
                Set.of(ContactIntakeService.Purpose.ASSISTANCE), Duration.ofMinutes(2));
    }

    public ContactIntakeServlet.DurableBinding binding() { return binding; }

    private record Owner(String run, String actor, Instant expiresAt, byte[] sessionHash, ContactIntakeServlet.Authorization authorization) {
        @Override public String toString() { return TEXT_SYNTHETICCONTACT_OWNER_REDACTED; }
    }

    private synchronized Instant live() {
        Instant now = clock.instant();
        if (closed || now.isBefore(lastSeen)) throw new SecurityException(DENIED);
        if (!now.isBefore(expiresAt)) { closed = true; throw new SecurityException(DENIED); }
        lastSeen = now;
        return now;
    }

    private static String actor(HttpSession session) {
        if (session == null || !CommonLiteralConstants.ROLE_ADMIN.equals(session.getAttribute(CommonLiteralConstants.ROLE))) throw new SecurityException(DENIED);
        Object value = session.getAttribute(CommonLiteralConstants.VALUE_USER);
        if (!(value instanceof String name) || name.isBlank() || name.length() > 128 || name.codePoints().anyMatch(Character::isISOControl)) throw new SecurityException(DENIED);
        return name;
    }

    private Owner owner(HttpServletRequest request, boolean create) {
        Instant now = live();
        HttpSession session = request.getSession(false);
        String actor;
        try { actor = actor(session); }
        catch (SecurityException denied) {
            if (session != null && session.getAttribute(OWNER_ATTRIBUTE) instanceof Owner owner) {
                owner.authorization().invalidate();
                if (session.getAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE) == owner.authorization()) session.removeAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE);
            }
            throw denied;
        }
        synchronized (session) {
            Object existing = session.getAttribute(OWNER_ATTRIBUTE);
            if (existing == null && create) {
                if (session.getAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE) != null || owners.incrementAndGet() > 64) throw new SecurityException(DENIED);
                Instant expiry = now.plus(Duration.ofMinutes(10));
                if (expiry.isAfter(expiresAt)) expiry = expiresAt;
                if (Duration.between(now, expiry).getSeconds() < 1) throw new SecurityException(DENIED);
                byte[] nonce = new byte[32]; random.nextBytes(nonce);
                String csrf = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
                java.util.Arrays.fill(nonce, (byte) 0);
                var authorization = new ContactIntakeServlet.Authorization(UUID.randomUUID(), BACKEND, source, csrf, CONSENT_VERSION, now, expiry);
                existing = new Owner(configuration.database(), actor, expiry, sessionHash(session), authorization);
                session.setAttribute(OWNER_ATTRIBUTE, existing);
                session.setAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE, authorization);
                session.setAttribute(OWNER_ATTRIBUTE + TEXT_CSRF, csrf);
            }
            if (!(existing instanceof Owner owner)) throw new SecurityException(DENIED);
            if (!owner.run().equals(configuration.database()) || !owner.actor().equals(actor) || !now.isBefore(owner.expiresAt())
                    || !MessageDigest.isEqual(owner.sessionHash(), sessionHash(session))
                    || session.getAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE) != owner.authorization()) {
                owner.authorization().invalidate();
                if (session.getAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE) == owner.authorization()) session.removeAttribute(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE);
                throw new SecurityException(DENIED);
            }
            return owner;
        }
    }

    private static byte[] sessionHash(HttpSession session) {
        String id = session.getId();
        if (id == null || id.isBlank() || id.length() > 256) throw new SecurityException(DENIED);
        return hash(id);
    }

    private static byte[] hash(String value) {
        try { return MessageDigest.getInstance(CommonLiteralConstants.DIGEST_SHA_256).digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(DENIED); }
    }

    private void check(HttpServletRequest request, ContactIntakeServlet.Authorization authorization, ContactIntakeService.Request submission) {
        Owner owner = owner(request, false);
        if (owner.authorization() != authorization || !FIELDS.equals(submission.fields()) || !submission.assistanceOptIn() || submission.marketingOptIn()) {
            throw new SecurityException(DENIED);
        }
    }

    String render(HttpServletRequest request) throws SQLException {
        Owner owner = owner(request, true);
        String contextPath = request.getContextPath();
        if (contextPath == null || !contextPath.matches(TEXT_A_ZA_Z0_9)) throw new SecurityException(DENIED);
        var document = Jsoup.parse(ContactIntakeFormRenderer.render(contextPath,
                new ContactIntakeFormRenderer.Configuration(ALLOWED_FIELDS, false,
                        TEXT_I_AGREE_TO_SUBMIT_THESE_FICTIONAL_DETAILS_TO_THIS_LOCAL_SYNTHETI, null)));
        document.outputSettings().prettyPrint(false);
        document.title(TEXT_SYNTHETIC_CONTACT_DEMO_SIM);
        document.selectFirst(TAG_H1).text(TEXT_SYNTHETIC_CONTACT_DEMO);
        var form = document.selectFirst(TAG_FORM);
        form.attr(TEXT_DATA_SYNTHETIC_DEMO, FIELD_TRUE).attr(TEXT_DATA_ENDPOINT, contextPath + PATH_CONTACT_INTAKE)
                .attr(TEXT_DATA_CSRF, (String) request.getSession(false).getAttribute(OWNER_ATTRIBUTE + TEXT_CSRF))
                .attr(TEXT_DATA_CONSENT_VERSION, CONSENT_VERSION).attr(TEXT_DATA_EXPIRES_AT, owner.expiresAt().toString());
        FIELDS.forEach((name, value) -> document.selectFirst(TEXT_DATA_CONTACT_FIELD_NAME + name + CLOSING_BRACKET).val(value).attr(FIELD_READONLY, true));
        var reviewer = new ScopedIdentity.Access(owner.actor(), CUSTOMER, ScopedIdentity.Role.ADMIN);
        var saved = store.load(reviewer, source, owner.authorization().ownerId());
        if (saved.isPresent()) {
            var review = Jsoup.parse(ContactIntakeReviewRenderer.render(contextPath, intake, reviewer, saved.get()));
            var section = review.selectFirst(TAG_SECTION);
            section.addClass(TEXT_INTAKE_REVIEW).attr(TEXT_DATA_SYNTHETIC_SAVED, FIELD_TRUE);
            section.selectFirst(TEXT_ROLE_STATUS).text(TEXT_SYNTHETIC_PROFILE_SAVED);
            section.selectFirst(TAG_H1).tagName(TAG_H2).text(TEXT_SAVED_FICTIONAL_CONTACT);
            document.head().appendChild(review.selectFirst(TAG_STYLE));
            document.selectFirst(TAG_MAIN).appendChild(section);
        }
        owner(request, false);
        document.body().appendElement(TAG_SCRIPT).attr(FIELD_SRC, contextPath + PATH_ASSETS_JS_CONTACT_INTAKE_FORM_JS).attr(FIELD_DEFER, true);
        document.body().appendElement(TAG_SCRIPT).attr(FIELD_SRC, contextPath + PATH_ASSETS_JS_SYNTHETIC_CONTACT_DEMO_JS).attr(FIELD_DEFER, true);
        return document.outerHtml();
    }

    @Override public synchronized void close() { closed = true; }
    @Override public String toString() { return TEXT_SYNTHETICCONTACTDEMO_REDACTED; }
}