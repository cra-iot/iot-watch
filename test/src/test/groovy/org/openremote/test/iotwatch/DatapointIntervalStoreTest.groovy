package org.openremote.test.iotwatch

import org.openremote.container.persistence.PersistenceService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetDatapointService
import org.openremote.manager.iotwatch.DatapointIntervalStore
import org.openremote.manager.iotwatch.IntervalMeterProcessor
import org.openremote.manager.iotwatch.IntervalStore
import org.openremote.manager.security.ManagerIdentityService
import org.openremote.model.attribute.AttributeRef
import org.openremote.model.datapoint.ValueDatapoint
import org.openremote.model.electricityinterval.ElectricityIntervalMeterAsset
import org.openremote.model.security.Realm
import org.openremote.test.ManagerContainerTrait
import spock.lang.IgnoreIf
import spock.lang.Shared
import spock.lang.Specification

import java.time.Instant
import java.time.LocalDate

// Boots the OpenRemote container (ManagerContainerTrait), which needs a running PostgreSQL and Keycloak.
// Runs only when OR_CONTAINER_TESTS=true (i.e. the dev stack is up); otherwise the spec is skipped.
// Fixtures use their own realm; all identifiers are fixture values, never real device codes.
// Rerunnable against a persistent dev database: leftovers of an aborted run are purged before the
// fixtures are created, and cleanupSpec removes the fixture realm with its assets.
@IgnoreIf({ env['OR_CONTAINER_TESTS'] != 'true' })
class DatapointIntervalStoreTest extends Specification implements ManagerContainerTrait {

    static final String REALM = "interval-test"
    static final String ENERGY = IntervalMeterProcessor.ENERGY

    @Shared AssetStorageService assetStorageService
    @Shared AssetDatapointService datapointService
    @Shared DatapointIntervalStore store

    def setupSpec() {
        def container = startContainer(defaultConfig(findEphemeralPort()), defaultServices())
        def identityProvider = container.getService(ManagerIdentityService).getIdentityProvider()
        assetStorageService = container.getService(AssetStorageService)
        datapointService = container.getService(AssetDatapointService)

        FleetEndpointTest.removeFixtureRealm(identityProvider, assetStorageService, REALM)
        identityProvider.createRealm(new Realm().setName(REALM).setDisplayName(REALM).setEnabled(true))

        store = new DatapointIntervalStore(datapointService, container.getService(PersistenceService))
    }

    def cleanupSpec() {
        if (container == null) {
            return
        }
        FleetEndpointTest.removeFixtureRealm(
                container.getService(ManagerIdentityService).getIdentityProvider(),
                container.getService(AssetStorageService), REALM)
    }

    static String createMeter(AssetStorageService assetStorageService, String name) {
        def meter = new ElectricityIntervalMeterAsset(name)
        meter.setRealm(REALM)
        return assetStorageService.merge(meter).getId()
    }

    static long ms(String instant) {
        return Instant.parse(instant).toEpochMilli()
    }

    def "an upsert of an existing timestamp replaces the value"() {
        given:
        def assetId = createMeter(assetStorageService, "TEST-INTERVAL-0001")
        long at = ms("2026-11-19T10:00:00Z")

        when:
        store.upsert(assetId, ENERGY, [new ValueDatapoint<>(at, 1.0d)] as List<ValueDatapoint<?>>)
        store.upsert(assetId, ENERGY, [new ValueDatapoint<>(at, 2.5d)] as List<ValueDatapoint<?>>)
        def points = datapointService.getDatapoints(new AttributeRef(assetId, ENERGY))

        then:
        points.size() == 1
        (points[0].value as Number).doubleValue() == 2.5d
    }

    def "a day sums the intervals ending after its start up to its end"() {
        given:
        def assetId = createMeter(assetStorageService, "TEST-INTERVAL-0002")
        store.upsert(assetId, ENERGY, [
                new ValueDatapoint<>(ms("2026-11-18T23:00:00Z"), 9.0d),
                new ValueDatapoint<>(ms("2026-11-18T23:15:00Z"), 1.25d),
                new ValueDatapoint<>(ms("2026-11-19T23:00:00Z"), 0.5d)
        ] as List<ValueDatapoint<?>>)

        expect: "2026-11-18T23:00Z is Prague midnight, the last interval of the previous day"
        store.sumDay(assetId, LocalDate.parse("2026-11-19")) == new IntervalStore.DaySum(1.75d, 2)
    }
}
