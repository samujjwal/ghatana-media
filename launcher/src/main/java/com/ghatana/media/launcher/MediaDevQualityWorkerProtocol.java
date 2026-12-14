package com.ghatana.media.launcher;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Authenticates the private loopback protocol without disclosing its per-worker key on HTTP. */
final class MediaDevQualityWorkerProtocol {
    static final String NONCE_HEADER = "X-Media-Quality-Nonce";
    static final String REQUEST_MAC_HEADER = "X-Media-Quality-Request-Mac";
    static final String RESPONSE_MAC_HEADER = "X-Media-Quality-Response-Mac";
    static final String ENCRYPTED_CREDENTIALS_HEADER = "X-Media-Quality-Delegated-Credentials";
    static final int MAX_CREDENTIAL_BYTES = 16 * 1024;

    private static final String[] CREDENTIAL_ORDER = {"Authorization", "X-API-Key", "X-Tenant-Id"};
    private static final SecureRandom RANDOM = new SecureRandom();

    private MediaDevQualityWorkerProtocol() { }

    static String nonce() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String requestMac(String secret, String method, String path, String requestId,
                             String remainingNanos, String nonce, byte[] body, String encryptedCredentials) {
        requireNonce(nonce);
        return mac(secret, fields("media-j19-worker-request-v1", method, path, nullToEmpty(requestId),
                nullToEmpty(remainingNanos), nonce, sha256(body), sha256Text(nullToEmpty(encryptedCredentials))));
    }

