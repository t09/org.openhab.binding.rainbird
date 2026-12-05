package org.openhab.binding.rainbird.internal;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.thing.ThingTypeUID;

/**
 * Binding-weite Konstanten.
 */
@NonNullByDefault
public final class RainbirdBindingConstants {

    private RainbirdBindingConstants() {
    }

    // -----------------------------------------------------------------------
    // IDs
    // -----------------------------------------------------------------------
    public static final String BINDING_ID = "rainbird";

    // Bridge
    public static final String BRIDGE_ID = "bridge";

    // ThingTypeUIDs
    public static final ThingTypeUID BRIDGE_TYPE_UID = new ThingTypeUID(BINDING_ID, BRIDGE_ID);

    // Channel IDs (müssen zu channel-types.xml passen)
    public static final String CHANNEL_NETWORK_UP = "networkUp";
    public static final String CHANNEL_INTERNET_UP = "internetUp";
    public static final String CHANNEL_WIFI_SIGNAL = "wifiSignal";
    public static final String CHANNEL_WIFI_SSID = "wifiSsid";
    public static final String CHANNEL_WIFI_MAC = "wifiMac";
    public static final String CHANNEL_ZONE_COUNT = "zoneCount";
    public static final String CHANNEL_PROGRAM_COUNT = "programCount";
    public static final String CHANNEL_SCHEDULE_SUMMARY = "scheduleSummary";
    public static final String CHANNEL_PROGRAM_SELECTOR = "programSelector";
    public static final String CHANNEL_MANUAL_ZONE_SELECTOR = "manualZoneSelector";
    public static final String CHANNEL_CONTROLLER_TIME = "controllerTime";
    public static final String CHANNEL_RAIN_DELAY = "rainDelay";
    public static final String CHANNEL_SEASONAL_ADJUST = "seasonalAdjust";
    public static final String CHANNEL_ACTIVE_STATION = "activeStation";
    public static final String CHANNEL_LAST_POLL = "lastPoll";

    // Dynamic zone channel prefixes (bridge channels)
    public static final String CHANNEL_ZONE_ACTIVE_PREFIX = "zoneActive";
    public static final String CHANNEL_ZONE_DURATION_PREFIX = "zoneDuration";
    public static final String CHANNEL_ZONE_REMAINING_PREFIX = "zoneRemaining";

    public static final String CHANNEL_TYPE_ZONE_ACTIVE = "zoneActive";
    public static final String CHANNEL_TYPE_ZONE_DURATION = "zoneDuration";
    public static final String CHANNEL_TYPE_ZONE_REMAINING = "zoneRemaining";

    // Config-Parameter (müssen zu thing-types.xml passen)
    public static final String CONFIG_HOST = "host";
    public static final String CONFIG_PORT = "port";
    public static final String CONFIG_PASSWORD = "password";
    public static final String CONFIG_REFRESH = "refresh";
    public static final String CONFIG_COUNTDOWN_INTERVAL = "countdownInterval";
    public static final String CONFIG_TIMEOUT = "timeout";

    public static final String CONFIG_DEVICE_ID = "deviceId";
    public static final String CONFIG_ALLOW_SELF_SIGNED = "allowSelfSignedCertificates";
    public static final String CONFIG_SSL_FINGERPRINT = "sslCertificateFingerprint";

    // Unified manual duration limits (minutes; max 99 min = 5940 s in channel-types.xml)
    public static final int DEFAULT_MANUAL_DURATION_MINUTES = 5;
    public static final int MIN_MANUAL_DURATION_MINUTES = 1;
    public static final int MAX_MANUAL_DURATION_MINUTES = 99;

    // Thing property names
    public static final String PROPERTY_CONTROLLER_MODEL = "controller.model";
    public static final String PROPERTY_CONTROLLER_FIRMWARE = "controller.firmware";
    public static final String PROPERTY_WIFI_FIRMWARE = "wifi.firmware";
    public static final String PROPERTY_CUSTOM_STATION_NAME = "controller.customStationName";
    public static final String PROPERTY_CITY = "controller.city";
    public static final String PROPERTY_ZIP_CODE = "controller.zipCode";
    public static final String PROPERTY_COUNTRY = "controller.country";
}
