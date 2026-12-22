package com.sim.chatserver.web.profile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class ContactProfileCipher {
    private static final String ENVELOPE_SEPARATOR = ".";
    private static final String ENCRYPTION_FAILED = "Contact profile encryption failed";
    private static final String ENVELOPE_SEPARATOR_PATTERN = "\\.";
    private static final String CIPHER_REDACTED = "ContactProfileCipher[redacted]";

    private static final String VERSION = "CP1";
    private static final String DOMAIN = "sim-contact-profile-payload-v1";
    private static final String ALGORITHM = com.sim.chatserver.util.CommonLiteralConstants.CRYPTO_KEY_ALGORITHM_AES;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String KEY_ID_PATTERN = "[A-Za-z0-9_-]{1,32}";
    private static final String INVALID_CONFIGURATION = "Invalid contact profile encryption configuration";
    private static final String INVALID_CONTEXT = "Invalid contact profile encryption context";
    private static final String INVALID_PAYLOAD = "Contact profile payload is invalid";
    private static final int MAX_PAYLOAD_BYTES = 65536;
    private static final int MAX_ENVELOPE_LENGTH = 87500;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final String activeKeyId;
    private final Map<String, SecretKey> keys;
    private final SecureRandom random = new SecureRandom();

    public ContactProfileCipher(String activeKeyId, Map<String, SecretKey> keys) {
        if (activeKeyId == null || !activeKeyId.matches(KEY_ID_PATTERN) || keys == null
                || keys.isEmpty() || keys.size() > 8 || !keys.containsKey(activeKeyId)) {
            throw new IllegalArgumentException(INVALID_CONFIGURATION);
        }
        Map<String, SecretKey> snapshot = new HashMap<>();
        keys.forEach((keyId, key) -> {
            if (keyId == null || !keyId.matches(KEY_ID_PATTERN) || key == null || !ALGORITHM.equals(key.getAlgorithm())) {
                throw new IllegalArgumentException(INVALID_CONFIGURATION);
            }
            byte[] encoded = key.getEncoded();
            if (encoded == null || encoded.length != 32) throw new IllegalArgumentException(INVALID_CONFIGURATION);
            byte[] owned = encoded.clone();
            try { snapshot.put(keyId, new SecretKeySpec(owned, ALGORITHM)); }
            finally { Arrays.fill(owned, (byte) 0); }
        });
        this.activeKeyId = activeKeyId;
        this.keys = Map.copyOf(snapshot);
    }

    public String seal(ContactIntakeService.Source source, UUID profileId, UUID submissionId, byte[] payload) {
        byte[] associated = associatedData(source, profileId, submissionId, activeKeyId);
        if (payload == null || payload.length == 0 || payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(INVALID_PAYLOAD);
        }
        byte[] owned = payload.clone();
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(activeKeyId), new GCMParameterSpec(TAG_BYTES * 8, nonce));
            cipher.updateAAD(associated);
            byte[] encrypted = cipher.doFinal(owned);
            return String.join(ENVELOPE_SEPARATOR, VERSION, activeKeyId, ENCODER.encodeToString(nonce), ENCODER.encodeToString(encrypted));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(ENCRYPTION_FAILED);
        } finally { Arrays.fill(owned, (byte) 0); }
    }

    public byte[] open(ContactIntakeService.Source source, UUID profileId, UUID submissionId, String envelope) {
        if (envelope == null || envelope.length() > MAX_ENVELOPE_LENGTH) throw new SecurityException(INVALID_PAYLOAD);
        String[] parts = envelope.split(ENVELOPE_SEPARATOR_PATTERN, -1);
        if (parts.length != 4 || !VERSION.equals(parts[0]) || !parts[1].matches(KEY_ID_PATTERN)) {
            throw new SecurityException(INVALID_PAYLOAD);
        }
        SecretKey key = keys.get(parts[1]);
        if (key == null) throw new SecurityException(INVALID_PAYLOAD);
        byte[] associated = associatedData(source, profileId, submissionId, parts[1]);
        try {
            byte[] nonce = DECODER.decode(parts[2]);
            byte[] encrypted = DECODER.decode(parts[3]);
            if (nonce.length != NONCE_BYTES || encrypted.length <= TAG_BYTES || encrypted.length > MAX_PAYLOAD_BYTES + TAG_BYTES
                    || !ENCODER.encodeToString(nonce).equals(parts[2]) || !ENCODER.encodeToString(encrypted).equals(parts[3])) {
                throw new SecurityException(INVALID_PAYLOAD);
            }
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
            cipher.updateAAD(associated);
            return cipher.doFinal(encrypted);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new SecurityException(INVALID_PAYLOAD);
        }
    }

    private static byte[] associatedData(ContactIntakeService.Source source, UUID profileId, UUID submissionId, String keyId) {
        if (source == null || profileId == null || submissionId == null || profileId.version() != 4 || profileId.variant() != 2
                || submissionId.version() != 4 || submissionId.variant() != 2) throw new IllegalArgumentException(INVALID_CONTEXT);
        var parts = List.of(DOMAIN, VERSION, keyId, source.siteId(), source.origin(), source.grant().upstreamKey(),
                source.grant().embedId(), source.grant().customerId(), profileId.toString(), submissionId.toString());
        try (var output = new ByteArrayOutputStream()) {
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                output.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                output.writeBytes(bytes);
            }
            return output.toByteArray();
        } catch (IOException failure) { throw new IllegalStateException(INVALID_CONTEXT); }
    }

    @Override public String toString() { return CIPHER_REDACTED; }
}