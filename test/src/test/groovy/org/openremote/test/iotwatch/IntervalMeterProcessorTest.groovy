package org.openremote.test.iotwatch

import org.openremote.manager.iotwatch.IntervalDays
import org.openremote.manager.iotwatch.IntervalMeterProcessor
import org.openremote.manager.iotwatch.IntervalStore
import spock.lang.Specification

import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import java.util.function.LongSupplier
import java.util.function.Supplier

import static org.openremote.manager.iotwatch.IntervalMeterProcessor.*

class IntervalMeterProcessorTest extends Specification {

    static final String ASSET = "fixtureIntervalAsset01"
    static final Set<String> ALL = IntervalMeterProcessor.ATTRIBUTES
    static final LocalDate DAY_19 = LocalDate.parse("2026-11-19")
    static final LocalDate DAY_20 = LocalDate.parse("2026-11-20")
    static final LocalDate DAY_21 = LocalDate.parse("2026-11-21")
    static final long MSG = Instant.parse("2026-11-21T10:00:00Z").toEpochMilli()
    /** Fixed clock: the processor runs when the message arrives, during Prague day 2026-11-21. */
    static final long NOW = MSG

    FakeIntervalStore store = new FakeIntervalStore()
    IntervalMeterProcessor processor = new IntervalMeterProcessor(store, { NOW })
    List<String> warnings = []

    private static long ms(String instant) {
        return Instant.parse(instant).toEpochMilli()
    }

    private static Map message(List<List> readings) {
        return [data_decoded: [readings: readings.collect { r ->
            [measured_at: ms(r[0] as String), power_total: r[1], energy_active_interval: r[2]]
        }]]
    }

    private static Map day19(double third = 1.0d) {
        return message([["2026-11-18T23:15:00Z", 7.0d, 1.75d], ["2026-11-18T23:30:00Z", 6.0d, 1.5d],
                        ["2026-11-18T23:45:00Z", 4.0d, third], ["2026-11-19T00:00:00Z", 5.0d, 1.25d]])
    }

    private List process(Map msg, Set<String> targets = ALL) {
        return processor.process(ASSET, msg, targets, MSG, { warnings << it })
    }

    def "one day of intervals is stored, summed and announced"() {
        when:
        def events = process(day19())
        long stamp = IntervalDays.dayStampMillis(DAY_19)

        then:
        store.series(ASSET, ENERGY).size() == 4
        store.series(ASSET, POWER).size() == 4
        store.series(ASSET, DAY_SUM) == [(stamp): 5.5d] as TreeMap
        store.series(ASSET, DAY_COUNT) == [(stamp): 4] as TreeMap
        store.series(ASSET, DAY_COUNT)[stamp] instanceof Integer

        and:
        events*.name as Set == [POWER, ENERGY, DAY_SUM, DAY_COUNT] as Set
        events.find { it.name == DAY_SUM }.value.orElse(null) == 5.5d
        events.find { it.name == DAY_SUM }.value.orElse(null) instanceof Double
        events.find { it.name == DAY_SUM }.timestamp == stamp
        events.find { it.name == DAY_COUNT }.value.orElse(null) instanceof Integer
        events.find { it.name == POWER }.timestamp == ms("2026-11-19T00:00:00Z")
        events.find { it.name == POWER }.value.orElse(null) == 5.0d
        warnings.isEmpty()
    }

    def "a repeated day replaces the values and re-sums the day"() {
        when:
        process(day19())
        process(day19(2.0d))

        then:
        store.series(ASSET, DAY_SUM)[IntervalDays.dayStampMillis(DAY_19)] == 6.5d
        store.series(ASSET, ENERGY).size() == 4
    }

    def "a two-day message updates both days and announces the newest"() {
        when:
        def events = process(message([["2026-11-19T10:00:00Z", 2.0d, 0.5d], ["2026-11-20T10:00:00Z", 3.0d, 0.75d],
                                      ["2026-11-20T10:15:00Z", 3.0d, 0.25d]]))
        def daySum = events.find { it.name == DAY_SUM }

        then:
        store.series(ASSET, DAY_SUM) == [(IntervalDays.dayStampMillis(DAY_19)): 0.5d,
                                         (IntervalDays.dayStampMillis(DAY_20)): 1.0d] as TreeMap
        daySum.timestamp == IntervalDays.dayStampMillis(DAY_20)
        daySum.value.orElse(null) == 1.0d
        events.find { it.name == DAY_COUNT }.value.orElse(null) == 2
    }

