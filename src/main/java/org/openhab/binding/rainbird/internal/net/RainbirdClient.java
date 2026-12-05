package org.openhab.binding.rainbird.internal.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.rainbird.internal.config.RainbirdConfiguration;
import org.openhab.binding.rainbird.internal.util.ModelInfoRegistry;
import org.openhab.binding.rainbird.internal.util.ModelInfoRegistry.ModelInfo;
import org.openhab.binding.rainbird.internal.util.RainbirdFingerprintCrypto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client implementation that communicates with a Rain Bird controller via the
 * encrypted stick protocol.
 */
@NonNullByDefault
public class RainbirdClient {

    /**
     * SHA-256 fingerprint of Rain Bird's official cloud TLS certificate ({@code rdz-rbcloud.rainbird.com}).
     */
    public static final String RAINBIRD_CLOUD_CERT_SHA256 = "D99D0ED76BA686740B7FBF693FF3C3B9B7E5B63C9E1FD11ED70AC50992794731";

    private static final Logger LOGGER = LoggerFactory.getLogger(RainbirdClient.class);
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_STATION_PAGES = 4;
    private static final int UINT16_UNAVAILABLE = 0xFFFF;
    private static final Map<String, String> RAINBIRD_APP_HEADERS;

    static {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept-Language", "en");
        headers.put("Accept-Encoding", "gzip, deflate");
        headers.put("User-Agent", "okhttp/3.12.12");
        headers.put("Accept", "*/*");
        headers.put("Content-Type", "application/octet-stream");
        headers.put("Connection", "keep-alive");
        RAINBIRD_APP_HEADERS = Collections.unmodifiableMap(headers);
    }

    private final RainbirdPayloadCoder coder;
    private final URI endpoint;
    private final Duration requestTimeout;
    private final @Nullable SSLSocketFactory sslSocketFactory;
    private final @Nullable HostnameVerifier hostnameVerifier;
    private final AtomicBoolean loggedPeerFingerprint = new AtomicBoolean(false);
    private final AtomicReference<@Nullable String> observedPeerFingerprint = new AtomicReference<>();
    private final AtomicReference<byte @Nullable []> dynamicPinnedFingerprint = new AtomicReference<>();
    private final AtomicLong requestId = new AtomicLong();
    private volatile int cachedProgramCount = -1;
    private volatile @Nullable AvailableStationsData cachedStations;

    public RainbirdClient(RainbirdConfiguration configuration) {
        this.coder = new RainbirdPayloadCoder(configuration.password);
        this.requestTimeout = resolveTimeout(configuration);
        this.endpoint = resolveEndpoint(configuration);
        TlsSettings tls = createTlsSettings(configuration, this.endpoint, this.loggedPeerFingerprint,
                this.observedPeerFingerprint, this.dynamicPinnedFingerprint);
        this.sslSocketFactory = tls.socketFactory;
        this.hostnameVerifier = tls.hostnameVerifier;
    }

    public URI getEndpoint() {
        return endpoint;
    }

    public @Nullable String getObservedPeerFingerprint() {
        return observedPeerFingerprint.get();
    }

    public boolean activateObservedPin() {
        String fp = observedPeerFingerprint.get();
        if (fp == null || fp.isBlank()) {
            return false;
        }
        String hex = normalizeFingerprint(fp);
        if (hex.isEmpty()) {
            return false;
        }
        dynamicPinnedFingerprint.set(hexToBytes(hex));
        return true;
    }

    private static Duration resolveTimeout(RainbirdConfiguration configuration) {
        int timeout = configuration.timeoutMillis > 0 ? configuration.timeoutMillis : 15000;
        return Duration.ofMillis(Math.max(1000, timeout));
    }

    public static URI resolveEndpoint(RainbirdConfiguration configuration) {
        String rawHost = configuration.host.trim();
        if (rawHost.isEmpty()) {
            throw new IllegalArgumentException("Rain Bird host is not configured");
        }

        boolean hasExplicitScheme = false;
        String explicitScheme = "";
        int schemeIdx = rawHost.indexOf("://");
        if (schemeIdx >= 0) {
            hasExplicitScheme = true;
            explicitScheme = rawHost.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
            if (!"http".equals(explicitScheme) && !"https".equals(explicitScheme)) {
                throw new IllegalArgumentException("Only HTTP and HTTPS connections are supported: " + explicitScheme);
            }
        }

        String normalizedHost = rawHost;
        if (!hasExplicitScheme) {
            int slashIdx = normalizedHost.indexOf('/');
            String authority = slashIdx >= 0 ? normalizedHost.substring(0, slashIdx) : normalizedHost;
            String suffix = slashIdx >= 0 ? normalizedHost.substring(slashIdx) : "";
            int firstColon = authority.indexOf(':');
            if (firstColon >= 0 && authority.indexOf(':', firstColon + 1) >= 0 && !authority.startsWith("[")) {
                int pct = authority.indexOf('%');
                String cleanIpv6 = pct > 0 ? authority.substring(0, pct) : authority;
                normalizedHost = "[" + cleanIpv6 + "]" + suffix;
            }
        }

        String uriCandidate = hasExplicitScheme ? normalizedHost : "http://" + normalizedHost;
        URI parsed;
        try {
            parsed = URI.create(uriCandidate);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Rain Bird host: " + rawHost, e);
        }

        String host = parsed.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Rain Bird host is not configured");
        }

        int urlPort = parsed.getPort();
        if (urlPort > 65535) {
            throw new IllegalArgumentException("Invalid TCP port in Rain Bird host: " + urlPort);
        }

        String configScheme = configuration.scheme.trim().toLowerCase(Locale.ROOT);
        if (!configScheme.isEmpty() && !"http".equals(configScheme) && !"https".equals(configScheme)) {
            throw new IllegalArgumentException("Only HTTP and HTTPS schemes are supported: " + configScheme);
        }

        int configuredPort = configuration.port;
        int effectivePort;
        if (urlPort > 0) {
            effectivePort = urlPort;
        } else if (hasExplicitScheme) {
            if ("https".equals(explicitScheme)) {
                effectivePort = (configuredPort <= 0 || configuredPort == 80) ? 443 : configuredPort;
            } else {
                effectivePort = (configuredPort <= 0 || configuredPort == 443) ? 80 : configuredPort;
            }
        } else if (configuredPort > 0) {
            effectivePort = configuredPort;
        } else if ("http".equals(configScheme)) {
            effectivePort = 80;
        } else {
            effectivePort = 443;
        }

        String effectiveScheme;
        if (hasExplicitScheme) {
            effectiveScheme = explicitScheme;
        } else if (!configScheme.isEmpty()) {
            effectiveScheme = configScheme;
        } else {
            effectiveScheme = (effectivePort == 443 || effectivePort == 8443) ? "https" : "http";
        }

        String rawPath = parsed.getPath();
        String path = (rawPath != null && !rawPath.isBlank() && !"/".equals(rawPath.trim())) ? rawPath.trim()
                : configuration.basePath.trim();
        if (path.isEmpty() || "/".equals(path)) {
            path = "/stick";
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }

