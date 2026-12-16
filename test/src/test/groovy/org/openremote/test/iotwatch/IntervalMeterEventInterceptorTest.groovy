package org.openremote.test.iotwatch

import jakarta.persistence.EntityManager
import org.openremote.manager.iotwatch.IntervalDays
import org.openremote.manager.iotwatch.IntervalMeterEventInterceptor
import org.openremote.manager.iotwatch.IntervalStore
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.attribute.MetaItem
import org.openremote.model.attribute.MetaMap
import org.openremote.model.electricityinterval.ElectricityIntervalMeterAsset
import org.openremote.model.watermeter.WaterMeterAsset
import spock.lang.Specification

import java.time.LocalDate

import static org.openremote.manager.iotwatch.IntervalMeterProcessor.*
import static org.openremote.model.value.MetaItemType.LABEL
import static org.openremote.model.value.MetaItemType.STORE_DATA_POINTS

class IntervalMeterEventInterceptorTest extends Specification {

    static final String METER = "fixtureIntervalAsset01"
    static final LocalDate DAY = LocalDate.parse("2026-11-20")
    static final long STAMP = IntervalDays.dayStampMillis(DAY)

    EntityManager em = Mock(EntityManager)
    List<List> sums = []
    IntervalMeterEventInterceptor interceptor = new IntervalMeterEventInterceptor(
        { EntityManager e, String id, LocalDate day ->
            sums << [e, id, day]
            new IntervalStore.DaySum(23.5d, 96)
        } as IntervalMeterEventInterceptor.DaySums)

    /** An event as OpenRemote enriches it: asset class and the attribute's meta, no source from the decoder. */
    private static AttributeEvent event(String name, Object value, MetaMap meta,
                                        Class assetClass = ElectricityIntervalMeterAsset, String source = null,
                                        long timestamp = STAMP) {
        AttributeEvent event = new AttributeEvent(METER, name, value, timestamp)
        event.setMeta(meta)
        event.assetClass = assetClass
        event.setSource(source)
        return event
    }

    private static MetaMap attributeMeta() {
        return new MetaMap([new MetaItem<>(STORE_DATA_POINTS, true), new MetaItem<>(LABEL, "Daily")])
    }

    private static Optional<Boolean> storeFlag(AttributeEvent event) {
        return event.getMeta().get(STORE_DATA_POINTS).flatMap { it.getValue() }
    }

    def "a daily #name event takes the recomputed value of its day and stores no data point"() {
        given:
        MetaMap original = attributeMeta()
        AttributeEvent e = event(name, partial, original)

        when:
        boolean consumed = interceptor.intercept(em, e)

        then: "the event continues to the attribute update"
        !consumed
        e.getValue().orElse(null) == expected
        sums == [[em, METER, DAY]]

        and: "only the event's own meta says not to store, the attribute's meta map is untouched"
        storeFlag(e) == Optional.of(false)
        e.getMeta().get(LABEL).flatMap { it.getValue() } == Optional.of("Daily")
        !e.getMeta().is(original)
        original.get(STORE_DATA_POINTS).flatMap { it.getValue() } == Optional.of(true)

        where:
        name      | partial | expected
        DAY_SUM   | 7.25d   | 23.5d
        DAY_COUNT | 28      | 96
    }

    def "an interval #name event keeps its value and stores no data point, the decoder already stored it"() {
        given:
        MetaMap original = attributeMeta()
        AttributeEvent e = event(name, 1.5d, original)

        when:
        boolean consumed = interceptor.intercept(em, e)

        then:
        !consumed
        e.getValue().orElse(null) == 1.5d
        sums.isEmpty()
        storeFlag(e) == Optional.of(false)
        original.get(STORE_DATA_POINTS).flatMap { it.getValue() } == Optional.of(true)

        where:
        name << [POWER, ENERGY]
    }

    def "the day is the Prague day of the event timestamp"() {
        when:
        interceptor.intercept(em, event(DAY_SUM, 1d, attributeMeta(), ElectricityIntervalMeterAsset, null,
            IntervalDays.dayStartMillis(DAY) + 60_000))

        then:
        sums == [[em, METER, DAY]]
    }

    def "an event without meta gets meta that only stops the data point"() {
        given:
        AttributeEvent e = event(DAY_COUNT, 3, null)

        when:
        interceptor.intercept(em, e)

        then:
        storeFlag(e) == Optional.of(false)
        e.getMeta().size() == 1
    }

    def "events of other asset types, other attributes or with a source are left alone"() {
        given:
        MetaMap meta = attributeMeta()
        AttributeEvent e = event(name, 5d, meta, assetClass, source)

        when:
        boolean consumed = interceptor.intercept(em, e)

        then:
        !consumed
        e.getValue().orElse(null) == 5d
        e.getMeta().is(meta)
        sums.isEmpty()

        where:
        name       | assetClass                    | source
        DAY_SUM    | WaterMeterAsset               | null
        ENERGY     | WaterMeterAsset               | null
        DAY_SUM    | null                          | null
        "rawValue" | ElectricityIntervalMeterAsset | null
        "interval_minutes" | ElectricityIntervalMeterAsset | null
        DAY_SUM    | ElectricityIntervalMeterAsset | "CLIENT"
        ENERGY     | ElectricityIntervalMeterAsset | "RULES"
    }
}
