package org.openremote.test.iotwatch

import org.openremote.manager.iotwatch.IntervalReadings
import spock.lang.Specification

import java.time.Instant

class IntervalReadingsTest extends Specification {

    static final long MSG = Instant.parse("2026-11-20T10:00:00Z").toEpochMilli()

    private static long ms(String instant) {
        return Instant.parse(instant).toEpochMilli()
    }

    private static Map reading(Object at, Object power = 7.0d, Object energy = 1.75d) {
        Map r = [measured_at: at]
        if (power != null) r.power_total = power
        if (energy != null) r.energy_active_interval = energy
        return r
    }

    private static Map message(List readings) {
        return [data_decoded: [readings: readings]]
    }

    def "three readings are parsed in time order"() {
        given:
        def msg = message([reading(ms("2026-11-19T00:30:00Z")), reading(ms("2026-11-19T00:00:00Z")),
                           reading(ms("2026-11-19T00:15:00Z"))])

        when:
        def parsed = IntervalReadings.parse(msg, MSG)

        then:
        parsed.intervals()*.at() == [ms("2026-11-19T00:00:00Z"), ms("2026-11-19T00:15:00Z"), ms("2026-11-19T00:30:00Z")]
        parsed.intervals()[0].powerKw() == 7.0d
        parsed.intervals()[0].energyKwh() == 1.75d
        parsed.warnings().isEmpty()
    }

    def "a failed decode yields nothing"() {
        when:
        def parsed = IntervalReadings.parse(
            [data_decoded: [decoded: false, readings: [reading(ms("2026-11-19T00:00:00Z"))]]], MSG)

        then:
        parsed.intervals().isEmpty()
        parsed.warnings().isEmpty()
    }

    def "a missing readings list yields one warning"() {
        when:
        def parsed = IntervalReadings.parse([data_decoded: [power_total: 1.0d]], MSG)

        then:
        parsed.intervals().isEmpty()
        parsed.warnings().size() == 1
    }

    def "a reading outside the validity window is dropped with a warning"() {
        when:
        def parsed = IntervalReadings.parse(message([reading(MSG + 25L * 3600 * 1000)]), MSG)

        then:
        parsed.intervals().isEmpty()
        parsed.warnings().size() == 1
    }

    def "a reading later than the message timestamp is dropped with a warning"() {
        when:
        def parsed = IntervalReadings.parse(message([reading(MSG + 60L * 1000)]), MSG)

        then:
        parsed.intervals().isEmpty()
        parsed.warnings().size() == 1
        parsed.warnings()[0].contains("later than message timestamp")
    }

    def "a reading ending at the message timestamp is kept"() {
        when:
        def parsed = IntervalReadings.parse(message([reading(MSG)]), MSG)

        then:
        parsed.intervals()*.at() == [MSG]
        parsed.warnings().isEmpty()
    }

    def "a non-integral measured_at is dropped"() {
        when:
        def parsed = IntervalReadings.parse(message([reading(1.5d)]), MSG)

        then:
        parsed.intervals().isEmpty()
        parsed.warnings().size() == 1
    }

    def "a repeated timestamp keeps the later reading"() {
        given:
        long at = ms("2026-11-19T00:00:00Z")

        when:
        def parsed = IntervalReadings.parse(message([reading(at, 1.0d, 0.25d), reading(at, 2.0d, 0.5d)]), MSG)

        then:
        parsed.intervals().size() == 1
        parsed.intervals()[0].powerKw() == 2.0d
        parsed.intervals()[0].energyKwh() == 0.5d
        parsed.warnings().size() == 1
        parsed.warnings()[0].contains("repeated reading at " + at)
    }

    def "a repeated timestamp keeps a value only the earlier reading carries"() {
        given:
        long at = ms("2026-11-19T00:00:00Z")

        when:
        def parsed = IntervalReadings.parse(message([reading(at, 1.0d, 0.25d), reading(at, 2.0d, null)]), MSG)

        then:
        parsed.intervals().size() == 1
        parsed.intervals()[0].powerKw() == 2.0d
        parsed.intervals()[0].energyKwh() == 0.25d
        parsed.warnings().size() == 1
    }