    static boolean verifyRequest(String secret, String method, String path, String requestId,
                                 String remainingNanos, String nonce, byte[] body, String encryptedCredentials,
                                 String suppliedMac) {
        if (suppliedMac == null || !suppliedMac.matches("[A-Za-z0-9_-]{40,64}")) return false;
        try {
            byte[] expected = Base64.getUrlDecoder().decode(requestMac(secret, method, path, requestId,
                    remainingNanos, nonce, body, encryptedCredentials));
            byte[] supplied = Base64.getUrlDecoder().decode(suppliedMac);
            return MessageDigest.isEqual(expected, supplied);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static String responseMac(String secret, String method, String path, String requestId,
                               String nonce, int status, byte[] body) {
        requireNonce(nonce);
        return mac(secret, fields("media-j19-worker-response-v1", method, path, nullToEmpty(requestId),
                nonce, Integer.toString(status), sha256(body)));
    }

    static boolean verifyResponse(String secret, String method, String path, String requestId, String nonce,
                                  int status, byte[] body, String suppliedMac) {
        if (suppliedMac == null || !suppliedMac.matches("[A-Za-z0-9_-]{40,64}")) return false;
        try {
            byte[] expected = Base64.getUrlDecoder().decode(responseMac(secret, method, path, requestId,
                    nonce, status, body));
            byte[] supplied = Base64.getUrlDecoder().decode(suppliedMac);
            return MessageDigest.isEqual(expected, supplied);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static String encryptCredentials(String secret, String method, String path, String requestId, String nonce,
                                     Map<String, String> credentials) {
        requireNonce(nonce);
        Map<String, String> safe = validateCredentials(credentials);
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                output.writeInt(safe.size());
                for (String name : CREDENTIAL_ORDER) {
                    String value = safe.get(name);
                    if (value != null) {
                        writeString(output, name);
                        writeString(output, value);
                    }
                }
            }
            byte[] cleartext = bytes.toByteArray();
            if (cleartext.length > MAX_CREDENTIAL_BYTES) {
                throw new IllegalArgumentException("delegated credentials exceed the worker protocol limit");
            }
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, secret, nonce, method, path, requestId);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(cipher.doFinal(cleartext));
        } catch (GeneralSecurityException | IOException failure) {
            throw new IllegalStateException("could not encrypt delegated worker credentials", failure);
        }
    }

    static Map<String, String> decryptCredentials(String secret, String method, String path, String requestId,
                                                  String nonce, String encrypted) {
        requireNonce(nonce);
        if (encrypted == null || encrypted.isBlank() || encrypted.length() > MAX_CREDENTIAL_BYTES * 2) {
            throw new IllegalArgumentException("delegated worker credentials are missing or too large");
        }
        try {
            byte[] cleartext = cipher(Cipher.DECRYPT_MODE, secret, nonce, method, path, requestId)
                    .doFinal(Base64.getUrlDecoder().decode(encrypted));
            if (cleartext.length > MAX_CREDENTIAL_BYTES) {
                throw new IllegalArgumentException("delegated credentials exceed the worker protocol limit");
            }
            Map<String, String> decoded = new LinkedHashMap<>();
            try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(cleartext))) {
                int count = input.readInt();
                if (count < 1 || count > CREDENTIAL_ORDER.length) {
                    throw new IllegalArgumentException("delegated credential count is invalid");
                }
                for (int index = 0; index < count; index++) {
                    String name = readString(input);
                    String value = readString(input);
                    if (!MediaDevQualityWorkerGate.DELEGATED_CREDENTIAL_HEADERS.contains(name)
                            || value.isBlank() || hasControlCharacters(value)
                            || decoded.putIfAbsent(name, value) != null) {
                        throw new IllegalArgumentException("delegated worker credentials are invalid");
                    }
                }
                if (input.read() != -1) throw new IllegalArgumentException("delegated credentials have trailing data");
            }
            return Map.copyOf(decoded);
        } catch (GeneralSecurityException | IOException | IllegalArgumentException failure) {
            throw new IllegalArgumentException("delegated worker credentials could not be authenticated", failure);
        }
    }

    private static Cipher cipher(int mode, String secret, String nonce, String method, String path, String requestId)
            throws GeneralSecurityException {
        byte[] key = key(secret);
        byte[] nonceBytes = Base64.getUrlDecoder().decode(nonce);
        byte[] iv = java.util.Arrays.copyOf(nonceBytes, 12);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(derive(key, "media-j19-worker-encryption-v1"), "AES"),
                new GCMParameterSpec(128, iv));
        cipher.updateAAD(fields("media-j19-worker-credentials-v1", method, path, nullToEmpty(requestId), nonce));
        return cipher;
    }

    private static Map<String, String> validateCredentials(Map<String, String> credentials) {
        Objects.requireNonNull(credentials, "credentials");
        if (credentials.isEmpty() || credentials.size() > CREDENTIAL_ORDER.length
                || !MediaDevQualityWorkerGate.DELEGATED_CREDENTIAL_HEADERS.containsAll(credentials.keySet())) {
            throw new IllegalArgumentException("delegated worker credential set is invalid");
        }
        Map<String, String> safe = new LinkedHashMap<>();
        credentials.forEach((name, value) -> {
            if (name == null || value == null || value.isBlank() || hasControlCharacters(value)) {
                throw new IllegalArgumentException("delegated worker credentials are invalid");
            }
            safe.put(name, value);
        });
        return Map.copyOf(safe);
    }

    private static boolean hasControlCharacters(String value) {
        return value.chars().anyMatch(Character::isISOControl);
    }

    private static void writeString(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 1 || bytes.length > MAX_CREDENTIAL_BYTES) {
            throw new IllegalArgumentException("delegated credential field exceeds the worker protocol limit");
        }
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 1 || length > MAX_CREDENTIAL_BYTES) {
            throw new IllegalArgumentException("delegated credential field length is invalid");
        }
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length) throw new IOException("delegated credential frame ended early");
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    }

    private static String mac(String secret, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(derive(key(secret), "media-j19-worker-authentication-v1"), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(message));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("could not authenticate the worker protocol message", failure);
        }
    }

    private static byte[] key(String secret) {
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(Objects.requireNonNull(secret, "secret"));
            if (decoded.length != 32) throw new IllegalArgumentException("worker secret has an invalid length");
            return decoded;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("worker secret is malformed", invalid);
        }
    }

    private static byte[] derive(byte[] master, String purpose) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(master, "HmacSHA256"));
            return mac.doFinal(purpose.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("worker protocol key derivation failed", failure);
        }
    }

    private static byte[] fields(String... values) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                for (String value : values) writeProtocolField(output,
                        Objects.requireNonNull(value, "protocol field"));
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("could not encode worker protocol fields", impossible);
        }
    }

    private static void writeProtocolField(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CREDENTIAL_BYTES * 2) {
            throw new IllegalArgumentException("worker protocol field exceeds its size limit");
        }
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String sha256(byte[] bytes) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(Objects.requireNonNull(bytes, "body")));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    private static String sha256Text(String value) { return sha256(value.getBytes(StandardCharsets.UTF_8)); }
    private static String nullToEmpty(String value) { return value == null ? "" : value; }

    private static void requireNonce(String nonce) {
        if (nonce == null || !nonce.matches("[A-Za-z0-9_-]{32,64}")) {
            throw new IllegalArgumentException("worker protocol nonce is malformed");
        }
        byte[] bytes = Base64.getUrlDecoder().decode(nonce);
        if (bytes.length != 24) throw new IllegalArgumentException("worker protocol nonce has an invalid length");
    }
}
