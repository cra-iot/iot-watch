package org.openremote.model.electricityinterval;

import jakarta.persistence.Entity;

import java.util.Optional;

import org.openremote.model.Constants;
import org.openremote.model.asset.Asset;
import org.openremote.model.asset.AssetDescriptor;
import org.openremote.model.attribute.MetaItem;
import org.openremote.model.meter.DeliveryPoint;
import org.openremote.model.value.AttributeDescriptor;
import org.openremote.model.value.MetaItemType;
import org.openremote.model.value.ValueDescriptor;
import org.openremote.model.value.ValueType;

/**
 * Electricity meter fed by interval data from the distributor portal (15 minutes unless
 * interval_minutes says otherwise).
 *
 * The data is scraped from the distributor portal and arrives as a list of readings, one per
 * interval. By design there is no meter state (no registers, no total): the type only
 * carries the interval power and energy and the daily consumption derived from them.
 *
 * devEui + rawValue are required, as on every IoT Watch type. All four measurements are required
 * descriptors too (not optional): assets are created by hand in the Manager UI, so every new
 * asset must get them automatically. Attribute-name strings equal the decoder's canonical
 * snake_case keys. energy_consumption_day and interval_count_day are derived by the decoder and
 * are not decodable keys.
 *
 * See docs/electricity-interval-meter-dictionary.md for the key contract and
 * docs/ingest-data-spec.md for the device-agnostic envelope, reserved keys and failure signalling.
 */
@Entity
public class ElectricityIntervalMeterAsset extends Asset<ElectricityIntervalMeterAsset> {

    // -- Identity / ingest ----------------------------------------------------

    public static final AttributeDescriptor<String> DEV_EUI_ATTRIBUTE_DESCRIPTOR =
            new AttributeDescriptor<>("devEui", ValueType.TEXT,
                    new MetaItem<>(MetaItemType.LABEL, "Identifikátor zařízení (devEUI)"),
                    new MetaItem<>(MetaItemType.ACCESS_RESTRICTED_READ));

    public static final AttributeDescriptor<ValueType.ObjectMap> RAW_VALUE_ATTRIBUTE_DESCRIPTOR =
            new AttributeDescriptor<>("rawValue", ValueType.JSON_OBJECT,
                    new MetaItem<>(MetaItemType.LABEL, "Surová data"),
                    new MetaItem<>(MetaItemType.READ_ONLY),
                    new MetaItem<>(MetaItemType.RULE_STATE));

    public static final AttributeDescriptor<String> METER_ID_ATTRIBUTE_DESCRIPTOR =
            new AttributeDescriptor<>("meter_id", ValueType.TEXT,
                    new MetaItem<>(MetaItemType.LABEL, "Výrobní číslo elektroměru"),
                    new MetaItem<>(MetaItemType.READ_ONLY),
                    new MetaItem<>(MetaItemType.ACCESS_RESTRICTED_READ))
                    .withOptional(true);

    // Operator-provisioned routing/binding key; not READ_ONLY, not decoded.
    public static final AttributeDescriptor<String> EXTERNAL_ID_ATTRIBUTE_DESCRIPTOR =
            new AttributeDescriptor<>("external_id", ValueType.TEXT,
                    new MetaItem<>(MetaItemType.LABEL, "Externí identifikátor"),
                    new MetaItem<>(MetaItemType.ACCESS_RESTRICTED_READ))
                    .withOptional(true);

    // Operator-provisioned interval length in minutes (default 15, must divide 60); not READ_ONLY,
    // not decoded.
    public static final AttributeDescriptor<Integer> INTERVAL_MINUTES_ATTRIBUTE_DESCRIPTOR =
            new AttributeDescriptor<>("interval_minutes", ValueType.POSITIVE_INTEGER,
                    new MetaItem<>(MetaItemType.LABEL, "Délka intervalu [min]"),
                    new MetaItem<>(MetaItemType.ACCESS_RESTRICTED_READ))
                    .withOptional(true);

    // Operator-provisioned delivery-point identifier (EAN); shared name across every meter type.
    // Never decoded.
    public static final AttributeDescriptor<String> DELIVERY_POINT_ID_ATTRIBUTE_DESCRIPTOR =
            DeliveryPoint.descriptor();