    def "a repeated timestamp takes a value only the later reading carries"() {
        given:
        long at = ms("2026-11-19T00:00:00Z")

        when:
        def parsed = IntervalReadings.parse(message([reading(at, null, 0.25d), reading(at, 2.0d, null)]), MSG)

        then:
        parsed.intervals()[0].powerKw() == 2.0d
        parsed.intervals()[0].energyKwh() == 0.25d
    }

    def "a reading without either value is dropped"() {
        when:
        def parsed = IntervalReadings.parse(message([reading(ms("2026-11-19T00:00:00Z"), null, null)]), MSG)

        then:
        parsed.intervals().isEmpty()
        parsed.warnings().size() == 1
    }

    def "a non-numeric value becomes null"() {
        when:
        def parsed = IntervalReadings.parse(message([reading(ms("2026-11-19T00:00:00Z"), "7", 1.75d)]), MSG)

        then:
        parsed.intervals().size() == 1
        parsed.intervals()[0].powerKw() == null
        parsed.intervals()[0].energyKwh() == 1.75d
    }

    def "readings arriving as a Java array are parsed"() {
        when:
        def parsed = IntervalReadings.parse(
            [data_decoded: [readings: [reading(ms("2026-11-19T00:00:00Z"))] as Object[]]], MSG)

        then:
        parsed.intervals().size() == 1
    }

    def "a reading flagged as a failed decode is dropped with a warning"() {
        given:
        def failed = reading(ms("2026-11-19T00:00:00Z")) + [decoded: false]
        def notOk = reading(ms("2026-11-19T00:15:00Z")) + [ok: false]
        def valid = reading(ms("2026-11-19T00:30:00Z"))

        when:
        def parsed = IntervalReadings.parse(message([failed, notOk, valid]), MSG)

        then:
        parsed.intervals()*.at() == [ms("2026-11-19T00:30:00Z")]
        parsed.warnings().size() == 2
    }

    def "a reading tagged for another meter is skipped"() {
        given:
        def mine = reading(ms("2026-11-19T00:00:00Z")) + [external_id: "M1"]
        def other = reading(ms("2026-11-19T00:15:00Z")) + [external_id: "M2"]
        def untagged = reading(ms("2026-11-19T00:30:00Z"))

        when:
        def parsed = IntervalReadings.parse(message([mine, other, untagged]), MSG, "M1", [] as Set)

        then:
        parsed.intervals()*.at() == [ms("2026-11-19T00:00:00Z"), ms("2026-11-19T00:30:00Z")]
        parsed.warnings().isEmpty()
    }

    def "a tagged reading is skipped by an asset without a selector"() {
        when:
        def parsed = IntervalReadings.parse(
            message([reading(ms("2026-11-19T00:00:00Z")) + [external_id: "M1"]]), MSG, null, [] as Set)

        then:
        parsed.intervals().isEmpty()
    }

    def "contested fields are dropped from untagged readings with a warning"() {
        given:
        def untagged = reading(ms("2026-11-19T00:00:00Z"))
        def tagged = reading(ms("2026-11-19T00:15:00Z")) + [external_id: "M1"]

        when:
        def parsed = IntervalReadings.parse(message([untagged, tagged]), MSG, "M1", ["power_total"] as Set)

        then:
        parsed.intervals().size() == 2
        parsed.intervals()[0].powerKw() == null
        parsed.intervals()[0].energyKwh() == 1.75d
        parsed.intervals()[1].powerKw() == 7.0d
        parsed.warnings().size() == 1
        parsed.warnings()[0].contains("power_total")
    }

    def "an untagged reading left without values after dropping contested fields is dropped"() {
        when:
        def parsed = IntervalReadings.parse(message([reading(ms("2026-11-19T00:00:00Z"))]), MSG, null,
            ["power_total", "energy_active_interval"] as Set)

        then:
        parsed.intervals().isEmpty()
        parsed.warnings().size() == 1
    }
}
