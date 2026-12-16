package org.openremote.test.iotwatch

import org.openremote.container.message.MessageBrokerService
import org.openremote.container.persistence.PersistenceService
import org.openremote.manager.asset.AssetProcessingService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetDatapointService
import org.openremote.manager.event.ClientEventService
import org.openremote.manager.iotwatch.IntervalMeterEventInterceptor
import org.openremote.model.Container
import org.openremote.manager.asset.OutdatedAttributeEvent
import org.openremote.manager.iotwatch.DecoderRegistry
import org.openremote.manager.iotwatch.IntervalMeterDecoder
import org.openremote.manager.iotwatch.IntervalMeterProcessor
import org.openremote.manager.iotwatch.IotWatchDecodeService
import org.openremote.manager.iotwatch.IotWatchDecodeService.CachedPlan
import org.openremote.manager.iotwatch.SameNameDecoder
import org.openremote.model.PersistenceEvent
import org.openremote.model.attribute.Attribute
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.electricityinterval.ElectricityIntervalMeterAsset
import org.openremote.model.util.ValueUtil
import org.openremote.model.datapoint.ValueDatapoint
import org.openremote.model.watermeter.WaterMeterAsset
import spock.lang.Specification

class IotWatchDecodeServiceTest extends Specification {

    def setupSpec() { ValueUtil.initialise(null) }

    static class TestableService extends IotWatchDecodeService {
        List<AttributeEvent> dispatched = []
        Map<String, Set<String>> resets = [:]
        @Override protected void dispatch(AttributeEvent event) { dispatched << event }
        @Override protected void resetMeasurementTimestamps(String assetId, Set<String> names) { resets[assetId] = names }
        @Override protected CachedPlan loadPlan(String assetId) { return null }
    }

    TestableService service = new TestableService()
    SameNameDecoder sameName = new SameNameDecoder()
    static final long MSG_TS = 1_700_000_000_000L
    static final long DAY = 86_400_000L

    private CachedPlan plan(String realm, String devEui, Set<String> targets, String externalId, Set<String> contested) {
        new IotWatchDecodeService.CachedPlan(realm, devEui,
            new DecoderRegistry.DecodePlan(sameName, targets), externalId, contested, 15)
    }

    def "disjoint-field siblings each decode their own fields from a flat payload without external_id"() {
        given: "temp+humidity asset and radiation asset share a devEui; nothing contested"
        service.planCache.put("th", plan("master", "AABB", ["temperature", "humidity"] as Set, null, [] as Set))
        service.planCache.put("rad", plan("master", "AABB", ["radiation"] as Set, null, [] as Set))
        def message = [data_decoded: [temperature: 21.4d, humidity: 55, radiation: 0.12d]]

        when:
        service.onRawValue(new AttributeEvent("th", "rawValue", message, 1000L))
        service.onRawValue(new AttributeEvent("rad", "rawValue", message, 1000L))

        then:
        service.dispatched.findAll { it.ref.id == "th" }*.ref*.name as Set == ["temperature", "humidity"] as Set
        service.dispatched.findAll { it.ref.id == "rad" }*.ref*.name as Set == ["radiation"] as Set
    }

    def "two same-type meters route by external_id from a tagged payload"() {
        given:
        service.planCache.put("w1", plan("master", "AABB", ["currentReading"] as Set, "W1", ["currentReading"] as Set))
        service.planCache.put("w2", plan("master", "AABB", ["currentReading"] as Set, "W2", ["currentReading"] as Set))
        def message = [data_decoded: [readings: [
                [external_id: "W1", currentReading: 10d],
                [external_id: "W2", currentReading: 20d]]]]

        when:
        service.onRawValue(new AttributeEvent("w1", "rawValue", message, 1000L))
        service.onRawValue(new AttributeEvent("w2", "rawValue", message, 1000L))

        then:
        service.dispatched.find { it.ref.id == "w1" }.value.get() == 10d
        service.dispatched.find { it.ref.id == "w2" }.value.get() == 20d
    }

