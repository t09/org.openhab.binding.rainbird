package org.openhab.binding.rainbird.internal.util;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.rainbird.internal.net.RainbirdClient;

/**
 * Encrypts and decrypts stored TLS certificate fingerprints using AES-256-GCM
 * with a key derived from the Rain Bird controller password.
 */
@NonNullByDefault
public final class RainbirdFingerprintCrypto {

    public static final String ENCRYPTED_PREFIX = "enc:v1:";
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final String KEY_DOMAIN_PREFIX = "rainbird-tls-fingerprint-v1:";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private RainbirdFingerprintCrypto() {
    }

    public static boolean isEncrypted(@Nullable String value) {
        return value != null && value.trim().startsWith(ENCRYPTED_PREFIX);
    }

    public static String encrypt(String fingerprint, String password) {
        if (password.isBlank()) {
            throw new IllegalArgumentException(
                    "Passwort erforderlich zum Verschlüsseln des TLS-Zertifikats-Fingerprints");
        }
        String normalized = RainbirdClient.normalizeFingerprint(fingerprint);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Leerer TLS-Zertifikats-Fingerprint kann nicht verschlüsselt werden");
        }
        byte[] key = deriveKey(password);
        byte[] iv = new byte[GCM_IV_BYTES];
        SECURE_RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(normalized.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buffer = ByteBuffer.allocate(iv.length + cipherText.length);
            buffer.put(iv);
            buffer.put(cipherText);
            return ENCRYPTED_PREFIX + Base64.getEncoder().encodeToString(buffer.array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM Verschlüsselung für TLS-Fingerprint nicht verfügbar", e);
        }
    }

    public static String decryptIfEncrypted(@Nullable String storedValue, @Nullable String password) {
        if (storedValue == null || storedValue.isBlank()) {
            return "";
        }
        String trimmed = storedValue.trim();
        if (!trimmed.startsWith(ENCRYPTED_PREFIX)) {
            return RainbirdClient.normalizeFingerprint(trimmed);
        }
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Passwort erforderlich zum Entschlüsseln des gespeicherten TLS-Fingerprints");
        }
        byte[] payload;
        try {
            payload = Base64.getDecoder().decode(trimmed.substring(ENCRYPTED_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Gespeicherter TLS-Zertifikats-Fingerprint konnte mit dem aktuellen Passwort nicht entschlüsselt werden. Bei einem Stick-Wechsel muss das Thing neu angelegt werden.",
                    e);
        }
        if (payload.length < GCM_IV_BYTES + 16 + 1) {
            throw new IllegalArgumentException(
                    "Gespeicherter TLS-Zertifikats-Fingerprint konnte mit dem aktuellen Passwort nicht entschlüsselt werden. Bei einem Stick-Wechsel muss das Thing neu angelegt werden.");
        }
        byte[] iv = Arrays.copyOfRange(payload, 0, GCM_IV_BYTES);
        byte[] cipherText = Arrays.copyOfRange(payload, GCM_IV_BYTES, payload.length);
        byte[] key = deriveKey(password);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = cipher.doFinal(cipherText);
            return RainbirdClient.normalizeFingerprint(new String(plain, StandardCharsets.UTF_8));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Gespeicherter TLS-Zertifikats-Fingerprint konnte mit dem aktuellen Passwort nicht entschlüsselt werden. Bei einem Stick-Wechsel muss das Thing neu angelegt werden.",
                    e);
        }
    }

    private static byte[] deriveKey(String password) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest((KEY_DOMAIN_PREFIX + password).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
