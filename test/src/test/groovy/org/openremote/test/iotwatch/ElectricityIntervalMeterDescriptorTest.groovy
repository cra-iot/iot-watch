package org.openremote.test.iotwatch

import org.openremote.model.Constants
import org.openremote.model.electricityinterval.ElectricityIntervalMeterAsset
import org.openremote.model.meter.DeliveryPoint
import org.openremote.model.util.ValueUtil
import org.openremote.model.value.MetaItemType
import org.openremote.model.value.ValueType
import spock.lang.Shared
import spock.lang.Specification

class ElectricityIntervalMeterDescriptorTest extends Specification {

    @Shared
    def measurements = [
        ElectricityIntervalMeterAsset.POWER_TOTAL_ATTRIBUTE_DESCRIPTOR,
        ElectricityIntervalMeterAsset.ENERGY_ACTIVE_INTERVAL_ATTRIBUTE_DESCRIPTOR,
        ElectricityIntervalMeterAsset.ENERGY_CONSUMPTION_DAY_ATTRIBUTE_DESCRIPTOR,
        ElectricityIntervalMeterAsset.INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR
    ]

    def setupSpec() {
        ValueUtil.initialise(null)
    }

    def "identity attributes match the other meter types"() {
        expect:
        !ElectricityIntervalMeterAsset.DEV_EUI_ATTRIBUTE_DESCRIPTOR.isOptional()
        !ElectricityIntervalMeterAsset.RAW_VALUE_ATTRIBUTE_DESCRIPTOR.isOptional()
        ElectricityIntervalMeterAsset.METER_ID_ATTRIBUTE_DESCRIPTOR.isOptional()
        ElectricityIntervalMeterAsset.METER_ID_ATTRIBUTE_DESCRIPTOR.name == "meter_id"
        ElectricityIntervalMeterAsset.EXTERNAL_ID_ATTRIBUTE_DESCRIPTOR.isOptional()
        ElectricityIntervalMeterAsset.EXTERNAL_ID_ATTRIBUTE_DESCRIPTOR.name == "external_id"
        ElectricityIntervalMeterAsset.DELIVERY_POINT_ID_ATTRIBUTE_DESCRIPTOR.isOptional()
        ElectricityIntervalMeterAsset.DELIVERY_POINT_ID_ATTRIBUTE_DESCRIPTOR == DeliveryPoint.descriptor()
    }

    def "measurement attributes are required so every new asset gets them"() {
        expect:
        measurements.every { !it.isOptional() }
    }

    def "units"() {
        expect:
        ElectricityIntervalMeterAsset.POWER_TOTAL_ATTRIBUTE_DESCRIPTOR.units ==
                [Constants.UNITS_KILO, Constants.UNITS_WATT] as String[]
        ElectricityIntervalMeterAsset.ENERGY_ACTIVE_INTERVAL_ATTRIBUTE_DESCRIPTOR.units ==
                [Constants.UNITS_KILO, Constants.UNITS_WATT, Constants.UNITS_HOUR] as String[]
        ElectricityIntervalMeterAsset.ENERGY_CONSUMPTION_DAY_ATTRIBUTE_DESCRIPTOR.units ==
                [Constants.UNITS_KILO, Constants.UNITS_WATT, Constants.UNITS_HOUR] as String[]
        !ElectricityIntervalMeterAsset.INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR.units
        ElectricityIntervalMeterAsset.INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR.type == ValueType.POSITIVE_INTEGER
    }

    def "measurement meta"() {
        expect:
        measurements.every { d ->
            [MetaItemType.READ_ONLY, MetaItemType.STORE_DATA_POINTS, MetaItemType.RULE_STATE,
             MetaItemType.ACCESS_RESTRICTED_READ].every { d.getMeta().has(it) }
        }
    }

    def "label of '#descriptor.name' is '#label'"() {
        expect:
        descriptor.getMeta().get(MetaItemType.LABEL).get().value.get() == label

        where:
        descriptor                                                                | label
        ElectricityIntervalMeterAsset.POWER_TOTAL_ATTRIBUTE_DESCRIPTOR             | "Příkon za interval"
        ElectricityIntervalMeterAsset.ENERGY_ACTIVE_INTERVAL_ATTRIBUTE_DESCRIPTOR  | "Spotřeba za interval"
        ElectricityIntervalMeterAsset.ENERGY_CONSUMPTION_DAY_ATTRIBUTE_DESCRIPTOR  | "Denní spotřeba"
        ElectricityIntervalMeterAsset.INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR      | "Počet intervalů za den"
        ElectricityIntervalMeterAsset.INTERVAL_MINUTES_ATTRIBUTE_DESCRIPTOR       | "Délka intervalu [min]"
    }

    def "interval_minutes is an optional operator setting readable by restricted users"() {
        given:
        def d = ElectricityIntervalMeterAsset.INTERVAL_MINUTES_ATTRIBUTE_DESCRIPTOR

        expect:
        d.name == "interval_minutes"
        d.type == ValueType.POSITIVE_INTEGER
        d.optional
        d.meta.has(MetaItemType.ACCESS_RESTRICTED_READ)
        !d.meta.has(MetaItemType.READ_ONLY)
        !d.meta.has(MetaItemType.STORE_DATA_POINTS)
        !d.meta.has(MetaItemType.RULE_STATE)
    }

    def "asset info is registered"() {
        expect:
        ValueUtil.getAssetInfo("ElectricityIntervalMeterAsset").isPresent()
    }
}
