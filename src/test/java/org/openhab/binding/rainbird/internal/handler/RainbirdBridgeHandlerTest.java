package org.openhab.binding.rainbird.internal.handler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import javax.net.ssl.SSLHandshakeException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.openhab.binding.rainbird.internal.RainbirdBindingConstants;
import org.openhab.binding.rainbird.internal.config.RainbirdConfiguration;
import org.openhab.binding.rainbird.internal.net.RainbirdClient;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.CombinedState;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ControllerFirmwareVersion;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ControllerStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ModelAndVersion;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.NetworkStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.PollingResult;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ProgramStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.WifiStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ZipCodeInfo;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ZoneStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdCommandResult;
import org.openhab.binding.rainbird.internal.util.RainbirdFingerprintCrypto;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.config.core.validation.ConfigValidationException;
import org.openhab.core.i18n.TranslationProvider;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.BridgeBuilder;
import org.openhab.core.thing.binding.builder.ThingStatusInfoBuilder;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.osgi.framework.Bundle;

/**
 * Verifies that the bridge handler maps decoded controller state onto channels,
 * handles failures safely, and coordinates commands cleanly.
 */
@NonNullByDefault
class RainbirdBridgeHandlerTest {

    @Test
    void handlePollingResultEmitsChannelValuesWithUnitsAndInstant() {
        Bridge bridge = buildBridge(Map.of());
        RecordingBridgeHandler handler = new RecordingBridgeHandler(bridge);
        try {
            WifiStatus wifiStatus = new WifiStatus(-59, "GardenWiFi", "AA:BB:CC:DD:EE:FF", "3.15");
            NetworkStatus networkStatus = new NetworkStatus(true, true);
            CombinedState combined = new CombinedState(2, 0, 0, 110, 0, 3,
                    LocalDateTime.of(2024, 1, 1, 6, 15));
            Instant refreshedAt = Instant.parse("2024-01-02T12:00:00Z");
            ControllerStatus controller = new ControllerStatus(networkStatus, wifiStatus, combined, refreshedAt);
            ProgramStatus programs = new ProgramStatus(3,
                    List.of("Program A: Starts 04:00; Zones 1=25m"));
            ZoneStatus zones = new ZoneStatus(Set.of(1, 2, 3, 4, 5, 6), 6, 3, 0);
            PollingResult state = new PollingResult(controller, programs, zones);

            handler.handlePollingResult(state);

            Map<String, State> recorded = handler.getRecordedStates();
            assertEquals(OnOffType.ON, recorded.get(RainbirdBindingConstants.CHANNEL_NETWORK_UP));
            assertEquals(OnOffType.ON, recorded.get(RainbirdBindingConstants.CHANNEL_INTERNET_UP));
            assertEquals(new QuantityType<>(82, Units.PERCENT),
                    recorded.get(RainbirdBindingConstants.CHANNEL_WIFI_SIGNAL));
            assertEquals(new StringType("GardenWiFi"), recorded.get(RainbirdBindingConstants.CHANNEL_WIFI_SSID));
            assertEquals(new StringType("AA:BB:CC:DD:EE:FF"),
                    recorded.get(RainbirdBindingConstants.CHANNEL_WIFI_MAC));
            assertEquals(new DecimalType(6), recorded.get(RainbirdBindingConstants.CHANNEL_ZONE_COUNT));
            assertEquals(new DecimalType(3), recorded.get(RainbirdBindingConstants.CHANNEL_PROGRAM_COUNT));
            assertEquals(new StringType("Program A: Starts 04:00; Zones 1=25m"),
                    recorded.get(RainbirdBindingConstants.CHANNEL_SCHEDULE_SUMMARY));
            Instant expectedControllerInstant = LocalDateTime.of(2024, 1, 1, 6, 15)
                    .atZone(ZoneId.systemDefault()).toInstant();
            assertEquals(new DateTimeType(expectedControllerInstant),
                    recorded.get(RainbirdBindingConstants.CHANNEL_CONTROLLER_TIME));
            assertEquals(new QuantityType<>(2, Units.DAY),
                    recorded.get(RainbirdBindingConstants.CHANNEL_RAIN_DELAY));
            assertEquals(new QuantityType<>(110, Units.PERCENT),
                    recorded.get(RainbirdBindingConstants.CHANNEL_SEASONAL_ADJUST));
            assertEquals(new DecimalType(3), recorded.get(RainbirdBindingConstants.CHANNEL_ACTIVE_STATION));
            assertEquals(new DateTimeType(refreshedAt), recorded.get(RainbirdBindingConstants.CHANNEL_LAST_POLL));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void handlePollingResultUsesUndefForInvalidTimeAndMissingRssi() {
        Bridge bridge = buildBridge(Map.of());
        RecordingBridgeHandler handler = new RecordingBridgeHandler(bridge);
        try {
            WifiStatus wifiStatus = new WifiStatus((Integer) null, null, null, null);
            NetworkStatus networkStatus = new NetworkStatus(true, false);
            CombinedState combined = new CombinedState(null, 0, 0, null, 0, 0, null);
            ControllerStatus controller = new ControllerStatus(networkStatus, wifiStatus, combined, Instant.now());
            PollingResult state = new PollingResult(controller, new ProgramStatus(0, List.of()),
                    new ZoneStatus(Set.of(1), 1, 0, 0));

            handler.handlePollingResult(state);

            assertEquals(UnDefType.UNDEF, handler.getRecordedStates().get(RainbirdBindingConstants.CHANNEL_WIFI_SIGNAL));
            assertEquals(UnDefType.UNDEF,
                    handler.getRecordedStates().get(RainbirdBindingConstants.CHANNEL_CONTROLLER_TIME));
            assertEquals(UnDefType.UNDEF, handler.getRecordedStates().get(RainbirdBindingConstants.CHANNEL_RAIN_DELAY));
            assertEquals(UnDefType.UNDEF,
                    handler.getRecordedStates().get(RainbirdBindingConstants.CHANNEL_SEASONAL_ADJUST));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void missingOrEmptyConfigurationReportsConfigurationErrorWithoutException() {
        for (Map<String, Object> cfg : List.of(
                Map.<String, Object>of("password", "secret"),
                Map.<String, Object>of("host", "192.0.2.1"),
                Map.<String, Object>of("host", "192.0.2.1", "password", ""))) {
            RecordingBridgeHandler handler = new RecordingBridgeHandler(buildBridge(cfg));
            try {
                handler.initialize();
                ThingStatusInfo lastStatus = handler.getLastStatus();
                assertNotNull(lastStatus);
                assertEquals(ThingStatus.OFFLINE, lastStatus.getStatus());
                assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, lastStatus.getStatusDetail());
            } finally {
                handler.dispose();
            }
        }
    }

    @Test
    void nonContiguousZonesCreateExactChannels() {
        RecordingBridgeHandler handler = new RecordingBridgeHandler(buildBridge(Map.of()));
        try {
            PollingResult state = sampleState(Set.of(1, 3), 3, 3, 120);
            handler.handlePollingResult(state);

            List<String> channelIds = handler.getThing().getChannels().stream()
                    .map(c -> c.getUID().getId()).toList();
            assertEquals(List.of("zoneActive1", "zoneDuration1", "zoneRemaining1",
                    "zoneActive3", "zoneDuration3", "zoneRemaining3"), channelIds);
            assertEquals(new DecimalType(2), handler.getRecordedStates().get(RainbirdBindingConstants.CHANNEL_ZONE_COUNT));
            assertEquals(OnOffType.OFF, handler.getRecordedStates().get("zoneActive1"));
            assertEquals(OnOffType.ON, handler.getRecordedStates().get("zoneActive3"));
            assertEquals(new DecimalType(120), handler.getRecordedStates().get("zoneRemaining3"));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void failedStopSetsUndefAndFailedStartDoesNotPublishOptimisticRemainingTime() throws Exception {
        CountDownLatch stopLatch = new CountDownLatch(1);
        CountDownLatch startLatch = new CountDownLatch(1);

        RecordingBridgeHandler handler = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        return sampleState(Set.of(1, 3), 3, 1, 300);
                    }

                    @Override
                    public RainbirdCommandResult runStation(int zone, int durationMinutes) {
                        startLatch.countDown();
                        return new RainbirdCommandResult(false, 0x39, null, "Start error", true);
                    }

                    @Override
                    public RainbirdCommandResult stopAllZones() {
                        stopLatch.countDown();
                        return new RainbirdCommandResult(false, 0x40, null, "Stop error", true);
                    }
                });
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));

            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneActive1"), OnOffType.OFF);
            assertTrue(stopLatch.await(5, TimeUnit.SECONDS));
            waitUntil(() -> UnDefType.UNDEF.equals(handler.getRecordedStates().get("zoneActive1"))
                    && UnDefType.UNDEF.equals(handler.getRecordedStates().get("zoneRemaining1"))
                    && UnDefType.UNDEF.equals(handler.getRecordedStates().get("zoneActive3"))
                    && UnDefType.UNDEF.equals(handler.getRecordedStates().get("zoneRemaining3")));
            assertEquals(UnDefType.UNDEF, handler.getRecordedStates().get("zoneActive1"));
            assertEquals(UnDefType.UNDEF, handler.getRecordedStates().get("zoneRemaining1"));
            assertEquals(UnDefType.UNDEF, handler.getRecordedStates().get("zoneActive3"));
            assertEquals(UnDefType.UNDEF, handler.getRecordedStates().get("zoneRemaining3"));

            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneActive3"), OnOffType.ON);
            assertTrue(startLatch.await(5, TimeUnit.SECONDS));
            waitUntil(() -> UnDefType.UNDEF.equals(handler.getRecordedStates().get("zoneActive3"))
                    && UnDefType.UNDEF.equals(handler.getRecordedStates().get("zoneRemaining3")));
            assertEquals(UnDefType.UNDEF, handler.getRecordedStates().get("zoneRemaining3"));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void pollingFailureOnPort80OnlySwitchesTo443AfterVerifiedHttpsProbe() throws Exception {
        // Case 1: 443 probe fails -> configuration MUST NOT change
        AtomicInteger port80Calls = new AtomicInteger();
        RecordingBridgeHandler noFallback = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "192.0.2.10", "port", 80, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) throws IOException {
                        port80Calls.incrementAndGet();
                        throw new IOException("Connection refused");
                    }

                    @Override
                    public boolean checkReachable() throws IOException {
                        throw new IOException("HTTPS 443 unreachable");
                    }
                });
        try {
            noFallback.initialize();
            waitUntil(() -> port80Calls.get() >= 1 && noFallback.getLastStatus() != null
                    && noFallback.getLastStatus().getStatus() == ThingStatus.OFFLINE);
            assertNull(noFallback.getUpdatedConfiguration(), "Config must not be overwritten when 443 probe fails");
        } finally {
            noFallback.dispose();
        }

        // Case 2: 443 probe succeeds -> configuration switches to 443
        RecordingBridgeHandler withFallback = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "192.0.2.10", "port", 80, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) throws IOException {
                        throw new IOException("HTTP 80 refused");
                    }

                    @Override
                    public boolean checkReachable() {
                        return "https".equalsIgnoreCase(getEndpoint().getScheme()) && getEndpoint().getPort() == 443;
                    }
                });
        try {
            withFallback.initialize();
            waitUntil(() -> withFallback.getUpdatedConfiguration() != null);
            Configuration updated = withFallback.getUpdatedConfiguration();
            assertNotNull(updated);
            assertEquals(443, ((Number) updated.get(RainbirdBindingConstants.CONFIG_PORT)).intValue());
        } finally {
            withFallback.dispose();
        }
    }

    @Test
    void runtimeExceptionInPollDoesNotTerminateSchedulerAndExistingCloudPropsSkipCloudCalls() throws Exception {
        AtomicInteger pollAttempts = new AtomicInteger();
        AtomicInteger cloudCalls = new AtomicInteger();
        Bridge bridge = BridgeBuilder.create(RainbirdBindingConstants.BRIDGE_TYPE_UID, new ThingUID("rainbird:bridge:1"))
                .withConfiguration(new Configuration(
                        Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 5)))
                .withProperties(Map.of(RainbirdBindingConstants.PROPERTY_CITY, "Biedermannsdorf"))
                .build();
        RecordingBridgeHandler handler = new RecordingBridgeHandler(bridge,
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        if (pollAttempts.incrementAndGet() == 1) {
                            throw new IllegalStateException("Simulated runtime parser glitch");
                        }
                        return sampleState(Set.of(1), 1, 0, 0);
                    }
                },
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public WeatherStatus getWeatherAndStatus(String stickId, String country, String zipCode) {
                        cloudCalls.incrementAndGet();
                        return new WeatherStatus(stickId, "Cloud", "Biedermannsdorf", Map.of());
                    }
                });
        try {
            handler.initialize();
            waitUntil(() -> pollAttempts.get() >= 1 && handler.getLastStatus() != null
                    && handler.getLastStatus().getStatus() == ThingStatus.OFFLINE);
            assertEquals(0, cloudCalls.get());
        } finally {
            handler.dispose();
        }
    }

    @Test
    void allowSelfSignedCertificatesDefaultsToTrueForLocalBridgeAndFalseForCloud() {
        List<RainbirdConfiguration> localConfigs = new ArrayList<>();
        RecordingBridgeHandler handler = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "127.0.0.1", "port", 443, "password", "secret", "refresh", 3600)),
                cfg -> {
                    localConfigs.add(cfg);
                    return new StubRainbirdClient(cfg);
                },
                StubRainbirdClient::new);
        try {
            handler.initialize();
            assertEquals(1, localConfigs.size());
            assertTrue(localConfigs.get(0).allowSelfSignedCertificates,
                    "allowSelfSignedCertificates should default to true for local Rain Bird sticks");
            assertFalse(localConfigs.get(0).cloudMode,
                    "Local stick client must never use cloudMode TLS rules");
            assertEquals(15000, localConfigs.get(0).timeoutMillis,
                    "Local bridge default timeout should be 15000 ms for LNK2/LNK3 sticks");
            RainbirdConfiguration cloudCfg = handler.getLastCloudConfig();
            assertNotNull(cloudCfg);
            assertFalse(cloudCfg.allowSelfSignedCertificates,
                    "Cloud client must always enforce strict TLS certificate verification");
            assertTrue(cloudCfg.cloudMode);
            assertEquals(RainbirdClient.RAINBIRD_CLOUD_CERT_SHA256, cloudCfg.sslCertificateFingerprint);
        } finally {
            handler.dispose();
        }
    }

    @Test
    void oneTimeCloudLookupPopulatesCityAndCustomNameAndRunsOnlyOnce() throws Exception {
        // Case A: Cloud returns Weather.city and empty Controller -> city stored, Unknown customStationName cleared
        AtomicInteger cloudCallsA = new AtomicInteger();
        Bridge bridgeA = BridgeBuilder.create(RainbirdBindingConstants.BRIDGE_TYPE_UID, new ThingUID("rainbird:bridge:a"))
                .withConfiguration(new Configuration(
                        Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)))
                .withProperties(Map.of(RainbirdBindingConstants.PROPERTY_CUSTOM_STATION_NAME, "Unknown",
                        RainbirdBindingConstants.PROPERTY_CITY, "Unknown"))
                .build();
        RecordingBridgeHandler handlerA = new RecordingBridgeHandler(bridgeA, StubRainbirdClient::new,
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public WeatherStatus getWeatherAndStatus(String stickId, String country, String zipCode) {
                        cloudCallsA.incrementAndGet();
                        return new WeatherStatus("34AB9571C568", null, "Biedermannsdorf", Map.of());
                    }
                });
        try {
            handlerA.initialize();
            assertTrue(handlerA.waitForOnline(5));
            waitUntil(() -> cloudCallsA.get() == 1
                    && "Biedermannsdorf".equals(handlerA.getRecordedProperties().get(RainbirdBindingConstants.PROPERTY_CITY)));
            assertEquals(1, cloudCallsA.get());
            assertFalse(handlerA.getRecordedProperties().containsKey(RainbirdBindingConstants.PROPERTY_CUSTOM_STATION_NAME),
                    "Placeholder 'Unknown' must be cleared when Cloud returns no custom controller name");

            // Case B: Re-initializing the same Thing with populated controller.city must not call Cloud again
            handlerA.dispose();
            RecordingBridgeHandler handlerB = new RecordingBridgeHandler(handlerA.getThing(), StubRainbirdClient::new,
                    cfg -> new StubRainbirdClient(cfg) {
                        @Override
                        public WeatherStatus getWeatherAndStatus(String stickId, String country, String zipCode) {
                            cloudCallsA.incrementAndGet();
                            return new WeatherStatus("34AB9571C568", null, "Biedermannsdorf", Map.of());
                        }
                    });
            try {
                handlerB.initialize();
                assertTrue(handlerB.waitForOnline(5));
                Thread.sleep(60);
                assertEquals(1, cloudCallsA.get(), "Already-initialized Thing with city must not re-query Cloud");
            } finally {
                handlerB.dispose();
            }
        } finally {
            handlerA.dispose();
        }

        // Case C: Cloud returns both custom controller name and city -> both stored in Thing Properties
        AtomicInteger cloudCallsC = new AtomicInteger();
        RecordingBridgeHandler handlerC = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)),
                StubRainbirdClient::new,
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public WeatherStatus getWeatherAndStatus(String stickId, String country, String zipCode) {
                        cloudCallsC.incrementAndGet();
                        return new WeatherStatus("34AB9571C568", "Garten", "Biedermannsdorf", Map.of());
                    }
                });
        try {
            handlerC.initialize();
            assertTrue(handlerC.waitForOnline(5));
            waitUntil(() -> "Garten".equals(
                    handlerC.getRecordedProperties().get(RainbirdBindingConstants.PROPERTY_CUSTOM_STATION_NAME)));
            assertEquals("Biedermannsdorf", handlerC.getRecordedProperties().get(RainbirdBindingConstants.PROPERTY_CITY));
            assertEquals(1, cloudCallsC.get());
        } finally {
            handlerC.dispose();
        }
    }

    @Test
    void autoPinsObservedTlsFingerprintEncryptedOnFirstSuccessfulPoll() throws Exception {
        String sampleFp = "55:82:E1:B0:66:B5:1A:26:20:B5:AC:11:39:8C:A4:A3:F2:09:82:A2:74:BA:08:D9:18:ED:11:86:A9:5A:93:54";
        AtomicInteger activateCalls = new AtomicInteger();

        RecordingBridgeHandler handler = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "127.0.0.1", "port", 443, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public @Nullable String getObservedPeerFingerprint() {
                        return sampleFp;
                    }

                    @Override
                    public boolean activateObservedPin() {
                        activateCalls.incrementAndGet();
                        return true;
                    }
                });
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));
            waitUntil(() -> handler.getUpdatedConfiguration() != null);

            assertEquals(1, activateCalls.get());
            Configuration updated = handler.getUpdatedConfiguration();
            assertNotNull(updated);
            Object storedObj = updated.get(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT);
            assertNotNull(storedObj);
            String stored = String.valueOf(storedObj);
            assertTrue(RainbirdFingerprintCrypto.isEncrypted(stored),
                    "Stored fingerprint must be encrypted: " + stored);
            assertEquals("5582E1B066B51A2620B5AC11398CA4A3F20982A274BA08D918ED1186A95A9354",
                    RainbirdFingerprintCrypto.decryptIfEncrypted(stored, "secret"));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void handleConfigurationUpdateUpdatesPollingIntervalEncryptsManualFingerprintAndReencryptsOnPasswordChange() {
        List<RainbirdConfiguration> verifyConfigs = new ArrayList<>();
        RecordingBridgeHandler handler = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "127.0.0.1", "port", 443, "password", "secret", "refresh", 30)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public boolean verifyIdentity() {
                        verifyConfigs.add(cfg);
                        return true;
                    }
                });
        ThingHandlerCallback callbackProxy = (ThingHandlerCallback) Proxy.newProxyInstance(
                ThingHandlerCallback.class.getClassLoader(),
                new Class<?>[] { ThingHandlerCallback.class },
                (proxy, method, args) -> null);
        handler.setCallback(callbackProxy);
        try {
            handler.initialize();
            assertEquals(30, handler.getPollingIntervalSeconds());

            // 1. Manual hex fingerprint entered on unpaired bridge is automatically stored encrypted
            String manualFp = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99";
            String expectedHex = "AABBCCDDEEFF00112233445566778899AABBCCDDEEFF00112233445566778899";
            handler.handleConfigurationUpdate(Map.of(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT, manualFp));
            Configuration afterManual = handler.getUpdatedConfiguration();
            assertNotNull(afterManual);
            String encAfterManual = String.valueOf(afterManual.get(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT));
            assertTrue(RainbirdFingerprintCrypto.isEncrypted(encAfterManual));
            assertEquals(expectedHex, RainbirdFingerprintCrypto.decryptIfEncrypted(encAfterManual, "secret"));
            assertTrue(verifyConfigs.isEmpty(), "Initial pairing without prior fingerprint does not call verifyIdentity");

            // 2. UI change of polling interval on paired bridge verifies SHA-256 fingerprint live against stick
            handler.handleConfigurationUpdate(Map.of("refresh", BigDecimal.valueOf(60)));
            assertEquals(60, handler.getPollingIntervalSeconds());
            assertEquals(1, verifyConfigs.size());
            assertEquals(expectedHex, verifyConfigs.get(0).sslCertificateFingerprint);
            assertFalse(verifyConfigs.get(0).allowSelfSignedCertificates,
                    "Identity verification must enforce strict SHA-256 pinning");

            // 3. Password change on paired bridge verifies against stick and re-encrypts the stored fingerprint
            handler.handleConfigurationUpdate(Map.of("password", "newSecret",
                    RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT, encAfterManual));
            assertEquals(2, verifyConfigs.size());
            assertEquals("newSecret", verifyConfigs.get(1).password);
            assertEquals(expectedHex, verifyConfigs.get(1).sslCertificateFingerprint);
            Configuration afterPwd = handler.getUpdatedConfiguration();
            assertNotNull(afterPwd);
            String encAfterPwd = String.valueOf(afterPwd.get(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT));
            assertTrue(RainbirdFingerprintCrypto.isEncrypted(encAfterPwd));
            assertEquals(expectedHex, RainbirdFingerprintCrypto.decryptIfEncrypted(encAfterPwd, "newSecret"));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void configUpdateAfterPinningKeepsLocalClientInLocalTlsModeWhileCloudClientUsesCloudTlsMode() {
        String expectedHex = "5582E1B066B51A2620B5AC11398CA4A3F20982A274BA08D918ED1186A95A9354";
        String encryptedFp = RainbirdFingerprintCrypto.encrypt(expectedHex, "secret");
        List<RainbirdConfiguration> localConfigs = new ArrayList<>();
        List<RainbirdConfiguration> verifyConfigs = new ArrayList<>();

        RecordingBridgeHandler pinnedHandler = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "192.168.1.202", "port", 443, "password", "secret", "refresh", 30,
                        "allowSelfSignedCertificates", true,
                        RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT, encryptedFp)),
                cfg -> {
                    localConfigs.add(cfg);
                    return new StubRainbirdClient(cfg) {
                        @Override
                        public boolean verifyIdentity() {
                            verifyConfigs.add(cfg);
                            return true;
                        }
                    };
                },
                StubRainbirdClient::new);
        ThingHandlerCallback callbackProxy = (ThingHandlerCallback) Proxy.newProxyInstance(
                ThingHandlerCallback.class.getClassLoader(),
                new Class<?>[] { ThingHandlerCallback.class },
                (proxy, method, args) -> null);
        pinnedHandler.setCallback(callbackProxy);
        try {
            pinnedHandler.initialize();
            assertEquals(1, localConfigs.size());
            assertFalse(localConfigs.get(0).cloudMode);
            assertNotNull(pinnedHandler.getLastCloudConfig());

            pinnedHandler.handleConfigurationUpdate(Map.of("refresh", BigDecimal.valueOf(60)));

            assertEquals(1, verifyConfigs.size());
            assertFalse(verifyConfigs.get(0).cloudMode);
            assertEquals(expectedHex, verifyConfigs.get(0).sslCertificateFingerprint);

            RainbirdConfiguration latestLocalCfg = localConfigs.get(localConfigs.size() - 1);
            assertFalse(latestLocalCfg.cloudMode, "Local stick client must always stay in local TLS mode");
            assertEquals(expectedHex, latestLocalCfg.sslCertificateFingerprint);

            RainbirdConfiguration cloudCfg = pinnedHandler.getLastCloudConfig();
            assertNotNull(cloudCfg);
            assertTrue(cloudCfg.cloudMode);
            assertEquals(RainbirdClient.RAINBIRD_CLOUD_CERT_SHA256, cloudCfg.sslCertificateFingerprint);
        } finally {
            pinnedHandler.dispose();
        }
    }

    @Test
    void handleConfigurationUpdateRejectsChangesOnFingerprintMismatchWrongPasswordTamperOrHttpDowngrade() {
        String expectedHex = "5582E1B066B51A2620B5AC11398CA4A3F20982A274BA08D918ED1186A95A9354";
        String encryptedFp = RainbirdFingerprintCrypto.encrypt(expectedHex, "secret");
        AtomicInteger verifyCalls = new AtomicInteger();

        // Subcases without OSGi Bundle/TranslationProvider: settings must remain untouched
        RuntimeException[] failureToThrow = new RuntimeException[1];
        IOException[] ioToThrow = new IOException[1];
        RecordingBridgeHandler handler = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "127.0.0.1", "port", 443, "password", "secret", "refresh", 30,
                        RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT, encryptedFp)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public boolean verifyIdentity() throws IOException {
                        verifyCalls.incrementAndGet();
                        if (ioToThrow[0] != null) {
                            throw ioToThrow[0];
                        }
                        if (failureToThrow[0] != null) {
                            throw failureToThrow[0];
                        }
                        return true;
                    }
                });
        ThingHandlerCallback callbackProxy = (ThingHandlerCallback) Proxy.newProxyInstance(
                ThingHandlerCallback.class.getClassLoader(),
                new Class<?>[] { ThingHandlerCallback.class },
                (proxy, method, args) -> null);
        handler.setCallback(callbackProxy);
        try {
            handler.initialize();
            assertEquals(30, handler.getPollingIntervalSeconds());

            // 1. Fingerprint mismatch on stick -> refresh change rejected
            ioToThrow[0] = new SSLHandshakeException("Server certificate SHA-256 fingerprint mismatch");
            handler.handleConfigurationUpdate(Map.of("refresh", BigDecimal.valueOf(60)));
            assertEquals(1, verifyCalls.get());
            assertEquals(30, handler.getPollingIntervalSeconds());
            assertEquals(30, ((Number) Objects.requireNonNull(handler.getThing().getConfiguration().get("refresh")))
                    .intValue());

            // 2. Wrong password on stick -> password change rejected
            ioToThrow[0] = new IOException("Rain Bird payload checksum mismatch (corrupted response or wrong password)");
            handler.handleConfigurationUpdate(Map.of("password", "wrongPass"));
            assertEquals(2, verifyCalls.get());
            assertEquals("secret", handler.getThing().getConfiguration().get("password"));
            assertEquals(encryptedFp, handler.getThing().getConfiguration()
                    .get(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT));

            // 3. Clearing or modifying stored fingerprint is rejected without contacting stick
            ioToThrow[0] = null;
            handler.handleConfigurationUpdate(Map.of(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT, ""));
            handler.handleConfigurationUpdate(Map.of(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT,
                    "00".repeat(32)));
            assertEquals(2, verifyCalls.get());
            assertEquals(encryptedFp, handler.getThing().getConfiguration()
                    .get(RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT));

            // 4. Downgrading a paired HTTPS thing to HTTP port 80 is rejected without contacting stick
            handler.handleConfigurationUpdate(Map.of("port", BigDecimal.valueOf(80)));
            assertEquals(2, verifyCalls.get());
            assertEquals(443,
                    ((Number) Objects.requireNonNull(handler.getThing().getConfiguration().get("port"))).intValue());
        } finally {
            handler.dispose();
        }

        // Subcase with OSGi Bundle + TranslationProvider: rejection throws ConfigValidationException
        Bundle bundleProxy = (Bundle) Proxy.newProxyInstance(Bundle.class.getClassLoader(),
                new Class<?>[] { Bundle.class }, (proxy, method, args) -> null);
        TranslationProvider tpProxy = (TranslationProvider) Proxy.newProxyInstance(
                TranslationProvider.class.getClassLoader(),
                new Class<?>[] { TranslationProvider.class },
                (proxy, method, args) -> args != null && args.length >= 3 ? args[2] : null);
        RecordingBridgeHandler strictHandler = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "127.0.0.1", "port", 443, "password", "secret", "refresh", 30,
                        RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT, encryptedFp)),
                tpProxy, bundleProxy,
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public boolean verifyIdentity() throws IOException {
                        throw new SSLHandshakeException("Server certificate SHA-256 fingerprint mismatch");
                    }
                });
        strictHandler.setCallback(callbackProxy);
        try {
            strictHandler.initialize();
            assertThrows(ConfigValidationException.class,
                    () -> strictHandler.handleConfigurationUpdate(Map.of("refresh", BigDecimal.valueOf(60))));
            assertEquals(30, strictHandler.getPollingIntervalSeconds());
        } finally {
            strictHandler.dispose();
        }
    }

    @Test
    void zoneDurationsAreNotStoredInPropertiesAndStopPriorityCommandQueueWorks() throws Exception {
        Bridge bridge = BridgeBuilder.create(RainbirdBindingConstants.BRIDGE_TYPE_UID, new ThingUID("rainbird:bridge:1"))
                .withConfiguration(new Configuration(
                        Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)))
                .withProperties(Map.of("zone.durations", "3=12",
                        RainbirdBindingConstants.PROPERTY_CITY, "Biedermannsdorf"))
                .build();

        List<String> executedOrder = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch stopDone = new CountDownLatch(1);

        RecordingBridgeHandler handler = new RecordingBridgeHandler(bridge, cfg -> new StubRainbirdClient(cfg) {
            @Override
            public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                return sampleState(Set.of(1, 3), 3, 0, 0);
            }

            @Override
            public RainbirdCommandResult runStation(int zone, int durationMinutes) {
                executedOrder.add("START:" + zone + ":" + durationMinutes);
                if (zone == 1) {
                    firstStarted.countDown();
                    try {
                        releaseFirst.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return new RainbirdCommandResult(true, 0x39, null, null, false);
            }

            @Override
            public RainbirdCommandResult stopAllZones() {
                executedOrder.add("STOP");
                stopDone.countDown();
                return new RainbirdCommandResult(true, 0x40, null, null, false);
            }
        });
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));
            waitUntil(() -> !handler.getRecordedProperties().containsKey("zone.durations"));

            // Update zone 1 duration to 8 minutes (480s) -> held in memory, NOT written to Thing Properties
            handler.handleCommand(new ChannelUID(bridge.getUID(), "zoneDuration1"), new DecimalType(480));
            assertEquals(new DecimalType(480), handler.getRecordedStates().get("zoneDuration1"));
            assertFalse(handler.getRecordedProperties().containsKey("zone.durations"));

            // Enqueue START 1 (blocks on latch), then START 3 (queued), then STOP (must drop queued START 3)
            handler.handleCommand(new ChannelUID(bridge.getUID(), RainbirdBindingConstants.CHANNEL_MANUAL_ZONE_SELECTOR),
                    new StringType("ZONE1_ON"));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            handler.handleCommand(new ChannelUID(bridge.getUID(), RainbirdBindingConstants.CHANNEL_MANUAL_ZONE_SELECTOR),
                    new StringType("ZONE3_ON"));
            handler.handleCommand(new ChannelUID(bridge.getUID(), "zoneActive3"), OnOffType.OFF);

            releaseFirst.countDown();
            assertTrue(stopDone.await(5, TimeUnit.SECONDS));
            assertEquals(List.of("START:1:8", "STOP"), executedOrder);
        } finally {
            releaseFirst.countDown();
            handler.dispose();
        }
    }

    @Test
    void localCountdownTicksEverySecondAndTriggersVerificationPollAtZero() throws Exception {
        AtomicInteger activeZoneRef = new AtomicInteger(1);
        AtomicInteger remainingRef = new AtomicInteger(3);
        AtomicInteger followUpPolls = new AtomicInteger();

        RecordingBridgeHandler handler = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        if (!refreshStationsAndSettings) {
                            followUpPolls.incrementAndGet();
                        }
                        return sampleState(Set.of(1, 2), 2, activeZoneRef.get(), remainingRef.get());
                    }
                },
                null, 20L, 40L, new AtomicLong(1_000_000_000_000L), 20L);
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));
            assertEquals(new DecimalType(3), handler.getRecordedStates().get("zoneRemaining1"));
            assertEquals(new DecimalType(1), handler.getRecordedStates().get(RainbirdBindingConstants.CHANNEL_ACTIVE_STATION));

            handler.advanceClockSeconds(1);
            waitUntil(() -> new DecimalType(2).equals(handler.getRecordedStates().get("zoneRemaining1")));

            handler.advanceClockSeconds(1);
            waitUntil(() -> new DecimalType(1).equals(handler.getRecordedStates().get("zoneRemaining1")));

            activeZoneRef.set(0);
            remainingRef.set(0);
            handler.advanceClockSeconds(1);
            waitUntil(() -> new DecimalType(0).equals(handler.getRecordedStates().get("zoneRemaining1")));
            waitUntil(() -> followUpPolls.get() >= 1
                    && OnOffType.OFF.equals(handler.getRecordedStates().get("zoneActive1"))
                    && new DecimalType(0).equals(handler.getRecordedStates().get(RainbirdBindingConstants.CHANNEL_ACTIVE_STATION)));

            assertEquals(List.of(new DecimalType(3), new DecimalType(2), new DecimalType(1), new DecimalType(0)),
                    handler.getStateHistory("zoneRemaining1").stream().limit(4).toList());
        } finally {
            handler.dispose();
        }
    }

    @Test
    void coarseSixtySecondEspTm2PollAndRefreshDoNotJumpCountdownBackward() throws Exception {
        AtomicInteger polledRemaining = new AtomicInteger(0);
        AtomicInteger polledActiveZone = new AtomicInteger(0);

        RecordingBridgeHandler handler = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        return sampleState(Set.of(1, 2), 2, polledActiveZone.get(), polledRemaining.get());
                    }

                    @Override
                    public RainbirdCommandResult runStation(int zone, int durationMinutes) {
                        polledActiveZone.set(zone);
                        polledRemaining.set(durationMinutes * 60);
                        return new RainbirdCommandResult(true, 0x39, null, null, false);
                    }
                },
                null, 20L, 60_000L, new AtomicLong(2_000_000_000_000L), 20L);
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));

            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneActive1"), OnOffType.ON);
            waitUntil(() -> new DecimalType(300).equals(handler.getRecordedStates().get("zoneRemaining1")));

            handler.advanceClockSeconds(32);
            waitUntil(() -> new DecimalType(268).equals(handler.getRecordedStates().get("zoneRemaining1")));

            // Simulate ESP-TM2 returning stale 300s (60-second step plateau) on periodic poll
            handler.handlePollingResult(sampleState(Set.of(1, 2), 2, 1, 300));
            assertEquals(new DecimalType(268), handler.getRecordedStates().get("zoneRemaining1"));

            // Simulate UI item RefreshType.REFRESH replaying cached PollingResult
            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneRemaining1"), RefreshType.REFRESH);
            assertEquals(new DecimalType(268), handler.getRecordedStates().get("zoneRemaining1"));

            // When controller finally drops below local remaining (e.g. 240s), countdown snaps down immediately
            handler.handlePollingResult(sampleState(Set.of(1, 2), 2, 1, 240));
            assertEquals(new DecimalType(240), handler.getRecordedStates().get("zoneRemaining1"));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void stopCommandCancelsRunningCountdownImmediately() throws Exception {
        AtomicInteger polledActiveZone = new AtomicInteger(0);
        AtomicInteger polledRemaining = new AtomicInteger(0);

        RecordingBridgeHandler handler = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        return sampleState(Set.of(1, 2), 2, polledActiveZone.get(), polledRemaining.get());
                    }

                    @Override
                    public RainbirdCommandResult runStation(int zone, int durationMinutes) {
                        polledActiveZone.set(zone);
                        polledRemaining.set(durationMinutes * 60);
                        return new RainbirdCommandResult(true, 0x39, null, null, false);
                    }

                    @Override
                    public RainbirdCommandResult stopAllZones() {
                        polledActiveZone.set(0);
                        polledRemaining.set(0);
                        return new RainbirdCommandResult(true, 0x40, null, null, false);
                    }
                },
                null, 20L, 60_000L, new AtomicLong(3_000_000_000_000L), 20L);
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));

            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneActive1"), OnOffType.ON);
            waitUntil(() -> new DecimalType(300).equals(handler.getRecordedStates().get("zoneRemaining1")));

            handler.advanceClockSeconds(2);
            waitUntil(() -> new DecimalType(298).equals(handler.getRecordedStates().get("zoneRemaining1")));

            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneActive1"), OnOffType.OFF);
            waitUntil(() -> new DecimalType(0).equals(handler.getRecordedStates().get("zoneRemaining1"))
                    && OnOffType.OFF.equals(handler.getRecordedStates().get("zoneActive1")));

            int historySizeAtStop = handler.getStateHistory("zoneRemaining1").size();
            handler.advanceClockSeconds(5);
            Thread.sleep(80);
            assertEquals(new DecimalType(0), handler.getRecordedStates().get("zoneRemaining1"));
            assertEquals(historySizeAtStop, handler.getStateHistory("zoneRemaining1").size(),
                    "Stopped countdown must not emit further ticks");
        } finally {
            handler.dispose();
        }
    }

    @Test
    void startingDifferentZoneResetsPreviousZoneCountdownAndStartsNewOne() throws Exception {
        Bridge bridge = BridgeBuilder.create(RainbirdBindingConstants.BRIDGE_TYPE_UID, new ThingUID("rainbird:bridge:1"))
                .withConfiguration(new Configuration(
                        Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)))
                .build();

        AtomicReference<PollingResult> currentPoll = new AtomicReference<>(sampleState(Set.of(1, 3), 3, 1, 120));
        RecordingBridgeHandler handler = new RecordingBridgeHandler(
                bridge,
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        return Objects.requireNonNull(currentPoll.get());
                    }

                    @Override
                    public RainbirdCommandResult runStation(int zone, int durationMinutes) {
                        currentPoll.set(sampleState(Set.of(1, 3), 3, zone, durationMinutes * 60));
                        return new RainbirdCommandResult(true, 0x39, null, null, false);
                    }
                },
                null, 20L, 60_000L, new AtomicLong(4_000_000_000_000L), 20L);
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));
            assertEquals(new DecimalType(120), handler.getRecordedStates().get("zoneRemaining1"));
            assertEquals(OnOffType.ON, handler.getRecordedStates().get("zoneActive1"));

            handler.handleCommand(new ChannelUID(bridge.getUID(), "zoneDuration3"), new DecimalType(600));
            handler.handleCommand(new ChannelUID(bridge.getUID(), "zoneActive3"), OnOffType.ON);
            waitUntil(() -> new DecimalType(600).equals(handler.getRecordedStates().get("zoneRemaining3"))
                    && OnOffType.ON.equals(handler.getRecordedStates().get("zoneActive3"))
                    && OnOffType.OFF.equals(handler.getRecordedStates().get("zoneActive1"))
                    && new DecimalType(0).equals(handler.getRecordedStates().get("zoneRemaining1")));

            handler.advanceClockSeconds(1);
            waitUntil(() -> new DecimalType(599).equals(handler.getRecordedStates().get("zoneRemaining3")));
            assertEquals(new DecimalType(0), handler.getRecordedStates().get("zoneRemaining1"));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void countdownIntervalZeroDisablesIntermediateTicksWhileMaintainingCompletionPoll() throws Exception {
        AtomicInteger polledActiveZone = new AtomicInteger(0);
        AtomicInteger polledRemaining = new AtomicInteger(0);
        AtomicInteger followUpPolls = new AtomicInteger(0);

        RecordingBridgeHandler handler = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600,
                        "countdownInterval", 0)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        if (!refreshStationsAndSettings) {
                            followUpPolls.incrementAndGet();
                        }
                        return sampleState(Set.of(1, 2), 2, polledActiveZone.get(), polledRemaining.get());
                    }

                    @Override
                    public RainbirdCommandResult runStation(int zone, int durationMinutes) {
                        polledActiveZone.set(zone);
                        polledRemaining.set(durationMinutes * 60);
                        return new RainbirdCommandResult(true, 0x39, null, null, false);
                    }
                },
                null, 20L, 40L, new AtomicLong(5_000_000_000_000L), 20L);
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));
            assertEquals(0, handler.getCountdownIntervalSeconds());

            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneActive1"), OnOffType.ON);
            waitUntil(() -> new DecimalType(300).equals(handler.getRecordedStates().get("zoneRemaining1")));

            int historyBeforeWait = handler.getStateHistory("zoneRemaining1").size();
            handler.advanceClockSeconds(120);
            Thread.sleep(80);
            assertEquals(new DecimalType(300), handler.getRecordedStates().get("zoneRemaining1"),
                    "countdownInterval=0 must not emit intermediate remaining ticks");
            assertEquals(historyBeforeWait, handler.getStateHistory("zoneRemaining1").size());

            polledActiveZone.set(0);
            polledRemaining.set(0);
            handler.advanceClockSeconds(180);
            waitUntil(() -> new DecimalType(0).equals(handler.getRecordedStates().get("zoneRemaining1"))
                    && followUpPolls.get() >= 1
                    && OnOffType.OFF.equals(handler.getRecordedStates().get("zoneActive1")));
            assertEquals(OnOffType.OFF, handler.getRecordedStates().get("zoneActive1"));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void configValidationMessagesFormatBracesAndQuotesCleanlyInGermanAndEnglish() throws Exception {
        java.util.Properties enProps = new java.util.Properties();
        java.util.Properties deProps = new java.util.Properties();
        try (java.io.InputStream enIn = Objects.requireNonNull(
                getClass().getClassLoader().getResourceAsStream("OH-INF/i18n/rainbird.properties"));
                java.io.InputStream deIn = Objects.requireNonNull(
                        getClass().getClassLoader().getResourceAsStream("OH-INF/i18n/rainbird_de.properties"))) {
            enProps.load(new java.io.InputStreamReader(enIn, java.nio.charset.StandardCharsets.UTF_8));
            deProps.load(new java.io.InputStreamReader(deIn, java.nio.charset.StandardCharsets.UTF_8));
        }

        List<String> requiredKeys = List.of(
                "config.rainbird.bridge.sslCertificateFingerprint.decryptFailed",
                "config.rainbird.bridge.sslCertificateFingerprint.immutable",
                "config.rainbird.bridge.sslCertificateFingerprint.noHttpDowngrade",
                "config.rainbird.bridge.sslCertificateFingerprint.mismatch",
                "config.rainbird.bridge.host.required",
                "config.rainbird.bridge.password.required",
                "config.rainbird.bridge.port.invalid",
                "config.rainbird.bridge.invalid",
                "config.rainbird.bridge.verificationFailed",
                "config.rainbird.bridge.verificationInterrupted");
        for (String key : requiredKeys) {
            assertNotNull(enProps.getProperty(key), "Missing English i18n key: " + key);
            assertNotNull(deProps.getProperty(key), "Missing German i18n key: " + key);
        }

        String rawFp = "AA".repeat(32);
        String encryptedFp = RainbirdFingerprintCrypto.encrypt(rawFp, "secret");
        Bundle bundleProxy = (Bundle) Proxy.newProxyInstance(Bundle.class.getClassLoader(),
                new Class<?>[] { Bundle.class }, (proxy, method, args) -> null);
        TranslationProvider tpProxy = (TranslationProvider) Proxy.newProxyInstance(
                TranslationProvider.class.getClassLoader(),
                new Class<?>[] { TranslationProvider.class },
                (proxy, method, args) -> {
                    if ("getText".equals(method.getName()) && args != null && args.length >= 4) {
                        String key = (String) args[1];
                        String defaultText = (String) args[2];
                        java.util.Locale locale = (java.util.Locale) args[3];
                        java.util.Properties src = java.util.Locale.GERMAN.equals(locale) ? deProps : enProps;
                        String pattern = src.getProperty(key, defaultText);
                        Object[] fmtArgs = (args.length >= 5 && args[4] instanceof Object[] oa) ? oa : new Object[0];
                        return pattern != null ? java.text.MessageFormat.format(pattern, fmtArgs) : null;
                    }
                    return null;
                });
        ThingHandlerCallback callbackProxy = (ThingHandlerCallback) Proxy.newProxyInstance(
                ThingHandlerCallback.class.getClassLoader(),
                new Class<?>[] { ThingHandlerCallback.class },
                (proxy, method, args) -> null);

        String hostileError = "Malformed JSON payload {\"error\": 'unmatched_quote";
        RecordingBridgeHandler handler = new RecordingBridgeHandler(buildBridge(
                Map.of("host", "127.0.0.1", "port", 443, "password", "secret", "refresh", 30,
                        RainbirdBindingConstants.CONFIG_SSL_FINGERPRINT, encryptedFp)),
                tpProxy, bundleProxy,
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public boolean verifyIdentity() throws IOException {
                        throw new IOException(hostileError);
                    }
                });
        handler.setCallback(callbackProxy);
        try {
            handler.initialize();
            ConfigValidationException ex = assertThrows(ConfigValidationException.class,
                    () -> handler.handleConfigurationUpdate(
                            Map.of("refresh", BigDecimal.valueOf(60), "cloudMode", Boolean.TRUE)));
            Map<String, String> defaultMessages = ex.getValidationMessages();
            Map<String, String> deMessages = ex.getValidationMessages(java.util.Locale.GERMAN);
            Map<String, String> enMessages = ex.getValidationMessages(java.util.Locale.ENGLISH);
            assertTrue(Objects.requireNonNull(defaultMessages.get(RainbirdBindingConstants.CONFIG_PASSWORD))
                    .contains(hostileError));
            assertTrue(Objects.requireNonNull(deMessages.get(RainbirdBindingConstants.CONFIG_PASSWORD))
                    .contains(hostileError));
            assertTrue(Objects.requireNonNull(enMessages.get(RainbirdBindingConstants.CONFIG_PASSWORD))
                    .contains(hostileError));
        } finally {
            handler.dispose();
        }
    }

    @Test
    void programDStartsProgramIndex3ResetsCountdownAndTargetedRefreshAvoidsChannelStorm() throws Exception {
        AtomicInteger startedProgram = new AtomicInteger(-1);
        AtomicInteger polledActiveZone = new AtomicInteger(0);
        AtomicInteger polledRemaining = new AtomicInteger(0);

        RecordingBridgeHandler handler = new RecordingBridgeHandler(
                buildBridge(Map.of("host", "127.0.0.1", "port", 80, "password", "secret", "refresh", 3600)),
                cfg -> new StubRainbirdClient(cfg) {
                    @Override
                    public PollingResult pollStatus(boolean refreshStationsAndSettings) {
                        return sampleState(Set.of(1, 2), 2, polledActiveZone.get(), polledRemaining.get());
                    }

                    @Override
                    public RainbirdCommandResult runStation(int zone, int durationMinutes) {
                        polledActiveZone.set(zone);
                        polledRemaining.set(durationMinutes * 60);
                        return new RainbirdCommandResult(true, 0x39, null, null, false);
                    }

                    @Override
                    public RainbirdCommandResult runProgram(int programIndex) {
                        startedProgram.set(programIndex);
                        polledActiveZone.set(1);
                        polledRemaining.set(290);
                        return new RainbirdCommandResult(true, 0x38, null, null, false);
                    }
                },
                null, 20L, 60_000L, new AtomicLong(6_000_000_000_000L), 20L);
        try {
            handler.initialize();
            assertTrue(handler.waitForOnline(5));

            // Targeted RefreshType.REFRESH on zoneDuration1 must NOT re-emit wifiSsid
            int ssidUpdatesBefore = handler.getStateHistory(RainbirdBindingConstants.CHANNEL_WIFI_SSID).size();
            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneDuration1"), RefreshType.REFRESH);
            assertEquals(new DecimalType(300), handler.getRecordedStates().get("zoneDuration1"));
            assertEquals(ssidUpdatesBefore,
                    handler.getStateHistory(RainbirdBindingConstants.CHANNEL_WIFI_SSID).size());

            // Start manual zone 1 (300s), let it count down to 250s
            handler.handleCommand(new ChannelUID(handler.getThing().getUID(), "zoneActive1"), OnOffType.ON);
            waitUntil(() -> new DecimalType(300).equals(handler.getRecordedStates().get("zoneRemaining1")));
            handler.advanceClockSeconds(50);
            waitUntil(() -> new DecimalType(250).equals(handler.getRecordedStates().get("zoneRemaining1")));

            // Start Program D -> must call runProgram(3), clear manual countdown, and re-anchor to 290s on poll
            handler.handleCommand(
                    new ChannelUID(handler.getThing().getUID(), RainbirdBindingConstants.CHANNEL_PROGRAM_SELECTOR),
                    new StringType("D"));
            waitUntil(() -> startedProgram.get() == 3);
            handler.handlePollingResult(sampleState(Set.of(1, 2), 2, 1, 290));
            assertEquals(new DecimalType(290), handler.getRecordedStates().get("zoneRemaining1"));
        } finally {
            handler.dispose();
        }
    }

    private static Bridge buildBridge(Map<String, Object> config) {
        return BridgeBuilder.create(RainbirdBindingConstants.BRIDGE_TYPE_UID, new ThingUID("rainbird:bridge:1"))
                .withConfiguration(new Configuration(config)).build();
    }

    private static PollingResult sampleState(Set<Integer> zones, int slots, int activeZone, int remainingSec) {
        WifiStatus wifi = new WifiStatus(-60, "GardenWiFi", "AA:BB:CC:DD:EE:FF", "3.15");
        NetworkStatus net = new NetworkStatus(true, true);
        CombinedState combined = new CombinedState(0, 0, 0, 100, remainingSec, activeZone,
                LocalDateTime.of(2026, 6, 1, 8, 0));
        ControllerStatus controller = new ControllerStatus(net, wifi, combined, Instant.now());
        return new PollingResult(controller, new ProgramStatus(1, List.of()),
                new ZoneStatus(zones, slots, activeZone, remainingSec));
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "Condition did not become true within timeout");
    }

    private static class StubRainbirdClient extends RainbirdClient {

        StubRainbirdClient(RainbirdConfiguration configuration) {
            super(configuration);
        }

        @Override
        public PollingResult pollStatus(boolean refreshStationsAndSettings) throws IOException, InterruptedException {
            return sampleState(Set.of(1), 1, 0, 0);
        }

        @Override
        public List<String> fetchScheduleSummaries(int programCount, Set<Integer> activeZones, int slotCount) {
            return List.of();
        }

        @Override
        public ModelAndVersion getModelAndVersion() {
            return new ModelAndVersion(0x0005, 2, 0);
        }

        @Override
        public ControllerFirmwareVersion getControllerFirmwareVersion() {
            return new ControllerFirmwareVersion(1, 0, 0);
        }

        @Override
        public ZipCodeInfo getZipCode() {
            return new ZipCodeInfo("12345", "DE");
        }

        @Override
        public boolean verifyIdentity() throws IOException, InterruptedException {
            return true;
        }
    }

    private static final class RecordingBridgeHandler extends RainbirdBridgeHandler {

        private final Map<String, State> recordedStates = new ConcurrentHashMap<>();
        private final Map<String, List<State>> stateHistory = new ConcurrentHashMap<>();
        private final List<ThingStatusInfo> recordedStatuses = new CopyOnWriteArrayList<>();
        private final Map<String, String> recordedProperties = new ConcurrentHashMap<>();
        private final @Nullable Function<RainbirdConfiguration, RainbirdClient> localFactory;
        private final @Nullable Function<RainbirdConfiguration, RainbirdClient> cloudFactory;
        private final long countdownTickIntervalMs;
        private final long countdownEndPollDelayMs;
        private final long oneShotDelayMs;
        private final @Nullable AtomicLong virtualClockNanos;
        private volatile @Nullable Configuration updatedConfiguration;
        private volatile @Nullable RainbirdConfiguration lastCloudConfig;

        RecordingBridgeHandler(Bridge bridge) {
            this(bridge, null, null);
        }

        RecordingBridgeHandler(Bridge bridge,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> localFactory) {
            this(bridge, localFactory, null);
        }

        RecordingBridgeHandler(Bridge bridge,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> localFactory,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> cloudFactory) {
            this(bridge, null, null, localFactory, cloudFactory, 1000L, 2000L, null, 0L);
        }

        RecordingBridgeHandler(Bridge bridge,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> localFactory,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> cloudFactory,
                long countdownTickIntervalMs,
                long countdownEndPollDelayMs,
                @Nullable AtomicLong virtualClockNanos,
                long oneShotDelayMs) {
            this(bridge, null, null, localFactory, cloudFactory, countdownTickIntervalMs, countdownEndPollDelayMs,
                    virtualClockNanos, oneShotDelayMs);
        }

        RecordingBridgeHandler(Bridge bridge,
                @Nullable TranslationProvider i18nProvider,
                @Nullable Bundle bundle,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> localFactory) {
            this(bridge, i18nProvider, bundle, localFactory, null, 1000L, 2000L, null, 0L);
        }

        RecordingBridgeHandler(Bridge bridge,
                @Nullable TranslationProvider i18nProvider,
                @Nullable Bundle bundle,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> localFactory,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> cloudFactory) {
            this(bridge, i18nProvider, bundle, localFactory, cloudFactory, 1000L, 2000L, null, 0L);
        }

        RecordingBridgeHandler(Bridge bridge,
                @Nullable TranslationProvider i18nProvider,
                @Nullable Bundle bundle,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> localFactory,
                @Nullable Function<RainbirdConfiguration, RainbirdClient> cloudFactory,
                long countdownTickIntervalMs,
                long countdownEndPollDelayMs,
                @Nullable AtomicLong virtualClockNanos,
                long oneShotDelayMs) {
            super(bridge, i18nProvider, null, bundle);
            this.localFactory = localFactory;
            this.cloudFactory = cloudFactory;
            this.countdownTickIntervalMs = countdownTickIntervalMs;
            this.countdownEndPollDelayMs = countdownEndPollDelayMs;
            this.virtualClockNanos = virtualClockNanos;
            this.oneShotDelayMs = oneShotDelayMs;
            Map<String, String> initialProps = bridge.getProperties();
            if (initialProps != null) {
                recordedProperties.putAll(initialProps);
            }
        }

        @Override
        protected long currentTimeNanos() {
            AtomicLong clock = virtualClockNanos;
            return clock != null ? clock.get() : super.currentTimeNanos();
        }

        @Override
        protected long getCountdownTickIntervalMillis() {
            if (getCountdownIntervalSeconds() <= 0) {
                return 0L;
            }
            return countdownTickIntervalMs;
        }

        @Override
        protected long computeOneShotDelayMillis(long remainingNanos) {
            return oneShotDelayMs > 0L ? oneShotDelayMs : super.computeOneShotDelayMillis(remainingNanos);
        }

        @Override
        protected long getCountdownEndPollDelayMillis() {
            return countdownEndPollDelayMs;
        }

        void advanceClockSeconds(long seconds) {
            AtomicLong clock = Objects.requireNonNull(virtualClockNanos);
            clock.addAndGet(seconds * 1_000_000_000L);
        }

        @Override
        protected RainbirdClient createLocalClient(RainbirdConfiguration configuration) {
            if (localFactory != null) {
                return localFactory.apply(configuration);
            }
            return super.createLocalClient(configuration);
        }

        @Override
        protected RainbirdClient createCloudClient(RainbirdConfiguration configuration) {
            lastCloudConfig = configuration;
            if (cloudFactory != null) {
                return cloudFactory.apply(configuration);
            }
            return super.createCloudClient(configuration);
        }

        @Override
        protected void updateState(String channelId, State state) {
            recordedStates.put(channelId, state);
            stateHistory.computeIfAbsent(channelId, k -> new CopyOnWriteArrayList<>()).add(state);
        }

        @Override
        protected void updateStatus(ThingStatus status) {
            updateStatus(status, ThingStatusDetail.NONE, null);
        }

        @Override
        protected void updateStatus(ThingStatus status, ThingStatusDetail statusDetail,
                @Nullable String description) {
            ThingStatusInfoBuilder builder = ThingStatusInfoBuilder.create(status, statusDetail);
            if (description != null) {
                builder.withDescription(description);
            }
            ThingStatusInfo info = builder.build();
            this.thing.setStatusInfo(info);
            recordedStatuses.add(info);
        }

        @Override
        protected void updateThing(Thing thing) {
            this.thing = thing;
        }

        @Override
        protected void updateProperties(@Nullable Map<String, String> properties) {
            recordedProperties.clear();
            if (properties != null) {
                recordedProperties.putAll(properties);
                this.thing.setProperties(properties);
            }
        }

        @Override
        protected void updateConfiguration(Configuration configuration) {
            this.thing.getConfiguration().setProperties(configuration.getProperties());
            this.updatedConfiguration = configuration;
        }

        Map<String, State> getRecordedStates() {
            return recordedStates;
        }

        List<State> getStateHistory(String channelId) {
            return List.copyOf(stateHistory.getOrDefault(channelId, List.of()));
        }

        @Nullable
        ThingStatusInfo getLastStatus() {
            return recordedStatuses.isEmpty() ? null : recordedStatuses.get(recordedStatuses.size() - 1);
        }

        Map<String, String> getRecordedProperties() {
            return recordedProperties;
        }

        @Nullable
        Configuration getUpdatedConfiguration() {
            return updatedConfiguration;
        }

        @Nullable
        RainbirdConfiguration getLastCloudConfig() {
            return lastCloudConfig;
        }

        boolean waitForOnline(int seconds) throws InterruptedException {
            long deadline = System.currentTimeMillis() + seconds * 1000L;
            while (System.currentTimeMillis() < deadline) {
                ThingStatusInfo info = getLastStatus();
                if (info != null && info.getStatus() == ThingStatus.ONLINE) {
                    return true;
                }
                Thread.sleep(20);
            }
            return false;
        }
    }
}