package io.jenkins.plugins.secondscron;

import hudson.scheduler.Hash;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses the seconds field of a schedule entry into a bit mask with one bit per second of the minute. */
final class SecondsField {

    private static final int FIRST_SECOND = 0;
    private static final int LAST_SECOND = 59;

    private static final int NO_STEP = 1;
    private static final String TERM_SEPARATOR = ",";
    private static final String NUMBER = "(\\d{1,9})";
    private static final String STEP = "(?:/" + NUMBER + ")?";
    private static final Pattern RANGE = Pattern.compile(NUMBER + "(?:-" + NUMBER + STEP + ")?");
    private static final Pattern EVERY = Pattern.compile("\\*" + STEP);
    private static final Pattern HASHED = Pattern.compile("H(?:\\(" + NUMBER + "-" + NUMBER + "\\))?" + STEP);

    private SecondsField() {}

    static long parse(String field, Hash hash) {
        long bits = 0;
        for (String term : field.split(TERM_SEPARATOR, -1)) {
            bits |= parseTerm(term, hash);
        }
        return bits;
    }

    private static long parseTerm(String term, Hash hash) {
        Matcher range = RANGE.matcher(term);
        if (range.matches()) {
            int start = Integer.parseInt(range.group(1));
            return range(start, numberOr(range.group(2), start), numberOr(range.group(3), NO_STEP));
        }
        Matcher every = EVERY.matcher(term);
        if (every.matches()) {
            return range(FIRST_SECOND, LAST_SECOND, numberOr(every.group(1), NO_STEP));
        }
        Matcher hashed = HASHED.matcher(term);
        if (hashed.matches()) {
            int start = numberOr(hashed.group(1), FIRST_SECOND);
            int end = numberOr(hashed.group(2), LAST_SECOND);
            return hashed(start, end, numberOr(hashed.group(3), NO_STEP), hash);
        }
        throw new IllegalArgumentException(Messages.SecondsField_InvalidTerm(term));
    }

    private static long range(int start, int end, int step) {
        checkRange(start, end, step);
        return steppedFrom(start, end, step);
    }

    private static long hashed(int start, int end, int step, Hash hash) {
        checkRange(start, end, step);
        int size = end - start + 1;
        if (step > size) {
            throw new IllegalArgumentException(Messages.SecondsField_OutOfRange(step, 1, size));
        }
        if (step == NO_STEP) {
            return 1L << (start + hash.next(size));
        }
        return steppedFrom(start + hash.next(step), end, step);
    }

    private static long steppedFrom(int start, int end, int step) {
        long bits = 0;
        for (int second = start; second <= end; second += step) {
            bits |= 1L << second;
        }
        return bits;
    }

    private static void checkRange(int start, int end, int step) {
        checkBounds(start);
        checkBounds(end);
        if (step <= 0) {
            throw new IllegalArgumentException(Messages.SecondsField_MustBePositive(step));
        }
        if (start > end) {
            throw new IllegalArgumentException(Messages.SecondsField_StartEndReversed(end, start));
        }
    }

    private static void checkBounds(int value) {
        if (value < FIRST_SECOND || value > LAST_SECOND) {
            throw new IllegalArgumentException(Messages.SecondsField_OutOfRange(value, FIRST_SECOND, LAST_SECOND));
        }
    }

    private static int numberOr(String digits, int fallback) {
        return digits == null ? fallback : Integer.parseInt(digits);
    }
}