    def "the midnight interval belongs to the day that ends"() {
        when:
        process(message([["2026-11-19T23:00:00Z", 1.0d, 0.25d]]))

        then:
        store.series(ASSET, DAY_SUM).keySet() == [IntervalDays.dayStampMillis(DAY_19)] as Set
    }

    def "attributes the asset lacks are neither stored nor sent"() {
        when:
        def events = process(day19(), [ENERGY, DAY_SUM, DAY_COUNT] as Set)

        then:
        !store.has(ASSET, POWER)
        !events*.name.contains(POWER)
        events*.name as Set == [ENERGY, DAY_SUM, DAY_COUNT] as Set

        when:
        def powerOnly = new FakeIntervalStore()
        def powerEvents = new IntervalMeterProcessor(powerOnly).process(ASSET, day19(), [POWER] as Set, MSG, {})

        then:
        powerOnly.points.keySet() == [FakeIntervalStore.key(ASSET, POWER)] as Set
        powerEvents*.name == [POWER]
    }

    def "a message without valid readings writes nothing"() {
        when:
        def events = process([data_decoded: [decoded: false]])

        then:
        store.points.isEmpty()
        store.upsertCalls == 0
        events.isEmpty()
    }

    def "readings without energy create no daily values"() {
        when:
        def events = process(message([["2026-11-19T10:00:00Z", 2.0d, null]]))

        then:
        store.series(ASSET, POWER).size() == 1
        !store.has(ASSET, ENERGY)
        !store.has(ASSET, DAY_SUM)
        events*.name == [POWER]
    }

    def "the current day is stored but not announced"() {
        when:
        def events = process(message([["2026-11-21T08:45:00Z", 3.0d, 0.75d], ["2026-11-21T09:00:00Z", 2.0d, 0.5d]]))
        long todayStamp = IntervalDays.dayStampMillis(DAY_21)

        then:
        todayStamp > NOW
        store.series(ASSET, DAY_SUM) == [(todayStamp): 1.25d] as TreeMap
        store.series(ASSET, DAY_COUNT) == [(todayStamp): 2] as TreeMap

        and:
        events*.name as Set == [POWER, ENERGY] as Set
        events.find { it.name == ENERGY }.timestamp == ms("2026-11-21T09:00:00Z")
    }

    def "with the current day in the message the newest past day is announced"() {
        when:
        def events = process(message([["2026-11-20T10:00:00Z", 2.0d, 0.5d], ["2026-11-20T10:15:00Z", 2.0d, 0.25d],
                                      ["2026-11-21T09:00:00Z", 3.0d, 1.0d]]))
        def daySum = events.find { it.name == DAY_SUM }
        def dayCount = events.find { it.name == DAY_COUNT }

        then:
        store.series(ASSET, DAY_SUM) == [(IntervalDays.dayStampMillis(DAY_20)): 0.75d,
                                         (IntervalDays.dayStampMillis(DAY_21)): 1.0d] as TreeMap
        daySum.timestamp == IntervalDays.dayStampMillis(DAY_20)
        daySum.value.orElse(null) == 0.75d
        dayCount.timestamp == IntervalDays.dayStampMillis(DAY_20)
        dayCount.value.orElse(null) == 2
        events.every { it.timestamp <= NOW }
    }

    def "an all-zero day sums to 0.0 over 96 intervals"() {
        given:
        long start = IntervalDays.dayStartMillis(DAY_19)
        def readings = (1..96).collect { i ->
            [Instant.ofEpochMilli(start + i * 15L * 60 * 1000).toString(), 0.0d, 0.0d]
        }

        when:
        def events = process(message(readings))
        long stamp = IntervalDays.dayStampMillis(DAY_19)

        then:
        store.series(ASSET, DAY_SUM) == [(stamp): 0.0d] as TreeMap
        store.series(ASSET, DAY_COUNT) == [(stamp): 96] as TreeMap
        events.find { it.name == DAY_SUM }.value.orElse(null) == 0.0d
        events.find { it.name == DAY_COUNT }.value.orElse(null) == 96
    }

