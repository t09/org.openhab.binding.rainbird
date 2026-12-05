package org.openhab.binding.rainbird.internal.handler;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.thing.type.ChannelTypeUID;

/**
 * Tests for {@link RainbirdChannelHelper}.
 */
class RainbirdChannelHelperTest {

    @Test
    void testIsDynamicZoneChannel() {
        assertTrue(RainbirdChannelHelper.isDynamicZoneChannel("zoneActive1"));
        assertTrue(RainbirdChannelHelper.isDynamicZoneChannel("zoneDuration2"));
        assertTrue(RainbirdChannelHelper.isDynamicZoneChannel("zoneRemaining3"));
        assertFalse(RainbirdChannelHelper.isDynamicZoneChannel("zoneEndTime4"));
        assertFalse(RainbirdChannelHelper.isDynamicZoneChannel("wifiSignal"));
        assertFalse(RainbirdChannelHelper.isDynamicZoneChannel("networkUp"));
    }

    @Test
    void testParseZoneIndex() {
        assertEquals(1, RainbirdChannelHelper.parseZoneIndex("zoneActive1", "zoneActive"));
        assertEquals(12, RainbirdChannelHelper.parseZoneIndex("zoneDuration12", "zoneDuration"));
        assertNull(RainbirdChannelHelper.parseZoneIndex("zoneActiveabc", "zoneActive"));
        assertNull(RainbirdChannelHelper.parseZoneIndex("otherPrefix1", "zoneActive"));
    }

    @Test
    void testIsValidZoneIndex() {
        assertTrue(RainbirdChannelHelper.isValidZoneIndex(1, 6));
        assertTrue(RainbirdChannelHelper.isValidZoneIndex(6, 6));
        assertFalse(RainbirdChannelHelper.isValidZoneIndex(0, 6));
        assertFalse(RainbirdChannelHelper.isValidZoneIndex(7, 6));
        assertFalse(RainbirdChannelHelper.isValidZoneIndex(null, 6));
        assertTrue(RainbirdChannelHelper.isValidZoneIndex(3, Set.of(1, 3)));
        assertFalse(RainbirdChannelHelper.isValidZoneIndex(2, Set.of(1, 3)));
    }

    @Test
    void testSecondsToMinutesCeiling() {
        assertEquals(0, RainbirdChannelHelper.secondsToMinutesCeiling(0));
        assertEquals(1, RainbirdChannelHelper.secondsToMinutesCeiling(1));
        assertEquals(1, RainbirdChannelHelper.secondsToMinutesCeiling(60));
        assertEquals(2, RainbirdChannelHelper.secondsToMinutesCeiling(61));
        assertEquals(5, RainbirdChannelHelper.secondsToMinutesCeiling(300));
        assertEquals(1, RainbirdChannelHelper.secondsToMinutesCeiling(0.5));
        assertEquals(2, RainbirdChannelHelper.secondsToMinutesCeiling(60.5));
    }

    @Test
    void testSanitizeDurationMinutes() {
        assertEquals(5, RainbirdChannelHelper.sanitizeDurationMinutes(0, 5, 99));
        assertEquals(5, RainbirdChannelHelper.sanitizeDurationMinutes(-10, 5, 99));
        assertEquals(1, RainbirdChannelHelper.sanitizeDurationMinutes(1, 5, 99));
        assertEquals(99, RainbirdChannelHelper.sanitizeDurationMinutes(150, 5, 99));
        assertEquals(99, RainbirdChannelHelper.sanitizeDurationMinutes(100));
    }

    @Test
    void testParseZoneNumberFromCommand() {
        assertEquals(1, RainbirdChannelHelper.parseZoneNumberFromCommand("ZONE1_ON"));
        assertEquals(4, RainbirdChannelHelper.parseZoneNumberFromCommand("ZONE4_OFF"));
        assertEquals(-1, RainbirdChannelHelper.parseZoneNumberFromCommand("INVALID"));
    }

