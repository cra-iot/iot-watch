package org.openremote.test.iotwatch

import org.openremote.manager.asset.AssetProcessingService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetDatapointService
import org.openremote.manager.iotwatch.IntervalDays
import org.openremote.manager.iotwatch.IntervalMeterProcessor
import org.openremote.manager.security.ManagerIdentityService
import org.openremote.model.asset.impl.ThingAsset
import org.openremote.model.attribute.Attribute
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.attribute.AttributeRef
import org.openremote.model.attribute.MetaItem
import org.openremote.model.electricityinterval.ElectricityIntervalMeterAsset
import org.openremote.model.security.Realm
import org.openremote.model.util.ValueUtil
import org.openremote.model.value.MetaItemType
import org.openremote.model.value.ValueType
import org.openremote.test.ManagerContainerTrait
import spock.lang.IgnoreIf
import spock.lang.Shared
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

/**
 * Upgrade guard for the interval meter timestamp reset (IotWatchDecodeService + AttributeTimestampReset),
 * which works around OpenRemote internals. Run it on every OpenRemote upgrade:
 * <ul>
 *   <li>the two "OpenRemote still ..." features document the core behaviour that makes the reset
 *       necessary; if one of them fails after an upgrade, the core changed and the reset may be obsolete
 *       or need rework;</li>
 *   <li>the remaining features prove the reset still works end to end on the real database.</li>
 * </ul>
 * Boots the OpenRemote container, so it needs PostgreSQL and Keycloak and runs only with
 * OR_CONTAINER_TESTS=true; never against a stack whose data matters.
 */
@IgnoreIf({ env['OR_CONTAINER_TESTS'] != 'true' })
class IntervalMeterTimestampResetTest extends Specification implements ManagerContainerTrait {

    static final String REALM = "interval-reset-test"
    static final long DAY = 86_400_000L

    @Shared AssetStorageService assetStorageService
    @Shared AssetProcessingService assetProcessingService
    @Shared AssetDatapointService datapointService

    PollingConditions conditions = new PollingConditions(timeout: 15, delay: 0.2)

    def setupSpec() {
        def container = startContainer(defaultConfig(findEphemeralPort()), defaultServices())
        def identityProvider = container.getService(ManagerIdentityService).getIdentityProvider()
        assetStorageService = container.getService(AssetStorageService)
        assetProcessingService = container.getService(AssetProcessingService)
        datapointService = container.getService(AssetDatapointService)

        FleetEndpointTest.removeFixtureRealm(identityProvider, assetStorageService, REALM)
        identityProvider.createRealm(new Realm().setName(REALM).setDisplayName(REALM).setEnabled(true))
    }

    def cleanupSpec() {
        if (container == null) {
            return
        }
        FleetEndpointTest.removeFixtureRealm(
                container.getService(ManagerIdentityService).getIdentityProvider(),
                container.getService(AssetStorageService), REALM)
    }

    /** Creates a meter the way the Manager UI does: every attribute present, measurements without value. */
    private String createMeter(String name, Map<String, Object> values = [:]) {
        def meter = new ElectricityIntervalMeterAsset(name)
        meter.setRealm(REALM)
        [ElectricityIntervalMeterAsset.POWER_TOTAL_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.ENERGY_ACTIVE_INTERVAL_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.ENERGY_CONSUMPTION_DAY_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.RAW_VALUE_ATTRIBUTE_DESCRIPTOR,
         ElectricityIntervalMeterAsset.DEV_EUI_ATTRIBUTE_DESCRIPTOR].each { d ->
            meter.getAttributes().addOrReplace(new Attribute(d, values[d.name]))
        }
        return assetStorageService.merge(meter).getId()
    }

    private Attribute<?> attribute(String assetId, String name) {
        return assetStorageService.find(assetId, true).getAttribute(name).orElseThrow()
    }

    private long storedTimestamp(String assetId, String name) {
        return attribute(assetId, name).getTimestamp().orElse(0L)
    }

    /** The end of the 15-minute interval containing the instant, as measured_at of a reading. */
    private static long intervalEnd(long millis) {
        return millis - Math.floorMod(millis, 900_000L) + 900_000L
    }

    /**
     * Sends one reading through the real decoder, as ingest does: a rawValue message newer than the
     * creation stamp of rawValue, carrying a past measured_at.
     */
    private void sendReading(String assetId, long measuredAt, double energyKwh) {
        Map message = [data_decoded: [readings: [[measured_at: measuredAt, energy_active_interval: energyKwh]]]]
        assetProcessingService.sendAttributeEvent(new AttributeEvent(assetId, "rawValue",
                ValueUtil.JSON.convertValue(message, ValueType.ObjectMap), System.currentTimeMillis()))
    }

