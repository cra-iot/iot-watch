package org.openremote.test.iotwatch

import org.openremote.manager.iotwatch.IntervalDays
import spock.lang.Specification

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class IntervalDaysTest extends Specification {

    private static long ms(String instant) {
        return Instant.parse(instant).toEpochMilli()
    }

    def "an interval belongs to the Prague day containing its end minus 1 ms"() {
        expect:
        IntervalDays.dayOf(ms(end)) == LocalDate.parse(day)

        where:
        end                    | day
        "2026-11-19T23:00:00Z" | "2026-11-19"
        "2026-11-18T23:15:00Z" | "2026-11-19"
        "2026-07-15T22:00:00Z" | "2026-07-15"
        // spring forward: the midnight starting 29.3. (CET) ends 28.3.; the one starting 30.3. (CEST) ends 29.3.
        "2026-03-28T23:00:00Z" | "2026-03-28"
        "2026-03-29T22:00:00Z" | "2026-03-29"
        // fall back: the midnight starting 25.10. (CEST) ends 24.10.; the one starting 26.10. (CET) ends 25.10.
        "2026-10-24T22:00:00Z" | "2026-10-24"
        "2026-10-25T23:00:00Z" | "2026-10-25"
    }

    def "the day stamp is 1 ms before the next Prague midnight"() {
        expect:
        IntervalDays.dayStampMillis(LocalDate.parse("2026-11-19")) == ms("2026-11-19T22:59:59.999Z")
        IntervalDays.dayStartMillis(LocalDate.parse("2026-11-19")) == ms("2026-11-18T23:00:00Z")
        IntervalDays.dayEndMillis(LocalDate.parse("2026-11-19")) == ms("2026-11-19T23:00:00Z")
    }

    def "a day stamp maps back to its own day"() {
        expect:
        IntervalDays.dayOf(IntervalDays.dayStampMillis(LocalDate.parse(day))) == LocalDate.parse(day)

        where:
        day << ["2026-11-19", "2026-03-29", "2026-10-25"]
    }

    def "expected intervals follow the length of the Prague day"() {
        expect:
        IntervalDays.expectedIntervals(LocalDate.parse(day), 15) == count

        where:
        day          | count
        "2026-11-19" | 96
        "2026-03-29" | 92
        "2026-10-25" | 100
    }

    def "expected intervals of a range sum its days"() {
        expect:
        IntervalDays.expectedIntervals(LocalDate.parse(first), LocalDate.parse(last), 15) == count

        where:
        first        | last         | count
        "2026-10-01" | "2026-10-31" | 2980
        "2026-03-01" | "2026-03-31" | 2972
    }

    def "expected intervals follow the configured length"() {
        expect:
        IntervalDays.expectedIntervals(LocalDate.parse(day), minutes) == count

        where:
        day          | minutes | count
        "2026-11-19" | 60      | 24
        "2026-03-29" | 60      | 23
        "2026-10-25" | 60      | 25
        "2026-11-19" | 5       | 288
        "2026-03-29" | 30      | 46
    }

    def "a month of an hourly meter"() {
        expect:
        IntervalDays.expectedIntervals(LocalDate.parse("2026-10-01"), LocalDate.parse("2026-10-31"), 60) == 745
    }

    def "effective minutes fall back to 15 unless the value divides 60"() {
        expect:
        IntervalDays.effectiveMinutes(configured) == effective
        IntervalDays.isValidMinutes(configured) == valid

        where:
        configured | effective | valid
        null       | 15        | false
        0          | 15        | false
        -15        | 15        | false
        7          | 15        | false
        45         | 15        | false
        90         | 15        | false
        1          | 1         | true
        5          | 5         | true
        30         | 30        | true
        60         | 60        | true
    }

    def "only a range containing a repeated local hour of the storage zone is reported"() {
        expect:
        IntervalDays.repeatsStoredHour(LocalDate.parse(first), LocalDate.parse(last), ZoneId.of(zone)) == repeats

        where:
        first        | last         | zone               || repeats
        "2026-10-25" | "2026-10-25" | "Europe/Amsterdam" || true
        "2026-10-24" | "2026-10-24" | "Europe/Amsterdam" || false
        "2026-10-26" | "2026-10-26" | "Europe/Amsterdam" || false
        "2026-10-01" | "2026-10-31" | "Europe/Amsterdam" || true
        // spring forward skips an hour: nothing is overwritten
        "2026-03-29" | "2026-03-29" | "Europe/Amsterdam" || false
        "2026-10-25" | "2026-10-25" | "UTC"              || false
        "2026-01-01" | "2026-12-31" | "UTC"              || false
    }
}
