package org.openhab.binding.rainbird.internal.net;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openhab.binding.rainbird.internal.config.RainbirdConfiguration;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.PollingResult;
import org.openhab.binding.rainbird.internal.net.RainbirdCommandResult;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

@NonNullByDefault
class RainbirdClientTest {

    private @Nullable HttpServer server;
    private @Nullable MockRainbirdClient client;
    private final Deque<Map<String, @Nullable Object>> responses = new ArrayDeque<>();

    @BeforeEach
    void setUp() throws IOException {
        HttpServer serverLocal = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverLocal.createContext("/stick", this::handleRequest);
        serverLocal.start();
        server = serverLocal;

        RainbirdConfiguration config = new RainbirdConfiguration();
        config.scheme = "http";
        config.host = "127.0.0.1";
        config.port = serverLocal.getAddress().getPort();
        config.password = "testpassword";
        config.timeoutMillis = 2000;

        client = new MockRainbirdClient(config);
        System.setProperty("http.keepAlive", "false");
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("http.keepAlive");
        HttpServer serverLocal = server;
        if (serverLocal != null) {
            serverLocal.stop(0);
        }
    }

    @Test
    @SuppressWarnings("null")
    void testGetRecordedParams() throws IOException, InterruptedException {
        MockRainbirdClient clientLocal = client;
        if (clientLocal == null) {
            return;
        }
        Map<String, @Nullable Object> response1 = new LinkedHashMap<>();
        response1.put("data", "3801");
        responses.add(response1);

        Map<String, @Nullable Object> response2 = new LinkedHashMap<>();
        response2.put("data", "3900050A");
        responses.add(response2);

        Map<String, @Nullable Object> response3 = new LinkedHashMap<>();
        response3.put("data", "40");
        responses.add(response3);

        Map<String, @Nullable Object> params = new LinkedHashMap<>();
        params.put("data", "02");
        params.put("length", Objects.requireNonNull(Integer.valueOf(1)));
        clientLocal.invoke("tunnelSip", params);
        clientLocal.invoke("tunnelSip", params);
        clientLocal.invoke("tunnelSip", params);

        List<Map<String, @Nullable Object>> recorded = clientLocal.getRecordedParams();
        assertEquals(3, recorded.size());
        assertEquals("02", Objects.requireNonNull(recorded.get(0).get("data")));
        assertEquals("02", Objects.requireNonNull(recorded.get(1).get("data")));
        assertEquals("02", Objects.requireNonNull(recorded.get(2).get("data")));
    }

    @Test
    void testStartCommandsDoNotRetryOnDroppedConnection() throws IOException {
        AtomicInteger receivedCount = new AtomicInteger();
        HttpServer dropServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        dropServer.createContext("/stick", ex -> {
            ex.getRequestBody().readAllBytes();
            receivedCount.incrementAndGet();
            ex.close();
        });
        dropServer.start();
        try {
            RainbirdConfiguration cfg = createHttpConfig(dropServer.getAddress().getPort());
            RainbirdClient c = new RainbirdClient(cfg);

            RainbirdCommandResult stationRes = c.runStation(1, 5);
            assertFalse(stationRes.isSuccess());
            assertTrue(stationRes.isCommunicationError());
            assertEquals(1, receivedCount.get(), "runStation must not retry on dropped connection");

            RainbirdCommandResult programRes = c.runProgram(0);
            assertFalse(programRes.isSuccess());
            assertTrue(programRes.isCommunicationError());
            assertEquals(2, receivedCount.get(), "runProgram must not retry on dropped connection");
        } finally {
            dropServer.stop(0);
        }
    }

