package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import com.sim.chatserver.service.identity.ScopedIdentity;

class ContactProfileCipherTest {
    private static final ContactIntakeService.Source SOURCE = source("site-a", "https://intake.example.test", "a".repeat(64), "embed-a", "customer-a");
    private static final UUID PROFILE = UUID.randomUUID();
    private static final UUID SUBMISSION = UUID.randomUUID();
    private static final String KEY_ID = "contact-key-a";
    private static final byte[] PAYLOAD = "{\"work_email\":\"visitor@example.test\",\"name\":\"Sandbox\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void roundTripPreservesExactBytesWithoutPlaintextInEnvelope() {
        var cipher = cipher(key());
        String envelope = cipher.seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD);
        assertArrayEquals(PAYLOAD, cipher.open(SOURCE, PROFILE, SUBMISSION, envelope));
        assertFalse(envelope.contains("visitor@example.test"));
        assertFalse(cipher.toString().contains(KEY_ID));
        byte[] binary = {0, 1, -1, 34, 92};
        assertArrayEquals(binary, cipher.open(SOURCE, PROFILE, SUBMISSION, cipher.seal(SOURCE, PROFILE, SUBMISSION, binary)));
    }

    @Test
    void associatedDataUsesTheExistingUtf8LengthPrefixFormat() throws Exception {
        var unicodeSource = source("site-a", SOURCE.origin(), "a".repeat(64), "embed-\u00e9", "customer-a");
        var method = ContactProfileCipher.class.getDeclaredMethod("associatedData", ContactIntakeService.Source.class,
                UUID.class, UUID.class, String.class);
        method.setAccessible(true);
        byte[] actual = (byte[]) method.invoke(null, unicodeSource, PROFILE, SUBMISSION, KEY_ID);
        try (var bytes = new java.io.ByteArrayOutputStream(); var output = new java.io.DataOutputStream(bytes)) {
            for (String part : java.util.List.of("sim-contact-profile-payload-v1", "CP1", KEY_ID,
                    unicodeSource.siteId(), unicodeSource.origin(), unicodeSource.grant().upstreamKey(),
                    unicodeSource.grant().embedId(), unicodeSource.grant().customerId(), PROFILE.toString(), SUBMISSION.toString())) {
                byte[] encoded = part.getBytes(StandardCharsets.UTF_8);
                output.writeInt(encoded.length);
                output.write(encoded);
            }
            output.flush();
            assertArrayEquals(bytes.toByteArray(), actual);
        }
    }

    @Test
    void repeatedAndConcurrentWritesHaveDistinctNonces() throws Exception {
        var cipher = cipher(key());
        try (var executor = Executors.newFixedThreadPool(4)) {
            var calls = new ArrayList<Callable<String>>();
            for (int index = 0; index < 32; index++) calls.add(() -> cipher.seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD));
            var nonces = new java.util.HashSet<String>();
            for (var result : executor.invokeAll(calls)) {
                String envelope = result.get();
                nonces.add(envelope.split("\\.", -1)[2]);
                assertArrayEquals(PAYLOAD, cipher.open(SOURCE, PROFILE, SUBMISSION, envelope));
            }
            assertEquals(32, nonces.size());
        }
    }

    @Test
    void everySourceComponentAndBothRecordIdsAreAuthenticated() {
        var cipher = cipher(key());
        String envelope = cipher.seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD);
        for (var changed : new ContactIntakeService.Source[] {
                source("site-b", SOURCE.origin(), "a".repeat(64), "embed-a", "customer-a"),
                source(SOURCE.siteId(), "https://other.example.test", "a".repeat(64), "embed-a", "customer-a"),
                source(SOURCE.siteId(), SOURCE.origin(), "b".repeat(64), "embed-a", "customer-a"),
                source(SOURCE.siteId(), SOURCE.origin(), "a".repeat(64), "embed-b", "customer-a"),
                source(SOURCE.siteId(), SOURCE.origin(), "a".repeat(64), "embed-a", "customer-b")}) {
            assertThrows(SecurityException.class, () -> cipher.open(changed, PROFILE, SUBMISSION, envelope));
        }
        assertThrows(SecurityException.class, () -> cipher.open(SOURCE, UUID.randomUUID(), SUBMISSION, envelope));
        assertThrows(SecurityException.class, () -> cipher.open(SOURCE, PROFILE, UUID.randomUUID(), envelope));
    }

    @Test
    void ciphertextNonceAndKeyIdTamperingFailWithSanitizedErrors() {
        var shared = key();
        var cipher = new ContactProfileCipher(KEY_ID, Map.of(KEY_ID, shared, "alias-key", shared));
        String envelope = cipher.seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD);
        String[] parts = envelope.split("\\.", -1);
        for (int component : new int[] {2, 3}) {
            String[] changed = parts.clone();
            byte[] decoded = Base64.getUrlDecoder().decode(changed[component]);
            decoded[0] ^= 1;
            changed[component] = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded);
            var failure = assertThrows(SecurityException.class,
                    () -> cipher.open(SOURCE, PROFILE, SUBMISSION, String.join(".", changed)));
            assertEquals("Contact profile payload is invalid", failure.getMessage());
            assertEquals(null, failure.getCause());
        }
        assertThrows(SecurityException.class, () -> cipher.open(SOURCE, PROFILE, SUBMISSION, envelope.replace(KEY_ID, "alias-key")));
        assertThrows(SecurityException.class, () -> cipher(key()).open(SOURCE, PROFILE, SUBMISSION, envelope));
    }

    @Test
    void rotationReadsRetainedKeysButWritesOnlyWithTheActiveKey() {
        var oldKey = key();
        var newKey = key();
        String previous = cipher(oldKey).seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD);
        var rotated = new ContactProfileCipher("contact-key-b", Map.of(KEY_ID, oldKey, "contact-key-b", newKey));
        assertArrayEquals(PAYLOAD, rotated.open(SOURCE, PROFILE, SUBMISSION, previous));
        String current = rotated.seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD);
        assertEquals("contact-key-b", current.split("\\.", -1)[1]);
        assertNotEquals(previous, current);
        var retired = new ContactProfileCipher("contact-key-b", Map.of("contact-key-b", newKey));
        assertThrows(SecurityException.class, () -> retired.open(SOURCE, PROFILE, SUBMISSION, previous));
        assertArrayEquals(PAYLOAD, retired.open(SOURCE, PROFILE, SUBMISSION, current));
    }

    @Test
    void missingWeakOrUnboundedKeyConfigurationIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ContactProfileCipher(KEY_ID, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new ContactProfileCipher(KEY_ID, null));
        assertThrows(IllegalArgumentException.class, () -> new ContactProfileCipher(null, Map.of(KEY_ID, key())));
        assertThrows(IllegalArgumentException.class, () -> new ContactProfileCipher("unsafe.key", Map.of("unsafe.key", key())));
        assertThrows(IllegalArgumentException.class, () -> cipher(new SecretKeySpec(new byte[16], "AES")));
        assertThrows(IllegalArgumentException.class, () -> cipher(new SecretKeySpec(new byte[32], "HmacSHA256")));
        var many = new HashMap<String, SecretKey>();
        for (int index = 0; index < 9; index++) many.put("key-" + index, key());
        assertThrows(IllegalArgumentException.class, () -> new ContactProfileCipher("key-0", many));
    }

    @Test
    void keyMapChangesCannotChangeTheCipherConfiguration() {
        var keys = new HashMap<String, SecretKey>();
        keys.put(KEY_ID, key());
        var cipher = new ContactProfileCipher(KEY_ID, keys);
        String envelope = cipher.seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD);
        keys.clear();
        keys.put(KEY_ID, key());
        assertArrayEquals(PAYLOAD, cipher.open(SOURCE, PROFILE, SUBMISSION, envelope));
    }

    @Test
    void plaintextLegacyMalformedAndOversizedEnvelopesNeverFallBack() {
        var cipher = cipher(key());
        String envelope = cipher.seal(SOURCE, PROFILE, SUBMISSION, PAYLOAD);
        for (String invalid : new String[] {null, "", new String(PAYLOAD, StandardCharsets.UTF_8),
                "ENCv1:legacy", envelope + ".extra", " " + envelope, envelope + "=",
                envelope.replace("CP1.", "CP2."), "CP1." + KEY_ID + ".AA.AA", "x".repeat(90000)}) {
            assertThrows(SecurityException.class, () -> cipher.open(SOURCE, PROFILE, SUBMISSION, invalid));
        }
    }

    @Test
    void payloadBoundsAndContextValidationFailClosed() {
        var cipher = cipher(key());
        byte[] maximum = new byte[65536];
        String envelope = cipher.seal(SOURCE, PROFILE, SUBMISSION, maximum);
        assertArrayEquals(maximum, cipher.open(SOURCE, PROFILE, SUBMISSION, envelope));
        assertThrows(IllegalArgumentException.class, () -> cipher.seal(SOURCE, PROFILE, SUBMISSION, new byte[65537]));
        assertThrows(IllegalArgumentException.class, () -> cipher.seal(SOURCE, PROFILE, SUBMISSION, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> cipher.seal(SOURCE, PROFILE, SUBMISSION, null));
        assertThrows(IllegalArgumentException.class, () -> cipher.seal(null, PROFILE, SUBMISSION, PAYLOAD));
        assertThrows(IllegalArgumentException.class, () -> cipher.seal(SOURCE, null, SUBMISSION, PAYLOAD));
        UUID nil = new UUID(0, 0);
        assertThrows(IllegalArgumentException.class, () -> cipher.seal(SOURCE, PROFILE, nil, PAYLOAD));
    }

    private static ContactProfileCipher cipher(SecretKey key) {
        return new ContactProfileCipher(KEY_ID, Map.of(KEY_ID, key));
    }

    private static SecretKey key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return new SecretKeySpec(bytes, "AES");
    }

    private static ContactIntakeService.Source source(String site, String origin, String upstream, String embed, String customer) {
        return new ContactIntakeService.Source(site, origin, new ScopedIdentity.Grant(upstream, embed, customer));
    }
}