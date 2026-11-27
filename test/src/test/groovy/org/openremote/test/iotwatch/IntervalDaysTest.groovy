package org.openremote.test.iotwatch

import org.openremote.manager.iotwatch.IntervalDays
import spock.lang.Specification

import java.time.Instant
import java.time.LocalDate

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
        IntervalDays.expectedIntervals(LocalDate.parse(day)) == count

        where:
        day          | count
        "2026-11-19" | 96
        "2026-03-29" | 92
        "2026-10-25" | 100
    }

    def "expected intervals of a range sum its days"() {
        expect:
        IntervalDays.expectedIntervals(LocalDate.parse(first), LocalDate.parse(last)) == count

        where:
        first        | last         | count
        "2026-10-01" | "2026-10-31" | 2980
        "2026-03-01" | "2026-03-31" | 2972
    }
}