        try {
            return new URI(effectiveScheme, null, host, effectivePort, path, null, null);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid Rain Bird endpoint", e);
        }
    }

    public static String normalizeFingerprint(@Nullable String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) {
            return "";
        }
        String cleaned = fingerprint.replaceAll("[:\\-\\s]", "").toUpperCase(Locale.ROOT);
        if (!cleaned.matches("[0-9A-F]{64}")) {
            throw new IllegalArgumentException(
                    "Invalid SHA-256 certificate fingerprint (expected 64 hex characters)");
        }
        return cleaned;
    }

    private static TlsSettings createTlsSettings(RainbirdConfiguration configuration, URI endpoint,
            AtomicBoolean loggedPeerFingerprint, AtomicReference<@Nullable String> observedPeerFingerprint,
            AtomicReference<byte @Nullable []> dynamicPinnedFingerprint) {
        String normalizedPin = RainbirdFingerprintCrypto.decryptIfEncrypted(configuration.sslCertificateFingerprint,
                configuration.password);
        if (!"https".equalsIgnoreCase(endpoint.getScheme())) {
            return new TlsSettings(null, null);
        }
        if (normalizedPin.isEmpty() && !configuration.allowSelfSignedCertificates) {
            // Standard JVM certificate and hostname verification
            return new TlsSettings(null, null);
        }
        try {
            if (!normalizedPin.isEmpty()) {
                byte[] expectedBytes = hexToBytes(normalizedPin);
                TrustManager[] pinManagers;
                if (configuration.cloudMode) {
                    @Nullable
                    X509TrustManager defaultTrustManager = createDefaultX509TrustManager();
                    pinManagers = new TrustManager[] { new X509TrustManager() {
                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return defaultTrustManager != null ? defaultTrustManager.getAcceptedIssuers()
                                    : new X509Certificate[0];
                        }

                        @Override
                        public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType)
                                throws CertificateException {
                            try {
                                verifyPinnedCertificate(certs, expectedBytes);
                            } catch (CertificateException pinFailure) {
                                if (defaultTrustManager != null && certs != null) {
                                    try {
                                        defaultTrustManager.checkServerTrusted(certs, authType);
                                        return;
                                    } catch (CertificateException ignored) {
                                        // Preserve specific SHA-256 mismatch error below
                                    }
                                }
                                throw pinFailure;
                            }
                        }
                    } };
                } else {
                    // Use X509ExtendedTrustManager for local LAN sticks so Java does not wrap it in
                    // AbstractTrustManagerWrapper and reject certificates lacking SAN extensions.
                    pinManagers = new TrustManager[] { new X509ExtendedTrustManager() {
                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }

                        @Override
                        public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType) {
                        }

                        @Override
                        public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                                @Nullable Socket socket) {
                        }

                        @Override
                        public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                                @Nullable SSLEngine engine) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType)
                                throws CertificateException {
                            verifyPinnedCertificate(certs, expectedBytes);
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                                @Nullable Socket socket) throws CertificateException {
                            verifyPinnedCertificate(certs, expectedBytes);
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                                @Nullable SSLEngine engine) throws CertificateException {
                            verifyPinnedCertificate(certs, expectedBytes);
                        }
                    } };
                }
                SSLContext sc = SSLContext.getInstance("TLS");
                sc.init(null, pinManagers, new SecureRandom());
                HostnameVerifier pinVerifier = configuration.cloudMode
                        ? HttpsURLConnection.getDefaultHostnameVerifier()
                        : (hostname, session) -> verifySessionCertificate(session, expectedBytes);
                return new TlsSettings(sc.getSocketFactory(), pinVerifier);
            }

            // Explicit opt-in for self-signed LAN certificates (with TOFU pinning support; X509ExtendedTrustManager
            // avoids implicit SAN/IP hostname checks on local LNK sticks without SAN extensions).
            TrustManager[] optInManagers = new TrustManager[] { new X509ExtendedTrustManager() {
                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }

                @Override
                public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType) {
                }

                @Override
                public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                        @Nullable Socket socket) {
                }

                @Override
                public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                        @Nullable SSLEngine engine) {
                }

                @Override
                public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType)
                        throws CertificateException {
                    handleTofuServerCerts(certs, dynamicPinnedFingerprint, observedPeerFingerprint,
                            loggedPeerFingerprint);
                }

                @Override
                public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                        @Nullable Socket socket) throws CertificateException {
                    handleTofuServerCerts(certs, dynamicPinnedFingerprint, observedPeerFingerprint,
                            loggedPeerFingerprint);
                }

                @Override
                public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                        @Nullable SSLEngine engine) throws CertificateException {
                    handleTofuServerCerts(certs, dynamicPinnedFingerprint, observedPeerFingerprint,
                            loggedPeerFingerprint);
                }
            } };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, optInManagers, new SecureRandom());
            HostnameVerifier optInVerifier = (hostname, session) -> {
                byte[] activeDynamicPin = dynamicPinnedFingerprint.get();
                if (activeDynamicPin != null) {
                    return verifySessionCertificate(session, activeDynamicPin);
                }
                return true;
            };
            return new TlsSettings(sc.getSocketFactory(), optInVerifier);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize TLS configuration for Rain Bird client", e);
        }
    }

    private static void handleTofuServerCerts(X509Certificate @Nullable [] certs,
            AtomicReference<byte @Nullable []> dynamicPinnedFingerprint,
            AtomicReference<@Nullable String> observedPeerFingerprint,
            AtomicBoolean loggedPeerFingerprint) throws CertificateException {
        byte[] activeDynamicPin = dynamicPinnedFingerprint.get();
        if (activeDynamicPin != null) {
            verifyPinnedCertificate(certs, activeDynamicPin);
            return;
        }
        if (certs != null && certs.length > 0) {
            try {
                String fp = formatFingerprint(sha256(certs[0].getEncoded()));
                observedPeerFingerprint.set(fp);
                if (loggedPeerFingerprint.compareAndSet(false, true)) {
                    LOGGER.info("Rain Bird stick TLS certificate SHA-256 fingerprint: {}", fp);
                }
            } catch (CertificateEncodingException | IOException e) {
                LOGGER.debug("Could not compute peer certificate fingerprint", e);
            }
        }
    }

    private static boolean verifySessionCertificate(javax.net.ssl.SSLSession session, byte[] expectedBytes) {
        try {
            Certificate[] peerCerts = session.getPeerCertificates();
            if (peerCerts.length == 0) {
                return false;
            }
            byte[] actual = sha256(peerCerts[0].getEncoded());
            return MessageDigest.isEqual(expectedBytes, actual);
        } catch (CertificateEncodingException | IOException e) {
            LOGGER.debug("Pinned TLS hostname verification failed", e);
            return false;
        }
    }

    private static void verifyPinnedCertificate(X509Certificate @Nullable [] certs, byte[] expectedBytes)
            throws CertificateException {
        if (certs == null || certs.length == 0) {
            throw new CertificateException("Server presented no X.509 certificate");
        }
        try {
            byte[] actual = sha256(certs[0].getEncoded());
            if (!MessageDigest.isEqual(expectedBytes, actual)) {
                throw new CertificateException("Server certificate SHA-256 fingerprint mismatch: got "
                        + formatFingerprint(actual) + ", expected " + formatFingerprint(expectedBytes));
            }
        } catch (IOException e) {
            throw new CertificateException("Unable to compute certificate fingerprint", e);
        }
    }

    private static @Nullable X509TrustManager createDefaultX509TrustManager() {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    return x509;
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Could not initialize JVM default X509TrustManager", e);
        }
        return null;
    }

    private static byte[] sha256(byte[] input) throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 algorithm not available", e);
        }
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    public static String formatFingerprint(byte[] digest) {
        StringBuilder sb = new StringBuilder(digest.length * 3);
        for (int i = 0; i < digest.length; i++) {
            if (i > 0) {
                sb.append(':');
            }
            sb.append(String.format(Locale.ROOT, "%02X", digest[i] & 0xFF));
        }
        return sb.toString();
    }

    /**
     * Lightweight reachability check (e.g. for verifying a fallback transport).
     */
    public boolean checkReachable() throws IOException, InterruptedException {
        invoke("getNetworkStatus", new LinkedHashMap<String, @Nullable Object>(), false);
        return true;
    }

    /**
     * Verifies both TLS certificate identity (when pinned) and controller password
     * using a lightweight {@code getWifiParams} request.
     */
    public boolean verifyIdentity() throws IOException, InterruptedException {
        invoke("getWifiParams", new LinkedHashMap<String, @Nullable Object>(), true);
        return true;
    }

    /**
     * Poll the controller for its current status, programs and zone state.
     */
    public PollingResult poll() throws IOException, InterruptedException {
        PollingResult status = pollStatus(true);
        List<String> scheduleSummaries = List.of();
        try {
            scheduleSummaries = fetchScheduleSummaries(status.getProgramStatus().getProgramCount(),
                    status.getZoneStatus().getAvailableZones(), status.getZoneStatus().getSlotCount());
        } catch (IOException e) {
            LOGGER.debug("Schedule retrieval failed during poll, preserving status values: {}", e.getMessage());
        }
        ProgramStatus programStatus = new ProgramStatus(status.getProgramStatus().getProgramCount(), scheduleSummaries);
        return new PollingResult(status.getControllerStatus(), programStatus, status.getZoneStatus());
    }

    /**
     * Poll time-critical controller status without reading schedule segments.
     */
    public PollingResult pollStatus(boolean refreshStationsAndSettings) throws IOException, InterruptedException {
        Map<String, @Nullable Object> networkPayload = invoke("getNetworkStatus",
                new LinkedHashMap<String, @Nullable Object>());
        NetworkStatus networkStatus = new NetworkStatus(asBoolean(networkPayload.get("networkUp")),
                asBoolean(networkPayload.get("internetUp")));

        Map<String, @Nullable Object> wifiPayload = invoke("getWifiParams",
                new LinkedHashMap<String, @Nullable Object>());
        WifiStatus wifiStatus = decodeWifiStatus(wifiPayload);

        int programCount = cachedProgramCount;
        AvailableStationsData stations = cachedStations;
        if (refreshStationsAndSettings || programCount < 0 || stations == null) {
            Map<String, @Nullable Object> settingsPayload = invoke("getSettings",
                    new LinkedHashMap<String, @Nullable Object>());
            programCount = asInt(settingsPayload.get("numPrograms"), 0);
            stations = fetchAvailableStations();
            cachedProgramCount = programCount;
            cachedStations = stations;
        }

        CombinedState combinedState = sendCommand(StickCommand.COMBINED_CONTROLLER_STATE,
                RainbirdClient::decodeCombinedControllerState);

        ControllerStatus controllerStatus = new ControllerStatus(networkStatus, wifiStatus, combinedState,
                Instant.now());
        ProgramStatus programStatus = new ProgramStatus(programCount, List.of());
        ZoneStatus zoneStatus = new ZoneStatus(stations.activeZones(), stations.slotCount(),
                combinedState.getActiveStation(), combinedState.getRemainingRuntime());

        return new PollingResult(controllerStatus, programStatus, zoneStatus);
    }

    /**
     * Fetch and parse irrigation schedule summaries independently of status polling.
     */
    public List<String> fetchScheduleSummaries(int programCount, Set<Integer> activeZones, int slotCount)
            throws IOException, InterruptedException {
        return fetchScheduleSummaries(programCount, new AvailableStationsData(activeZones, slotCount));
    }

    private AvailableStationsData fetchAvailableStations() throws IOException, InterruptedException {
        AvailableStationsData page0 = sendCommandWithRetry(StickCommand.AVAILABLE_STATIONS,
                RainbirdClient::decodeAvailableStations, true, 0);
        if (page0.slotCount() < 32 || !page0.activeZones().contains(32)) {
            return page0;
        }
        Set<Integer> mergedZones = new HashSet<>(page0.activeZones());
        int totalSlots = page0.slotCount();
        for (int page = 1; page < MAX_STATION_PAGES; page++) {
            try {
                AvailableStationsData nextPage = sendCommandWithRetry(StickCommand.AVAILABLE_STATIONS,
                        RainbirdClient::decodeAvailableStations, true, page);
                if (nextPage.activeZones().isEmpty()) {
                    break;
                }
                mergedZones.addAll(nextPage.activeZones());
                totalSlots += nextPage.slotCount();
                if (!nextPage.activeZones().contains((page + 1) * 32)) {
                    break;
                }
            } catch (IOException e) {
                LOGGER.debug("Optional station page {} not supported or failed: {}", Integer.valueOf(page),
                        e.getMessage());
                break;
            }
        }
        return new AvailableStationsData(mergedZones, totalSlots);
    }

    /**
     * Retrieve the controller model and protocol version.
     */
    public ModelAndVersion getModelAndVersion() throws IOException, InterruptedException {
        return sendCommand(StickCommand.MODEL_AND_VERSION, RainbirdClient::decodeModelAndVersion);
    }

    /**
     * Retrieve the controller firmware version.
     */
    public ControllerFirmwareVersion getControllerFirmwareVersion() throws IOException, InterruptedException {
        return sendCommand(StickCommand.CONTROLLER_FIRMWARE_VERSION,
                RainbirdClient::decodeControllerFirmwareVersion);
    }

    /**
     * Retrieve the configured zip code and country.
     */
    public ZipCodeInfo getZipCode() throws IOException, InterruptedException {
        Map<String, @Nullable Object> response = invoke("getZipCode", new LinkedHashMap<String, @Nullable Object>());
        return decodeZipCode(response);
    }

    /**
     * Retrieve controller metadata from the Rain Bird cloud.
     */
    public WeatherStatus getWeatherAndStatus(String stickId, String country, String zipCode)
            throws IOException, InterruptedException {
        String normalizedStickId = stickId.replaceAll("[:\\-\\s]", "").toUpperCase(Locale.ROOT);
        Map<String, @Nullable Object> params = new LinkedHashMap<>();
        params.put("StickId", normalizedStickId);
        params.put("Country", country);
        params.put("ZipCode", zipCode);
        Map<String, @Nullable Object> response = invoke("requestWeatherAndStatus", params);
        return decodeWeatherStatus(response);
    }

    /**
     * Run a stored irrigation program.
     */
    public RainbirdCommandResult runProgram(int programIndex) {
        if (programIndex < 0 || programIndex > 255) {
            return new RainbirdCommandResult(false, StickCommand.MANUALLY_RUN_PROGRAM.commandEcho(), null,
                    "Ungültiger Programmindex: " + programIndex, false);
        }
        try {
            return sendCommandWithRetry(StickCommand.MANUALLY_RUN_PROGRAM, RainbirdClient::decodeCommandResult, false,
                    Integer.valueOf(programIndex));
        } catch (IOException e) {
            LOGGER.warn("Error starting program {}", Integer.valueOf(programIndex), e);
            return new RainbirdCommandResult(false, StickCommand.MANUALLY_RUN_PROGRAM.commandEcho(), null,
                    e.getMessage(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new RainbirdCommandResult(false, StickCommand.MANUALLY_RUN_PROGRAM.commandEcho(), null,
                    "Programmbefehl unterbrochen", true);
        }
    }

    /**
     * Run a single irrigation zone for the supplied number of minutes.
     */
    public RainbirdCommandResult runStation(int zone, int durationMinutes) {
        if (zone <= 0) {
            return new RainbirdCommandResult(false, StickCommand.MANUALLY_RUN_STATION.commandEcho(), null,
                    "Ungültige Zonennummer: " + zone, false);
        }
        int safeZone = Math.max(1, Math.min(65535, zone));
        int safeDuration = Math.max(1, Math.min(255, durationMinutes));
        try {
            return sendCommandWithRetry(StickCommand.MANUALLY_RUN_STATION, RainbirdClient::decodeCommandResult, false,
                    Integer.valueOf(safeZone), Integer.valueOf(safeDuration));
        } catch (IOException e) {
            LOGGER.warn("Error starting zone {}", Integer.valueOf(zone), e);
            return new RainbirdCommandResult(false, StickCommand.MANUALLY_RUN_STATION.commandEcho(), null,
                    e.getMessage(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new RainbirdCommandResult(false, StickCommand.MANUALLY_RUN_STATION.commandEcho(), null,
                    "Zonenbefehl unterbrochen", true);
        }
    }

    /**
     * Run each irrigation zone in sequence for the supplied duration.
     */
    public RainbirdCommandResult runZones(List<Integer> zones, int durationMinutes) {
        RainbirdCommandResult result = failureResult(StickCommand.MANUALLY_RUN_STATION);
        for (int zone : zones) {
            if (zone <= 0) {
                continue;
            }
            result = runStation(zone, durationMinutes);
            if (!result.isSuccess()) {
                return result;
            }
        }
        return result;
    }

    /**
     * Stop all irrigation immediately.
     */
    public RainbirdCommandResult stopAllZones() {
        try {
            return sendCommandWithRetry(StickCommand.STOP_IRRIGATION, RainbirdClient::decodeCommandResult, true);
        } catch (IOException e) {
            LOGGER.warn("Error stopping irrigation", e);
            return new RainbirdCommandResult(false, StickCommand.STOP_IRRIGATION.commandEcho(), null,
                    e.getMessage(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new RainbirdCommandResult(false, StickCommand.STOP_IRRIGATION.commandEcho(), null,
                    "Stoppbefehl unterbrochen", true);
        }
    }

    protected synchronized Map<String, @Nullable Object> invoke(String method, Map<String, @Nullable Object> params)
            throws IOException, InterruptedException {
        return invoke(method, params, true);
    }

    protected synchronized Map<String, @Nullable Object> invoke(String method, Map<String, @Nullable Object> params,
            boolean retryOnTransportError) throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Rain Bird request interrupted");
        }
        long expectedId = nextRequestId();
        Map<String, @Nullable Object> payload = RainbirdPayloadCoder.requestPayload(expectedId, method,
                new LinkedHashMap<>(params));
        byte[] body = coder.encode(payload);
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Sending Rain Bird request '{}' (id={}) to {} with payload {}", method,
                    Long.valueOf(expectedId), endpoint, payload);
        }
        byte[] responseBody = sendRequest(body, retryOnTransportError);
        Map<String, @Nullable Object> envelope = coder.decode(responseBody);
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Rain Bird response for '{}' from {}: {}", method, endpoint, envelope);
        }
        Object responseIdObj = envelope.get("id");
        if (!(responseIdObj instanceof Number) || ((Number) responseIdObj).longValue() != expectedId) {
            throw new IOException(
                    "Rain Bird JSON-RPC id mismatch: expected " + expectedId + ", got " + responseIdObj);
        }
        Map<String, @Nullable Object> error = asMap(envelope.get("error"));
        if (error != null) {
            throw new IOException("Rain Bird responded with an error: " + error.get("message"));
        }
        Map<String, @Nullable Object> result = asMap(envelope.get("result"));
        if (result == null) {
            throw new IOException("Unexpected Rain Bird response payload");
        }
        return result;
    }

    private byte[] sendRequest(byte[] body, boolean retryOnTransportError) throws IOException, InterruptedException {
        return sendRequestInternal(body, false, retryOnTransportError);
    }

    private byte[] sendRequestInternal(byte[] body, boolean isRetry, boolean retryOnTransportError)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Rain Bird request interrupted");
        }
        // Add a small delay between requests to avoid overwhelming the slow ESP-TM2 web server
        Thread.sleep(100);
        HttpURLConnection connection = openConnection();
        try {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Rain Bird HTTP POST {} ({} bytes)", connection.getURL(), Integer.valueOf(body.length));
            }
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            byte[] response = readResponse(connection, status);
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Rain Bird HTTP response {} {} from {}:\n{}",
                        Integer.valueOf(status), connection.getResponseMessage(), connection.getURL(),
                        toHexDump(response));
            }
            if (status >= 400) {
                throw new HttpStatusException(status,
                        "Unexpected HTTP status " + status + " from Rain Bird controller");
            }
            return response;
        } catch (IOException e) {
            // Disconnect to drop the broken or stale connection from the pool
            connection.disconnect();

            if (e instanceof HttpStatusException || e instanceof SSLException) {
                throw e;
            }
            // Retry at most once for idempotent / safe requests on stale keep-alive transport errors
            if (!isRetry && retryOnTransportError && !Thread.currentThread().isInterrupted()) {
                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug("Request failed (stale connection?), retrying once: {}", e.getMessage());
                }
                return sendRequestInternal(body, true, retryOnTransportError);
            }
            throw e;
        }
    }

    private HttpURLConnection openConnection() throws IOException {
        URL url = endpoint.toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();

        if (connection instanceof HttpsURLConnection httpsConnection) {
            SSLSocketFactory sf = this.sslSocketFactory;
            if (sf != null) {
                httpsConnection.setSSLSocketFactory(sf);
            }
            HostnameVerifier hv = this.hostnameVerifier;
            if (hv != null) {
                httpsConnection.setHostnameVerifier(hv);
            }
        }

        int timeout = toTimeoutMillis(requestTimeout);
        connection.setConnectTimeout(timeout);
        connection.setReadTimeout(timeout);
        connection.setInstanceFollowRedirects(false);
        connection.setDoOutput(true);
        connection.setDoInput(true);
        connection.setRequestMethod("POST");
        connection.setUseCaches(false);
        RAINBIRD_APP_HEADERS.forEach(connection::setRequestProperty);
        if (!coder.isEncrypted()) {
            connection.setRequestProperty("Content-Type", "application/json");
        }
        return connection;
    }

    private static int toTimeoutMillis(Duration timeout) {
        long millis = timeout.toMillis();
        if (millis > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        if (millis < 0) {
            return 0;
        }
        return (int) millis;
    }

    private byte[] readResponse(HttpURLConnection connection, int status) throws IOException {
        InputStream responseStream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (responseStream == null) {
            return new byte[0];
        }
        try (InputStream rawStream = responseStream;
                InputStream stream = wrapContentStream(rawStream, connection.getContentEncoding())) {
            return readBounded(stream, MAX_RESPONSE_BYTES);
        }
    }

    private static byte[] readBounded(InputStream stream, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        int read;
        while ((read = stream.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Rain Bird response exceeded maximum allowed size of " + maxBytes + " bytes");
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private InputStream wrapContentStream(InputStream stream, @Nullable String encoding) throws IOException {
        if (encoding == null) {
            return stream;
        }
        String normalized = encoding.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("gzip")) {
            return new GZIPInputStream(stream);
        }
        if (normalized.contains("deflate")) {
            return new InflaterInputStream(stream);
        }
        return stream;
    }

    private <T> T sendCommand(StickCommand command, SipDecoder<T> decoder, Object... args)
            throws IOException, InterruptedException {
        return sendCommandWithRetry(command, decoder, true, args);
    }

    private <T> T sendCommandWithRetry(StickCommand command, SipDecoder<T> decoder, boolean retryOnTransportError,
            Object... args) throws IOException, InterruptedException {
        String payload = command.encode(args);
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Tunneling StickCommand {} with payload '{}'", command.name(), payload);
        }
        Map<String, @Nullable Object> params = new LinkedHashMap<>();
        params.put("data", payload);
        params.put("length", command.length);
        Map<String, @Nullable Object> response = invoke("tunnelSip", params, retryOnTransportError);
        String data = asString(response.get("data"));
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Received StickCommand response for {}: '{}'", command.name(), data);
        }
        if (data == null) {
            throw new IOException("Rain Bird tunnel response missing data field");
        }
        if (data.length() < 2) {
            throw new IOException("Rain Bird tunnel response malformed");
        }
        return decoder.decode(command, data);
    }

    private static WifiStatus decodeWifiStatus(@Nullable Map<String, @Nullable Object> wifiParams) {
        if (wifiParams == null) {
            return new WifiStatus((Integer) null, null, null, null, null);
        }
        Integer rssi = asIntegerNullable(wifiParams.get("rssi"));
        String ssid = asString(wifiParams.get("wifiSsid"));
        String mac = asString(wifiParams.get("macAddress"));
        String firmware = asString(wifiParams.get("stickVersion"));
        String stickId = asString(wifiParams.get("stickId"));
        return new WifiStatus(rssi, ssid, mac, firmware, stickId);
    }

    private static AvailableStationsData decodeAvailableStations(StickCommand command, String data) throws IOException {
        expectPrefix(command, data, "83");
        if (data.length() < 6) {
            throw new IOException("Available stations response too short");
        }
        int page = parseHex(data, 2, 2);
        String mask = data.substring(4);
        if (mask.length() % 2 != 0) {
            throw new IOException("Available stations bitmask has odd hex length");
        }
        Set<Integer> active = new HashSet<>();
        int position = page * 32;
        for (int i = 0; i + 2 <= mask.length(); i += 2) {
            int current = parseHex(mask, i, 2);
            for (int bit = 0; bit < 8; bit++) {
                if ((current & (1 << bit)) != 0) {
                    active.add(position + bit + 1);
                }
            }
            position += 8;
        }
        int slotCount = mask.length() * 4;
        return new AvailableStationsData(active, slotCount);
    }

    private static ModelAndVersion decodeModelAndVersion(StickCommand command, String data) throws IOException {
        expectPrefix(command, data, "82");
        if (data.length() < 10) {
            throw new IOException("Model and version response too short");
        }
        int modelId = parseHex(data, 2, 4);
        int major = parseHex(data, 6, 2);
        int minor = parseHex(data, 8, 2);
        return new ModelAndVersion(modelId, major, minor);
    }

    private static CombinedState decodeCombinedControllerState(StickCommand command, String data) throws IOException {
        expectPrefix(command, data, "CC");
        if (data.length() < 32) {
            throw new IOException("Combined controller state response too short");
        }
        int hour = parseHex(data, 2, 2);
        int minute = parseHex(data, 4, 2);
        int second = parseHex(data, 6, 2);
        int day = parseHex(data, 8, 2);
        int month = parseHex(data, 10, 1);
        int year = parseHex(data, 11, 3);
        int rawDelay = parseHex(data, 14, 4);
        int sensorState = parseHex(data, 18, 2);
        int irrigationState = parseHex(data, 20, 2);
        int rawSeasonalAdjust = parseHex(data, 22, 4);
        int rawRemainingRuntime = parseHex(data, 26, 4);
        int activeStation = parseHex(data, 30, 2);
        @Nullable
        Integer delaySetting = rawDelay == UINT16_UNAVAILABLE ? null : Integer.valueOf(rawDelay);
        @Nullable
        Integer seasonalAdjust = rawSeasonalAdjust == UINT16_UNAVAILABLE ? null : Integer.valueOf(rawSeasonalAdjust);
        int remainingRuntime = rawRemainingRuntime == UINT16_UNAVAILABLE ? 0 : rawRemainingRuntime;
        @Nullable
        LocalDateTime controllerTime = parseControllerTime(year, month, day, hour, minute, second);
        return new CombinedState(delaySetting, sensorState, irrigationState, seasonalAdjust, remainingRuntime,
                activeStation, controllerTime);
    }

    private static ControllerFirmwareVersion decodeControllerFirmwareVersion(StickCommand command, String data)
            throws IOException {
        expectPrefix(command, data, "8B");
        if (data.length() < 10) {
            throw new IOException("Controller firmware response too short");
        }
        int major = parseHex(data, 2, 2);
        int minor = parseHex(data, 4, 2);
        int patch = parseHex(data, 6, 4);
        return new ControllerFirmwareVersion(major, minor, patch);
    }

    private static RainbirdCommandResult decodeCommandResult(StickCommand command, String data) throws IOException {
        if (data.length() < 4) {
            throw new IOException("Truncated acknowledgement '" + data + "' for command " + command.name());
        }
        String prefix = data.substring(0, 2);
        if ("00".equals(prefix)) {
            int echo = parseHex(data, 2, 2);
            if (echo != command.commandEcho()) {
                throw new IOException("Unexpected NAK command echo 0x" + String.format("%02X", echo)
                        + " for command " + command.name());
            }
            @Nullable
            Integer nak = data.length() >= 6 ? Integer.valueOf(parseHex(data, 4, 2)) : null;
            String msg = "Controller rejected command " + command.name()
                    + (nak != null ? String.format(" (NAK 0x%02X)", nak) : "");
            return new RainbirdCommandResult(false, echo, nak, msg, false);
        }
        if ("01".equals(prefix)) {
            int echo = parseHex(data, 2, 2);
            if (echo != command.commandEcho()) {
                throw new IOException("Unexpected ACK command echo 0x" + String.format("%02X", echo)
                        + " for command " + command.name());
            }
            return new RainbirdCommandResult(true, echo, null, null, false);
        }
        throw new IOException("Unexpected acknowledgement '" + data + "' for command " + command.name());
    }

    private static String decodeScheduleSegment(StickCommand command, String data) throws IOException {
        if (data.startsWith("00")) {
            throw new IOException("Rain Bird command was rejected for " + command.name());
        }
        expectPrefix(command, data, "A0");
        return data;
    }

    private static ZipCodeInfo decodeZipCode(@Nullable Map<String, @Nullable Object> response) {
        if (response == null) {
            return new ZipCodeInfo(null, null);
        }
        String zipCode = asString(response.get("ZipCode"));
        if (zipCode == null) {
            zipCode = asString(response.get("zipCode"));
        }
        if (zipCode == null) {
            zipCode = asString(response.get("zipcode"));
        }
        if (zipCode == null) {
            zipCode = asString(response.get("postalCode"));
        }
        if (zipCode == null) {
            zipCode = asString(response.get("code"));
        }
        String country = asString(response.get("Country"));
        if (country == null) {
            country = asString(response.get("country"));
        }
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Rain Bird getZipCode response payload: {}. Extracted zipCode: '{}', country: '{}'", response, zipCode, country);
        }
        return new ZipCodeInfo(zipCode, country);
    }

    @SuppressWarnings("null")
    private static WeatherStatus decodeWeatherStatus(@Nullable Map<String, @Nullable Object> response) {
        if (response == null) {
            return new WeatherStatus(null, null, Collections.emptyMap());
        }
        String stickId = asString(response.get("StickId"));
        @Nullable
        String controllerName = null;
        @Nullable
        String city = null;
        Map<String, @Nullable Object> weather = asMap(response.get("Weather"));
        if (weather != null) {
            city = asString(weather.get("city"));
        }
        Map<Integer, String> stationNames = new LinkedHashMap<>();
        Map<String, @Nullable Object> controller = asMap(response.get("Controller"));
        if (controller != null) {
            controllerName = asString(controller.get("custom_name"));
            if (controllerName == null) {
                controllerName = asString(controller.get("customName"));
            }
            if (controllerName == null) {
                controllerName = asString(controller.get("name"));
            }
            Map<@Nullable Object, @Nullable Object> names = asMapGeneric(controller.get("customStationNames"));
            if (names != null) {
                for (Map.Entry<@Nullable Object, @Nullable Object> entry : names.entrySet()) {
                    String key = asString(entry.getKey());
                    String value = asString(entry.getValue());
                    if (key == null || value == null) {
                        continue;
                    }
                    try {
                        int zone = Integer.parseInt(key);
                        stationNames.put(zone, value);
                    } catch (NumberFormatException e) {
                        LOGGER.debug("Ignoring invalid custom station key {}", key, e);
                    }
                }
            }
        }
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug(
                    "Rain Bird getWeatherAndStatus response payload: {}. Extracted stickId: '{}', city: '{}', controllerName: '{}', stations: {}",
                    response, stickId, city, controllerName, stationNames);
        }
        return new WeatherStatus(stickId, controllerName, city, stationNames);
    }

    private List<String> fetchScheduleSummaries(int programCount, AvailableStationsData stations)
            throws IOException, InterruptedException {
        Set<Integer> activeZones = stations.activeZones();
        List<String> responses = new ArrayList<>();
        responses.add(sendCommand(StickCommand.RETRIEVE_SCHEDULE, RainbirdClient::decodeScheduleSegment, 0));
        for (int program = 0; program < programCount; program++) {
            responses.add(sendCommand(StickCommand.RETRIEVE_SCHEDULE, RainbirdClient::decodeScheduleSegment,
                    0x10 | program));
        }
        for (int program = 0; program < programCount; program++) {
            responses.add(sendCommand(StickCommand.RETRIEVE_SCHEDULE, RainbirdClient::decodeScheduleSegment,
                    0x60 | program));
        }
        int highestActive = activeZones.stream().mapToInt(Integer::intValue).max().orElse(0);
        int slotCount = stations.slotCount();
        int zoneLimit = highestActive > 0 ? highestActive : Math.min(slotCount, 22);
        int pages = (zoneLimit + 1) / 2;
        for (int page = 0; page < pages; page++) {
            responses.add(sendCommand(StickCommand.RETRIEVE_SCHEDULE, RainbirdClient::decodeScheduleSegment,
                    0x80 | page));
        }
        RainbirdScheduleParser parser = new RainbirdScheduleParser(programCount, activeZones);
        for (String response : responses) {
            parser.accept(response);
        }
        return parser.buildSummaries();
    }

    private long nextRequestId() {
        return requestId.incrementAndGet();
    }

    private static @Nullable Integer asIntegerNullable(@Nullable Object value) {
        if (value instanceof Number) {
            return Integer.valueOf(((Number) value).intValue());
        }
        if (value instanceof String) {
            String trimmed = ((String) value).trim();
            if (!trimmed.isEmpty()) {
                try {
                    return Integer.valueOf(Integer.parseInt(trimmed));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static int asInt(@Nullable Object value, int defaultValue) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return defaultValue;
    }

    private static boolean asBoolean(@Nullable Object value) {
        if (value instanceof Boolean) {
            return ((Boolean) value).booleanValue();
        } else if (value instanceof Number) {
            return ((Number) value).intValue() != 0;
        } else if (value instanceof String) {
            String text = ((String) value).trim();
            if (text.isEmpty()) {
                return false;
            }
            // "true", "1" -> true
            return "true".equalsIgnoreCase(text) || "1".equals(text);
        }
        return false;
    }

    private static @Nullable String asString(@Nullable Object value) {
        if (value instanceof String) {
            String text = ((String) value).trim();
            return text.isEmpty() ? null : text;
        } else if (value instanceof Number) {
            return String.valueOf(value);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, @Nullable Object> asMap(@Nullable Object value) {
        if (value instanceof Map) {
            return (Map<String, @Nullable Object>) value;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<@Nullable Object, @Nullable Object> asMapGeneric(@Nullable Object value) {
        if (value instanceof Map) {
            return (Map<@Nullable Object, @Nullable Object>) value;
        }
        return null;
    }

    private static int parseHex(String data, int position, int length) throws IOException {
        int end = position + length;
        if (position < 0 || end > data.length()) {
            throw new IOException("Rain Bird tunnel response truncated");
        }
        String segment = data.substring(position, end);
        try {
            return Integer.parseInt(segment, 16);
        } catch (NumberFormatException e) {
            throw new IOException(
                    "Invalid hex field '" + segment + "' at position " + position + " in Rain Bird response", e);
        }
    }

    private static @Nullable LocalDateTime parseControllerTime(int year, int month, int day, int hour, int minute,
            int second) {
        try {
            return LocalDateTime.of(year, month, day, hour, minute, second);
        } catch (DateTimeException e) {
            LOGGER.debug("Invalid controller time reported: {}-{}-{} {}:{}:{}", Integer.valueOf(year),
                    Integer.valueOf(month), Integer.valueOf(day), Integer.valueOf(hour), Integer.valueOf(minute),
                    Integer.valueOf(second));
            return null;
        }
    }

    private static RainbirdCommandResult failureResult(StickCommand command) {
        return new RainbirdCommandResult(false, command.commandEcho(), null);
    }

    private static void expectPrefix(StickCommand command, String data, String prefix) throws IOException {
        if (!data.startsWith(prefix)) {
            if (data.startsWith("00")) {
                throw new IOException("Rain Bird command was rejected for " + command.name());
            }
            throw new IOException("Unexpected response " + data + " for command " + command.name());
        }
    }

    /**
     * Strongly typed view of the current controller, program and zone data.
     */
    public static final class PollingResult {

        private final ControllerStatus controllerStatus;
        private final ProgramStatus programStatus;
        private final ZoneStatus zoneStatus;

        public PollingResult(ControllerStatus controllerStatus, ProgramStatus programStatus, ZoneStatus zoneStatus) {
            this.controllerStatus = Objects.requireNonNull(controllerStatus);
            this.programStatus = Objects.requireNonNull(programStatus);
            this.zoneStatus = Objects.requireNonNull(zoneStatus);
        }

        public ControllerStatus getControllerStatus() {
            return controllerStatus;
        }

        public ProgramStatus getProgramStatus() {
            return programStatus;
        }

        public ZoneStatus getZoneStatus() {
            return zoneStatus;
        }
    }

    public static final class ControllerStatus {

        private final NetworkStatus networkStatus;
        private final WifiStatus wifiStatus;
        private final CombinedState combinedState;
        private final Instant refreshedAt;

        public ControllerStatus(NetworkStatus networkStatus, WifiStatus wifiStatus, CombinedState combinedState,
                Instant refreshedAt) {
            this.networkStatus = Objects.requireNonNull(networkStatus);
            this.wifiStatus = Objects.requireNonNull(wifiStatus);
            this.combinedState = Objects.requireNonNull(combinedState);
            this.refreshedAt = Objects.requireNonNull(refreshedAt);
        }

        public NetworkStatus getNetworkStatus() {
            return networkStatus;
        }

        public WifiStatus getWifiStatus() {
            return wifiStatus;
        }

        public CombinedState getCombinedState() {
            return combinedState;
        }

        public Instant getRefreshedAt() {
            return refreshedAt;
        }
    }

    public static final class ProgramStatus {

        private final int programCount;
        private final List<String> summaries;

        public ProgramStatus(int programCount, List<String> summaries) {
            this.programCount = programCount;
            this.summaries = Collections.unmodifiableList(new ArrayList<>(summaries));
        }

        public int getProgramCount() {
            return programCount;
        }

        public List<String> getSummaries() {
            return summaries;
        }
    }

    public static final class ZoneStatus {

        private final Set<Integer> availableZones;
        private final int slotCount;
        private final int activeZone;
        private final int remainingRuntime;

        public ZoneStatus(Set<Integer> availableZones, int slotCount, int activeZone, int remainingRuntime) {
            this.availableZones = Collections.unmodifiableSet(new HashSet<>(availableZones));
            this.slotCount = slotCount;
            this.activeZone = activeZone;
            this.remainingRuntime = remainingRuntime;
        }

        public Set<Integer> getAvailableZones() {
            return availableZones;
        }

        public int getSlotCount() {
            return slotCount;
        }

        public int getActiveZone() {
            return activeZone;
        }

        public int getRemainingRuntime() {
            return remainingRuntime;
        }
    }

    public static final class ModelAndVersion {

        private final int modelId;
        private final int protocolMajor;
        private final int protocolMinor;
        private final ModelInfo modelInfo;

        public ModelAndVersion(int modelId, int protocolMajor, int protocolMinor) {
            this.modelId = modelId;
            this.protocolMajor = protocolMajor;
            this.protocolMinor = protocolMinor;
            this.modelInfo = ModelInfoRegistry.lookup(modelId);
        }

        public int getModelId() {
            return modelId;
        }

        public int getProtocolMajor() {
            return protocolMajor;
        }

        public int getProtocolMinor() {
            return protocolMinor;
        }

        public String getModelCode() {
            return modelInfo.getCode();
        }

        public String getModelName() {
            return modelInfo.getName();
        }
    }

    public static final class ControllerFirmwareVersion {

        private final int major;
        private final int minor;
        private final int patch;

        public ControllerFirmwareVersion(int major, int minor, int patch) {
            this.major = major;
            this.minor = minor;
            this.patch = patch;
        }

        public int getMajor() {
            return major;
        }

        public int getMinor() {
            return minor;
        }

        public int getPatch() {
            return patch;
        }

        public String asVersionString() {
            return major + "." + minor + "." + patch;
        }
    }

    public static final class ZipCodeInfo {

        private final @Nullable String code;
        private final @Nullable String country;

        public ZipCodeInfo(@Nullable String code, @Nullable String country) {
            this.code = code;
            this.country = country;
        }

        public @Nullable String getCode() {
            return code;
        }

        public @Nullable String getCountry() {
            return country;
        }
    }

    public static final class WeatherStatus {

        private final @Nullable String stickId;
        private final @Nullable String controllerName;
        private final @Nullable String city;
        private final Map<Integer, String> customStationNames;

        public WeatherStatus(@Nullable String stickId, @Nullable String controllerName,
                Map<Integer, String> customStationNames) {
            this(stickId, controllerName, null, customStationNames);
        }

        public WeatherStatus(@Nullable String stickId, @Nullable String controllerName, @Nullable String city,
                Map<Integer, String> customStationNames) {
            this.stickId = stickId;
            this.controllerName = controllerName;
            this.city = city;
            this.customStationNames = Objects
                    .requireNonNull(Collections.unmodifiableMap(new LinkedHashMap<>(customStationNames)));
        }

        public @Nullable String getStickId() {
            return stickId;
        }

        public @Nullable String getControllerName() {
            return controllerName;
        }

        public @Nullable String getCity() {
            return city;
        }

        public Map<Integer, String> getCustomStationNames() {
            return customStationNames;
        }
    }

    public static final class NetworkStatus {

        private final boolean networkUp;
        private final boolean internetUp;

        public NetworkStatus(boolean networkUp, boolean internetUp) {
            this.networkUp = networkUp;
            this.internetUp = internetUp;
        }

        public boolean isNetworkUp() {
            return networkUp;
        }

        public boolean isInternetUp() {
            return internetUp;
        }
    }

    public static final class WifiStatus {

        private final @Nullable Integer rssi;
        private final @Nullable String ssid;
        private final @Nullable String macAddress;
        private final @Nullable String firmwareVersion;
        private final @Nullable String stickId;

        public WifiStatus(int rssi, @Nullable String ssid, @Nullable String macAddress,
                @Nullable String firmwareVersion) {
            this(Integer.valueOf(rssi), ssid, macAddress, firmwareVersion, null);
        }

        public WifiStatus(@Nullable Integer rssi, @Nullable String ssid, @Nullable String macAddress,
                @Nullable String firmwareVersion) {
            this(rssi, ssid, macAddress, firmwareVersion, null);
        }

        public WifiStatus(@Nullable Integer rssi, @Nullable String ssid, @Nullable String macAddress,
                @Nullable String firmwareVersion, @Nullable String stickId) {
            this.rssi = rssi;
            this.ssid = ssid;
            this.macAddress = macAddress;
            this.firmwareVersion = firmwareVersion;
            this.stickId = stickId;
        }

        public @Nullable Integer getRssi() {
            return rssi;
        }

        public @Nullable String getSsid() {
            return ssid;
        }

        public @Nullable String getMacAddress() {
            return macAddress;
        }

        public @Nullable String getFirmwareVersion() {
            return firmwareVersion;
        }

        public @Nullable String getStickId() {
            return stickId;
        }
    }

    public static final class CombinedState {

        private final @Nullable Integer delaySetting;
        private final int sensorState;
        private final int irrigationState;
        private final @Nullable Integer seasonalAdjust;
        private final int remainingRuntime;
        private final int activeStation;
        private final @Nullable LocalDateTime controllerTime;

        public CombinedState(int delaySetting, int sensorState, int irrigationState, int seasonalAdjust,
                int remainingRuntime,
                int activeStation, @Nullable LocalDateTime controllerTime) {
            this(Integer.valueOf(delaySetting), sensorState, irrigationState, Integer.valueOf(seasonalAdjust),
                    remainingRuntime, activeStation, controllerTime);
        }

        public CombinedState(@Nullable Integer delaySetting, int sensorState, int irrigationState,
                @Nullable Integer seasonalAdjust, int remainingRuntime, int activeStation,
                @Nullable LocalDateTime controllerTime) {
            this.delaySetting = delaySetting;
            this.sensorState = sensorState;
            this.irrigationState = irrigationState;
            this.seasonalAdjust = seasonalAdjust;
            this.remainingRuntime = remainingRuntime;
            this.activeStation = activeStation;
            this.controllerTime = controllerTime;
        }

        public @Nullable Integer getDelaySetting() {
            return delaySetting;
        }

        public int getSensorState() {
            return sensorState;
        }

        public int getIrrigationState() {
            return irrigationState;
        }

        public @Nullable Integer getSeasonalAdjust() {
            return seasonalAdjust;
        }

        public int getRemainingRuntime() {
            return remainingRuntime;
        }

        public int getActiveStation() {
            return activeStation;
        }

        public @Nullable LocalDateTime getControllerTime() {
            return controllerTime;
        }
    }

    public static final class HttpStatusException extends IOException {

        private static final long serialVersionUID = 1L;
        private final int statusCode;

        public HttpStatusException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        public int getStatusCode() {
            return statusCode;
        }
    }

    private static final class TlsSettings {

        final @Nullable SSLSocketFactory socketFactory;
        final @Nullable HostnameVerifier hostnameVerifier;

        TlsSettings(@Nullable SSLSocketFactory socketFactory, @Nullable HostnameVerifier hostnameVerifier) {
            this.socketFactory = socketFactory;
            this.hostnameVerifier = hostnameVerifier;
        }
    }

    private static final class AvailableStationsData {

        private final Set<Integer> activeZones;
        private final int slotCount;

        AvailableStationsData(Set<Integer> activeZones, int slotCount) {
            this.activeZones = activeZones;
            this.slotCount = slotCount;
        }

        Set<Integer> activeZones() {
            return activeZones;
        }

        int slotCount() {
            return slotCount;
        }
    }

    private enum StickCommand {
        MODEL_AND_VERSION("02", 1),
        AVAILABLE_STATIONS("03", 2),
        RETRIEVE_SCHEDULE("20", 3),
        MANUALLY_RUN_PROGRAM("38", 2),
        MANUALLY_RUN_STATION("39", 4),
        STOP_IRRIGATION("40", 1),
        COMBINED_CONTROLLER_STATE("4C", 1),
        CONTROLLER_FIRMWARE_VERSION("0B", 1);

        private final String commandCode;
        private final int length;

        StickCommand(String commandCode, int length) {
            this.commandCode = commandCode;
            this.length = length;
        }

        public String encode(Object... args) {
            StringBuilder builder = new StringBuilder(commandCode);
            if (this == RETRIEVE_SCHEDULE) {
                int value = args.length > 0 ? toInt(args[0]) : 0;
                builder.append(String.format("%04X", value & 0xFFFF));
                return builder.toString();
            }
            if (this == MANUALLY_RUN_STATION) {
                int zone = args.length > 0 ? toInt(args[0]) : 0;
                int minutes = args.length > 1 ? toInt(args[1]) : 0;
                builder.append(String.format("%04X%02X", zone & 0xFFFF, minutes & 0xFF));
                return builder.toString();
            }
            for (Object arg : args) {
                builder.append(String.format("%02X", toInt(arg) & 0xFF));
            }
            return builder.toString();
        }

        public int commandEcho() {
            return Integer.parseInt(commandCode, 16);
        }
    }

    @FunctionalInterface
    private interface SipDecoder<T> {
        T decode(StickCommand command, String data) throws IOException, InterruptedException;
    }

    private static int toInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            return Integer.parseInt((String) value);
        }
        throw new IllegalArgumentException("Unsupported argument type: " + value);
    }

    private static String toHexDump(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int offset = 0;
        for (int i = 0; i < data.length; i += 16) {
            sb.append(String.format("%04X: ", offset));
            int j;
            for (j = 0; j < 16 && i + j < data.length; j++) {
                sb.append(String.format("%02X ", data[i + j] & 0xFF));
            }
            for (; j < 16; j++) {
                sb.append("   ");
            }
            sb.append("  ");
            for (j = 0; j < 16 && i + j < data.length; j++) {
                int b = data[i + j] & 0xFF;
                char ch = (b >= 32 && b <= 126) ? (char) b : '.';
                sb.append(ch);
            }
            sb.append('\n');
            offset += 16;
        }
        return sb.toString();
    }

}
