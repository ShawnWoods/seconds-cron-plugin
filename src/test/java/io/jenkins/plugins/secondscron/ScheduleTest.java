package io.jenkins.plugins.secondscron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.scheduler.Hash;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ScheduleTest {

    private static final long SECOND = 1000L;
    private static final long MINUTE = 60 * SECOND;
    private static final long HOUR = 60 * MINUTE;

    private static Locale defaultLocale;

    @BeforeAll
    static void useEnglishMessages() {
        defaultLocale = Locale.getDefault();
        Locale.setDefault(Locale.ENGLISH);
    }

    @AfterAll
    static void restoreLocale() {
        Locale.setDefault(defaultLocale);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "*/15 * * * * *  | 2026-01-15T10:20:31     | 2026-01-15T10:20:45",
                "*/15 * * * * *  | 2026-01-15T10:20:50     | 2026-01-15T10:21:00",
                "* * * * * *     | 2026-01-15T10:20:31.250 | 2026-01-15T10:20:32",
                "10 30 * * * *   | 2026-01-15T10:20:00     | 2026-01-15T10:30:10",
                "5 0 * * * *     | 2026-01-15T10:20:00     | 2026-01-15T11:00:05",
                "10 * 10 * * *   | 2026-01-15T10:59:30     | 2026-01-16T10:00:10",
                "0 0 0 * * *     | 2026-01-15T23:59:59.500 | 2026-01-16T00:00:00",
                "0 0 0 1 * *     | 2026-01-15T10:20:00     | 2026-02-01T00:00:00",
                "45 15 8 * * 1-5 | 2026-01-16T09:00:00     | 2026-01-19T08:15:45",
                "0 0 12 * * 7    | 2026-01-15T10:20:00     | 2026-01-18T12:00:00",
            })
    void findsTheNextFireTime(String spec, String after, String expected) {
        assertNextFireTime(spec, after, expected);
    }

    @Test
    void instantExactlyOnAFireTimeReturnsTheFollowingOne() {
        assertNextFireTime("*/15 * * * * *", "2026-01-15T10:20:15", "2026-01-15T10:20:30");
        assertNextFireTime("*/15 * * * * *", "2026-01-15T10:20:14.999", "2026-01-15T10:20:15");
    }

    @Test
    void firesWithinIncludesTheEndOfTheIntervalButNotItsStart() {
        Schedule schedule = Schedule.parse("0 * * * * *", null);
        long minute = at("2026-01-15T10:20:00");

        assertTrue(schedule.firesWithin(minute - SECOND, minute));
        assertFalse(schedule.firesWithin(minute, minute + MINUTE - SECOND));
    }

    @Test
    void earliestEntryWins() {
        assertNextFireTime("0 0 12 * * *\n30 20 10 * * *\n0 21 10 * * *", "2026-01-15T10:20:00", "2026-01-15T10:20:30");
    }

    @Test
    void ignoresCommentsAndBlankLines() {
        assertNextFireTime("# a comment\n\n   \n15 * * * * *\r\n", "2026-01-15T10:20:00", "2026-01-15T10:20:15");
    }

    @Test
    void timezoneLineAppliesToAllEntries() {
        Schedule schedule = Schedule.parse("TZ=Asia/Tokyo\n0 0 9 * * *", null);

        OptionalLong next =
                schedule.nextFireTimeAfter(Instant.parse("2026-01-14T12:00:00Z").toEpochMilli());

        assertEquals(OptionalLong.of(Instant.parse("2026-01-15T00:00:00Z").toEpochMilli()), next);
        assertEquals(ZoneId.of("Asia/Tokyo"), schedule.getZone());
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "America/Chicago     | 0 0 */2 * * * | 2026-03-08T06:00:01Z | 2026-03-08T09:00:00Z",
                "Europe/Berlin       | 0 0 2,14 * * * | 2026-03-29T00:30:00Z | 2026-03-29T12:00:00Z",
                "America/New_York    | 0 */5 * * * * | 2026-11-01T04:55:00Z | 2026-11-01T05:00:00Z",
                "America/New_York    | 0 */5 * * * * | 2026-11-01T05:55:00Z | 2026-11-01T06:00:00Z",
                "America/New_York    | 0 30 1 * * *  | 2026-11-01T05:30:00Z | 2026-11-01T06:30:00Z",
                "Australia/Lord_Howe | 0 0 * * * *   | 2026-04-04T14:00:00Z | 2026-04-04T15:30:00Z",
                "Australia/Lord_Howe | 0 0 * * * *   | 2026-04-04T14:30:00Z | 2026-04-04T15:30:00Z",
            })
    void followsWallClockTimeAcrossDaylightSavingChanges(String zone, String entry, String after, String expected) {
        Schedule schedule = Schedule.parse("TZ=" + zone + "\n" + entry, null);

        OptionalLong next = schedule.nextFireTimeAfter(Instant.parse(after).toEpochMilli());

        assertEquals(OptionalLong.of(Instant.parse(expected).toEpochMilli()), next, () -> entry + " after " + after);
    }

    @Test
    void aliasFiresHourlyAtTheHashedSecond() {
        Hash draws = Hash.from("folder/job");
        long second = draws.next(60);
        long minute = draws.next(60);
        Schedule schedule = Schedule.parse("@hourly", Hash.from("folder/job"));

        long first = schedule.nextFireTimeAfter(at("2026-01-15T09:59:59.999")).orElseThrow();

        assertEquals(at("2026-01-15T10:00:00") + minute * MINUTE + second * SECOND, first);
        assertEquals(OptionalLong.of(first + HOUR), schedule.nextFireTimeAfter(first));
    }

    @Test
    void emptySpecHasNoEntries() {
        Schedule schedule = Schedule.parse("# nothing here\n", null);

        assertTrue(schedule.isEmpty());
        assertTrue(schedule.nextFireTimeAfter(0).isEmpty());
    }

    @Test
    void impossibleDateNeverFires() {
        Schedule schedule = Schedule.parse("0 0 0 31 2 *", null);

        assertFalse(schedule.isEmpty());
        assertTrue(schedule.nextFireTimeAfter(at("2026-01-15T10:20:00")).isEmpty());
    }

    @Test
    void secondsErrorNamesTheLine() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> Schedule.parse("0 * * * * *\n\n61 * * * * *", null));

        assertTrue(e.getMessage().contains("line 3"), e.getMessage());
        assertTrue(e.getMessage().contains("61 is an invalid value"), e.getMessage());
    }

    @Test
    void coreFieldErrorNamesTheLine() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> Schedule.parse("# header\n0 * * * 13 *", null));

        assertTrue(
                e.getMessage().startsWith("Invalid input on line 2 \"0 * * * 13 *\": 13 is an invalid value"),
                e.getMessage());
    }

    @Test
    void fiveFieldLineExplainsThatSecondsComeFirst() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> Schedule.parse("H * * * *", null));

        assertTrue(e.getMessage().contains("line 1"), e.getMessage());
        assertTrue(e.getMessage().contains("Expected 6 fields"), e.getMessage());
        assertTrue(e.getMessage().contains("found 5"), e.getMessage());
        assertTrue(e.getMessage().contains("The first field is the second"), e.getMessage());
    }

    @Test
    void rejectsAnInvalidTimezone() {
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class, () -> Schedule.parse("TZ=Mars/Olympus\n0 * * * * *", null));

        assertEquals("Invalid or unsupported time zone \"Mars/Olympus\"", e.getMessage());
    }

    @Test
    void hashedFieldsAreStablePerJobName() {
        long after = at("2026-01-15T10:20:00");

        OptionalLong first =
                Schedule.parse("H H * * * *", Hash.from("folder/job")).nextFireTimeAfter(after);
        OptionalLong second =
                Schedule.parse("H H * * * *", Hash.from("folder/job")).nextFireTimeAfter(after);

        assertTrue(first.isPresent());
        assertEquals(first, second);
    }

    @Test
    void hashIsConsumedInReadingOrderWithTheSecondsFieldFirst() {
        Hash draws = Hash.from("folder/job");
        long firstSecond = draws.next(60);
        long firstMinute = draws.next(60);
        long secondSecond = draws.next(60);
        long secondMinute = draws.next(60);
        long hour = at("2026-01-15T10:00:00");
        List<Long> expected = List.of(
                        hour + firstMinute * MINUTE + firstSecond * SECOND,
                        hour + secondMinute * MINUTE + secondSecond * SECOND)
                .stream()
                .sorted()
                .toList();
        Schedule schedule = Schedule.parse("H H * * * *\nH H * * * *", Hash.from("folder/job"));

        long first = schedule.nextFireTimeAfter(hour - 1).orElseThrow();
        long second = schedule.nextFireTimeAfter(first).orElseThrow();

        assertEquals(expected, List.of(first, second));
    }

    private static void assertNextFireTime(String spec, String after, String expected) {
        OptionalLong next = Schedule.parse(spec, null).nextFireTimeAfter(at(after));

        assertEquals(OptionalLong.of(at(expected)), next, () -> spec + " after " + after);
    }

    private static long at(String localDateTime) {
        return LocalDateTime.parse(localDateTime)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli();
    }
}
