package org.openhab.binding.rainbird.internal.handler;

import static org.openhab.binding.rainbird.internal.RainbirdBindingConstants.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.rainbird.internal.config.RainbirdConfiguration;
import org.openhab.binding.rainbird.internal.net.RainbirdClient;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.CombinedState;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ControllerFirmwareVersion;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ControllerStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.HttpStatusException;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ModelAndVersion;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.NetworkStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.PollingResult;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ProgramStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.WeatherStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.WifiStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ZipCodeInfo;
import org.openhab.binding.rainbird.internal.net.RainbirdClient.ZoneStatus;
import org.openhab.binding.rainbird.internal.net.RainbirdCommandResult;
import org.openhab.binding.rainbird.internal.util.ConfigurationUtils;
import org.openhab.binding.rainbird.internal.util.RainbirdFingerprintCrypto;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.config.core.validation.ConfigValidationException;
import org.openhab.core.config.core.validation.ConfigValidationMessage;
import org.openhab.core.i18n.LocaleProvider;
import org.openhab.core.i18n.TranslationProvider;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.binding.BaseBridgeHandler;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.UnDefType;
import org.osgi.framework.Bundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verantwortlich für Verbindungsmanagement und die Controller-Kanäle.
 */
@NonNullByDefault
public class RainbirdBridgeHandler extends BaseBridgeHandler {

    private static final int DEFAULT_REFRESH_SECONDS = 30;
    private static final int DEFAULT_COUNTDOWN_INTERVAL_SECONDS = 1;
    private static final Duration METADATA_REFRESH_INTERVAL = Duration.ofMinutes(15);
    private static final Duration SCHEDULE_REFRESH_INTERVAL = Duration.ofMinutes(5);
    private static final Duration SCHEDULE_RETRY_BACKOFF = Duration.ofMinutes(2);
    private static final Duration PROPERTY_RETRY_BACKOFF = Duration.ofMinutes(15);
    private static final Duration CLOUD_RETRY_BACKOFF = Duration.ofMinutes(30);
    private static final long COMMAND_REFRESH_DELAY_MS = 1500L;
    private static final long COUNTDOWN_TICK_INTERVAL_MS = 1000L;
    private static final long COUNTDOWN_END_POLL_DELAY_MS = 2000L;
    private static final int COARSE_STEP_TOLERANCE_SECONDS = 65;
    private static final int MINOR_JITTER_TOLERANCE_SECONDS = 5;
    private static final String LEGACY_PROPERTY_ZONE_DURATIONS = "zone.durations";
    private static final String LEGACY_CONFIG_CLOUD_MODE = "cloudMode";

    private final Logger logger = LoggerFactory.getLogger(RainbirdBridgeHandler.class);
    private final @Nullable TranslationProvider i18nProvider;
    private final @Nullable LocaleProvider localeProvider;
    private final @Nullable Bundle bundle;

    private final Object taskLock = new Object();
    private final Object countdownLock = new Object();
    private final Object propertiesLock = new Object();

    private volatile @Nullable Client client;
    private volatile @Nullable RainbirdConfiguration activeLocalConfiguration;
    private @Nullable ScheduledFuture<?> pollTask;
    private @Nullable ScheduledFuture<?> delayedRefreshTask;
    private @Nullable ScheduledFuture<?> countdownTask;
    private int countdownZone = 0;
    private long countdownEndNanos = 0L;
    private int countdownLastPublishedSeconds = -1;
    private int countdownLastReportedByController = -1;
    private int pollingIntervalSeconds = DEFAULT_REFRESH_SECONDS;
    private volatile int countdownIntervalSeconds = DEFAULT_COUNTDOWN_INTERVAL_SECONDS;
    private String deviceId = "controller";
    private volatile boolean disposed = false;
    private volatile boolean hasSuccessfulPoll = false;
    private volatile boolean httpsFallbackAttempted = false;
    private volatile boolean fingerprintAutoPinAttempted = false;
    private volatile boolean cloudMetadataLookupDone = false;

    private volatile @Nullable Instant lastStationsRefresh;
    private volatile @Nullable Instant lastScheduleRefresh;
    private volatile Instant nextScheduleRetry = Instant.EPOCH;
    private volatile Instant nextModelRetry = Instant.EPOCH;
    private volatile Instant nextFirmwareRetry = Instant.EPOCH;
    private volatile Instant nextZipRetry = Instant.EPOCH;
    private volatile Instant nextCloudRetry = Instant.EPOCH;

    private @Nullable ModelAndVersion cachedModel;
    private @Nullable ControllerFirmwareVersion cachedControllerFirmware;
    private @Nullable ZipCodeInfo cachedZipCode;
    private volatile List<String> cachedScheduleSummaries = List.of();
    private volatile @Nullable PollingResult lastAppliedState;

    private final Map<Integer, Integer> zoneDurationsMinutes = new ConcurrentHashMap<>();
    private volatile Set<Integer> knownZoneNumbers = Set.of();

    private final Deque<QueuedCommand> commandQueue = new ArrayDeque<>();
    private boolean commandWorkerRunning = false;

    public RainbirdBridgeHandler(Bridge bridge) {
        this(bridge, null, null, null);
    }

    public RainbirdBridgeHandler(Bridge bridge, @Nullable TranslationProvider i18nProvider,
            @Nullable LocaleProvider localeProvider, @Nullable Bundle bundle) {
        super(bridge);
        this.i18nProvider = i18nProvider;
        this.localeProvider = localeProvider;
        this.bundle = bundle;
    }