    def "parse warnings reach the callback"() {
        when:
        process([data_decoded: [readings: [[measured_at: "bad", power_total: 1.0d]]]])

        then:
        warnings.size() == 1
        store.points.isEmpty()
    }

    def "a spacing mismatch is warned but every reading is stored"() {
        given:
        def hourly = message([["2026-11-18T23:00:00Z", 7.0d, 1.75d], ["2026-11-19T00:00:00Z", 6.0d, 1.5d],
                              ["2026-11-19T01:00:00Z", 4.0d, 1.0d], ["2026-11-19T02:00:00Z", 5.0d, 1.25d]])

        when:
        process(hourly)

        then:
        warnings.size() == 1
        warnings[0].contains("60 min")
        store.series(ASSET, ENERGY).size() == 4
    }

    def "storage runs under the lock of the message's asset"() {
        given:
        List<String> locked = []
        def locking = { String assetId, Supplier action -> locked << assetId; action.get() } as IntervalMeterProcessor.AssetLocking
        def lockedProcessor = new IntervalMeterProcessor(store, { NOW } as LongSupplier, locking)

        when:
        def events = lockedProcessor.process(ASSET, day19(), ALL, MSG, { warnings << it })

        then:
        locked == [ASSET]
        events*.name as Set == [POWER, ENERGY, DAY_SUM, DAY_COUNT] as Set
    }

    def "a message without valid readings does not take the lock"() {
        given:
        List<String> locked = []
        def locking = { String assetId, Supplier action -> locked << assetId; action.get() } as IntervalMeterProcessor.AssetLocking
        def lockedProcessor = new IntervalMeterProcessor(store, { NOW } as LongSupplier, locking)

        when:
        def events = lockedProcessor.process(ASSET, [data_decoded: [readings: []]], ALL, MSG, { warnings << it })

        then:
        events.isEmpty()
        locked.isEmpty()
    }

    def "two messages for the same day processed at once leave the full daily sum, not a stale one"() {
        given: "a store whose first day sum pauses after reading, so a second message could write in between"
        def entered = new CountDownLatch(1)
        def paused = new AtomicBoolean()
        def slow = new FakeIntervalStore() {
            @Override
            IntervalStore.DaySum sumDay(String assetId, LocalDate day) {
                def sum = super.sumDay(assetId, day)
                if (paused.compareAndSet(false, true)) {
                    entered.countDown()
                    Thread.sleep(300)
                }
                return sum
            }
        }
        def lock = new ReentrantLock()
        def locking = { String assetId, Supplier action ->
            lock.lock()
            try {
                return action.get()
            } finally {
                lock.unlock()
            }
        } as IntervalMeterProcessor.AssetLocking
        def concurrent = new IntervalMeterProcessor(slow, { NOW } as LongSupplier, locking)
        def first = message([["2026-11-18T23:15:00Z", 7.0d, 1.75d], ["2026-11-18T23:30:00Z", 6.0d, 1.5d]])
        def second = message([["2026-11-18T23:45:00Z", 4.0d, 1.0d], ["2026-11-19T00:00:00Z", 5.0d, 1.25d]])
        long stamp = IntervalDays.dayStampMillis(DAY_19)

        when:
        def a = Thread.start { concurrent.process(ASSET, first, ALL, MSG, {}) }
        entered.await(5, TimeUnit.SECONDS)
        def b = Thread.start { concurrent.process(ASSET, second, ALL, MSG, {}) }
        a.join(5000)
        b.join(5000)

        then:
        slow.series(ASSET, ENERGY).size() == 4
        slow.series(ASSET, DAY_SUM)[stamp] == 5.5d
        slow.series(ASSET, DAY_COUNT)[stamp] == 4
    }

    def "readings later than now are not stored, even when the message timestamp is in the future"() {
        given: "a message stamped two hours ahead with one past and one future reading"
        def msg = message([["2026-11-21T09:45:00Z", 4.0d, 1.0d], ["2026-11-21T11:00:00Z", 5.0d, 1.25d]])

        when:
        def events = processor.process(ASSET, msg, ALL, NOW + 7_200_000L, { warnings << it })

        then:
        store.series(ASSET, ENERGY).keySet() == [ms("2026-11-21T09:45:00Z")] as Set
        warnings.any { it.contains("later than message timestamp") }
        events.every { it.timestamp <= NOW }
    }
}