    def "contested field in an untagged payload is dropped (no duplicate fill)"() {
        given: "two same-type meters, no external_id, flat payload"
        service.planCache.put("w1", plan("master", "AABB", ["currentReading"] as Set, null, ["currentReading"] as Set))
        service.planCache.put("w2", plan("master", "AABB", ["currentReading"] as Set, null, ["currentReading"] as Set))
        def message = [data_decoded: [currentReading: 10d]]

        when:
        service.onRawValue(new AttributeEvent("w1", "rawValue", message, 1000L))
        service.onRawValue(new AttributeEvent("w2", "rawValue", message, 1000L))

        then:
        service.dispatched.isEmpty()
    }

    def "contested field in an untagged payload is dropped end-to-end with index-computed contestedNames"() {
        given: "two real WaterMeterAsset siblings sharing a devEui, no external_id"
        def w1 = new WaterMeterAsset("W1"); w1.setId("w1"); w1.setRealm("master")
        w1.getAttributes().clear()
        w1.getAttributes().getOrCreate(WaterMeterAsset.DEV_EUI_ATTRIBUTE_DESCRIPTOR).setValue("AABB")
        w1.getAttributes().getOrCreate(WaterMeterAsset.CURRENT_READING_ATTRIBUTE_DESCRIPTOR)
        def w2 = new WaterMeterAsset("W2"); w2.setId("w2"); w2.setRealm("master")
        w2.getAttributes().clear()
        w2.getAttributes().getOrCreate(WaterMeterAsset.DEV_EUI_ATTRIBUTE_DESCRIPTOR).setValue("AABB")
        w2.getAttributes().getOrCreate(WaterMeterAsset.CURRENT_READING_ATTRIBUTE_DESCRIPTOR)
        service.cacheAsset(w1); service.cacheAsset(w2)

        when:
        service.onRawValue(new AttributeEvent("w1", "rawValue", [data_decoded: [currentReading: 10d]], 1000L))

        then: "currentReading is contested (both siblings claim it) and the payload is untagged"
        service.dispatched.isEmpty()
    }

    def "computes contestedNames across siblings when assets are cached"() {
        given: "two water meters that both provision currentReading, same devEui"
        def a = new WaterMeterAsset("W1"); a.setId("w1"); a.setRealm("master")
        a.getAttributes().clear()
        a.getAttributes().getOrCreate(WaterMeterAsset.DEV_EUI_ATTRIBUTE_DESCRIPTOR).setValue("AABB")
        a.getAttributes().getOrCreate(WaterMeterAsset.CURRENT_READING_ATTRIBUTE_DESCRIPTOR)
        def b = new WaterMeterAsset("W2"); b.setId("w2"); b.setRealm("master")
        b.getAttributes().clear()
        b.getAttributes().getOrCreate(WaterMeterAsset.DEV_EUI_ATTRIBUTE_DESCRIPTOR).setValue("AABB")
        b.getAttributes().getOrCreate(WaterMeterAsset.CURRENT_READING_ATTRIBUTE_DESCRIPTOR)

        when:
        service.cacheAsset(a)
        service.cacheAsset(b)

        then: "each sees currentReading as contested (the other claims it too)"
        service.planCache.get("w1").contestedNames() == ["currentReading"] as Set
        service.planCache.get("w2").contestedNames() == ["currentReading"] as Set
    }

    def "a batch flagged as a failed decode writes nothing"() {
        given:
        service.planCache.put("w1", plan("master", "AABB", ["currentReading"] as Set, null, [] as Set))
        def message = [data_decoded: [ok: false, readings: [
                [measured_at: MSG_TS - DAY, currentReading: 10d],
                [measured_at: MSG_TS, currentReading: 11d]] as Object[]]]

        when: "the platform signalled the failure next to the readings list"
        service.onRawValue(new AttributeEvent("w1", "rawValue", message, MSG_TS))

        then: "no reading of that batch reaches an attribute"
        service.dispatched.isEmpty()
    }

    def "decoded events are stamped with the reading's measured_at, not the message timestamp"() {
        given:
        service.planCache.put("w1", plan("master", "AABB", ["currentReading"] as Set, null, [] as Set))
        def message = [data_decoded: [measured_at: MSG_TS - DAY, currentReading: 12.5d]]

        when: "the message is delivered now but the measurement was taken yesterday"
        service.onRawValue(new AttributeEvent("w1", "rawValue", message, MSG_TS))

        then:
        service.dispatched.size() == 1
        service.dispatched[0].ref.name == "currentReading"
        service.dispatched[0].timestamp == MSG_TS - DAY
    }

