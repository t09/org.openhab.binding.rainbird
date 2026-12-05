package org.openhab.binding.rainbird.internal.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;

/**
 * Verifiziert das Parsing von Programmen und Zeitplänen.
 */
@NonNullByDefault
class RainbirdScheduleParserTest {

    @Test
    void parseScheduleProducesSummaries() throws IOException {
        List<String> responses = List.of(
                "A0000000000400",
                "A000106A0601006401",
                "A000117F0300002D00",
                "A00012000300006400",
                "A0006000F0FFFFFFFFFFFF",
                "A000610168FFFFFFFFFFFF",
                "A00062FFFFFFFFFFFFFFFF",
                "A00080001900010000001400020000",
                "A00081000700030000001400040000",
                "A00082000A00060000000000000000",
                "B0000064",
                "B0010050",
                "B0020050",
                "0131");

        RainbirdScheduleParser parser = new RainbirdScheduleParser(3, Objects.requireNonNull(Set.of(1, 2, 3, 4, 5, 6)));
        for (String response : responses) {
            parser.accept(response);
        }
        List<String> summaries = parser.buildSummaries();
        assertEquals(3, summaries.size());
        assertEquals("Program A: Starts 04:00; Zones 1=25m, 2=20m, 3=7m, 4=20m, 5=10m",
                Objects.requireNonNull(summaries.get(0)));
        assertEquals("Program B: Starts 06:00; Zones 1=1m, 2=2m, 3=3m, 4=4m, 5=6m",
                Objects.requireNonNull(summaries.get(1)));
        assertEquals("Program C: No starts; No zones", Objects.requireNonNull(summaries.get(2)));
    }

    @Test
    void parseScheduleZones33To64AndProgramDAreNotDroppedByBitmaskCollision() throws IOException {
        List<String> responses = List.of(
                "A000106A0601006401",
                "A000136A0601006401",
                "A0006001E0FFFFFFFFFFFF",
                "A000630212FFFFFFFFFFFF",
                // Page 0x10 (subcommand 0x90) -> Zones 33 & 34 across 4 programs (A..D)
                "A00090000F000000000005000A000000000008",
                // Page 0x1F (subcommand 0x9F) -> Zones 63 & 64 across 4 programs (A..D)
                "A0009F0014000000000000000000000000000C");

        RainbirdScheduleParser parser = new RainbirdScheduleParser(4,
                Objects.requireNonNull(Set.of(33, 34, 63, 64)));
        for (String response : responses) {
            parser.accept(response);
        }
        List<String> summaries = parser.buildSummaries();
        assertEquals(4, summaries.size());
        assertEquals("Program A: Starts 08:00; Zones 33=15m, 34=10m, 63=20m",
                Objects.requireNonNull(summaries.get(0)));
        assertEquals("Program D: Starts 08:50; Zones 33=5m, 34=8m, 64=12m",
                Objects.requireNonNull(summaries.get(3)));
    }

    @Test
    void invalidHexInScheduleThrowsIoException() {
        RainbirdScheduleParser parser = new RainbirdScheduleParser(3, Objects.requireNonNull(Set.of(1, 2)));
        assertThrows(IOException.class, () -> parser.accept("A000GG"));
        assertThrows(IOException.class, () -> parser.accept("A00060ZZZZ"));
        assertThrows(IOException.class, () -> parser.accept("A00080ZZZZ0001"));
    }
}
