package org.openhab.binding.rainbird.internal.util;

import static org.junit.jupiter.api.Assertions.*;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;

@NonNullByDefault
class RainbirdFingerprintCryptoTest {

    private static final String SAMPLE_FINGERPRINT_COLONS = "55:82:E1:B0:66:B5:1A:26:20:B5:AC:11:39:8C:A4:A3:F2:09:82:A2:74:BA:08:D9:18:ED:11:86:A9:5A:93:54";
    private static final String SAMPLE_FINGERPRINT_HEX = "5582E1B066B51A2620B5AC11398CA4A3F20982A274BA08D918ED1186A95A9354";

    @Test
    void encryptAndDecryptRoundTripUsesRandomIv() {
        String enc1 = RainbirdFingerprintCrypto.encrypt(SAMPLE_FINGERPRINT_COLONS, "mySecretPass");
        String enc2 = RainbirdFingerprintCrypto.encrypt(SAMPLE_FINGERPRINT_COLONS, "mySecretPass");

        assertTrue(RainbirdFingerprintCrypto.isEncrypted(enc1));
        assertTrue(enc1.startsWith(RainbirdFingerprintCrypto.ENCRYPTED_PREFIX));
        assertNotEquals(enc1, enc2, "Each encryption must use a fresh random GCM IV");

        assertEquals(SAMPLE_FINGERPRINT_HEX, RainbirdFingerprintCrypto.decryptIfEncrypted(enc1, "mySecretPass"));
        assertEquals(SAMPLE_FINGERPRINT_HEX, RainbirdFingerprintCrypto.decryptIfEncrypted(enc2, "mySecretPass"));
    }

    @Test
    void plaintextFingerprintPassesThroughForManualCompatibility() {
        assertFalse(RainbirdFingerprintCrypto.isEncrypted(SAMPLE_FINGERPRINT_COLONS));
        assertEquals(SAMPLE_FINGERPRINT_HEX,
                RainbirdFingerprintCrypto.decryptIfEncrypted(SAMPLE_FINGERPRINT_COLONS, "unused"));
        assertEquals("", RainbirdFingerprintCrypto.decryptIfEncrypted("", "mySecretPass"));
        assertEquals("", RainbirdFingerprintCrypto.decryptIfEncrypted(null, "mySecretPass"));
    }

    @Test
    void wrongPasswordOrTamperedCiphertextIsRejected() {
        String encrypted = RainbirdFingerprintCrypto.encrypt(SAMPLE_FINGERPRINT_COLONS, "correctPass");
        assertThrows(IllegalArgumentException.class,
                () -> RainbirdFingerprintCrypto.decryptIfEncrypted(encrypted, "wrongPass"));
        assertThrows(IllegalArgumentException.class,
                () -> RainbirdFingerprintCrypto.decryptIfEncrypted(encrypted, ""));

        char lastChar = encrypted.charAt(encrypted.length() - 1);
        String tampered = encrypted.substring(0, encrypted.length() - 1) + (lastChar == 'A' ? 'B' : 'A');
        assertThrows(IllegalArgumentException.class,
                () -> RainbirdFingerprintCrypto.decryptIfEncrypted(tampered, "correctPass"));
    }
}
