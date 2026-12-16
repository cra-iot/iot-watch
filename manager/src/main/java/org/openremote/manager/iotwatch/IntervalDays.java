package org.openremote.manager.iotwatch;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;

/**
 * Prague day arithmetic for interval meters (interval length configurable, default 15 minutes).
 *
 * An interval timestamp is the interval END, so an interval belongs to the Prague day containing
 * {@code measured_at - 1 ms}: the interval ending at Prague midnight is the last one of the day
 * that ends, the first interval ending after midnight belongs to the next. The source's
 * documentation does not confirm end versus start; this class ({@link #dayOf}) is the single place
 * to change if it turns out to be the start.
 *
 * Daily data points are stamped 1 ms before the next Prague midnight ({@link #dayStampMillis}).
 * With 15-minute intervals a day has 92, 96 or 100 intervals depending on DST.
 */
public final class IntervalDays {

    public static final ZoneId ZONE = FleetExportPeriod.ZONE;
    public static final int DEFAULT_INTERVAL_MINUTES = 15;

    private IntervalDays() {
    }

    /** The Prague day an interval ending at the given instant belongs to. */
    public static LocalDate dayOf(long intervalEndMillis) {
        return Instant.ofEpochMilli(intervalEndMillis - 1).atZone(ZONE).toLocalDate();
    }

    /** Prague midnight starting the day. */
    public static long dayStartMillis(LocalDate day) {
        return day.atStartOfDay(ZONE).toInstant().toEpochMilli();
    }

    /** The next Prague midnight; an interval of the day has start &lt; end &lt;= this value. */
    public static long dayEndMillis(LocalDate day) {
        return day.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
    }

    /** Timestamp of the day's daily data point: 1 ms before the next Prague midnight. */
    public static long dayStampMillis(LocalDate day) {
        return dayEndMillis(day) - 1;
    }

    /** True when the length is positive and divides an hour evenly. */
    public static boolean isValidMinutes(Integer minutes) {
        return minutes != null && minutes > 0 && 60 % minutes == 0;
    }

    /** The configured length when valid, else {@link #DEFAULT_INTERVAL_MINUTES}. */
    public static int effectiveMinutes(Integer configured) {
        return isValidMinutes(configured) ? configured : DEFAULT_INTERVAL_MINUTES;
    }

    /**
     * Number of intervals of the given length in the Prague day (DST days are shorter or longer).
     * Callers pass a valid length, e.g. from {@link #effectiveMinutes}.
     */
    public static int expectedIntervals(LocalDate day, int intervalMinutes) {
        return (int) (Duration.ofMillis(dayEndMillis(day) - dayStartMillis(day)).toMinutes() / intervalMinutes);
    }

    /** Number of intervals of the given length in the inclusive range of Prague days. */
    public static int expectedIntervals(LocalDate firstDay, LocalDate lastDayInclusive, int intervalMinutes) {
        return (int) (Duration.ofMillis(dayEndMillis(lastDayInclusive) - dayStartMillis(firstDay)).toMinutes()
            / intervalMinutes);
    }

    /**
     * Whether the inclusive range of Prague days contains a clock change of the storage zone that repeats an
     * hour of local time. OpenRemote stores data points as local time of the JVM zone, so the intervals of the
     * repeated hour overwrite each other: such a range can never hold all its intervals and lacks their energy.
     */
    public static boolean repeatsStoredHour(LocalDate firstDay, LocalDate lastDayInclusive, ZoneId storageZone) {
        ZoneRules rules = storageZone.getRules();
        Instant start = Instant.ofEpochMilli(dayStartMillis(firstDay));
        Instant end = Instant.ofEpochMilli(dayEndMillis(lastDayInclusive));
        ZoneOffsetTransition transition = rules.nextTransition(start.minusMillis(1));
        while (transition != null && transition.getInstant().isBefore(end)) {
            if (transition.isOverlap()) {
                return true;
            }
            transition = rules.nextTransition(transition.getInstant());
        }
        return false;
    }
}