    private static Map intervalMessage() {
        return [data_decoded: [readings: [
                [measured_at: MSG_TS - 900_000L, power_total: 4.0d, energy_active_interval: 1.0d],
                [measured_at: MSG_TS, power_total: 8.0d, energy_active_interval: 2.0d]]]]
    }

    def "an interval meter message goes to the interval processor, not the reading router"() {
        given:
        def store = new FakeIntervalStore()
        service.intervalProcessor = new IntervalMeterProcessor(store)
        service.planCache.put("iv1", new IotWatchDecodeService.CachedPlan("master", null,
            new DecoderRegistry.DecodePlan(new IntervalMeterDecoder(), IntervalMeterProcessor.ATTRIBUTES), null, [] as Set, 15))

        when:
        service.onRawValue(new AttributeEvent("iv1", "rawValue", intervalMessage(), MSG_TS))

        then:
        service.dispatched*.ref*.name.flatten().contains("energy_consumption_day")
        store.series("iv1", IntervalMeterProcessor.ENERGY).size() == 2
    }

    def "an outdated interval meter message is still decoded"() {
        given:
        def store = new FakeIntervalStore()
        service.intervalProcessor = new IntervalMeterProcessor(store)
        service.planCache.put("iv1", new IotWatchDecodeService.CachedPlan("master", null,
            new DecoderRegistry.DecodePlan(new IntervalMeterDecoder(), IntervalMeterProcessor.ATTRIBUTES), null, [] as Set, 15))

        when:
        service.onOutdatedRawValue(new OutdatedAttributeEvent(new AttributeEvent("iv1", "rawValue", intervalMessage(), MSG_TS)))

        then:
        store.series("iv1", IntervalMeterProcessor.ENERGY).size() == 2
        service.dispatched*.ref*.name.flatten().contains("energy_consumption_day")
    }

    def "outdated messages of other asset types, outdated non-rawValue events and unknown assets are ignored"() {
        given:
        def store = new FakeIntervalStore()
        service.intervalProcessor = new IntervalMeterProcessor(store)
        service.planCache.put("iv1", new IotWatchDecodeService.CachedPlan("master", null,
            new DecoderRegistry.DecodePlan(new IntervalMeterDecoder(), IntervalMeterProcessor.ATTRIBUTES), null, [] as Set, 15))
        service.planCache.put("w1", plan("master", "AABB", ["currentReading"] as Set, null, [] as Set))

        when:
        service.onOutdatedRawValue(new OutdatedAttributeEvent(new AttributeEvent("w1", "rawValue", [data_decoded: [currentReading: 10d]], 1000L)))
        service.onOutdatedRawValue(new OutdatedAttributeEvent(new AttributeEvent("iv1", "energy_consumption_day", 5.5d, MSG_TS)))
        service.onOutdatedRawValue(new OutdatedAttributeEvent(new AttributeEvent("unknown", "rawValue", intervalMessage(), MSG_TS)))

        then:
        service.dispatched.isEmpty()
        store.points.isEmpty()
    }

    def "an outdated interval meter message is recognised from the event's asset class while the plan cache is refreshed"() {
        given: "no cached plan, as between removeAsset and put while an asset save re-caches it"
        def enriched = new AttributeEvent("iv1", "rawValue", intervalMessage(), MSG_TS)
        enriched.assetClass = ElectricityIntervalMeterAsset
        def water = new AttributeEvent("w1", "rawValue", [:], MSG_TS)
        water.assetClass = WaterMeterAsset

        expect:
        service.isIntervalMeter(enriched)
        !service.isIntervalMeter(water)
        !service.isIntervalMeter(new AttributeEvent("iv1", "rawValue", intervalMessage(), MSG_TS))
    }

