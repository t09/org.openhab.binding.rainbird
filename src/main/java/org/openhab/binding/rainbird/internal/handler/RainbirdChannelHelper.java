package org.openhab.binding.rainbird.internal.handler;

import static org.openhab.binding.rainbird.internal.RainbirdBindingConstants.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.Command;

/**
 * Utility-Klasse zur Verwaltung und Erstellung dynamischer Zonen-Kanäle für das RainBird Bridge Handler.
 */
@NonNullByDefault
public class RainbirdChannelHelper {

    private static final String LEGACY_CHANNEL_ZONE_END_TIME_PREFIX = "zoneEndTime";

    private RainbirdChannelHelper() {
        // Utility class
    }

    public static boolean isDynamicZoneChannel(String channelId) {
        return channelId.startsWith(CHANNEL_ZONE_ACTIVE_PREFIX)
                || channelId.startsWith(CHANNEL_ZONE_DURATION_PREFIX)
                || channelId.startsWith(CHANNEL_ZONE_REMAINING_PREFIX);
    }

    public static @Nullable Integer parseZoneIndex(String channelId, String prefix) {
        if (!channelId.startsWith(prefix)) {
            return null;
        }
        try {
            return Integer.valueOf(channelId.substring(prefix.length()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static boolean isValidZoneIndex(@Nullable Integer zoneIndex, int expectedZoneCount) {
        if (zoneIndex == null) {
            return false;
        }
        int index = zoneIndex.intValue();
        return index > 0 && index <= expectedZoneCount;
    }

    public static boolean isValidZoneIndex(@Nullable Integer zoneIndex, Set<Integer> expectedZones) {
        return zoneIndex != null && expectedZones.contains(zoneIndex);
    }

    public static Set<Integer> contiguousZoneSet(int zoneCount) {
        Set<Integer> zones = new LinkedHashSet<>();
        for (int i = 1; i <= zoneCount; i++) {
            zones.add(Integer.valueOf(i));
        }
        return zones;
    }

    public static boolean hasMismatchedDynamicChannels(Thing thing, int expectedZoneCount) {
        return hasMismatchedDynamicChannels(thing, contiguousZoneSet(expectedZoneCount));
    }

    public static boolean hasMismatchedDynamicChannels(Thing thing, Set<Integer> expectedZones) {
        List<Channel> channels = thing.getChannels();
        for (Channel channel : channels) {
            String channelId = channel.getUID().getId();
            if (channelId.startsWith(CHANNEL_ZONE_ACTIVE_PREFIX)) {
                if (!isValidZoneIndex(parseZoneIndex(channelId, CHANNEL_ZONE_ACTIVE_PREFIX), expectedZones)
                        || !isCompatibleDynamicChannel(channel, CHANNEL_TYPE_ZONE_ACTIVE, "Switch")) {
                    return true;
                }
            } else if (channelId.startsWith(CHANNEL_ZONE_DURATION_PREFIX)) {
                if (!isValidZoneIndex(parseZoneIndex(channelId, CHANNEL_ZONE_DURATION_PREFIX), expectedZones)
                        || !isCompatibleDynamicChannel(channel, CHANNEL_TYPE_ZONE_DURATION, "Number")) {
                    return true;
                }
            } else if (channelId.startsWith(CHANNEL_ZONE_REMAINING_PREFIX)) {
                if (!isValidZoneIndex(parseZoneIndex(channelId, CHANNEL_ZONE_REMAINING_PREFIX), expectedZones)
                        || !isCompatibleDynamicChannel(channel, CHANNEL_TYPE_ZONE_REMAINING, "Number")) {
                    return true;
                }
            } else if (channelId.startsWith(LEGACY_CHANNEL_ZONE_END_TIME_PREFIX)) {
                return true;
            }
        }

        for (Integer zoneObj : expectedZones) {
            int zone = zoneObj.intValue();
            if (!containsChannel(channels, CHANNEL_ZONE_ACTIVE_PREFIX + zone)
                    || !containsChannel(channels, CHANNEL_ZONE_DURATION_PREFIX + zone)
                    || !containsChannel(channels, CHANNEL_ZONE_REMAINING_PREFIX + zone)) {
                return true;
            }
        }

        return false;
    }

    public static List<Channel> buildUpdatedChannels(Thing thing, int zoneCount) {
        return buildUpdatedChannels(thing, contiguousZoneSet(zoneCount), null);
    }

    public static List<Channel> buildUpdatedChannels(Thing thing, Set<Integer> zoneNumbers) {
        return buildUpdatedChannels(thing, zoneNumbers, null);
    }

    public static List<Channel> buildUpdatedChannels(Thing thing, Set<Integer> zoneNumbers,
            @Nullable BiFunction<String, Integer, String> labelResolver) {
        ThingUID thingUID = thing.getUID();
        List<Channel> existingChannels = thing.getChannels();
        List<Channel> updatedChannels = new ArrayList<>();
        Map<String, Channel> existingDynamic = new LinkedHashMap<>();

        for (Channel channel : existingChannels) {
            String channelId = channel.getUID().getId();
            if (channelId.startsWith(LEGACY_CHANNEL_ZONE_END_TIME_PREFIX)) {
                continue;
            }
            if (!isDynamicZoneChannel(channelId)) {
                updatedChannels.add(channel);
            } else {
                existingDynamic.put(channelId, channel);
            }
        }

        for (Integer zoneObj : new TreeSet<>(zoneNumbers)) {
            int zone = zoneObj.intValue();
            if (zone <= 0) {
                continue;
            }
            updatedChannels.add(resolveOrCreateZoneChannel(thingUID, existingDynamic,
                    CHANNEL_ZONE_ACTIVE_PREFIX + zone, CHANNEL_TYPE_ZONE_ACTIVE, "Switch",
                    resolveLabel(labelResolver, CHANNEL_TYPE_ZONE_ACTIVE, zone, "Zone " + zone + " Active"),
                    Set.of("Switch")));
            updatedChannels.add(resolveOrCreateZoneChannel(thingUID, existingDynamic,
                    CHANNEL_ZONE_DURATION_PREFIX + zone, CHANNEL_TYPE_ZONE_DURATION, "Number",
                    resolveLabel(labelResolver, CHANNEL_TYPE_ZONE_DURATION, zone, "Zone " + zone + " Duration"),
                    Set.of("Setpoint", "Duration")));
            updatedChannels.add(resolveOrCreateZoneChannel(thingUID, existingDynamic,
                    CHANNEL_ZONE_REMAINING_PREFIX + zone, CHANNEL_TYPE_ZONE_REMAINING, "Number",
                    resolveLabel(labelResolver, CHANNEL_TYPE_ZONE_REMAINING, zone, "Zone " + zone + " Remaining"),
                    Set.of("Status", "Duration")));
        }

        return updatedChannels;
    }

    private static String resolveLabel(@Nullable BiFunction<String, Integer, String> labelResolver,
            String channelTypeId, int zone, String fallback) {
        if (labelResolver == null) {
            return fallback;
        }
        String resolved = labelResolver.apply(channelTypeId, Integer.valueOf(zone));
        return (resolved != null && !resolved.isBlank()) ? resolved : fallback;
    }

    private static Channel resolveOrCreateZoneChannel(ThingUID thingUID, Map<String, Channel> existingDynamic,
            String channelId, String channelTypeId, String itemType, String label, Set<String> tags) {
        Channel existing = existingDynamic.get(channelId);
        if (existing != null && isCompatibleDynamicChannel(existing, channelTypeId, itemType)) {
            return existing;
        }
        return createZoneChannel(thingUID, channelId, channelTypeId, itemType, label, tags);
    }

    private static boolean isCompatibleDynamicChannel(Channel channel, String expectedTypeId,
            String expectedItemType) {
        ChannelTypeUID typeUID = channel.getChannelTypeUID();
        if (typeUID == null || !BINDING_ID.equals(typeUID.getBindingId())
                || !expectedTypeId.equals(typeUID.getId())) {
            return false;
        }
        String acceptedItemType = channel.getAcceptedItemType();
        return expectedItemType.equals(acceptedItemType);
    }

    private static boolean containsChannel(List<Channel> channels, String channelId) {
        for (Channel channel : channels) {
            if (channelId.equals(channel.getUID().getId())) {
                return true;
            }
        }
        return false;
    }

    private static Channel createZoneChannel(ThingUID thingUID, String channelId, String channelTypeId,
            String itemType, String label, Set<String> tags) {
        ChannelUID channelUID = new ChannelUID(thingUID, channelId);
        ChannelTypeUID channelTypeUID = new ChannelTypeUID(BINDING_ID, channelTypeId);

        return ChannelBuilder.create(channelUID, itemType).withType(channelTypeUID).withLabel(label)
                .withDefaultTags(tags).build();
    }

    public static int extractDurationMinutes(Command command) {
        if (command instanceof QuantityType<?> quantity) {
            try {
                QuantityType<?> seconds = quantity.toUnit(Units.SECOND);
                if (seconds == null) {
                    return -1;
                }
                return secondsToMinutesCeiling(seconds.doubleValue());
            } catch (IllegalArgumentException e) {
                return -1;
            }
        }
        if (command instanceof DecimalType decimal) {
            return secondsToMinutesCeiling(decimal.doubleValue());
        }
        return -1;
    }

    public static int secondsToMinutesCeiling(int seconds) {
        return secondsToMinutesCeiling((double) seconds);
    }

    public static int secondsToMinutesCeiling(double seconds) {
        if (!Double.isFinite(seconds) || seconds <= 0.0) {
            return 0;
        }
        return (int) Math.ceil(seconds / 60.0);
    }

    public static int sanitizeDurationMinutes(int minutes) {
        return sanitizeDurationMinutes(minutes, DEFAULT_MANUAL_DURATION_MINUTES, MAX_MANUAL_DURATION_MINUTES);
    }

    public static int sanitizeDurationMinutes(int minutes, int defaultMinutes, int maxMinutes) {
        if (minutes <= 0) {
            return defaultMinutes;
        }
        return Math.max(MIN_MANUAL_DURATION_MINUTES, Math.min(maxMinutes, minutes));
    }

    public static int parseZoneNumberFromCommand(String command) {
        int start = command.indexOf('E') + 1;
        int end = command.indexOf('_', start);
        if (start <= 0 || end <= start) {
            return -1;
        }
        try {
            return Integer.parseInt(command.substring(start, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Convert controller RSSI (dBm) to a 0..100 % Wi-Fi signal quality value.
     */
    public static @Nullable Integer rssiToQualityPercent(@Nullable Integer rssi) {
        if (rssi == null) {
            return null;
        }
        int value = rssi.intValue();
        if (value == 0) {
            return null;
        }
        if (value < 0) {
            return Integer.valueOf(Math.max(0, Math.min(100, 2 * (value + 100))));
        }
        if (value <= 100) {
            return Integer.valueOf(value);
        }
        return null;
    }

    public static boolean containsZone(Collection<Integer> zones, int zone) {
        return zones.contains(Integer.valueOf(zone));
    }
}