    // -- Measurements (required, see class Javadoc) ---------------------------

    public static final AttributeDescriptor<Double> POWER_TOTAL_ATTRIBUTE_DESCRIPTOR =
            measurement("power_total", "Příkon za interval", ValueType.NUMBER,
                    Constants.UNITS_KILO, Constants.UNITS_WATT);

    public static final AttributeDescriptor<Double> ENERGY_ACTIVE_INTERVAL_ATTRIBUTE_DESCRIPTOR =
            measurement("energy_active_interval", "Spotřeba za interval", ValueType.NUMBER,
                    Constants.UNITS_KILO, Constants.UNITS_WATT, Constants.UNITS_HOUR);

    public static final AttributeDescriptor<Double> ENERGY_CONSUMPTION_DAY_ATTRIBUTE_DESCRIPTOR =
            measurement("energy_consumption_day", "Denní spotřeba", ValueType.NUMBER,
                    Constants.UNITS_KILO, Constants.UNITS_WATT, Constants.UNITS_HOUR);

    public static final AttributeDescriptor<Integer> INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR =
            measurement("interval_count_day", "Počet intervalů za den", ValueType.POSITIVE_INTEGER);

    public static final AssetDescriptor<ElectricityIntervalMeterAsset> ELECTRICITY_INTERVAL_METER_ASSET_DESCRIPTOR =
            new AssetDescriptor<>("meter-electric", "7CB342", ElectricityIntervalMeterAsset.class);

    // -- Descriptor factory helper (measurement meta is identical everywhere) --

    private static <T> AttributeDescriptor<T> measurement(String name, String label,
                                                          ValueDescriptor<T> type,
                                                          String... units) {
        AttributeDescriptor<T> d = new AttributeDescriptor<>(name, type,
                new MetaItem<>(MetaItemType.LABEL, label),
                new MetaItem<>(MetaItemType.READ_ONLY),
                new MetaItem<>(MetaItemType.RULE_STATE),
                new MetaItem<>(MetaItemType.STORE_DATA_POINTS),
                new MetaItem<>(MetaItemType.ACCESS_RESTRICTED_READ));
        return units.length > 0 ? d.withUnits(units) : d;
    }

    protected ElectricityIntervalMeterAsset() {
        // For JPA/Jackson
    }

    public ElectricityIntervalMeterAsset(String name) {
        super(name);
    }

    // -- Getters --------------------------------------------------------------

    public Optional<String> getDevEui() { return getAttributes().getValue(DEV_EUI_ATTRIBUTE_DESCRIPTOR); }
    public Optional<ValueType.ObjectMap> getRawValue() { return getAttributes().getValue(RAW_VALUE_ATTRIBUTE_DESCRIPTOR); }
    public Optional<String> getMeterId() { return getAttributes().getValue(METER_ID_ATTRIBUTE_DESCRIPTOR); }
    public Optional<String> getExternalId() { return getAttributes().getValue(EXTERNAL_ID_ATTRIBUTE_DESCRIPTOR); }
    public Optional<Integer> getIntervalMinutes() { return getAttributes().getValue(INTERVAL_MINUTES_ATTRIBUTE_DESCRIPTOR); }
    public Optional<String> getDeliveryPointId() { return getAttributes().getValue(DELIVERY_POINT_ID_ATTRIBUTE_DESCRIPTOR); }

    public Optional<Double> getPowerTotal() { return getAttributes().getValue(POWER_TOTAL_ATTRIBUTE_DESCRIPTOR); }
    public Optional<Double> getEnergyActiveInterval() { return getAttributes().getValue(ENERGY_ACTIVE_INTERVAL_ATTRIBUTE_DESCRIPTOR); }
    public Optional<Double> getEnergyConsumptionDay() { return getAttributes().getValue(ENERGY_CONSUMPTION_DAY_ATTRIBUTE_DESCRIPTOR); }
    public Optional<Integer> getIntervalCountDay() { return getAttributes().getValue(INTERVAL_COUNT_DAY_ATTRIBUTE_DESCRIPTOR); }
}