    @Test
    void testStopRetriesOnceOnTransportErrorButNeverOnHttp401() throws IOException {
        RainbirdPayloadCoder coder = new RainbirdPayloadCoder("testpassword");
        AtomicInteger stopAttempts = new AtomicInteger();
        HttpServer customServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        customServer.createContext("/stick", ex -> {
            byte[] req = ex.getRequestBody().readAllBytes();
            Map<String, @Nullable Object> decoded = coder.decode(req);
            int attempt = stopAttempts.incrementAndGet();
            if (attempt == 1) {
                ex.close();
                return;
            }
            if (attempt == 2) {
                byte[] resp = coder.encode(Map.of("jsonrpc", "2.0", "id", decoded.get("id"),
                        "result", Map.of("data", "0140")));
                ex.sendResponseHeaders(200, resp.length);
                ex.getResponseBody().write(resp);
                ex.close();
                return;
            }
            byte[] unauth = "Unauthorized".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(401, unauth.length);
            ex.getResponseBody().write(unauth);
            ex.close();
        });
        customServer.start();
        try {
            RainbirdClient c = new RainbirdClient(createHttpConfig(customServer.getAddress().getPort()));
            RainbirdCommandResult stopRes = c.stopAllZones();
            assertTrue(stopRes.isSuccess());
            assertEquals(2, stopAttempts.get(), "stopAllZones should retry once on transport drop");

            assertThrows(RainbirdClient.HttpStatusException.class, () -> c.checkReachable());
            assertEquals(3, stopAttempts.get(), "HTTP 401 must not be retried");
        } finally {
            customServer.stop(0);
        }
    }

    @Test
    void testInvalidHexFieldsThrowIoException() throws Exception {
        RainbirdClient c = Objects.requireNonNull(this.client);
        // Queue network, wifi, settings, available stations, and malformed CC response
        responses.add(Map.of("networkUp", true, "internetUp", true));
        responses.add(Map.of("rssi", -55, "wifiSsid", "Garden", "macAddress", "AA:BB:CC:DD:EE:FF"));
        responses.add(Map.of("numPrograms", 1));
        responses.add(Map.of("data", "830000000003"));
        responses.add(Map.of("data", "CCGG1E200977E80000000200FA001405"));

        assertThrows(IOException.class, () -> c.pollStatus(true));

        // Also test invalid hex in AVAILABLE_STATIONS
        responses.clear();
        responses.add(Map.of("networkUp", true, "internetUp", true));
        responses.add(Map.of("rssi", -55));
        responses.add(Map.of("numPrograms", 1));
        responses.add(Map.of("data", "8300GGGGGGGG"));

        assertThrows(IOException.class, () -> c.pollStatus(true));
    }

    @Test
    void testControllerTimePreservesMonthEndAndRejectsInvalidDate() throws Exception {
        RainbirdClient c = Objects.requireNonNull(this.client);
        responses.add(Map.of("networkUp", true, "internetUp", true));
        responses.add(Map.of("rssi", -60));
        responses.add(Map.of("numPrograms", 0));
        responses.add(Map.of("data", "830000000001"));
        // 2026-12-31 12:30:45 -> hour 0C, min 1E, sec 2D, day 1F, month C, year 7EA
        responses.add(Map.of("data", "CC0C1E2D1FC7EA000000000064000000"));

        PollingResult dec31 = c.pollStatus(true);
        assertEquals(LocalDateTime.of(2026, 12, 31, 12, 30, 45),
                dec31.getControllerStatus().getCombinedState().getControllerTime());

        // 2026-02-30 -> invalid calendar date returns null instead of host clock
        responses.add(Map.of("networkUp", true, "internetUp", true));
        responses.add(Map.of("rssi", -60));
        responses.add(Map.of("data", "CC0C1E2D1E27EA000000000064000000"));

        PollingResult invalidDate = c.pollStatus(false);
        assertNull(invalidDate.getControllerStatus().getCombinedState().getControllerTime());
    }