    @Test
    void testExtractDurationMinutes() {
        assertEquals(5, RainbirdChannelHelper.extractDurationMinutes(new DecimalType(300)));
        assertEquals(2, RainbirdChannelHelper.extractDurationMinutes(new DecimalType(90)));
        assertEquals(0, RainbirdChannelHelper.extractDurationMinutes(new DecimalType(0)));
        assertEquals(1, RainbirdChannelHelper.extractDurationMinutes(new DecimalType("0.5")));
        assertEquals(2, RainbirdChannelHelper.extractDurationMinutes(new DecimalType("60.5")));

        assertEquals(5, RainbirdChannelHelper.extractDurationMinutes(new QuantityType<>(5, Units.MINUTE)));
        assertEquals(2, RainbirdChannelHelper.extractDurationMinutes(new QuantityType<>(60.5, Units.SECOND)));
        assertEquals(1, RainbirdChannelHelper.extractDurationMinutes(new QuantityType<>(0.5, Units.SECOND)));
        assertEquals(-1, RainbirdChannelHelper.extractDurationMinutes(new QuantityType<>(5, Units.PERCENT)));
        assertEquals(-1, RainbirdChannelHelper.extractDurationMinutes(new QuantityType<>(5, SIUnits.METRE)));
    }

    @Test
    void testBuildUpdatedChannelsPreservesCustomizationsAndHandlesGaps() {
        ThingUID uid = new ThingUID("rainbird:bridge:test");
        Channel customDuration = ChannelBuilder.create(new ChannelUID(uid, "zoneDuration1"), "Number")
                .withType(new ChannelTypeUID("rainbird", "zoneDuration")).withLabel("Mein Garten")
                .withConfiguration(new Configuration(Map.of("custom", "value"))).build();
        Channel obsoleteZone2 = ChannelBuilder.create(new ChannelUID(uid, "zoneActive2"), "Switch")
                .withType(new ChannelTypeUID("rainbird", "zoneActive")).withLabel("Zone 2 Active").build();
        Channel legacyEndTime1 = ChannelBuilder.create(new ChannelUID(uid, "zoneEndTime1"), "DateTime")
                .withType(new ChannelTypeUID("rainbird", "zoneEndTime")).withLabel("Zone 1 End Time").build();
        Thing thing = ThingBuilder.create(new ThingTypeUID("rainbird", "bridge"), uid)
                .withChannel(customDuration).withChannel(obsoleteZone2).withChannel(legacyEndTime1).build();

        assertTrue(RainbirdChannelHelper.hasMismatchedDynamicChannels(thing, Set.of(1, 3)));

        List<Channel> rebuilt = RainbirdChannelHelper.buildUpdatedChannels(thing, Set.of(1, 3));
        List<String> ids = rebuilt.stream().map(c -> c.getUID().getId()).toList();
        assertEquals(List.of("zoneActive1", "zoneDuration1", "zoneRemaining1",
                "zoneActive3", "zoneDuration3", "zoneRemaining3"), ids);

        Channel preserved = rebuilt.stream().filter(c -> "zoneDuration1".equals(c.getUID().getId())).findFirst()
                .orElseThrow();
        assertEquals("Mein Garten", preserved.getLabel());
        assertEquals("value", preserved.getConfiguration().get("custom"));

        Thing updatedThing = ThingBuilder.create(new ThingTypeUID("rainbird", "bridge"), uid).withChannels(rebuilt)
                .build();
        assertFalse(RainbirdChannelHelper.hasMismatchedDynamicChannels(updatedThing, Set.of(1, 3)));
    }

    @Test
    void testRssiToQualityPercent() {
        assertNull(RainbirdChannelHelper.rssiToQualityPercent(null));
        assertNull(RainbirdChannelHelper.rssiToQualityPercent(0));
        assertEquals(0, RainbirdChannelHelper.rssiToQualityPercent(-100));
        assertEquals(82, RainbirdChannelHelper.rssiToQualityPercent(-59));
        assertEquals(100, RainbirdChannelHelper.rssiToQualityPercent(-50));
        assertEquals(100, RainbirdChannelHelper.rssiToQualityPercent(-30));
        assertEquals(65, RainbirdChannelHelper.rssiToQualityPercent(65));
        assertNull(RainbirdChannelHelper.rssiToQualityPercent(150));
    }
}
