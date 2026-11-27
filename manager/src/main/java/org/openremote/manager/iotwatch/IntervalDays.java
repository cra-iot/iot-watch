package org.openremote.manager.iotwatch;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Prague day arithmetic for 15-minute interval meters.
 *
 * An interval timestamp is the interval END, so an interval belongs to the Prague day containing
 * {@code measured_at - 1 ms}: the interval ending at Prague midnight is the last one of the day
 * that ends, the interval ending 15 minutes after midnight is the first of the next. The CEM2 API
 * documentation does not confirm end versus start; this class ({@link #dayOf}) is the single place
 * to change if it turns out to be the start.
 *
 * Daily data points are stamped 1 ms before the next Prague midnight ({@link #dayStampMillis}).
 * A day has 92, 96 or 100 intervals depending on DST.
 */
public final class IntervalDays {

    public static final ZoneId ZONE = FleetExportPeriod.ZONE;
    public static final int INTERVAL_MINUTES = 15;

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

    /** Number of 15-minute intervals in the Prague day: 92, 96 or 100. */
    public static int expectedIntervals(LocalDate day) {
        return (int) (Duration.ofMillis(dayEndMillis(day) - dayStartMillis(day)).toMinutes() / INTERVAL_MINUTES);
    }

    /** Number of 15-minute intervals in the inclusive range of Prague days. */
    public static int expectedIntervals(LocalDate firstDay, LocalDate lastDayInclusive) {
        return (int) (Duration.ofMillis(dayEndMillis(lastDayInclusive) - dayStartMillis(firstDay)).toMinutes()
            / INTERVAL_MINUTES);
    }
}
