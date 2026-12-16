package org.openremote.manager.iotwatch;

import jakarta.persistence.EntityManager;
import org.openremote.manager.event.AttributeEventInterceptor;
import org.openremote.model.attribute.AttributeEvent;
import org.openremote.model.attribute.MetaItem;
import org.openremote.model.attribute.MetaMap;
import org.openremote.model.electricityinterval.ElectricityIntervalMeterAsset;
import org.openremote.model.value.MetaItemType;

import java.time.LocalDate;

/**
 * Makes {@link IntervalMeterProcessor} the only data point writer of the interval meter attributes it
 * decodes, although OpenRemote processes attribute events in any order.
 *
 * <p>The processor stores the interval and daily data points itself, under its per-asset lock, and returns
 * attribute events only to update the attribute values. OpenRemote processes those events on several threads,
 * and {@code AssetDatapointService} would store each event's value again, on another thread and later, so an
 * earlier message's value (a partial daily total, or an interval value since corrected by a re-send) could
 * overwrite the correct data point. For the decoder's events (no source) of an interval meter this interceptor:
 * <ul>
 *   <li>gives the event its own copy of the meta with {@code storeDataPoints = false}, so
 *       {@code AssetDatapointService} (which reads the flag from the event, also for an outdated event)
 *       does not store a data point. The asset's attribute keeps {@code storeDataPoints}, so the Manager UI
 *       still lists its history;</li>
 *   <li>for the daily sum and count, replaces the value with the day recomputed from the stored intervals,
 *       so whichever event is processed last carries the final value.</li>
 * </ul>
 * Writes from any other source (rules, a superuser in the Manager UI) are left to OpenRemote.
 *
 * <p>OpenRemote calls interceptors under its asset lock inside the event's transaction: this class reads
 * through the given {@link EntityManager} and takes no lock. It never consumes the event. If the recompute
 * fails, OpenRemote drops the event (interceptor failure) and the attribute keeps its previous value; the data
 * points are already stored and the next event of that day sets the value.
 */
public class IntervalMeterEventInterceptor implements AttributeEventInterceptor {

    /** The day's interval sum and count, read through the event's transaction. */
    @FunctionalInterface
    public interface DaySums {
        IntervalStore.DaySum sumDay(EntityManager em, String assetId, LocalDate day);
    }

    private final DaySums daySums;

    public IntervalMeterEventInterceptor(DaySums daySums) {
        this.daySums = daySums;
    }

    /** Whether the (enriched) event belongs to an interval meter, from the event alone. */
    public static boolean isIntervalMeter(AttributeEvent event) {
        return ElectricityIntervalMeterAsset.class.equals(event.getAssetClass());
    }

    @Override
    public boolean intercept(EntityManager em, AttributeEvent event) {
        String name = event.getName();
        if (!IntervalMeterProcessor.ATTRIBUTES.contains(name) || event.getSource() != null
                || !isIntervalMeter(event)) {
            return false;
        }
        boolean sum = IntervalMeterProcessor.DAY_SUM.equals(name);
        if (sum || IntervalMeterProcessor.DAY_COUNT.equals(name)) {
            LocalDate day = IntervalDays.dayOf(event.getTimestamp());
            IntervalStore.DaySum daySum = daySums.sumDay(em, event.getId(), day);
            event.setValue(sum ? Double.valueOf(daySum.kwh()) : Integer.valueOf(daySum.count()));
        }

        // A copy: the event's meta is the attribute's own meta map of the loaded asset.
        MetaMap meta = event.getMeta() == null ? new MetaMap() : new MetaMap(event.getMeta());
        meta.addOrReplace(new MetaItem<>(MetaItemType.STORE_DATA_POINTS, false));
        event.setMeta(meta);
        return false;
    }
}