    def "subscriber callbacks are decoded on the decode executor, never on the delivering thread"() {
        given:
        service.decodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        def ran = new java.util.concurrent.CompletableFuture<Thread>()

        when:
        service.decodeAsync({ ran.complete(Thread.currentThread()) })

        then:
        !ran.get(5, java.util.concurrent.TimeUnit.SECONDS).is(Thread.currentThread())

        when: "a stopped executor neither throws nor runs the task on the caller"
        service.decodeExecutor.shutdown()
        boolean ranAfterStop = false
        service.decodeAsync({ ranAfterStop = true })

        then:
        noExceptionThrown()
        !ranAfterStop
    }

    def "init registers the interval meter interceptor and the processor does not use OpenRemote's asset lock"() {
        given:
        def processing = Mock(AssetProcessingService)
        def storage = Mock(AssetStorageService)
        def container = Mock(Container) {
            getService(AssetStorageService) >> storage
            getService(AssetProcessingService) >> processing
            getService(ClientEventService) >> Mock(ClientEventService)
            getService(MessageBrokerService) >> Mock(MessageBrokerService)
            getService(PersistenceService) >> Mock(PersistenceService)
            getService(AssetDatapointService) >> Mock(AssetDatapointService)
            getConfig() >> [:]
        }
        def plain = new IotWatchDecodeService()

        when:
        plain.init(container)
        plain.withIntervalLock("iv1", { [] })

        then:
        1 * processing.addEventInterceptor({ it instanceof IntervalMeterEventInterceptor })
        0 * storage.withAssetLock(_, _)

        cleanup:
        plain.stop(container)
    }

    def "a processor failure is logged, not thrown"() {
        given:
        def failing = new FakeIntervalStore() {
            @Override
            void upsert(String assetId, String attribute, List<ValueDatapoint<?>> values) {
                throw new IllegalStateException("boom")
            }
        }
        service.intervalProcessor = new IntervalMeterProcessor(failing)
        service.planCache.put("iv1", new IotWatchDecodeService.CachedPlan("master", null,
            new DecoderRegistry.DecodePlan(new IntervalMeterDecoder(), IntervalMeterProcessor.ATTRIBUTES), null, [] as Set, 15))

        when:
        service.onRawValue(new AttributeEvent("iv1", "rawValue", intervalMessage(), MSG_TS))

        then:
        noExceptionThrown()
        service.dispatched.isEmpty()
    }

    def "an interval meter message is routed by the asset's external_id selector"() {
        given:
        def store = new FakeIntervalStore()
        service.intervalProcessor = new IntervalMeterProcessor(store)
        service.planCache.put("iv1", new IotWatchDecodeService.CachedPlan("master", null,
            new DecoderRegistry.DecodePlan(new IntervalMeterDecoder(), IntervalMeterProcessor.ATTRIBUTES), "M1", [] as Set, 15))
        def message = [data_decoded: [readings: [
                [external_id: "M1", measured_at: MSG_TS - 900_000L, power_total: 4.0d, energy_active_interval: 1.0d],
                [external_id: "M2", measured_at: MSG_TS, power_total: 8.0d, energy_active_interval: 2.0d]]]]

        when:
        service.onRawValue(new AttributeEvent("iv1", "rawValue", message, MSG_TS))

        then:
        store.series("iv1", IntervalMeterProcessor.ENERGY).size() == 1
    }

    def "caching an asset stores its effective interval length"() {
        given:
        def asset = type == "interval" ? intervalMeter() : waterMeter()
        if (configured != null) {
            asset.getAttributes().getOrCreate(ElectricityIntervalMeterAsset.INTERVAL_MINUTES_ATTRIBUTE_DESCRIPTOR)
                .setValue(configured)
        }

        when:
        service.cacheAsset(asset)

        then:
        service.planCache.get(asset.getId()).intervalMinutes() == expected

        where:
        type       | configured | expected
        "interval" | 60         | 60
        "interval" | 7          | 15
        "interval" | null       | 15
        "water"    | null       | 15
    }

    private static WaterMeterAsset waterMeter() {
        def w = new WaterMeterAsset("W1"); w.setId("w1"); w.setRealm("master")
        w.getAttributes().clear()
        w.getAttributes().getOrCreate(WaterMeterAsset.CURRENT_READING_ATTRIBUTE_DESCRIPTOR)
        return w
    }

