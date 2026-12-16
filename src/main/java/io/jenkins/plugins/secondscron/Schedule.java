package io.jenkins.plugins.secondscron;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import hudson.scheduler.CronTab;
import hudson.scheduler.CronTabList;
import hudson.scheduler.Hash;
import java.time.Instant;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.SimpleTimeZone;
import java.util.TimeZone;
import java.util.regex.Pattern;

/** An immutable, parsed six-field schedule whose entries fire at whole seconds. */
final class Schedule {

    static final Schedule EMPTY = new Schedule(List.of(), null);

    private static final Pattern LINE_SEPARATOR = Pattern.compile("\\r?\\n");
    private static final Pattern FIELD_SEPARATOR = Pattern.compile("[ \\t]+");
    private static final Pattern CORE_POSITION_PREFIX = Pattern.compile("^line \\d+:\\d+: ");
    private static final String TIMEZONE_PREFIX = "TZ=";
    private static final String COMMENT_PREFIX = "#";
    private static final String ALIAS_PREFIX = "@";
    private static final String HASHED_SECOND = "H";
    private static final int FIELD_COUNT = 6;
    private static final long MILLIS_PER_SECOND = 1000L;
    private static final long MILLIS_PER_MINUTE = 60 * MILLIS_PER_SECOND;

    private final List<Entry> entries;
    private final @CheckForNull String timezone;

    private Schedule(List<Entry> entries, @CheckForNull String timezone) {
        this.entries = List.copyOf(entries);
        this.timezone = timezone;
    }

    static Schedule parse(String spec, @CheckForNull Hash hash) {
        List<Entry> entries = new ArrayList<>();
        String timezone = null;
        String[] lines = LINE_SEPARATOR.split(spec);
        for (int index = 0; index < lines.length; index++) {
            int lineNumber = index + 1;
            String line = lines[index].trim();
            if (lineNumber == 1 && line.startsWith(TIMEZONE_PREFIX)) {
                timezone = validTimezone(line.substring(TIMEZONE_PREFIX.length()));
            } else if (!line.isEmpty() && !line.startsWith(COMMENT_PREFIX)) {
                entries.add(parseEntry(line, lineNumber, hash, timezone));
            }
        }
        return new Schedule(entries, timezone);
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }

    ZoneId getZone() {
        return timezone == null
                ? ZoneId.systemDefault()
                : TimeZone.getTimeZone(timezone).toZoneId();
    }

    OptionalLong nextFireTimeAfter(long instant) {
        return entries.stream()
                .map(entry -> entry.nextFireTimeAfter(instant))
                .flatMapToLong(OptionalLong::stream)
                .min();
    }

    boolean firesWithin(long after, long until) {
        return nextFireTimeAfter(after).orElse(Long.MAX_VALUE) <= until;
    }

    private static String validTimezone(String timezone) {
        String valid = CronTabList.getValidTimezone(timezone);
        if (valid == null) {
            throw new IllegalArgumentException(Messages.Schedule_InvalidTimezone(timezone));
        }
        return valid;
    }

    private static Entry parseEntry(
            String line, int lineNumber, @CheckForNull Hash hash, @CheckForNull String timezone) {
        try {
            String secondsField;
            String cronTabSpec;
            if (line.startsWith(ALIAS_PREFIX)) {
                secondsField = HASHED_SECOND;
                cronTabSpec = line;
            } else {
                String[] fields = FIELD_SEPARATOR.split(line);
                if (fields.length != FIELD_COUNT) {
                    throw new IllegalArgumentException(Messages.Schedule_WrongFieldCount(fields.length));
                }
                secondsField = fields[0];
                cronTabSpec = String.join(" ", Arrays.asList(fields).subList(1, FIELD_COUNT));
            }
            long seconds = SecondsField.parse(secondsField, hash == null ? Hash.zero() : hash);
            return new Entry(seconds, new CronTab(cronTabSpec, lineNumber, hash, timezone));
        } catch (IllegalArgumentException e) {
            String reason =
                    CORE_POSITION_PREFIX.matcher(Util.fixNull(e.getMessage())).replaceFirst("");
            throw new IllegalArgumentException(Messages.Schedule_InvalidLine(lineNumber, line, reason), e);
        }
    }

    private record Entry(long seconds, CronTab cronTab) {

        OptionalLong nextFireTimeAfter(long instant) {
            TimeZone zone = Objects.requireNonNullElseGet(cronTab.getTimeZone(), TimeZone::getDefault);
            long candidate = (Math.floorDiv(instant, MILLIS_PER_SECOND) + 1) * MILLIS_PER_SECOND;
            int second = calendarAt(candidate, zone).get(Calendar.SECOND);
            long minuteStart = candidate - second * MILLIS_PER_SECOND;
            OptionalLong minute = firstMatchingMinute(minuteStart, zone);
            if (minute.isPresent() && minute.getAsLong() == minuteStart) {
                long remainingSeconds = seconds & (-1L << second);
                if (remainingSeconds != 0) {
                    return OptionalLong.of(atFirstSecond(minuteStart, remainingSeconds));
                }
                minute = firstMatchingMinute(minuteStart + MILLIS_PER_MINUTE, zone);
            }
            return minute.isPresent() ? OptionalLong.of(atFirstSecond(minute.getAsLong(), seconds)) : minute;
        }

        // CronTab.ceil misplaces wall-clock times across daylight saving changes when given a zone-aware calendar,
        // so it runs at the fixed offset in force up to each transition, matching core's per-minute check.
        private OptionalLong firstMatchingMinute(long minuteStart, TimeZone zone) {
            ZoneRules rules = zone.toZoneId().getRules();
            long from = minuteStart;
            while (true) {
                Instant fromInstant = Instant.ofEpochMilli(from);
                OptionalLong match =
                        ceilAtFixedOffset(from, rules.getOffset(fromInstant).getTotalSeconds());
                ZoneOffsetTransition transition = rules.nextTransition(fromInstant);
                if (match.isEmpty()
                        || transition == null
                        || match.getAsLong() < transition.getInstant().toEpochMilli()) {
                    return match;
                }
                from = transition.getInstant().toEpochMilli();
            }
        }

        private OptionalLong ceilAtFixedOffset(long minuteStart, int offsetSeconds) {
            TimeZone fixedOffset = new SimpleTimeZone(Math.toIntExact(offsetSeconds * MILLIS_PER_SECOND), "fixed");
            try {
                return OptionalLong.of(
                        cronTab.ceil(calendarAt(minuteStart, fixedOffset)).getTimeInMillis());
            } catch (RuntimeException e) {
                // CronTab.ceil reports "no match within two years" with an exception type restricted to core.
                return OptionalLong.empty();
            }
        }

        private static long atFirstSecond(long minuteStart, long secondBits) {
            return minuteStart + Long.numberOfTrailingZeros(secondBits) * MILLIS_PER_SECOND;
        }

        private static Calendar calendarAt(long instant, TimeZone zone) {
            Calendar calendar = new GregorianCalendar(zone, Locale.US);
            calendar.setTimeInMillis(instant);
            return calendar;
        }
    }
}
