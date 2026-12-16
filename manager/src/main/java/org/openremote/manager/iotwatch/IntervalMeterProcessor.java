package org.openremote.manager.iotwatch;

import org.openremote.model.attribute.AttributeEvent;
import org.openremote.model.datapoint.ValueDatapoint;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Processes one interval meter message: stores every interval as a data point, recomputes the
 * daily energy sum and interval count of each Prague day the message touches from storage, and returns
 * at most one attribute event per attribute carrying the newest value. Values are stored as received,
 * without unit conversion. Only attributes listed in the target names (those the asset has) are written.
 *
 * <p>No event is returned with a timestamp later than now: OpenRemote rewrites a future event timestamp
 * to now and then stores a second data point at now, which would count that Prague day twice. All data
 * points are still stored; an event carries the newest stored value whose timestamp is not in the future.
 * In particular, the daily values of the current Prague day (stamped 1 ms before its end) are stored but
 * not announced; an older day of the same message is announced instead.
 *
 * <p>The storage of one message runs under a per-asset lock ({@link AssetLocking}), so the daily data points
 * written here are always computed from every interval stored so far. The returned events are processed
 * asynchronously by OpenRemote in any order; {@link IntervalMeterEventInterceptor} stops OpenRemote from storing
 * them again as data points and recomputes the value of each daily event when it is processed, so a late event
 * can neither overwrite a data point nor leave a partial daily value on the attribute.
 */
public class IntervalMeterProcessor {

    public static final String POWER = "power_total";
    public static final String ENERGY = "energy_active_interval";
    public static final String DAY_SUM = "energy_consumption_day";
    public static final String DAY_COUNT = "interval_count_day";
    public static final Set<String> ATTRIBUTES = Set.of(POWER, ENERGY, DAY_SUM, DAY_COUNT);

    /**
     * Runs the storage of one message exclusively for its asset, so two messages touching the same Prague
     * day cannot interleave their read-compute-write of the daily values. In production this is a lock owned
     * by {@link IotWatchDecodeService}, not OpenRemote's asset lock, and it is not re-entrant.
     */
    @FunctionalInterface
    public interface AssetLocking {
        List<AttributeEvent> exclusively(String assetId, Supplier<List<AttributeEvent>> action);
    }

    /** No locking, for single-threaded callers such as unit tests. */
    public static final AssetLocking NO_LOCKING = (assetId, action) -> action.get();

    private final IntervalStore store;
    private final LongSupplier now;
    private final AssetLocking locking;

    public IntervalMeterProcessor(IntervalStore store) {
        this(store, System::currentTimeMillis);
    }

    /** @param now the clock (epoch millis) that decides which values are too new to announce */
    public IntervalMeterProcessor(IntervalStore store, LongSupplier now) {
        this(store, now, NO_LOCKING);
    }

    /** @param locking serialises the storage of messages per asset */
    public IntervalMeterProcessor(IntervalStore store, LongSupplier now, AssetLocking locking) {
        this.store = store;
        this.now = now;
        this.locking = locking;
    }

    /** Stores the intervals and daily values; returns the attribute events to dispatch. */
    public List<AttributeEvent> process(String assetId, Map<String, Object> message, Set<String> targetNames,
                                        long messageTimestamp, Consumer<String> warn) {
        return process(assetId, message, targetNames, null, Set.of(), IntervalDays.DEFAULT_INTERVAL_MINUTES,
            messageTimestamp, warn);
    }