    @Test
    void testCombinedControllerStateTreats0xFFFFSentinelsAsUnavailable() throws Exception {
        RainbirdClient c = Objects.requireNonNull(this.client);
        // Real ESP-TM2v3 / LNK3 payload: 2026-12-04 07:42:58, delay=0, seasonalAdjust=FFFF, remaining=0, active=0
        responses.add(Map.of("networkUp", true, "internetUp", true));
        responses.add(Map.of("rssi", -86, "wifiSsid", "Garden", "macAddress", "34:AB:95:71:C5:68"));
        responses.add(Map.of("numPrograms", 3));
        responses.add(Map.of("data", "83003F000000"));
        responses.add(Map.of("data", "CC072A3A04C7EA00000001FFFF000000"));

        PollingResult realEspTm2 = c.pollStatus(true);
        RainbirdClient.CombinedState realState = realEspTm2.getControllerStatus().getCombinedState();
        assertEquals(LocalDateTime.of(2026, 12, 4, 7, 42, 58), realState.getControllerTime());
        assertEquals(Integer.valueOf(0), realState.getDelaySetting());
        assertNull(realState.getSeasonalAdjust());
        assertEquals(0, realState.getRemainingRuntime());
        assertEquals(0, realState.getActiveStation());

        // All 16-bit numeric fields set to 0xFFFF sentinel
        responses.add(Map.of("networkUp", true, "internetUp", true));
        responses.add(Map.of("rssi", -86));
        responses.add(Map.of("data", "CC072A3A04C7EAFFFF0001FFFFFFFF00"));

        PollingResult sentinelResult = c.pollStatus(false);
        RainbirdClient.CombinedState sentinelState = sentinelResult.getControllerStatus().getCombinedState();
        assertNull(sentinelState.getDelaySetting());
        assertNull(sentinelState.getSeasonalAdjust());
        assertEquals(0, sentinelState.getRemainingRuntime());
    }

    @Test
    void testJsonRpcIdMismatchAndSipEchoMismatchRejected() throws Exception {
        RainbirdPayloadCoder coder = new RainbirdPayloadCoder("testpassword");
        HttpServer mismatchServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger call = new AtomicInteger();
        mismatchServer.createContext("/stick", ex -> {
            ex.getRequestBody().readAllBytes();
            int n = call.incrementAndGet();
            if (n == 1) {
                byte[] badId = coder.encode(Map.of("jsonrpc", "2.0", "id", 999, "result", Map.of("networkUp", true)));
                ex.sendResponseHeaders(200, badId.length);
                ex.getResponseBody().write(badId);
                ex.close();
                return;
            }
            // Valid id (2), but wrong SIP echo (0140 = STOP ack returned for runStation)
            byte[] wrongAck = coder.encode(Map.of("jsonrpc", "2.0", "id", 2, "result", Map.of("data", "0140")));
            ex.sendResponseHeaders(200, wrongAck.length);
            ex.getResponseBody().write(wrongAck);
            ex.close();
        });
        mismatchServer.start();
        try {
            RainbirdClient c = new RainbirdClient(createHttpConfig(mismatchServer.getAddress().getPort()));
            assertThrows(IOException.class, () -> c.checkReachable());

            RainbirdCommandResult res = c.runStation(1, 5);
            assertFalse(res.isSuccess());
            assertTrue(res.isCommunicationError());
        } finally {
            mismatchServer.stop(0);
        }
    }

    @Test
    void testInterruptedThreadSendsNoHttpRequests() throws IOException {
        AtomicInteger count = new AtomicInteger();
        HttpServer countingServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        countingServer.createContext("/stick", ex -> {
            count.incrementAndGet();
            ex.close();
        });
        countingServer.start();
        try {
            RainbirdClient c = new RainbirdClient(createHttpConfig(countingServer.getAddress().getPort()));
            Thread.currentThread().interrupt();
            try {
                RainbirdCommandResult res = c.runStation(1, 5);
                assertFalse(res.isSuccess());
                assertEquals(0, count.get());
                assertTrue(Thread.interrupted());
            } finally {
                Thread.interrupted();
            }
        } finally {
            countingServer.stop(0);
        }
    }

