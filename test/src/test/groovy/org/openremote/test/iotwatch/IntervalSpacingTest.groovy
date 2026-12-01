package org.openremote.test.iotwatch

import org.openremote.manager.iotwatch.IntervalReadings.Interval
import org.openremote.manager.iotwatch.IntervalSpacing
import spock.lang.Specification

import java.time.Instant

class IntervalSpacingTest extends Specification {

    static final long BASE = Instant.parse("2026-11-19T00:00:00Z").toEpochMilli()

    private static List<Interval> at(List<Integer> minutes) {
        return minutes.collect { new Interval(BASE + it * 60_000L, 1.0d, 0.25d) }
    }

    def "regular readings are not reported"() {
        expect:
        IntervalSpacing.check(at([15, 30, 45, 60]), 15).isEmpty()
    }

    def "a gap is not reported"() {
        expect:
        IntervalSpacing.check(at([15, 30, 75, 90]), 15).isEmpty()
    }

    def "evenly coarser readings are reported"() {
        when:
        def warning = IntervalSpacing.check(at([60, 120, 180, 240]), 15)

        then:
        warning.isPresent()
        warning.get().contains("60 min")
        warning.get().contains("15")
    }

    def "two coarser readings are not enough to report"() {
        expect:
        IntervalSpacing.check(at([60, 120]), 15).isEmpty()
    }

    def "two coarser spacings are not enough to report"() {
        expect:
        IntervalSpacing.check(at([60, 120, 180]), 15).isEmpty()
    }

    def "off-grid spacing is reported"() {
        when:
        def warning = IntervalSpacing.check(at([15, 30, 40]), 15)

        then:
        warning.isPresent()
        warning.get().contains("10 min")
    }

    def "off-grid spacing names the offending spacing"() {
        when:
        def warning = IntervalSpacing.check(at([15, 30, 50]), 15)

        then:
        warning.isPresent()
        warning.get().contains("20 min")
        !warning.get().contains("spacing of 15 min")
    }

    def "finer readings than configured are reported"() {
        when:
        def warning = IntervalSpacing.check(at([15, 30, 45, 60]), 60)

        then:
        warning.isPresent()
        warning.get().contains("15 min")
    }

    def "a single reading is not reported"() {
        expect:
        IntervalSpacing.check(at([15]), 15).isEmpty()
    }
}