    def "the cached interval length decides whether hourly readings are warned about"() {
        given:
        def records = []
        def logger = java.util.logging.Logger.getLogger(IotWatchDecodeService.name)
        def handler = new java.util.logging.Handler() {
            @Override void publish(java.util.logging.LogRecord r) { records << r.message }
            @Override void flush() {}
            @Override void close() {}
        }
        logger.addHandler(handler)
        service.intervalProcessor = new IntervalMeterProcessor(new FakeIntervalStore())
        service.planCache.put("iv1", new IotWatchDecodeService.CachedPlan("master", null,
            new DecoderRegistry.DecodePlan(new IntervalMeterDecoder(), IntervalMeterProcessor.ATTRIBUTES), null,
            [] as Set, minutes))
        def message = [data_decoded: [readings: (0..3).collect { i ->
            [measured_at: MSG_TS - (3 - i) * 3_600_000L, power_total: 4.0d, energy_active_interval: 1.0d]
        }]]

        when:
        service.onRawValue(new AttributeEvent("iv1", "rawValue", message, MSG_TS))

        then:
        records.count { it.contains("does not match interval_minutes") } == warnings

        cleanup:
        logger.removeHandler(handler)

        where:
        minutes | warnings
        60      | 0
        15      | 1
    }

    // -- New interval meters: null measurement attributes must not make past data outdated --

    static final long CREATED = 1_764_000_000_000L

    private static ElectricityIntervalMeterAsset intervalMeter(Map<String, Object> values = [:], long ts = CREATED) {
        def meter = new ElectricityIntervalMeterAsset("Interval")
        meter.setId("iv1"); meter.setRealm("master")
        [ElectricityIntervalMeterAsset.POWER_TOTAL_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.ENERGY_ACTIVE_INTERVAL_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.ENERGY_CONSUMPTION_DAY_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.RAW_VALUE_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.DEV_EUI_ATTRIBUTE_DESCRIPTOR].each { d ->
            meter.getAttributes().addOrReplace(new Attribute(d, values[d.name]).setTimestamp(ts))
        }
        return meter
    }

    private static PersistenceEvent event(PersistenceEvent.Cause cause, def asset) {
        new PersistenceEvent(cause, asset, null, null)
    }

    def "creating an interval meter resets the timestamps of its null measurement attributes"() {
        when:
        service.onAssetChange(event(PersistenceEvent.Cause.CREATE, intervalMeter()))

        then:
        service.resets["iv1"] == IntervalMeterProcessor.ATTRIBUTES
    }

    def "measurement attributes holding a value, rawValue and devEui are never reset"() {
        when:
        service.onAssetChange(event(PersistenceEvent.Cause.CREATE,
            intervalMeter([power_total: 4.0d, energy_consumption_day: 12.5d, rawValue: null, devEui: "AABB"])))

        then:
        service.resets["iv1"] == [IntervalMeterProcessor.ENERGY, IntervalMeterProcessor.DAY_COUNT] as Set
    }

    def "an update that re-stamps null measurement attributes resets them again"() {
        when: "a Manager UI save stamps every attribute without a timestamp with now"
        service.onAssetChange(event(PersistenceEvent.Cause.UPDATE, intervalMeter()))

        then:
        service.resets["iv1"] == IntervalMeterProcessor.ATTRIBUTES
    }

    def "attributes already reset to timestamp 0 are not reset again, so the reset cannot loop"() {
        when:
        service.onAssetChange(event(PersistenceEvent.Cause.UPDATE, intervalMeter([:], 0L)))

        then:
        service.resets.isEmpty()
    }

    def "other asset types and deletions are not reset"() {
        given:
        def water = new WaterMeterAsset("W1"); water.setId("w1"); water.setRealm("master")
        water.getAttributes().addOrReplace(new Attribute("currentReading", org.openremote.model.value.ValueType.NUMBER).setTimestamp(CREATED))

        when:
        service.onAssetChange(event(PersistenceEvent.Cause.CREATE, water))
        service.onAssetChange(event(PersistenceEvent.Cause.DELETE, intervalMeter()))

        then:
        service.resets.isEmpty()
    }
}