    /**
     * As {@link #process(String, Map, Set, long, Consumer)}, routing the readings by the asset's
     * {@code external_id} selector and dropping fields a sibling sharing the devEui also claims. Warns
     * (without dropping any reading) when the reading spacing does not match {@code intervalMinutes}.
     */
    public List<AttributeEvent> process(String assetId, Map<String, Object> message, Set<String> targetNames,
                                        String selector, Set<String> contestedNames, int intervalMinutes,
                                        long messageTimestamp, Consumer<String> warn) {
        // A reading later than now is a forecast, not a measurement: bound the message timestamp by the clock,
        // independently of OpenRemote already rewriting a future event timestamp to now.
        long boundedTimestamp = Math.min(messageTimestamp, now.getAsLong());
        IntervalReadings.Parsed parsed = IntervalReadings.parse(message, boundedTimestamp, selector, contestedNames);
        parsed.warnings().forEach(warn);
        List<IntervalReadings.Interval> intervals = parsed.intervals();
        if (intervals.isEmpty()) {
            return List.of();
        }
        IntervalSpacing.check(intervals, intervalMinutes).ifPresent(warn);

        // Only storage runs under the asset lock; the caller dispatches the returned events afterwards.
        return locking.exclusively(assetId, () -> store(assetId, intervals, targetNames));
    }

    private List<AttributeEvent> store(String assetId, List<IntervalReadings.Interval> intervals,
                                       Set<String> targetNames) {
        long nowMillis = now.getAsLong();
        List<AttributeEvent> events = new ArrayList<>();
        storeIntervals(assetId, POWER, IntervalReadings.Interval::powerKw, intervals, targetNames, nowMillis, events);
        storeIntervals(assetId, ENERGY, IntervalReadings.Interval::energyKwh, intervals, targetNames, nowMillis,
            events);

        if (targetNames.contains(ENERGY) && targetNames.contains(DAY_SUM) && targetNames.contains(DAY_COUNT)) {
            storeDays(assetId, intervals, nowMillis, events);
        }
        return events;
    }

    private void storeIntervals(String assetId, String attribute, Function<IntervalReadings.Interval, Double> value,
                                List<IntervalReadings.Interval> intervals, Set<String> targetNames,
                                long nowMillis, List<AttributeEvent> events) {
        if (!targetNames.contains(attribute)) {
            return;
        }
        List<ValueDatapoint<?>> points = new ArrayList<>();
        for (IntervalReadings.Interval interval : intervals) {
            Double v = value.apply(interval);
            if (v != null) {
                points.add(new ValueDatapoint<>(interval.at(), v));
            }
        }
        if (points.isEmpty()) {
            return;
        }
        store.upsert(assetId, attribute, points);
        announceNewest(assetId, attribute, points, nowMillis, events);
    }

    private void storeDays(String assetId, List<IntervalReadings.Interval> intervals, long nowMillis,
                           List<AttributeEvent> events) {
        TreeSet<LocalDate> days = new TreeSet<>();
        for (IntervalReadings.Interval interval : intervals) {
            if (interval.energyKwh() != null) {
                days.add(IntervalDays.dayOf(interval.at()));
            }
        }
        if (days.isEmpty()) {
            return;
        }
        List<ValueDatapoint<?>> sums = new ArrayList<>();
        List<ValueDatapoint<?>> counts = new ArrayList<>();
        for (LocalDate day : days) {
            IntervalStore.DaySum daySum = store.sumDay(assetId, day);
            long stamp = IntervalDays.dayStampMillis(day);
            sums.add(new ValueDatapoint<>(stamp, Double.valueOf(daySum.kwh())));
            counts.add(new ValueDatapoint<>(stamp, Integer.valueOf(daySum.count())));
        }
        store.upsert(assetId, DAY_SUM, sums);
        store.upsert(assetId, DAY_COUNT, counts);

        announceNewest(assetId, DAY_SUM, sums, nowMillis, events);
        announceNewest(assetId, DAY_COUNT, counts, nowMillis, events);
    }

    /**
     * Adds an event for the newest point (points ascending by timestamp) not later than now; none when
     * every point is in the future.
     */
    private static void announceNewest(String assetId, String attribute, List<ValueDatapoint<?>> points,
                                       long nowMillis, List<AttributeEvent> events) {
        for (int i = points.size() - 1; i >= 0; i--) {
            ValueDatapoint<?> point = points.get(i);
            if (point.getTimestamp() <= nowMillis) {
                events.add(new AttributeEvent(assetId, attribute, point.getValue(), point.getTimestamp()));
                return;
            }
        }
    }
}