    def "OpenRemote still stamps a value-less attribute of a created asset with the current time"() {
        given:
        def thing = new ThingAsset("TEST-RESET-PROBE-1")
        thing.setRealm(REALM)
        thing.getAttributes().addOrReplace(new Attribute("probe", ValueType.NUMBER))
        long before = System.currentTimeMillis()

        when:
        def id = assetStorageService.merge(thing).getId()

        then:
        storedTimestamp(id, "probe") >= before
    }

    def "OpenRemote still treats an event older than that stamp as outdated, although the attribute has no value"() {
        given:
        def thing = new ThingAsset("TEST-RESET-PROBE-2")
        thing.setRealm(REALM)
        thing.getAttributes().addOrReplace(new Attribute("probe", ValueType.NUMBER)
                .addMeta(new MetaItem<>(MetaItemType.STORE_DATA_POINTS)))
        def id = assetStorageService.merge(thing).getId()
        long past = System.currentTimeMillis() - DAY

        when:
        assetProcessingService.sendAttributeEvent(new AttributeEvent(id, "probe", 1.5d, past))

        then: "the data point is stored, the current value is not"
        conditions.eventually {
            assert datapointService.getDatapoints(new AttributeRef(id, "probe")).size() == 1
        }
        attribute(id, "probe").getValue().isEmpty()
    }

    def "creating an interval meter resets the timestamps of its value-less measurement attributes only"() {
        when:
        def id = createMeter("TEST-RESET-0001", [power_total: 4.0d, devEui: "AABBCCDDEEFF0001"])

        then:
        conditions.eventually {
            assert storedTimestamp(id, IntervalMeterProcessor.ENERGY) == 0L
            assert storedTimestamp(id, IntervalMeterProcessor.DAY_SUM) == 0L
            assert storedTimestamp(id, IntervalMeterProcessor.DAY_COUNT) == 0L
        }
        storedTimestamp(id, IntervalMeterProcessor.POWER) > 0L
        storedTimestamp(id, "devEui") > 0L
        storedTimestamp(id, "rawValue") > 0L
        attribute(id, IntervalMeterProcessor.POWER).getValue().orElse(null) == 4.0d
    }

    def "a past reading then sets the current values of a new interval meter, with one data point each"() {
        given:
        def id = createMeter("TEST-RESET-0002")
        conditions.eventually { assert storedTimestamp(id, IntervalMeterProcessor.DAY_SUM) == 0L }
        long at = intervalEnd(System.currentTimeMillis() - 2 * DAY)
        long dayStamp = IntervalDays.dayStampMillis(IntervalDays.dayOf(at))

        when:
        sendReading(id, at, 12.5d)

        then: "the decoder's daily and interval events set the current values"
        conditions.eventually {
            assert attribute(id, IntervalMeterProcessor.DAY_SUM).getValue().orElse(null) == 12.5d
            assert attribute(id, IntervalMeterProcessor.DAY_COUNT).getValue().orElse(null) == 1
            assert attribute(id, IntervalMeterProcessor.ENERGY).getValue().orElse(null) == 12.5d
        }
        storedTimestamp(id, IntervalMeterProcessor.DAY_SUM) == dayStamp
        storedTimestamp(id, IntervalMeterProcessor.ENERGY) == at

        and: "the history holds exactly the decoder's data points"
        datapointService.getDatapoints(new AttributeRef(id, IntervalMeterProcessor.DAY_SUM))*.timestamp == [dayStamp]
        datapointService.getDatapoints(new AttributeRef(id, IntervalMeterProcessor.ENERGY))*.timestamp == [at]
    }

    def "saving the meter again before data arrives resets the re-stamped timestamps again"() {
        given:
        def id = createMeter("TEST-RESET-0003")
        conditions.eventually { assert storedTimestamp(id, IntervalMeterProcessor.DAY_SUM) == 0L }

        when: "an ordinary save of the meter"
        def meter = assetStorageService.find(id, true)
        meter.setName("TEST-RESET-0003b")
        def saved = assetStorageService.merge(meter)

        then: "OpenRemote still stamps the value-less attribute with the current time on save"
        saved.getAttribute(IntervalMeterProcessor.DAY_SUM).orElseThrow().getTimestamp().orElse(0L) > 0L

        and: "the reset takes it back to 0, so a past reading still sets the current value"
        conditions.eventually {
            assert storedTimestamp(id, IntervalMeterProcessor.DAY_SUM) == 0L
        }
        sendReading(id, intervalEnd(System.currentTimeMillis() - DAY), 7.25d)
        conditions.eventually {
            assert attribute(id, IntervalMeterProcessor.DAY_SUM).getValue().orElse(null) == 7.25d
        }
    }
}
