package org.openhab.binding.rainbird.internal.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies that the payload coder can decrypt captured /stick responses and
 * re-encode them.
 */
@NonNullByDefault
class RainbirdPayloadCoderTest {

    private @Nullable Map<String, @Nullable Object> fixture;

    @BeforeEach
    void loadFixture() throws IOException {
        Path path = Objects.requireNonNull(Path.of("src/test/resources/fixtures/stick_polling.json"));
        String json = Objects.requireNonNull(Files.readString(path));
        fixture = RainbirdJson.parseObject(json);
    }

    @Test
    void decodeCapturedResponses() throws IOException {
        final Map<String, @Nullable Object> fixture = Objects.requireNonNull(this.fixture);
        @SuppressWarnings("unchecked")
        Map<String, @Nullable Object> responses = (Map<String, @Nullable Object>) Objects
                .requireNonNull(fixture.get("responses"));
        String password = (String) fixture.get("password");
        RainbirdPayloadCoder coder = new RainbirdPayloadCoder(password);

        Map<String, String> expectedPayloads = new HashMap<>();
        expectedPayloads.put("getNetworkStatus",
                "{\"id\":1,\"jsonrpc\":\"2.0\",\"result\":{\"networkUp\":true,\"internetUp\":true}}");
        expectedPayloads.put("getWifiParams",
                "{\"id\":2,\"jsonrpc\":\"2.0\",\"result\":{\"rssi\":-59,\"wifiSsid\":\"Garden\",\"macAddress\":\"AA:BB:CC:DD:EE:FF\"}}");
        expectedPayloads.put("getSettings",
                "{\"id\":3,\"jsonrpc\":\"2.0\",\"result\":{\"numPrograms\":3}}");
        expectedPayloads.put("tunnelSip_available",
                "{\"id\":4,\"jsonrpc\":\"2.0\",\"result\":{\"data\":\"83000000FFFF\"}}");
        expectedPayloads.put("tunnelSip_combined",
                "{\"id\":5,\"jsonrpc\":\"2.0\",\"result\":{\"data\":\"CC0A1E200977E80000000200FA001405\"}}");
        expectedPayloads.put("tunnelSip_ack",
                "{\"id\":6,\"jsonrpc\":\"2.0\",\"result\":{\"data\":\"0138\"}}");

        for (Map.Entry<String, @Nullable Object> entry : responses.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey());
            String hex = (String) Objects.requireNonNull(entry.getValue());
            byte[] payload = hexToBytes(hex);
            Map<String, @Nullable Object> decoded = coder.decode(payload);
            String expectedJson = Objects.requireNonNull(expectedPayloads.get(key));
            Map<String, @Nullable Object> expected = RainbirdJson.parseObject(expectedJson);
            assertEquals(expected, decoded, "Decoded payload did not match for " + key);

            byte[] reencoded = coder.encode(decoded);
            Map<String, @Nullable Object> roundTrip = coder.decode(reencoded);
            assertEquals(decoded, roundTrip, "Round-trip encode/decode mismatch for " + key);
            assertNotEquals(hex, bytesToHex(reencoded), "Encoded payload should use unique IV for " + key);
        }
    }

    @Test
    void corruptedChecksumIsRejected() throws IOException {
        RainbirdPayloadCoder coder = new RainbirdPayloadCoder("testpass");
        byte[] encoded = coder.encode(Map.of("result", Map.of("data", "0139")));
        encoded[0] ^= 1;
        assertThrows(IOException.class, () -> coder.decode(encoded));
    }

    @Test
    void rawDecryptedChecksumFromLnk2IsAccepted() throws Exception {
        String password = "lnk2password";
        String json = "{\"id\":7,\"jsonrpc\":\"2.0\",\"result\":{\"data\":\"0139\"}}";
        byte[] rawBytes = json.getBytes(StandardCharsets.UTF_8);
        int paddedLen = ((rawBytes.length + 15) / 16) * 16;
        byte[] padded = Arrays.copyOf(rawBytes, paddedLen); // zero-padded like RBEncryptionUtility

        byte[] key = MessageDigest.getInstance("SHA-256").digest(password.getBytes(StandardCharsets.UTF_8));
        byte[] rawHash = MessageDigest.getInstance("SHA-256").digest(padded);
        byte[] iv = new byte[16];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] encrypted = cipher.doFinal(padded);

        ByteBuffer buf = ByteBuffer.allocate(rawHash.length + iv.length + encrypted.length);
        buf.put(rawHash).put(iv).put(encrypted);

        RainbirdPayloadCoder coder = new RainbirdPayloadCoder(password);
        Map<String, @Nullable Object> decoded = coder.decode(buf.array());
        assertEquals(7, decoded.get("id"));
    }

    @Test
    void trailingJsonContentAndExcessiveDepthAreRejected() {
        assertThrows(IOException.class, () -> RainbirdJson.parseObject("{\"id\":1} trailing"));
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            deep.append("{\"a\":");
        }
        deep.append("1");
        for (int i = 0; i < 80; i++) {
            deep.append("}");
        }
        assertThrows(IOException.class, () -> RainbirdJson.parseObject(deep.toString()));
    }

    private static byte[] hexToBytes(String hex) {
        int length = hex.length();
        byte[] data = new byte[length / 2];
        for (int i = 0; i < length; i += 2) {
            data[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return data;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            builder.append(Objects.requireNonNull(String.format("%02x", Objects.requireNonNull(Byte.valueOf(b)))));
        }
        return Objects.requireNonNull(builder.toString());
    }
}