    @Override
    public void initialize() {
        cancelScheduledTasks();
        disposed = false;
        Configuration cfg = getThing().getConfiguration();
        String host = ConfigurationUtils.asString(cfg.get(CONFIG_HOST));
        int port = ConfigurationUtils.asInt(cfg.get(CONFIG_PORT), 443);
        String password = ConfigurationUtils.asString(cfg.get(CONFIG_PASSWORD));
        pollingIntervalSeconds = Math.max(5,
                ConfigurationUtils.asInt(cfg.get(CONFIG_REFRESH), DEFAULT_REFRESH_SECONDS));
        countdownIntervalSeconds = Math.max(0, Math.min(60,
                ConfigurationUtils.asInt(cfg.get(CONFIG_COUNTDOWN_INTERVAL), DEFAULT_COUNTDOWN_INTERVAL_SECONDS)));
        int timeoutMillis = ConfigurationUtils.asInt(cfg.get(CONFIG_TIMEOUT), 15000);
        String configuredDeviceId = ConfigurationUtils.asString(cfg.get(CONFIG_DEVICE_ID));
        deviceId = configuredDeviceId != null ? configuredDeviceId : "controller";
        boolean allowSelfSigned = ConfigurationUtils.asBoolean(cfg.get(CONFIG_ALLOW_SELF_SIGNED), true);
        String sslFingerprint = ConfigurationUtils.asString(cfg.get(CONFIG_SSL_FINGERPRINT));

        cachedModel = null;
        cachedControllerFirmware = null;
        cachedZipCode = null;
        cachedScheduleSummaries = List.of();
        lastAppliedState = null;
        lastStationsRefresh = null;
        lastScheduleRefresh = null;
        nextScheduleRetry = Instant.EPOCH;
        nextModelRetry = Instant.EPOCH;
        nextFirmwareRetry = Instant.EPOCH;
        nextZipRetry = Instant.EPOCH;
        nextCloudRetry = Instant.EPOCH;
        hasSuccessfulPoll = false;
        httpsFallbackAttempted = false;
        fingerprintAutoPinAttempted = false;
        knownZoneNumbers = Set.of();
        zoneDurationsMinutes.clear();

        if (host == null || host.isBlank()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "Host oder IP-Adresse ist nicht konfiguriert");
            return;
        }
        if (password == null || password.isBlank()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "Controller-Passwort ist nicht konfiguriert");
            return;
        }
        if (port < 1 || port > 65535) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "Ungültiger TCP-Port: " + port);
            return;
        }

        Map<String, String> existingProps = getThing().getProperties();
        cloudMetadataLookupDone = hasMeaningfulProperty(existingProps, PROPERTY_CITY)
                || hasMeaningfulProperty(existingProps, PROPERTY_CUSTOM_STATION_NAME);

        RainbirdConfiguration configuration;
        try {
            configuration = createConfiguration(host, port, password, pollingIntervalSeconds, timeoutMillis,
                    allowSelfSigned, sslFingerprint, false);
            configuration.countdownIntervalSeconds = countdownIntervalSeconds;
        } catch (IllegalArgumentException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
            return;
        }

        try {
            activeLocalConfiguration = configuration;
            RainbirdClient localClient = createLocalClient(configuration);
            RainbirdClient cloudClient = createCloudClient(createCloudConfiguration(configuration.timeoutMillis));
            client = new Client(localClient, cloudClient);
            updateStatus(ThingStatus.UNKNOWN);
            logger.info(
                    "Rain Bird Bridge '{}' initialisiert (Endpoint={}, Intervall={}s, Countdown={}s, Timeout={}ms, Selbstsigniert={}, TLS-Pinning={})",
                    getThing().getUID(), localClient.getEndpoint(), pollingIntervalSeconds, countdownIntervalSeconds,
                    configuration.timeoutMillis, configuration.allowSelfSignedCertificates,
                    !configuration.sslCertificateFingerprint.isEmpty());
        } catch (IllegalArgumentException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
            return;
        } catch (Exception e) {
            logger.warn("Fehler beim Initialisieren des Rain-Bird-Clients", e);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
            return;
        }

        synchronized (taskLock) {
            if (!disposed) {
                pollTask = scheduler.scheduleWithFixedDelay(this::pollController, 0, pollingIntervalSeconds,
                        TimeUnit.SECONDS);
            }
        }
    }

    protected long currentTimeNanos() {
        return System.nanoTime();
    }

    protected long getCountdownTickIntervalMillis() {
        int interval = countdownIntervalSeconds;
        return interval > 0 ? interval * COUNTDOWN_TICK_INTERVAL_MS : 0L;
    }

    protected long computeOneShotDelayMillis(long remainingNanos) {
        return Math.max(10L, (remainingNanos + 999_999L) / 1_000_000L);
    }

    protected long getCountdownEndPollDelayMillis() {
        return COUNTDOWN_END_POLL_DELAY_MS;
    }

    protected RainbirdClient createLocalClient(RainbirdConfiguration configuration) {
        return new RainbirdClient(configuration);
    }

    protected RainbirdClient createCloudClient(RainbirdConfiguration configuration) {
        return new RainbirdClient(configuration);
    }

    @Override
    public void handleConfigurationUpdate(Map<String, Object> configurationParameters) {
        Map<String, Object> oldProps = getThing().getConfiguration().getProperties();
        Map<String, Object> effectiveParams = new HashMap<>(configurationParameters);
        effectiveParams.remove(LEGACY_CONFIG_CLOUD_MODE);

        String oldPassword = ConfigurationUtils.asString(oldProps.get(CONFIG_PASSWORD));
        String newPassword = effectiveParams.containsKey(CONFIG_PASSWORD)
                ? ConfigurationUtils.asString(effectiveParams.get(CONFIG_PASSWORD))
                : oldPassword;
        String oldFp = ConfigurationUtils.asString(oldProps.get(CONFIG_SSL_FINGERPRINT));
        String newFp = effectiveParams.containsKey(CONFIG_SSL_FINGERPRINT)
                ? ConfigurationUtils.asString(effectiveParams.get(CONFIG_SSL_FINGERPRINT))
                : oldFp;

        if (oldFp != null && !oldFp.isBlank()) {
            final String expectedPin;
            try {
                expectedPin = RainbirdFingerprintCrypto.decryptIfEncrypted(oldFp, oldPassword);
            } catch (IllegalArgumentException e) {
                String err = String.valueOf(e.getMessage());
                String msg = "Gespeicherter TLS-Zertifikats-Fingerprint (SHA-256) konnte nicht entschlüsselt werden ("
                        + err
                        + "). Einstellungen wurden nicht übernommen — bei einem Stick-Wechsel muss das Thing neu angelegt werden.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_SSL_FINGERPRINT,
                        "Gespeicherter TLS-Zertifikats-Fingerprint (SHA-256) konnte nicht entschlüsselt werden ({0}). Einstellungen wurden nicht übernommen — bei einem Stick-Wechsel muss das Thing neu angelegt werden.",
                        "config.rainbird.bridge.sslCertificateFingerprint.decryptFailed", err);
                return;
            }

            if (effectiveParams.containsKey(CONFIG_SSL_FINGERPRINT)) {
                if (newFp == null || newFp.isBlank()) {
                    String msg = "Der gespeicherte TLS-Zertifikats-Fingerprint (SHA-256) darf nicht gelöscht werden. Einstellungen wurden nicht übernommen — bei einem Stick-Wechsel muss das Thing neu angelegt werden.";
                    logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(),
                            msg);
                    rejectConfigurationUpdate(CONFIG_SSL_FINGERPRINT, msg,
                            "config.rainbird.bridge.sslCertificateFingerprint.immutable");
                    return;
                } else if (!newFp.trim().equals(oldFp.trim())) {
                    if (!matchesExpectedPin(newFp, expectedPin, newPassword, oldPassword)) {
                        String msg = "Der gespeicherte TLS-Zertifikats-Fingerprint (SHA-256) darf nicht geändert werden. Einstellungen wurden nicht übernommen — bei einem Stick-Wechsel muss das Thing neu angelegt werden.";
                        logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}",
                                getThing().getUID(), msg);
                        rejectConfigurationUpdate(CONFIG_SSL_FINGERPRINT, msg,
                                "config.rainbird.bridge.sslCertificateFingerprint.immutable");
                        return;
                    }
                    effectiveParams.put(CONFIG_SSL_FINGERPRINT, oldFp);
                }
            }

            List<String> changes = describeConfigurationChanges(oldProps, effectiveParams);
            if (changes.isEmpty()) {
                super.handleConfigurationUpdate(effectiveParams);
                return;
            }

            String candidateHost = resolveConfigString(effectiveParams, oldProps, CONFIG_HOST);
            int candidatePort = resolveConfigInt(effectiveParams, oldProps, CONFIG_PORT, 443);
            String candidatePassword = resolveConfigString(effectiveParams, oldProps, CONFIG_PASSWORD);
            int candidateTimeout = resolveConfigInt(effectiveParams, oldProps, CONFIG_TIMEOUT, 15000);

            if (candidateHost == null || candidateHost.isBlank()) {
                String msg = "Host oder IP-Adresse darf nicht leer sein. Einstellungen wurden nicht übernommen.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_HOST, msg, "config.rainbird.bridge.host.required");
                return;
            }
            if (candidatePassword == null || candidatePassword.isBlank()) {
                String msg = "Controller-Passwort darf nicht leer sein. Einstellungen wurden nicht übernommen.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_PASSWORD, msg, "config.rainbird.bridge.password.required");
                return;
            }
            if (candidatePort < 1 || candidatePort > 65535) {
                String portText = Integer.toString(candidatePort);
                String msg = "Ungültiger TCP-Port: " + portText + ". Einstellungen wurden nicht übernommen.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_PORT,
                        "Ungültiger TCP-Port: {0}. Einstellungen wurden nicht übernommen.",
                        "config.rainbird.bridge.port.invalid", portText);
                return;
            }

            RainbirdClient verifyClient;
            try {
                RainbirdConfiguration verifyCfg = createConfiguration(candidateHost, candidatePort, candidatePassword,
                        pollingIntervalSeconds, Math.min(Math.max(candidateTimeout, 5000), 15000), false, expectedPin,
                        false);
                verifyClient = createLocalClient(verifyCfg);
            } catch (IllegalArgumentException e) {
                String err = String.valueOf(e.getMessage());
                String msg = "Ungültige Konfiguration (" + err
                        + "). Einstellungen wurden nicht übernommen.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_HOST,
                        "Ungültige Konfiguration ({0}). Einstellungen wurden nicht übernommen.",
                        "config.rainbird.bridge.invalid", err);
                return;
            }

            if (!"https".equalsIgnoreCase(verifyClient.getEndpoint().getScheme())) {
                String msg = "Ein Wechsel auf unverschlüsseltes HTTP ist bei gespeichertem SHA-256-Fingerprint nicht zulässig. Einstellungen wurden nicht übernommen — bei einem Stick-Wechsel muss das Thing neu angelegt werden.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_PORT, msg,
                        "config.rainbird.bridge.sslCertificateFingerprint.noHttpDowngrade");
                return;
            }

            try {
                verifyClient.verifyIdentity();
            } catch (IOException e) {
                String err = String.valueOf(e.getMessage());
                if (isSslException(e)) {
                    String msg = "SHA-256-Fingerprint stimmt nicht mit dem gespeicherten Wert überein ("
                            + err
                            + "). Einstellungen wurden nicht übernommen — bei einem Stick-Wechsel muss das Thing neu angelegt werden.";
                    logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(),
                            msg);
                    rejectConfigurationUpdate(CONFIG_SSL_FINGERPRINT,
                            "SHA-256-Fingerprint stimmt nicht mit dem gespeicherten Wert überein ({0}). Einstellungen wurden nicht übernommen — bei einem Stick-Wechsel muss das Thing neu angelegt werden.",
                            "config.rainbird.bridge.sslCertificateFingerprint.mismatch", err);
                    return;
                }
                String msg = "Stick-Verifizierung (SHA-256 / Passwort) fehlgeschlagen (" + err
                        + "). Einstellungen wurden nicht übernommen.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_PASSWORD,
                        "Stick-Verifizierung (SHA-256 / Passwort) fehlgeschlagen ({0}). Einstellungen wurden nicht übernommen.",
                        "config.rainbird.bridge.verificationFailed", err);
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                String msg = "Stick-Verifizierung wurde unterbrochen. Einstellungen wurden nicht übernommen.";
                logger.info("Konfigurationsänderung der Rain Bird Bridge '{}' abgelehnt: {}", getThing().getUID(), msg);
                rejectConfigurationUpdate(CONFIG_SSL_FINGERPRINT, msg,
                        "config.rainbird.bridge.verificationInterrupted");
                return;
            }

            if (oldPassword != null && !oldPassword.equals(candidatePassword)) {
                effectiveParams.put(CONFIG_SSL_FINGERPRINT,
                        RainbirdFingerprintCrypto.encrypt(expectedPin, candidatePassword));
            }
            logger.info(
                    "Rain Bird Bridge '{}': SHA-256-Fingerprint erfolgreich gegen Stick verifiziert — übernehme Konfigurationsänderung: {}",
                    getThing().getUID(), String.join(", ", changes));
            super.handleConfigurationUpdate(effectiveParams);
            return;
        }

        if (newFp != null && !newFp.isBlank() && !RainbirdFingerprintCrypto.isEncrypted(newFp)
                && newPassword != null && !newPassword.isBlank()) {
            try {
                String normalized = RainbirdClient.normalizeFingerprint(newFp);
                effectiveParams.put(CONFIG_SSL_FINGERPRINT,
                        RainbirdFingerprintCrypto.encrypt(normalized, newPassword));
            } catch (IllegalArgumentException ignored) {
                // Invalid hex input is validated and reported cleanly in initialize()
            }
        }

        List<String> changes = describeConfigurationChanges(oldProps, effectiveParams);
        if (!changes.isEmpty()) {
            logger.info("Konfiguration der Rain Bird Bridge '{}' geändert: {}", getThing().getUID(),
                    String.join(", ", changes));
        }

        super.handleConfigurationUpdate(effectiveParams);
    }

    @Override
    public void dispose() {
        disposed = true;
        cancelScheduledTasks();
        synchronized (commandQueue) {
            commandQueue.clear();
            commandWorkerRunning = false;
        }
        client = null;
        activeLocalConfiguration = null;
    }

    private void cancelScheduledTasks() {
        synchronized (taskLock) {
            ScheduledFuture<?> t = pollTask;
            if (t != null) {
                t.cancel(true);
                pollTask = null;
            }
            ScheduledFuture<?> r = delayedRefreshTask;
            if (r != null) {
                r.cancel(true);
                delayedRefreshTask = null;
            }
        }
        stopCountdown();
    }

    /** Wird von Tests/Service genutzt, um den gemeinsamen Client zu beziehen. */
    public @Nullable Client getClient() {
        return client;
    }

    public int getPollingIntervalSeconds() {
        return pollingIntervalSeconds;
    }

    public int getCountdownIntervalSeconds() {
        return countdownIntervalSeconds;
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        String id = channelUID.getId();

        if (command instanceof RefreshType) {
            handleRefreshCommand(id);
            return;
        }

        if (CHANNEL_PROGRAM_SELECTOR.equals(id)) {
            handleProgramCommand(command);
        } else if (CHANNEL_MANUAL_ZONE_SELECTOR.equals(id)) {
            handleManualZoneCommand(command);
        } else if (id.startsWith(CHANNEL_ZONE_ACTIVE_PREFIX)) {
            handleZoneActiveCommand(channelUID, command);
        } else if (id.startsWith(CHANNEL_ZONE_DURATION_PREFIX)) {
            handleZoneDurationCommand(channelUID, command);
        }
    }

    private void pollController() {
        if (disposed || Thread.currentThread().isInterrupted()) {
            return;
        }
        Client activeClient = client;
        if (activeClient == null) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "Client nicht initialisiert");
            return;
        }

        try {
            boolean refreshStationsAndSettings = !hasSuccessfulPoll
                    || isDue(lastStationsRefresh, METADATA_REFRESH_INTERVAL);
            PollingResult result = activeClient.pollStatus(refreshStationsAndSettings);
            if (disposed || Thread.currentThread().isInterrupted()) {
                return;
            }
            hasSuccessfulPoll = true;
            httpsFallbackAttempted = false;
            if (refreshStationsAndSettings) {
                lastStationsRefresh = Instant.now();
            }

            applyPollingState(result, false, true);
            updateStatus(ThingStatus.ONLINE);
            persistObservedTlsFingerprintIfNeeded(activeClient);

            refreshSchedulesIfDue(activeClient, result);
            if (!disposed && !Thread.currentThread().isInterrupted()) {
                refreshThingProperties(activeClient, result);
            }
        } catch (IOException e) {
            if (disposed) {
                return;
            }
            logger.debug("Rain Bird Polling fehlgeschlagen", e);
            tryVerifiedHttpsFallback(e);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, buildFailureMessage(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            if (disposed) {
                return;
            }
            logger.warn("Unerwarteter Fehler beim Rain-Bird-Polling", e);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                    "Unerwarteter Fehler: " + e.getMessage());
        }
    }

    private void pollStatusOnly() {
        if (disposed || Thread.currentThread().isInterrupted()) {
            return;
        }
        Client activeClient = client;
        if (activeClient == null) {
            return;
        }
        try {
            PollingResult result = activeClient.pollStatus(false);
            if (disposed || Thread.currentThread().isInterrupted()) {
                return;
            }
            applyPollingState(result, false, true);
            updateStatus(ThingStatus.ONLINE);
            persistObservedTlsFingerprintIfNeeded(activeClient);
        } catch (IOException e) {
            if (!disposed) {
                logger.debug("Status-Aktualisierung nach Befehl fehlgeschlagen: {}", e.getMessage());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            if (!disposed) {
                logger.warn("Unerwarteter Fehler bei Status-Aktualisierung nach Befehl", e);
            }
        }
    }

    private void refreshSchedulesIfDue(Client activeClient, PollingResult state) throws InterruptedException {
        Instant now = Instant.now();
        if (lastScheduleRefresh != null && !isDue(lastScheduleRefresh, SCHEDULE_REFRESH_INTERVAL)) {
            return;
        }
        if (now.isBefore(nextScheduleRetry)) {
            return;
        }
        try {
            List<String> summaries = activeClient.fetchScheduleSummaries(
                    state.getProgramStatus().getProgramCount(),
                    state.getZoneStatus().getAvailableZones(),
                    state.getZoneStatus().getSlotCount());
            if (disposed || Thread.currentThread().isInterrupted()) {
                return;
            }
            cachedScheduleSummaries = summaries;
            lastScheduleRefresh = Instant.now();
            nextScheduleRetry = Instant.EPOCH;
            String summary = summaries.isEmpty() ? "" : String.join("\n", summaries);
            updateState(CHANNEL_SCHEDULE_SUMMARY, new StringType(summary));
        } catch (IOException e) {
            nextScheduleRetry = Instant.now().plus(SCHEDULE_RETRY_BACKOFF);
            logger.debug("Zeitplanabfrage fehlgeschlagen, Statuswerte bleiben erhalten (nächster Versuch in {}): {}",
                    SCHEDULE_RETRY_BACKOFF, e.getMessage());
        }
    }

    private void tryVerifiedHttpsFallback(IOException cause) {
        if (httpsFallbackAttempted || cause instanceof HttpStatusException) {
            return;
        }
        Configuration config = getThing().getConfiguration();
        String host = ConfigurationUtils.asString(config.get(CONFIG_HOST));
        int port = ConfigurationUtils.asInt(config.get(CONFIG_PORT), 443);
        if (host == null || port != 80) {
            return;
        }
        String lowerHost = host.trim().toLowerCase(Locale.ROOT);
        if (lowerHost.startsWith("http://") || lowerHost.startsWith("https://")) {
            return;
        }
        RainbirdConfiguration current = activeLocalConfiguration;
        if (current == null || !"http".equalsIgnoreCase(current.scheme)) {
            return;
        }

        httpsFallbackAttempted = true;
        RainbirdConfiguration probeCfg = new RainbirdConfiguration();
        probeCfg.scheme = "https";
        probeCfg.host = current.host;
        probeCfg.port = 443;
        probeCfg.basePath = current.basePath;
        probeCfg.password = current.password;
        probeCfg.timeoutMillis = Math.min(current.timeoutMillis, 10000);
        probeCfg.pollingInterval = current.pollingInterval;
        probeCfg.allowSelfSignedCertificates = current.allowSelfSignedCertificates;
        probeCfg.sslCertificateFingerprint = current.sslCertificateFingerprint;

        try {
            RainbirdClient probeClient = createLocalClient(probeCfg);
            if (probeClient.checkReachable()) {
                logger.info(
                        "Rain-Bird Stick antwortet auf HTTPS (Port 443). Aktualisiere Konfiguration von Port 80 auf 443.");
                Configuration newConfig = new Configuration(config.getProperties());
                newConfig.put(CONFIG_PORT, Integer.valueOf(443));
                updateConfiguration(newConfig);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception probeEx) {
            logger.debug("HTTPS-Fallback-Probe auf Port 443 fehlgeschlagen, behalte Port 80 bei: {}",
                    probeEx.getMessage());
        }
    }

    private void persistObservedTlsFingerprintIfNeeded(Client activeClient) {
        if (fingerprintAutoPinAttempted) {
            return;
        }
        RainbirdConfiguration cfg = activeLocalConfiguration;
        if (cfg == null || !cfg.sslCertificateFingerprint.isEmpty() || !cfg.allowSelfSignedCertificates
                || cfg.password.isBlank()) {
            return;
        }
        String observed = activeClient.getObservedPeerFingerprint();
        if (observed == null || observed.isBlank()) {
            return;
        }
        fingerprintAutoPinAttempted = true;
        try {
            String normalized = RainbirdClient.normalizeFingerprint(observed);
            String encrypted = RainbirdFingerprintCrypto.encrypt(normalized, cfg.password);
            activeClient.activateObservedPin();
            cfg.sslCertificateFingerprint = normalized;
            Configuration updated = editConfiguration();
            updated.put(CONFIG_SSL_FINGERPRINT, encrypted);
            updateConfiguration(updated);
            logger.info(
                    "Rain Bird Bridge '{}': TLS-Zertifikats-Fingerprint (SHA-256) beim ersten Initialisieren verschlüsselt gespeichert (Stick-Bindung aktiv).",
                    getThing().getUID());
        } catch (RuntimeException e) {
            logger.debug("Konnte beobachteten TLS-Zertifikats-Fingerprint nicht persistieren: {}", e.getMessage(), e);
        }
    }

    private void rejectConfigurationUpdate(String parameterName, String defaultMessage, String messageKey,
            Object... content) {
        Bundle b = this.bundle;
        TranslationProvider tp = this.i18nProvider;
        if (b != null && tp != null) {
            throw new ConfigValidationException(b, tp,
                    List.of(new ConfigValidationMessage(parameterName, defaultMessage, messageKey, content)));
        }
    }

    private static boolean matchesExpectedPin(String candidateFp, String expectedPin,
            @Nullable String newPassword, @Nullable String oldPassword) {
        try {
            if (!RainbirdFingerprintCrypto.isEncrypted(candidateFp)) {
                return expectedPin.equals(RainbirdClient.normalizeFingerprint(candidateFp));
            }
            if (newPassword != null && !newPassword.isBlank()) {
                try {
                    if (expectedPin.equals(RainbirdFingerprintCrypto.decryptIfEncrypted(candidateFp, newPassword))) {
                        return true;
                    }
                } catch (IllegalArgumentException ignored) {
                    // Try previous password below
                }
            }
            if (oldPassword != null && !oldPassword.isBlank()) {
                return expectedPin.equals(RainbirdFingerprintCrypto.decryptIfEncrypted(candidateFp, oldPassword));
            }
            return false;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static @Nullable String resolveConfigString(Map<String, Object> effectiveParams,
            Map<String, Object> oldProps, String key) {
        return effectiveParams.containsKey(key) ? ConfigurationUtils.asString(effectiveParams.get(key))
                : ConfigurationUtils.asString(oldProps.get(key));
    }

    private static int resolveConfigInt(Map<String, Object> effectiveParams, Map<String, Object> oldProps,
            String key, int defaultValue) {
        return effectiveParams.containsKey(key) ? ConfigurationUtils.asInt(effectiveParams.get(key), defaultValue)
                : ConfigurationUtils.asInt(oldProps.get(key), defaultValue);
    }

    private static boolean isSslException(IOException e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SSLHandshakeException || cur instanceof SSLException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static List<String> describeConfigurationChanges(Map<String, Object> oldProps,
            Map<String, Object> newProps) {
        List<String> changes = new ArrayList<>();
        for (Map.Entry<String, Object> entry : newProps.entrySet()) {
            String key = entry.getKey();
            Object newVal = entry.getValue();
            Object oldVal = oldProps.get(key);
            if (configValuesEqual(oldVal, newVal)) {
                continue;
            }
            if (CONFIG_PASSWORD.equals(key)) {
                changes.add(key + ": *** (geändert)");
            } else if (CONFIG_SSL_FINGERPRINT.equals(key)) {
                boolean oldBlank = isBlankValue(oldVal);
                boolean newBlank = isBlankValue(newVal);
                if (oldBlank && !newBlank) {
                    changes.add(key + ": <leer> -> <gesetzt (verschlüsselt)>");
                } else if (!oldBlank && newBlank) {
                    changes.add(key + ": <gesetzt> -> <geleert>");
                } else {
                    changes.add(key + ": <geändert (verschlüsselt)>");
                }
            } else {
                changes.add(key + ": " + formatConfigValue(oldVal) + " -> " + formatConfigValue(newVal));
            }
        }
        return changes;
    }

    private static boolean configValuesEqual(@Nullable Object a, @Nullable Object b) {
        boolean aBlank = isBlankValue(a);
        boolean bBlank = isBlankValue(b);
        if (aBlank && bBlank) {
            return true;
        }
        if (aBlank || bBlank) {
            return false;
        }
        if (a instanceof Number && b instanceof Number) {
            try {
                return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
            } catch (NumberFormatException ignored) {
                // Fall back to string equality below
            }
        }
        return Objects.equals(String.valueOf(a).trim(), String.valueOf(b).trim());
    }

    private static boolean isBlankValue(@Nullable Object value) {
        return value == null || String.valueOf(value).trim().isEmpty();
    }

    private static String formatConfigValue(@Nullable Object value) {
        return isBlankValue(value) ? "<leer>" : String.valueOf(value).trim();
    }

    private static String buildFailureMessage(IOException e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SSLHandshakeException || cur instanceof SSLException) {
                String msg = cur.getMessage();
                if (msg != null && msg.toLowerCase(Locale.ROOT).contains("fingerprint mismatch")) {
                    return "TLS-Zertifikats-Fingerprint (SHA-256) stimmt nicht mit dem gespeicherten Wert überein ("
                            + e.getMessage()
                            + "). Bei einem Stick-Wechsel muss das Thing neu angelegt werden.";
                }
                return "HTTPS-Zertifikatsprüfung fehlgeschlagen (" + e.getMessage()
                        + "). Bitte Zertifikats-Fingerprint hinterlegen oder 'Selbstsignierte Zertifikate erlauben' aktivieren.";
            }
            cur = cur.getCause();
        }
        String msg = e.getMessage();
        return msg != null && !msg.isBlank() ? msg : e.getClass().getSimpleName();
    }

    private static boolean isDue(@Nullable Instant lastRun, Duration interval) {
        return lastRun == null || Instant.now().isAfter(lastRun.plus(interval));
    }

    protected void handlePollingResult(PollingResult state) {
        applyPollingState(state, true, true);
    }

    private void applyPollingState(PollingResult state, boolean updateScheduleSummary, boolean fromControllerPoll) {
        lastAppliedState = state;
        ControllerStatus controllerStatus = state.getControllerStatus();
        NetworkStatus networkStatus = controllerStatus.getNetworkStatus();
        updateState(CHANNEL_NETWORK_UP, networkStatus.isNetworkUp() ? OnOffType.ON : OnOffType.OFF);
        updateState(CHANNEL_INTERNET_UP, networkStatus.isInternetUp() ? OnOffType.ON : OnOffType.OFF);

        WifiStatus wifiStatus = controllerStatus.getWifiStatus();
        Integer wifiQuality = RainbirdChannelHelper.rssiToQualityPercent(wifiStatus.getRssi());
        updateState(CHANNEL_WIFI_SIGNAL,
                wifiQuality != null ? new QuantityType<>(wifiQuality.intValue(), Units.PERCENT) : UnDefType.UNDEF);
        String ssid = wifiStatus.getSsid();
        updateState(CHANNEL_WIFI_SSID, ssid != null && !ssid.isEmpty() ? new StringType(ssid) : UnDefType.NULL);
        String mac = wifiStatus.getMacAddress();
        updateState(CHANNEL_WIFI_MAC, mac != null && !mac.isEmpty() ? new StringType(mac) : UnDefType.NULL);

        if ((deviceId.isEmpty() || "controller".equals(deviceId)) && mac != null && !mac.isEmpty()) {
            deviceId = mac;
        }

        CombinedState combinedState = controllerStatus.getCombinedState();
        LocalDateTime ct = combinedState.getControllerTime();
        if (ct != null) {
            Instant controllerInstant = Objects.requireNonNull(ct.atZone(ZoneId.systemDefault()).toInstant());
            updateState(CHANNEL_CONTROLLER_TIME, new DateTimeType(controllerInstant));
        } else {
            updateState(CHANNEL_CONTROLLER_TIME, UnDefType.UNDEF);
        }
        Integer delaySetting = combinedState.getDelaySetting();
        updateState(CHANNEL_RAIN_DELAY,
                delaySetting != null ? new QuantityType<>(delaySetting.intValue(), Units.DAY) : UnDefType.UNDEF);
        Integer seasonalAdjust = combinedState.getSeasonalAdjust();
        updateState(CHANNEL_SEASONAL_ADJUST,
                seasonalAdjust != null ? new QuantityType<>(seasonalAdjust.intValue(), Units.PERCENT)
                        : UnDefType.UNDEF);

        ZoneStatus zoneStatus = state.getZoneStatus();
        Set<Integer> zoneNumbers = resolveZoneNumbers(zoneStatus);
        updateState(CHANNEL_ZONE_COUNT, new DecimalType(zoneNumbers.size()));
        updateZoneChannels(zoneNumbers);
        updateZoneChannelStates(zoneStatus, fromControllerPoll);

        ProgramStatus programStatus = state.getProgramStatus();
        updateState(CHANNEL_PROGRAM_COUNT, new DecimalType(programStatus.getProgramCount()));

        if (updateScheduleSummary) {
            List<String> summaries = programStatus.getSummaries();
            if (!summaries.isEmpty()) {
                cachedScheduleSummaries = summaries;
            }
            String summary = cachedScheduleSummaries.isEmpty() ? "" : String.join("\n", cachedScheduleSummaries);
            updateState(CHANNEL_SCHEDULE_SUMMARY, new StringType(summary));
        }

        updateState(CHANNEL_LAST_POLL, new DateTimeType(controllerStatus.getRefreshedAt()));
    }

    private void refreshThingProperties(Client activeClient, PollingResult state) throws InterruptedException {
        ModelAndVersion model = ensureModelInfo(activeClient);
        ControllerFirmwareVersion firmware = ensureControllerFirmware(activeClient);
        WifiStatus wifiStatus = state.getControllerStatus().getWifiStatus();
        ZipCodeInfo zipCode = ensureZipCode(activeClient);
        if (disposed || activeClient != client || Thread.currentThread().isInterrupted()) {
            return;
        }

        synchronized (propertiesLock) {
            Map<String, String> properties = new HashMap<>();
            Map<String, String> current = getThing().getProperties();
            if (current != null) {
                properties.putAll(current);
            }
            boolean changed = false;

            if (model != null) {
                changed |= applyProperty(properties, PROPERTY_CONTROLLER_MODEL, model.getModelName());
            }
            if (firmware != null) {
                changed |= applyProperty(properties, PROPERTY_CONTROLLER_FIRMWARE, firmware.asVersionString());
            }
            changed |= applyProperty(properties, PROPERTY_WIFI_FIRMWARE, wifiStatus.getFirmwareVersion());

            String zipCodeValue = zipCode != null ? zipCode.getCode() : null;
            changed |= applyProperty(properties, PROPERTY_ZIP_CODE, zipCodeValue);
            String countryValue = zipCode != null ? zipCode.getCountry() : null;
            changed |= applyProperty(properties, PROPERTY_COUNTRY, countryValue);
            if (properties.remove(LEGACY_PROPERTY_ZONE_DURATIONS) != null) {
                changed = true;
            }

            if (changed) {
                updateProperties(properties);
            }
        }

        if (!cloudMetadataLookupDone && Instant.now().isAfter(nextCloudRetry)) {
            scheduleCloudStationNameLookup(activeClient, zipCode, wifiStatus.getStickId(), wifiStatus.getMacAddress());
        }
    }

    private @Nullable ModelAndVersion ensureModelInfo(Client activeClient) throws InterruptedException {
        ModelAndVersion model = cachedModel;
        if (model != null) {
            return model;
        }
        if (Instant.now().isBefore(nextModelRetry)) {
            return null;
        }
        try {
            model = activeClient.getModelAndVersion();
            cachedModel = model;
            nextModelRetry = Instant.EPOCH;
            return model;
        } catch (IOException e) {
            nextModelRetry = Instant.now().plus(PROPERTY_RETRY_BACKOFF);
            logger.debug("Konnte das Rain-Bird-Modell nicht abrufen", e);
        }
        return null;
    }

    private @Nullable ControllerFirmwareVersion ensureControllerFirmware(Client activeClient)
            throws InterruptedException {
        ControllerFirmwareVersion firmware = cachedControllerFirmware;
        if (firmware != null) {
            return firmware;
        }
        if (Instant.now().isBefore(nextFirmwareRetry)) {
            return null;
        }
        try {
            firmware = activeClient.getControllerFirmwareVersion();
            cachedControllerFirmware = firmware;
            nextFirmwareRetry = Instant.EPOCH;
            return firmware;
        } catch (IOException e) {
            nextFirmwareRetry = Instant.now().plus(PROPERTY_RETRY_BACKOFF);
            logger.debug("Konnte die Controller-Firmware nicht abrufen", e);
        }
        return null;
    }

    private @Nullable ZipCodeInfo ensureZipCode(Client activeClient) throws InterruptedException {
        ZipCodeInfo info = cachedZipCode;
        if (info != null) {
            return info;
        }
        if (Instant.now().isBefore(nextZipRetry)) {
            return null;
        }
        try {
            info = activeClient.getZipCode();
            cachedZipCode = info;
            nextZipRetry = Instant.EPOCH;
            return info;
        } catch (IOException e) {
            nextZipRetry = Instant.now().plus(PROPERTY_RETRY_BACKOFF);
            logger.debug("Konnte die Standortinformationen nicht abrufen", e);
        }
        return null;
    }

    private void scheduleCloudStationNameLookup(Client activeClient, @Nullable ZipCodeInfo zipCode,
            @Nullable String wifiStickId, @Nullable String wifiMac) {
        if (zipCode == null) {
            return;
        }
        String stickId = wifiStickId != null && !wifiStickId.isBlank() ? wifiStickId : "";
        if (stickId.isBlank()) {
            stickId = (!deviceId.isBlank() && !"controller".equalsIgnoreCase(deviceId)) ? deviceId : "";
        }
        if (stickId.isBlank() && wifiMac != null) {
            stickId = wifiMac;
        }
        if (stickId.isBlank()) {
            return;
        }
        String zip = zipCode.getCode();
        String country = zipCode.getCountry();
        if (zip == null || zip.isBlank() || country == null || country.isBlank()) {
            return;
        }
        final String resolvedStickId = stickId;
        final String resolvedCountry = country;
        final String resolvedZip = zip;
        nextCloudRetry = Instant.now().plus(CLOUD_RETRY_BACKOFF);
        scheduler.execute(() -> {
            if (disposed || activeClient != client || Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                WeatherStatus weatherStatus = activeClient.getWeatherAndStatus(resolvedStickId, resolvedCountry,
                        resolvedZip);
                if (disposed || activeClient != client || weatherStatus == null) {
                    return;
                }
                String resolvedName = null;
                String controllerName = weatherStatus.getControllerName();
                if (controllerName != null && !controllerName.isBlank()) {
                    resolvedName = controllerName.trim();
                } else {
                    for (String value : weatherStatus.getCustomStationNames().values()) {
                        if (value != null && !value.isBlank()) {
                            resolvedName = value.trim();
                            break;
                        }
                    }
                }
                String resolvedCity = weatherStatus.getCity();
                if (resolvedCity != null && resolvedCity.isBlank()) {
                    resolvedCity = null;
                }
                cloudMetadataLookupDone = true;

                synchronized (propertiesLock) {
                    Map<String, String> properties = new HashMap<>();
                    Map<String, String> current = getThing().getProperties();
                    if (current != null) {
                        properties.putAll(current);
                    }
                    boolean propsChanged = false;
                    if (resolvedName != null) {
                        propsChanged |= applyProperty(properties, PROPERTY_CUSTOM_STATION_NAME, resolvedName);
                    } else if ("Unknown".equalsIgnoreCase(properties.get(PROPERTY_CUSTOM_STATION_NAME))) {
                        properties.remove(PROPERTY_CUSTOM_STATION_NAME);
                        propsChanged = true;
                    }
                    if (resolvedCity != null) {
                        propsChanged |= applyProperty(properties, PROPERTY_CITY, resolvedCity);
                    } else if ("Unknown".equalsIgnoreCase(properties.get(PROPERTY_CITY))) {
                        properties.remove(PROPERTY_CITY);
                        propsChanged = true;
                    }
                    if (propsChanged) {
                        updateProperties(properties);
                    }
                }

                if (resolvedName != null) {
                    logger.info("Rain Bird Bridge '{}': Cloud-Metadaten einmalig geladen (Stationsname='{}', Ort='{}')",
                            getThing().getUID(), resolvedName, resolvedCity != null ? resolvedCity : "-");
                } else if (resolvedCity != null) {
                    logger.info(
                            "Rain Bird Bridge '{}': Cloud-Metadaten einmalig geladen (Ort='{}', kein benutzerdefinierter Stationsname in der Rain Bird Cloud hinterlegt)",
                            getThing().getUID(), resolvedCity);
                } else {
                    logger.info(
                            "Rain Bird Bridge '{}': Cloud-Metadatenabruf abgeschlossen (keine benutzerdefinierten Stationsdaten in der Rain Bird Cloud hinterlegt)",
                            getThing().getUID());
                }
            } catch (IOException e) {
                logger.warn("Rain Bird Bridge '{}': Cloud-Metadatenabruf fehlgeschlagen: {}", getThing().getUID(),
                        e.getMessage());
                logger.debug("Details zum fehlgeschlagenen Cloud-Metadatenabruf", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static boolean hasMeaningfulProperty(@Nullable Map<String, String> properties, String key) {
        if (properties == null) {
            return false;
        }
        String value = properties.get(key);
        return value != null && !value.isBlank() && !"Unknown".equalsIgnoreCase(value.trim());
    }

    private boolean applyProperty(Map<String, String> properties, String key, @Nullable String value) {
        if (value == null) {
            if (properties.containsKey(key)) {
                properties.remove(key);
                return true;
            }
            return false;
        }
        return updateProperty(properties, key, value);
    }

    private boolean updateProperty(Map<String, String> properties, String key, String value) {
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            if (properties.containsKey(key)) {
                properties.remove(key);
                return true;
            }
            return false;
        }
        @Nullable
        String current = properties.get(key);
        if (trimmed.equals(current)) {
            return false;
        }
        properties.put(key, trimmed);
        return true;
    }

    private void enqueueCommand(boolean isStop, Runnable action) {
        synchronized (commandQueue) {
            if (disposed) {
                return;
            }
            if (isStop) {
                commandQueue.removeIf(cmd -> !cmd.isStop);
                commandQueue.addFirst(new QueuedCommand(true, action));
            } else {
                commandQueue.addLast(new QueuedCommand(false, action));
            }
            if (!commandWorkerRunning) {
                commandWorkerRunning = true;
                scheduler.execute(this::drainCommandQueue);
            }
        }
    }

    private void drainCommandQueue() {
        while (true) {
            QueuedCommand next;
            synchronized (commandQueue) {
                if (disposed || commandQueue.isEmpty()) {
                    commandWorkerRunning = false;
                    return;
                }
                next = commandQueue.pollFirst();
            }
            if (next != null) {
                try {
                    next.action.run();
                } catch (RuntimeException e) {
                    logger.warn("Unerwarteter Fehler bei Befehlsausführung", e);
                }
            }
        }
    }

    private void scheduleDelayedStatusPoll(long delayMillis) {
        synchronized (taskLock) {
            if (disposed) {
                return;
            }
            ScheduledFuture<?> previous = delayedRefreshTask;
            if (previous != null) {
                previous.cancel(false);
            }
            delayedRefreshTask = scheduler.schedule(this::pollStatusOnly, Math.max(0L, delayMillis),
                    TimeUnit.MILLISECONDS);
        }
    }

    private void handleProgramCommand(Command command) {
        if (!(command instanceof StringType)) {
            return;
        }

        String value = ((StringType) command).toString().trim().toUpperCase(Locale.ROOT);
        switch (value) {
            case "A":
                enqueueCommand(false, () -> executeProgramStart(0, "A"));
                break;
            case "B":
                enqueueCommand(false, () -> executeProgramStart(1, "B"));
                break;
            case "C":
                enqueueCommand(false, () -> executeProgramStart(2, "C"));
                break;
            case "D":
                enqueueCommand(false, () -> executeProgramStart(3, "D"));
                break;
            case "STOP":
                enqueueCommand(true, this::executeStopZones);
                break;
            default:
                logger.debug("Unbekannter Programm-Befehl: {}", value);
                break;
        }
    }

    private void executeProgramStart(int programIndex, String label) {
        if (disposed) {
            return;
        }
        Client activeClient = client;
        if (activeClient == null) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "Client nicht verfügbar");
            return;
        }
        RainbirdCommandResult result = activeClient.runProgram(programIndex);
        if (result.isSuccess()) {
            stopCountdown();
        } else {
            String details = result.formatError("Programmbefehl " + label + " fehlgeschlagen");
            logger.warn("{}", details);
            if (result.isCommunicationError()) {
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, details);
            }
        }
        scheduleDelayedStatusPoll(COMMAND_REFRESH_DELAY_MS);
    }

    private void handleManualZoneCommand(Command command) {
        if (!(command instanceof StringType)) {
            return;
        }

        String value = ((StringType) command).toString().trim().toUpperCase(Locale.ROOT);
        if (value.startsWith("ZONE") && value.endsWith("_ON")) {
            int zone = RainbirdChannelHelper.parseZoneNumberFromCommand(value);
            if (isKnownOrValidZone(zone)) {
                enqueueCommand(false, () -> executeStartZone(zone));
            } else {
                logger.debug("Ungültige oder unbekannte Zone im Befehl: {}", value);
            }
        } else if (value.startsWith("ZONE") && value.endsWith("_OFF")) {
            enqueueCommand(true, this::executeStopZones);
        }
    }

    private boolean isKnownOrValidZone(int zone) {
        if (zone <= 0) {
            return false;
        }
        Set<Integer> zones = knownZoneNumbers;
        return zones.isEmpty() || RainbirdChannelHelper.containsZone(zones, zone);
    }

    private Set<Integer> resolveZoneNumbers(ZoneStatus status) {
        Set<Integer> available = status.getAvailableZones();
        if (!available.isEmpty()) {
            TreeSet<Integer> sorted = new TreeSet<>();
            for (Integer z : available) {
                if (z != null && z.intValue() > 0) {
                    sorted.add(z);
                }
            }
            if (!sorted.isEmpty()) {
                return sorted;
            }
        }
        int slots = status.getSlotCount();
        if (slots > 0) {
            return RainbirdChannelHelper.contiguousZoneSet(slots);
        }
        return Set.of();
    }

    private void handleZoneActiveCommand(ChannelUID channelUID, Command command) {
        Integer zoneIndex = RainbirdChannelHelper.parseZoneIndex(channelUID.getId(), CHANNEL_ZONE_ACTIVE_PREFIX);
        if (zoneIndex == null) {
            return;
        }

        if (!(command instanceof OnOffType)) {
            return;
        }

        int zoneNumber = zoneIndex.intValue();
        if (command == OnOffType.ON) {
            if (!isKnownOrValidZone(zoneNumber)) {
                logger.debug("Ignoriere Startbefehl für unbekannte Zone {}", zoneIndex);
                return;
            }
            enqueueCommand(false, () -> executeStartZone(zoneNumber));
        } else if (command == OnOffType.OFF) {
            enqueueCommand(true, this::executeStopZones);
        }
    }

    private void executeStartZone(int zoneNumber) {
        if (disposed) {
            return;
        }
        Client activeClient = client;
        if (activeClient == null) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "Client nicht verfügbar");
            return;
        }
        int duration = RainbirdChannelHelper.sanitizeDurationMinutes(
                zoneDurationsMinutes.getOrDefault(Integer.valueOf(zoneNumber),
                        Integer.valueOf(DEFAULT_MANUAL_DURATION_MINUTES)).intValue());
        zoneDurationsMinutes.put(Integer.valueOf(zoneNumber), Integer.valueOf(duration));

        RainbirdCommandResult result = activeClient.runStation(zoneNumber, duration);
        if (disposed) {
            return;
        }
        if (result.isSuccess()) {
            int durationSeconds = duration * 60;
            int previousZone = startCountdownFromCommand(zoneNumber, durationSeconds);
            if (previousZone > 0 && previousZone != zoneNumber) {
                updateState(CHANNEL_ZONE_ACTIVE_PREFIX + previousZone, OnOffType.OFF);
                updateState(CHANNEL_ZONE_REMAINING_PREFIX + previousZone, new DecimalType(0));
            }
            updateState(CHANNEL_ZONE_ACTIVE_PREFIX + zoneNumber, OnOffType.ON);
            updateState(CHANNEL_ZONE_REMAINING_PREFIX + zoneNumber, new DecimalType(durationSeconds));
            updateState(CHANNEL_ACTIVE_STATION, new DecimalType(zoneNumber));
        } else {
            stopCountdownIfZone(zoneNumber);
            updateState(CHANNEL_ZONE_ACTIVE_PREFIX + zoneNumber, UnDefType.UNDEF);
            updateState(CHANNEL_ZONE_REMAINING_PREFIX + zoneNumber, UnDefType.UNDEF);
            String details = result.formatError("Zonenstart für Zone " + zoneNumber + " fehlgeschlagen");
            logger.warn("{}", details);
            if (result.isCommunicationError()) {
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, details);
            }
        }
        scheduleDelayedStatusPoll(COMMAND_REFRESH_DELAY_MS);
    }

    private void executeStopZones() {
        if (disposed) {
            return;
        }
        Client activeClient = client;
        if (activeClient == null) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "Client nicht verfügbar");
            return;
        }

        RainbirdCommandResult result = activeClient.stopAllZones();
        if (disposed) {
            return;
        }
        Collection<Integer> zonesToUpdate = knownZoneNumbers;
        if (result.isSuccess()) {
            stopCountdown();
            for (Integer zone : zonesToUpdate) {
                int z = zone.intValue();
                updateState(CHANNEL_ZONE_ACTIVE_PREFIX + z, OnOffType.OFF);
                updateState(CHANNEL_ZONE_REMAINING_PREFIX + z, new DecimalType(0));
            }
            updateState(CHANNEL_ACTIVE_STATION, new DecimalType(0));
        } else {
            stopCountdown();
            for (Integer zone : zonesToUpdate) {
                int z = zone.intValue();
                updateState(CHANNEL_ZONE_ACTIVE_PREFIX + z, UnDefType.UNDEF);
                updateState(CHANNEL_ZONE_REMAINING_PREFIX + z, UnDefType.UNDEF);
            }
            updateState(CHANNEL_ACTIVE_STATION, UnDefType.UNDEF);
            String details = result.formatError("Zonenstopp fehlgeschlagen");
            logger.warn("{}", details);
            if (result.isCommunicationError()) {
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, details);
            }
        }
        scheduleDelayedStatusPoll(COMMAND_REFRESH_DELAY_MS);
    }

    private void handleZoneDurationCommand(ChannelUID channelUID, Command command) {
        Integer zoneIndex = RainbirdChannelHelper.parseZoneIndex(channelUID.getId(), CHANNEL_ZONE_DURATION_PREFIX);
        if (zoneIndex == null) {
            return;
        }

        int minutes = RainbirdChannelHelper.extractDurationMinutes(command);
        if (minutes <= 0) {
            return;
        }
        int sanitized = RainbirdChannelHelper.sanitizeDurationMinutes(minutes);
        zoneDurationsMinutes.put(zoneIndex, Integer.valueOf(sanitized));
        updateState(channelUID.getId(), new DecimalType(sanitized * 60));
    }

    private void publishDurationState(int zoneIndex) {
        zoneDurationsMinutes.putIfAbsent(Integer.valueOf(zoneIndex), Integer.valueOf(DEFAULT_MANUAL_DURATION_MINUTES));
        Integer duration = zoneDurationsMinutes.get(Integer.valueOf(zoneIndex));
        if (duration != null) {
            updateState(CHANNEL_ZONE_DURATION_PREFIX + zoneIndex, new DecimalType(duration.intValue() * 60));
        }
    }

    private synchronized void updateZoneChannels(Set<Integer> zoneNumbers) {
        Set<Integer> targetZones = new TreeSet<>(zoneNumbers);
        zoneDurationsMinutes.keySet().removeIf(index -> !targetZones.contains(index));
        boolean needsUpdate = !targetZones.equals(knownZoneNumbers)
                || RainbirdChannelHelper.hasMismatchedDynamicChannels(getThing(), targetZones);
        if (needsUpdate) {
            if (rebuildDynamicZoneChannels(targetZones)) {
                knownZoneNumbers = Set.copyOf(targetZones);
            }
        } else {
            knownZoneNumbers = Set.copyOf(targetZones);
        }
        ensureDefaultZoneDurations(targetZones);
    }

    private void ensureDefaultZoneDurations(Set<Integer> zoneNumbers) {
        for (Integer zone : zoneNumbers) {
            publishDurationState(zone.intValue());
        }
    }

    private boolean rebuildDynamicZoneChannels(Set<Integer> zoneNumbers) {
        List<Channel> updatedChannels = RainbirdChannelHelper.buildUpdatedChannels(getThing(), zoneNumbers,
                this::resolveDynamicChannelLabel);
        ThingBuilder builder = editThing();
        builder.withChannels(updatedChannels);
        updateThing(builder.build());
        return true;
    }

    private String resolveDynamicChannelLabel(String channelTypeId, Integer zone) {
        TranslationProvider tp = this.i18nProvider;
        Bundle b = this.bundle;
        if (tp != null && b != null) {
            LocaleProvider lp = this.localeProvider;
            Locale locale = lp != null ? lp.getLocale() : Locale.getDefault();
            String key = "channel.rainbird." + channelTypeId + ".label";
            String localized = tp.getText(b, key, null, locale, zone);
            if (localized != null && !localized.isBlank()) {
                return localized;
            }
        }
        return switch (channelTypeId) {
            case CHANNEL_TYPE_ZONE_ACTIVE -> "Zone " + zone + " Active";
            case CHANNEL_TYPE_ZONE_DURATION -> "Zone " + zone + " Duration";
            case CHANNEL_TYPE_ZONE_REMAINING -> "Zone " + zone + " Remaining";
            default -> "Zone " + zone;
        };
    }

    private void handleRefreshCommand(String channelId) {
        if (CHANNEL_PROGRAM_SELECTOR.equals(channelId) || CHANNEL_MANUAL_ZONE_SELECTOR.equals(channelId)) {
            return;
        }
        if (channelId.startsWith(CHANNEL_ZONE_DURATION_PREFIX)) {
            Integer zoneIndex = RainbirdChannelHelper.parseZoneIndex(channelId, CHANNEL_ZONE_DURATION_PREFIX);
            if (zoneIndex != null && isKnownOrValidZone(zoneIndex.intValue())) {
                publishDurationState(zoneIndex.intValue());
            }
            return;
        }

        PollingResult snapshot = lastAppliedState;
        if (snapshot == null) {
            scheduleDelayedStatusPoll(0L);
            return;
        }

        ControllerStatus controllerStatus = snapshot.getControllerStatus();
        switch (channelId) {
            case CHANNEL_NETWORK_UP ->
                updateState(CHANNEL_NETWORK_UP,
                        controllerStatus.getNetworkStatus().isNetworkUp() ? OnOffType.ON : OnOffType.OFF);
            case CHANNEL_INTERNET_UP ->
                updateState(CHANNEL_INTERNET_UP,
                        controllerStatus.getNetworkStatus().isInternetUp() ? OnOffType.ON : OnOffType.OFF);
            case CHANNEL_WIFI_SIGNAL -> {
                Integer wifiQuality = RainbirdChannelHelper.rssiToQualityPercent(
                        controllerStatus.getWifiStatus().getRssi());
                updateState(CHANNEL_WIFI_SIGNAL,
                        wifiQuality != null ? new QuantityType<>(wifiQuality.intValue(), Units.PERCENT)
                                : UnDefType.UNDEF);
            }
            case CHANNEL_WIFI_SSID -> {
                String ssid = controllerStatus.getWifiStatus().getSsid();
                updateState(CHANNEL_WIFI_SSID,
                        ssid != null && !ssid.isEmpty() ? new StringType(ssid) : UnDefType.NULL);
            }
            case CHANNEL_WIFI_MAC -> {
                String mac = controllerStatus.getWifiStatus().getMacAddress();
                updateState(CHANNEL_WIFI_MAC,
                        mac != null && !mac.isEmpty() ? new StringType(mac) : UnDefType.NULL);
            }
            case CHANNEL_CONTROLLER_TIME -> {
                LocalDateTime ct = controllerStatus.getCombinedState().getControllerTime();
                if (ct != null) {
                    Instant controllerInstant = Objects.requireNonNull(ct.atZone(ZoneId.systemDefault()).toInstant());
                    updateState(CHANNEL_CONTROLLER_TIME, new DateTimeType(controllerInstant));
                } else {
                    updateState(CHANNEL_CONTROLLER_TIME, UnDefType.UNDEF);
                }
            }
            case CHANNEL_RAIN_DELAY -> {
                Integer delaySetting = controllerStatus.getCombinedState().getDelaySetting();
                updateState(CHANNEL_RAIN_DELAY,
                        delaySetting != null ? new QuantityType<>(delaySetting.intValue(), Units.DAY)
                                : UnDefType.UNDEF);
            }
            case CHANNEL_SEASONAL_ADJUST -> {
                Integer seasonalAdjust = controllerStatus.getCombinedState().getSeasonalAdjust();
                updateState(CHANNEL_SEASONAL_ADJUST,
                        seasonalAdjust != null ? new QuantityType<>(seasonalAdjust.intValue(), Units.PERCENT)
                                : UnDefType.UNDEF);
            }
            case CHANNEL_ZONE_COUNT ->
                updateState(CHANNEL_ZONE_COUNT, new DecimalType(resolveZoneNumbers(snapshot.getZoneStatus()).size()));
            case CHANNEL_PROGRAM_COUNT ->
                updateState(CHANNEL_PROGRAM_COUNT, new DecimalType(snapshot.getProgramStatus().getProgramCount()));
            case CHANNEL_SCHEDULE_SUMMARY -> {
                String summary = cachedScheduleSummaries.isEmpty() ? "" : String.join("\n", cachedScheduleSummaries);
                updateState(CHANNEL_SCHEDULE_SUMMARY, new StringType(summary));
            }
            case CHANNEL_LAST_POLL ->
                updateState(CHANNEL_LAST_POLL, new DateTimeType(controllerStatus.getRefreshedAt()));
            case CHANNEL_ACTIVE_STATION -> {
                EffectiveZoneState ez = resolveNonPollZoneState(snapshot.getZoneStatus(), knownZoneNumbers);
                updateState(CHANNEL_ACTIVE_STATION, new DecimalType(ez.activeZone));
            }
            default -> {
                if (channelId.startsWith(CHANNEL_ZONE_ACTIVE_PREFIX)) {
                    Integer zoneIndex = RainbirdChannelHelper.parseZoneIndex(channelId, CHANNEL_ZONE_ACTIVE_PREFIX);
                    Set<Integer> zones = knownZoneNumbers;
                    if (zoneIndex != null && zones.contains(zoneIndex)) {
                        EffectiveZoneState ez = resolveNonPollZoneState(snapshot.getZoneStatus(), zones);
                        updateState(channelId, zoneIndex.intValue() == ez.activeZone ? OnOffType.ON : OnOffType.OFF);
                    }
                } else if (channelId.startsWith(CHANNEL_ZONE_REMAINING_PREFIX)) {
                    Integer zoneIndex = RainbirdChannelHelper.parseZoneIndex(channelId, CHANNEL_ZONE_REMAINING_PREFIX);
                    Set<Integer> zones = knownZoneNumbers;
                    if (zoneIndex != null && zones.contains(zoneIndex)) {
                        EffectiveZoneState ez = resolveNonPollZoneState(snapshot.getZoneStatus(), zones);
                        int seconds = zoneIndex.intValue() == ez.activeZone ? ez.remainingSeconds : 0;
                        updateState(channelId, new DecimalType(seconds));
                    }
                }
            }
        }
    }

    private EffectiveZoneState resolveNonPollZoneState(ZoneStatus zoneStatus, Set<Integer> zones) {
        CountdownSnapshot live = getCountdownSnapshot();
        if (live != null && zones.contains(Integer.valueOf(live.zone))) {
            return new EffectiveZoneState(live.zone, live.remainingSeconds);
        }
        int active = zoneStatus.getActiveZone();
        int remaining = active > 0 ? Math.max(0, zoneStatus.getRemainingRuntime()) : 0;
        return new EffectiveZoneState(active, remaining);
    }

    private void updateZoneChannelStates(ZoneStatus zoneStatus, boolean fromControllerPoll) {
        Set<Integer> zones = knownZoneNumbers;
        int effectiveActiveZone;
        int effectiveRemaining;

        if (fromControllerPoll) {
            int polledActiveZone = zoneStatus.getActiveZone();
            int polledRemaining = Math.max(0, zoneStatus.getRemainingRuntime());
            effectiveActiveZone = polledActiveZone;
            if (polledActiveZone > 0 && zones.contains(Integer.valueOf(polledActiveZone)) && polledRemaining > 0) {
                effectiveRemaining = syncCountdownFromPoll(polledActiveZone, polledRemaining);
            } else {
                stopCountdown();
                effectiveRemaining = 0;
            }
        } else {
            EffectiveZoneState ez = resolveNonPollZoneState(zoneStatus, zones);
            effectiveActiveZone = ez.activeZone;
            effectiveRemaining = ez.remainingSeconds;
        }

        for (Integer zoneObj : zones) {
            int zone = zoneObj.intValue();
            boolean active = zone == effectiveActiveZone;
            updateState(CHANNEL_ZONE_ACTIVE_PREFIX + zone, active ? OnOffType.ON : OnOffType.OFF);
            int seconds = active ? effectiveRemaining : 0;
            updateState(CHANNEL_ZONE_REMAINING_PREFIX + zone, new DecimalType(seconds));
        }
        updateState(CHANNEL_ACTIVE_STATION, new DecimalType(effectiveActiveZone));
    }

    private int startCountdownFromCommand(int zoneNumber, int durationSeconds) {
        synchronized (countdownLock) {
            if (disposed || zoneNumber <= 0 || durationSeconds <= 0) {
                stopCountdownLocked();
                return 0;
            }
            int previousZone = countdownZone;
            long now = currentTimeNanos();
            countdownZone = zoneNumber;
            countdownEndNanos = now + (long) durationSeconds * 1_000_000_000L;
            countdownLastReportedByController = durationSeconds;
            countdownLastPublishedSeconds = durationSeconds;
            scheduleCountdownTaskLocked(now);
            return previousZone;
        }
    }

    private int syncCountdownFromPoll(int activeZone, int reportedSeconds) {
        synchronized (countdownLock) {
            if (disposed || activeZone <= 0 || reportedSeconds <= 0) {
                stopCountdownLocked();
                return 0;
            }
            long now = currentTimeNanos();
            ScheduledFuture<?> existing = countdownTask;
            if (existing == null || existing.isCancelled() || existing.isDone() || countdownZone != activeZone
                    || countdownEndNanos <= 0L) {
                countdownZone = activeZone;
                countdownEndNanos = now + (long) reportedSeconds * 1_000_000_000L;
                countdownLastReportedByController = reportedSeconds;
                countdownLastPublishedSeconds = reportedSeconds;
                scheduleCountdownTaskLocked(now);
                return reportedSeconds;
            }

            int localRemaining = computeRemainingSecondsLocked(now);
            int prevReported = countdownLastReportedByController;
            countdownLastReportedByController = reportedSeconds;

            boolean reanchor;
            if (reportedSeconds < localRemaining) {
                reanchor = true;
            } else if (prevReported > 0 && reportedSeconds > prevReported) {
                reanchor = true;
            } else if (reportedSeconds == prevReported) {
                reanchor = (reportedSeconds - localRemaining) > COARSE_STEP_TOLERANCE_SECONDS;
            } else {
                reanchor = (reportedSeconds - localRemaining) > MINOR_JITTER_TOLERANCE_SECONDS;
            }

            if (reanchor) {
                countdownEndNanos = now + (long) reportedSeconds * 1_000_000_000L;
                countdownLastPublishedSeconds = reportedSeconds;
                scheduleCountdownTaskLocked(now);
                return reportedSeconds;
            }
            countdownLastPublishedSeconds = localRemaining;
            return localRemaining;
        }
    }

    private void tickZoneCountdown() {
        if (disposed) {
            stopCountdown();
            return;
        }
        int zone;
        int remaining;
        boolean shouldPublishRemaining;
        boolean reachedZero;
        synchronized (countdownLock) {
            if (disposed || countdownTask == null || countdownZone <= 0) {
                return;
            }
            long now = currentTimeNanos();
            zone = countdownZone;
            remaining = computeRemainingSecondsLocked(now);
            reachedZero = remaining <= 0;
            if (reachedZero) {
                shouldPublishRemaining = remaining != countdownLastPublishedSeconds;
                stopCountdownLocked();
            } else {
                long tickMs = getCountdownTickIntervalMillis();
                if (tickMs <= 0L) {
                    shouldPublishRemaining = false;
                    scheduleCountdownTaskLocked(now);
                } else {
                    shouldPublishRemaining = remaining != countdownLastPublishedSeconds;
                    if (shouldPublishRemaining) {
                        countdownLastPublishedSeconds = remaining;
                    }
                    long remainingNanos = Math.max(0L, countdownEndNanos - now);
                    if (remainingNanos < tickMs * 1_000_000L) {
                        scheduleCountdownTaskLocked(now);
                    }
                }
            }
        }
        if (shouldPublishRemaining && !disposed) {
            updateState(CHANNEL_ZONE_REMAINING_PREFIX + zone, new DecimalType(remaining));
        }
        if (reachedZero && !disposed) {
            scheduleDelayedStatusPoll(getCountdownEndPollDelayMillis());
        }
    }

    private void scheduleCountdownTaskLocked(long nowNanos) {
        ScheduledFuture<?> previous = countdownTask;
        if (previous != null) {
            previous.cancel(false);
            countdownTask = null;
        }
        if (disposed) {
            return;
        }
        long remainingNanos = Math.max(0L, countdownEndNanos - nowNanos);
        long tickMs = getCountdownTickIntervalMillis();
        if (tickMs <= 0L || remainingNanos < tickMs * 1_000_000L) {
            long delayMs = computeOneShotDelayMillis(remainingNanos);
            countdownTask = scheduler.schedule(this::tickZoneCountdown, delayMs, TimeUnit.MILLISECONDS);
        } else {
            long periodMs = Math.max(10L, tickMs);
            countdownTask = scheduler.scheduleAtFixedRate(this::tickZoneCountdown, periodMs, periodMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    private void stopCountdown() {
        synchronized (countdownLock) {
            stopCountdownLocked();
        }
    }

    private void stopCountdownIfZone(int zoneNumber) {
        synchronized (countdownLock) {
            if (countdownZone == zoneNumber) {
                stopCountdownLocked();
            }
        }
    }

    private void stopCountdownLocked() {
        ScheduledFuture<?> task = countdownTask;
        if (task != null) {
            task.cancel(false);
            countdownTask = null;
        }
        countdownZone = 0;
        countdownEndNanos = 0L;
        countdownLastPublishedSeconds = -1;
        countdownLastReportedByController = -1;
    }

    private @Nullable CountdownSnapshot getCountdownSnapshot() {
        synchronized (countdownLock) {
            ScheduledFuture<?> task = countdownTask;
            if (task == null || task.isCancelled() || task.isDone() || countdownZone <= 0) {
                return null;
            }
            return new CountdownSnapshot(countdownZone, computeRemainingSecondsLocked(currentTimeNanos()));
        }
    }

    private int computeRemainingSecondsLocked(long nowNanos) {
        long remainingNanos = countdownEndNanos - nowNanos;
        if (remainingNanos <= 0L) {
            return 0;
        }
        long roundedSeconds = (remainingNanos + 500_000_000L) / 1_000_000_000L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, roundedSeconds));
    }

    private RainbirdConfiguration createConfiguration(String hostConfig, int configuredPort,
            @Nullable String password, int pollingInterval, int timeout) {
        return createConfiguration(hostConfig, configuredPort, password, pollingInterval, timeout, false, null, false);
    }

    private RainbirdConfiguration createConfiguration(String hostConfig, int configuredPort,
            @Nullable String password, int pollingInterval, int timeout, boolean allowSelfSignedCertificates,
            @Nullable String sslCertificateFingerprint, boolean cloudMode) {
        RainbirdConfiguration raw = new RainbirdConfiguration();
        raw.host = hostConfig.trim();
        raw.port = configuredPort;
        raw.password = password != null ? password : "";
        raw.pollingInterval = pollingInterval;
        raw.timeoutMillis = Math.max(1000, timeout);
        raw.allowSelfSignedCertificates = allowSelfSignedCertificates;
        raw.sslCertificateFingerprint = RainbirdFingerprintCrypto.decryptIfEncrypted(sslCertificateFingerprint,
                raw.password);
        raw.cloudMode = cloudMode;

        URI resolved = RainbirdClient.resolveEndpoint(raw);
        raw.scheme = resolved.getScheme() != null ? resolved.getScheme() : "https";
        raw.host = resolved.getHost() != null ? resolved.getHost() : raw.host;
        raw.port = resolved.getPort() > 0 ? resolved.getPort() : ("https".equalsIgnoreCase(raw.scheme) ? 443 : 80);
        raw.basePath = resolved.getPath() != null && !resolved.getPath().isBlank() ? resolved.getPath() : "/stick";

        return raw;
    }

    private RainbirdConfiguration createCloudConfiguration(int timeout) {
        RainbirdConfiguration cloud = new RainbirdConfiguration();
        cloud.scheme = "https";
        cloud.host = "rdz-rbcloud.rainbird.com";
        cloud.basePath = "/phone-api";
        cloud.port = 443;
        cloud.timeoutMillis = Math.max(1000, timeout);
        cloud.password = "";
        cloud.allowSelfSignedCertificates = false;
        cloud.sslCertificateFingerprint = RainbirdClient.RAINBIRD_CLOUD_CERT_SHA256;
        cloud.cloudMode = true;
        return cloud;
    }

    private static final class EffectiveZoneState {
        final int activeZone;
        final int remainingSeconds;

        EffectiveZoneState(int activeZone, int remainingSeconds) {
            this.activeZone = activeZone;
            this.remainingSeconds = remainingSeconds;
        }
    }

    private static final class CountdownSnapshot {
        final int zone;
        final int remainingSeconds;

        CountdownSnapshot(int zone, int remainingSeconds) {
            this.zone = zone;
            this.remainingSeconds = remainingSeconds;
        }
    }

    private static final class QueuedCommand {
        final boolean isStop;
        final Runnable action;

        QueuedCommand(boolean isStop, Runnable action) {
            this.isStop = isStop;
            this.action = action;
        }
    }

    public static class Client {
        private final RainbirdClient localClient;
        private final @Nullable RainbirdClient cloudClient;
        private volatile @Nullable PollingResult lastResult;

        Client(RainbirdClient localClient, @Nullable RainbirdClient cloudClient) {
            this.localClient = localClient;
            this.cloudClient = cloudClient;
        }

        public PollingResult poll() throws IOException, InterruptedException {
            PollingResult result = localClient.poll();
            lastResult = result;
            return result;
        }

        public PollingResult pollStatus(boolean refreshStationsAndSettings) throws IOException, InterruptedException {
            PollingResult result = localClient.pollStatus(refreshStationsAndSettings);
            lastResult = result;
            return result;
        }

        public List<String> fetchScheduleSummaries(int programCount, Set<Integer> activeZones, int slotCount)
                throws IOException, InterruptedException {
            return localClient.fetchScheduleSummaries(programCount, activeZones, slotCount);
        }

        public @Nullable PollingResult getLastResult() {
            return lastResult;
        }

        public RainbirdCommandResult runProgram(int programIndex) {
            return localClient.runProgram(programIndex);
        }

        public RainbirdCommandResult stopAllZones() {
            return localClient.stopAllZones();
        }

        public RainbirdCommandResult runStation(int zoneNumber, int durationMinutes) {
            return localClient.runStation(zoneNumber, durationMinutes);
        }

        public ModelAndVersion getModelAndVersion() throws IOException, InterruptedException {
            return localClient.getModelAndVersion();
        }

        public ControllerFirmwareVersion getControllerFirmwareVersion() throws IOException, InterruptedException {
            return localClient.getControllerFirmwareVersion();
        }

        public ZipCodeInfo getZipCode() throws IOException, InterruptedException {
            return localClient.getZipCode();
        }

        public @Nullable String getObservedPeerFingerprint() {
            return localClient.getObservedPeerFingerprint();
        }

        public boolean activateObservedPin() {
            return localClient.activateObservedPin();
        }

        public @Nullable WeatherStatus getWeatherAndStatus(String stickId, String country, String zipCode)
                throws IOException, InterruptedException {
            RainbirdClient cloud = cloudClient;
            if (cloud == null) {
                return null;
            }
            return cloud.getWeatherAndStatus(stickId, country, zipCode);
        }
    }
}