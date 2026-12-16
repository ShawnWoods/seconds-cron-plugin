package io.jenkins.plugins.secondscron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.scheduler.Hash;
import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SecondsFieldTest {

    private static final Hash SEEDED = Hash.from("folder/seeded-job");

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
                "5         | 5",
                "0         | 0",
                "59        | 59",
                "07        | 7",
                "0,30      | 0 30",
                "10-12     | 10 11 12",
                "0-59/20   | 0 20 40",
                "50-59/4   | 50 54 58",
                "*/15      | 0 15 30 45",
                "*/60      | 0",
                "H         | 0",
                "H/1       | 0",
                "H/20      | 0 20 40",
                "H(10-19)  | 10",
                "H(10-19)/5| 10 15",
                "1,2-3,*/30| 0 1 2 3 30",
            })
    void parsesEveryTermFormWithZeroHash(String field, String expectedSeconds) {
        assertEquals(bits(expectedSeconds), SecondsField.parse(field, Hash.zero()));
    }

    @Test
    void parsesStarAsEverySecond() {
        assertEquals((1L << 60) - 1, SecondsField.parse("*", Hash.zero()));
    }

    @Test
    void seededHashPicksOneSecondInsideItsRange() {
        long bits = SecondsField.parse("H(10-19)", SEEDED);

        assertEquals(1, Long.bitCount(bits));
        assertSecondsWithin(bits, 10, 19);
    }

    @Test
    void seededHashWithStepKeepsTheStepInsideItsRange() {
        long bits = SecondsField.parse("H(30-39)/5", SEEDED);

        assertEquals(2, Long.bitCount(bits));
        assertSecondsWithin(bits, 30, 39);
        int first = Long.numberOfTrailingZeros(bits);
        assertEquals(1L << (first + 5), bits & ~(1L << first));
    }

    @Test
    void seededHashOverTheWholeMinuteSpreadsTheStepEvenly() {
        long bits = SecondsField.parse("H/15", SEEDED);

        assertEquals(4, Long.bitCount(bits));
        assertTrue(Long.numberOfTrailingZeros(bits) < 15);
    }

    @Test
    void sameSeedYieldsTheSameSeconds() {
        assertEquals(
                SecondsField.parse("H", Hash.from("folder/seeded-job")),
                SecondsField.parse("H", Hash.from("folder/seeded-job")));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "60          | 60 is an invalid value. Must be within 0 and 59",
                "5-70        | 70 is an invalid value. Must be within 0 and 59",
                "30-10       | You mean 10-30?",
                "0-10/0      | step must be positive, but found 0",
                "*/0         | step must be positive, but found 0",
                "H/0         | step must be positive, but found 0",
                "H/61        | 61 is an invalid value. Must be within 1 and 60",
                "H(0-9)/11   | 11 is an invalid value. Must be within 1 and 10",
                "H(20-10)    | You mean 10-20?",
                "H(0-60)     | 60 is an invalid value. Must be within 0 and 59",
                "-1          | Invalid seconds expression \"-1\"",
                "5/2         | Invalid seconds expression \"5/2\"",
                "1-2-3       | Invalid seconds expression \"1-2-3\"",
                "1,          | Invalid seconds expression \"\"",
                "L           | Invalid seconds expression \"L\"",
                "?           | Invalid seconds expression \"?\"",
                "9999999999  | Invalid seconds expression \"9999999999\"",
            })
    void rejectsInvalidTerms(String field, String expectedMessage) {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> SecondsField.parse(field, Hash.zero()));
        assertEquals(expectedMessage, e.getMessage());
    }

    private static long bits(String seconds) {
        return Arrays.stream(seconds.split(" "))
                .mapToInt(Integer::parseInt)
                .mapToLong(second -> 1L << second)
                .reduce(0, (a, b) -> a | b);
    }

    private static void assertSecondsWithin(long bits, int first, int last) {
        assertTrue(Long.numberOfTrailingZeros(bits) >= first, () -> Long.toBinaryString(bits));
        assertTrue(63 - Long.numberOfLeadingZeros(bits) <= last, () -> Long.toBinaryString(bits));
    }
}