    @Test
    void testHttpsCertificateVerificationPinningAndOptIn(@TempDir Path tempDir) throws Exception {
        Path keystorePath = tempDir.resolve("stick.p12");
        String keytool = resolveKeytool();
        Process proc = new ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", "rainbird",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", keystorePath.toAbsolutePath().toString(),
                "-storepass", "changeit",
                "-keypass", "changeit",
                "-dname", "CN=127.0.0.1",
                "-ext", "SAN=ip:127.0.0.1",
                "-validity", "10").redirectErrorStream(true).start();
        String keytoolOutput = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, proc.waitFor(), "keytool failed: " + keytoolOutput);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream is = Files.newInputStream(keystorePath)) {
            ks.load(is, "changeit".toCharArray());
        }
        Certificate cert = ks.getCertificate("rainbird");
        byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        String fingerprint = RainbirdClient.formatFingerprint(sha256);

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), null, null);

        RainbirdPayloadCoder coder = new RainbirdPayloadCoder("testpassword");
        AtomicReference<@Nullable String> lastContentType = new AtomicReference<>();
        AtomicReference<@Nullable Object> lastCloudStickId = new AtomicReference<>();
        HttpsServer httpsServer = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpsServer.setHttpsConfigurator(new HttpsConfigurator(sslContext));
        httpsServer.createContext("/stick", ex -> {
            String ct = ex.getRequestHeaders().getFirst("Content-Type");
            lastContentType.set(ct);
            byte[] rawBody = ex.getRequestBody().readAllBytes();
            if (ct != null && ct.contains("application/json")) {
                Map<String, @Nullable Object> decoded = RainbirdJson
                        .parseObject(new String(rawBody, StandardCharsets.UTF_8));
                Object paramsObj = decoded.get("params");
                if (paramsObj instanceof Map<?, ?> paramsMap) {
                    lastCloudStickId.set(paramsMap.get("StickId"));
                }
                byte[] resp = RainbirdJson.stringify(Map.of("jsonrpc", "2.0", "id", decoded.get("id"),
                        "result", Map.of("StickId", "34AB9571C568",
                                "Weather", Map.of("city", "Biedermannsdorf"),
                                "Controller", Map.of("custom_name", "Garten Controller"))))
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, resp.length);
                ex.getResponseBody().write(resp);
                ex.close();
                return;
            }
            Map<String, @Nullable Object> decoded = coder.decode(rawBody);
            byte[] resp = coder.encode(Map.of("jsonrpc", "2.0", "id", decoded.get("id"),
                    "result", Map.of("networkUp", true, "internetUp", false)));
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        httpsServer.start();
        try {
            int port = httpsServer.getAddress().getPort();

            // 1. Strict default rejects self-signed certificate
            RainbirdConfiguration strictCfg = createHttpsConfig(port, false, "");
            RainbirdClient strictClient = new RainbirdClient(strictCfg);
            assertThrows(IOException.class, strictClient::checkReachable);

            // 2. Wrong fingerprint is rejected
            RainbirdConfiguration badPinCfg = createHttpsConfig(port, false,
                    "00".repeat(32));
            RainbirdClient badPinClient = new RainbirdClient(badPinCfg);
            assertThrows(IOException.class, badPinClient::checkReachable);

            // 3. Matching SHA-256 fingerprint succeeds (including verifyIdentity), mismatched pin throws SSLException, wrong password throws IOException
            RainbirdConfiguration pinCfg = createHttpsConfig(port, false, fingerprint);
            RainbirdClient pinClient = new RainbirdClient(pinCfg);
            assertTrue(pinClient.checkReachable());
            assertTrue(pinClient.verifyIdentity());

            assertThrows(javax.net.ssl.SSLException.class, badPinClient::verifyIdentity);

            RainbirdConfiguration wrongPassCfg = createHttpsConfig(port, false, fingerprint);
            wrongPassCfg.password = "wrongpassword";
            RainbirdClient wrongPassClient = new RainbirdClient(wrongPassCfg);
            assertThrows(IOException.class, wrongPassClient::verifyIdentity);

            // 4. Explicit opt-in succeeds and captures observed fingerprint for TOFU pinning
            RainbirdConfiguration optInCfg = createHttpsConfig(port, true, "");
            RainbirdClient optInClient = new RainbirdClient(optInCfg);
            assertTrue(optInClient.checkReachable());
            assertEquals(fingerprint, optInClient.getObservedPeerFingerprint());
            assertTrue(optInClient.activateObservedPin());
            assertTrue(optInClient.checkReachable());

            // 6. Encrypted fingerprint is decrypted and accepted
            String encryptedPin = org.openhab.binding.rainbird.internal.util.RainbirdFingerprintCrypto
                    .encrypt(fingerprint, "testpassword");
            RainbirdConfiguration encryptedPinCfg = createHttpsConfig(port, true, encryptedPin);
            RainbirdClient encryptedPinClient = new RainbirdClient(encryptedPinCfg);
            assertTrue(encryptedPinClient.checkReachable());

            // 7. Cloud client uses pinned cert with strict verification, application/json, and normalized StickId
            RainbirdConfiguration cloudCfg = createHttpsConfig(port, false, fingerprint);
            cloudCfg.password = "";
            cloudCfg.cloudMode = true;
            RainbirdClient cloudClient = new RainbirdClient(cloudCfg);
            RainbirdClient.WeatherStatus ws = cloudClient.getWeatherAndStatus("34:AB:95:71:C5:68", "AT", "2362");
            assertEquals("application/json", lastContentType.get());
            assertEquals("34AB9571C568", lastCloudStickId.get());
            assertEquals("Garten Controller", ws.getControllerName());
            assertEquals("Biedermannsdorf", ws.getCity());

            RainbirdConfiguration badCloudCfg = createHttpsConfig(port, false, "00".repeat(32));
            badCloudCfg.password = "";
            badCloudCfg.cloudMode = true;
            RainbirdClient badCloudClient = new RainbirdClient(badCloudCfg);
            assertThrows(javax.net.ssl.SSLException.class,
                    () -> badCloudClient.getWeatherAndStatus("34AB9571C568", "AT", "2362"));
        } finally {
            httpsServer.stop(0);
        }

        // 5. SSLException must not be retried
        AtomicInteger tlsAccepts = new AtomicInteger();
        try (ServerSocket nonTlsServer = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            Thread acceptThread = new Thread(() -> {
                while (!nonTlsServer.isClosed()) {
                    try (Socket s = nonTlsServer.accept()) {
                        tlsAccepts.incrementAndGet();
                        byte[] buf = new byte[128];
                        s.getInputStream().read(buf);
                        s.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        s.getOutputStream().flush();
                        // Keep socket open until client closes so Windows does not send TCP RST before TLS alert parsing
                        s.getInputStream().read(buf);
                    } catch (IOException ignored) {
                        // Server or client closed
                    }
                }
            });
            acceptThread.setDaemon(true);
            acceptThread.start();

            RainbirdClient sslFailClient = new RainbirdClient(
                    createHttpsConfig(nonTlsServer.getLocalPort(), false, ""));
            assertThrows(javax.net.ssl.SSLException.class, sslFailClient::checkReachable);
            assertEquals(1, tlsAccepts.get(), "SSLException must not trigger a retry");
        }
    }

    @Test
    void testOversizedResponseIsRejected() throws IOException {
        HttpServer bigServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bigServer.createContext("/stick", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] oversized = new byte[(1024 * 1024) + 1024];
            ex.sendResponseHeaders(200, oversized.length);
            ex.getResponseBody().write(oversized);
            ex.close();
        });
        bigServer.start();
        try {
            RainbirdClient c = new RainbirdClient(createHttpConfig(bigServer.getAddress().getPort()));
            IOException ex = assertThrows(IOException.class, c::checkReachable);
            assertTrue(ex.getMessage() != null && ex.getMessage().contains("maximum allowed size"));
        } finally {
            bigServer.stop(0);
        }
    }

    @Test
    void testAvailableStationsPage1DecodesZone33AndPollPreservesStatusOnScheduleFailure() throws Exception {
        RainbirdClient c = Objects.requireNonNull(this.client);
        // Page 0 has zone 32 set (bit 31 -> byte 3 = 0x80) so page 1 is queried too
        responses.add(Map.of("networkUp", true, "internetUp", true));
        responses.add(Map.of("rssi", -58, "wifiSsid", "Garden", "macAddress", "AA:BB:CC:DD:EE:FF",
                "stickId", "34AB9571C568"));
        responses.add(Map.of("numPrograms", 1));
        responses.add(Map.of("data", "830000000080"));
        responses.add(Map.of("data", "830101000000")); // page 1 bit 0 -> station 33
        responses.add(Map.of("data", "CC0C1E2D1FC7EA000000000064000000"));
        // Schedule command returns NAK -> poll() must still preserve status values
        responses.add(Map.of("data", "0020FF"));

        PollingResult result = c.poll();
        assertTrue(result.getZoneStatus().getAvailableZones().contains(32));
        assertTrue(result.getZoneStatus().getAvailableZones().contains(33));
        assertTrue(result.getProgramStatus().getSummaries().isEmpty());
        assertEquals("34AB9571C568", result.getControllerStatus().getWifiStatus().getStickId());
    }

    @Test
    void testResolveEndpointPrecedence() {
        RainbirdConfiguration cfg1 = new RainbirdConfiguration();
        cfg1.host = "https://192.0.2.1:8443/stick";
        cfg1.port = 443;
        assertEquals("https://192.0.2.1:8443/stick", RainbirdClient.resolveEndpoint(cfg1).toString());

        RainbirdConfiguration cfg2 = new RainbirdConfiguration();
        cfg2.host = "https://192.0.2.1";
        cfg2.port = 80;
        assertEquals("https://192.0.2.1:443/stick", RainbirdClient.resolveEndpoint(cfg2).toString());

        RainbirdConfiguration cfg3 = new RainbirdConfiguration();
        cfg3.host = "http://192.0.2.1";
        cfg3.port = 443;
        assertEquals("http://192.0.2.1:80/stick", RainbirdClient.resolveEndpoint(cfg3).toString());

        RainbirdConfiguration cfg4 = new RainbirdConfiguration();
        cfg4.host = "192.0.2.1";
        cfg4.port = 8443;
        assertEquals("https://192.0.2.1:8443/stick", RainbirdClient.resolveEndpoint(cfg4).toString());

        RainbirdConfiguration cfg5 = new RainbirdConfiguration();
        cfg5.host = "2001:db8::1";
        cfg5.port = 443;
        assertEquals("https://[2001:db8::1]:443/stick", RainbirdClient.resolveEndpoint(cfg5).toString());

        RainbirdConfiguration cfg6 = new RainbirdConfiguration();
        cfg6.host = "fe80::1%eth0";
        cfg6.port = 8443;
        assertEquals("https://[fe80::1]:8443/stick", RainbirdClient.resolveEndpoint(cfg6).toString());
    }

    @Test
    void testLocalStickHttpsWithoutSubjectAlternativeNameWorksWithTofuAndPinning(@TempDir Path tempDir)
            throws Exception {
        Path keystorePath = tempDir.resolve("stick-no-san.p12");
        String keytool = resolveKeytool();
        Process proc = new ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", "rainbird",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", keystorePath.toAbsolutePath().toString(),
                "-storepass", "changeit",
                "-keypass", "changeit",
                "-dname", "CN=RainBird",
                "-validity", "10").redirectErrorStream(true).start();
        String keytoolOutput = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, proc.waitFor(), "keytool failed: " + keytoolOutput);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream is = Files.newInputStream(keystorePath)) {
            ks.load(is, "changeit".toCharArray());
        }
        Certificate cert = ks.getCertificate("rainbird");
        byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        String fingerprint = RainbirdClient.formatFingerprint(sha256);

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), null, null);

        RainbirdPayloadCoder coder = new RainbirdPayloadCoder("testpassword");
        HttpsServer httpsServer = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpsServer.setHttpsConfigurator(new HttpsConfigurator(sslContext));
        httpsServer.createContext("/stick", ex -> {
            byte[] rawBody = ex.getRequestBody().readAllBytes();
            Map<String, @Nullable Object> decoded = coder.decode(rawBody);
            byte[] resp = coder.encode(Map.of("jsonrpc", "2.0", "id", decoded.get("id"),
                    "result", Map.of("networkUp", true, "internetUp", true)));
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        httpsServer.start();
        try {
            int port = httpsServer.getAddress().getPort();

            // 1. TOFU opt-in against certificate without SAN extension
            RainbirdConfiguration tofuCfg = createHttpsConfig(port, true, "");
            RainbirdClient tofuClient = new RainbirdClient(tofuCfg);
            assertTrue(tofuClient.checkReachable());
            assertEquals(fingerprint, tofuClient.getObservedPeerFingerprint());
            assertTrue(tofuClient.activateObservedPin());
            assertTrue(tofuClient.checkReachable());

            // 2. Pinned local stick client without SAN extension must not fail with No subject alternative names
            RainbirdConfiguration pinnedCfg = createHttpsConfig(port, false, fingerprint);
            RainbirdClient pinnedClient = new RainbirdClient(pinnedCfg);
            assertTrue(pinnedClient.checkReachable());
            assertTrue(pinnedClient.verifyIdentity());

            // 3. Mismatched fingerprint still fails
            RainbirdConfiguration badPinCfg = createHttpsConfig(port, false, "00".repeat(32));
            RainbirdClient badPinClient = new RainbirdClient(badPinCfg);
            assertThrows(javax.net.ssl.SSLException.class, badPinClient::checkReachable);
        } finally {
            httpsServer.stop(0);
        }
    }

    private static RainbirdConfiguration createHttpConfig(int port) {
        RainbirdConfiguration cfg = new RainbirdConfiguration();
        cfg.scheme = "http";
        cfg.host = "127.0.0.1";
        cfg.port = port;
        cfg.password = "testpassword";
        cfg.timeoutMillis = 2000;
        return cfg;
    }

    private static RainbirdConfiguration createHttpsConfig(int port, boolean allowSelfSigned, String fingerprint) {
        RainbirdConfiguration cfg = new RainbirdConfiguration();
        cfg.scheme = "https";
        cfg.host = "127.0.0.1";
        cfg.port = port;
        cfg.password = "testpassword";
        cfg.timeoutMillis = 2000;
        cfg.allowSelfSignedCertificates = allowSelfSigned;
        cfg.sslCertificateFingerprint = fingerprint;
        return cfg;
    }

    private static String resolveKeytool() {
        Path exe = Path.of(System.getProperty("java.home"), "bin", "keytool.exe");
        if (Files.isExecutable(exe)) {
            return exe.toString();
        }
        Path bin = Path.of(System.getProperty("java.home"), "bin", "keytool");
        if (Files.isExecutable(bin)) {
            return bin.toString();
        }
        return "keytool";
    }

    private void handleRequest(@Nullable HttpExchange exchange) throws IOException {
        if (exchange == null) {
            return;
        }
        try {
            byte[] body = Objects.requireNonNull(exchange.getRequestBody().readAllBytes());
            RainbirdPayloadCoder coder = new RainbirdPayloadCoder("testpassword");
            Map<String, @Nullable Object> payload = coder.decode(body);
            Map<String, @Nullable Object> responseBody = responses.pollFirst();
            if (responseBody == null) {
                responseBody = new LinkedHashMap<>();
                responseBody.put("data", "00");
            }
            Map<String, @Nullable Object> envelope = new LinkedHashMap<>();
            envelope.put("jsonrpc", "2.0");
            envelope.put("id", payload != null ? payload.get("id") : 1);
            envelope.put("result", responseBody);

            byte[] bytes = coder.encode(envelope);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        } catch (Throwable t) {
            t.printStackTrace();
            throw t;
        }
    }

    private class MockRainbirdClient extends RainbirdClient {
        private final List<Map<String, @Nullable Object>> recordedParams = new ArrayList<>();

        MockRainbirdClient(RainbirdConfiguration configuration) {
            super(configuration);
        }

        @Override
        public Map<String, @Nullable Object> invoke(String method, Map<String, @Nullable Object> params)
                throws IOException, InterruptedException {
            recordedParams.add(new LinkedHashMap<>(params));
            return super.invoke(method, params);
        }

        List<Map<String, @Nullable Object>> getRecordedParams() {
            return recordedParams;
        }
    }
}
