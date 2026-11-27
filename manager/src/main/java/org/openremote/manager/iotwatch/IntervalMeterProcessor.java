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

/**
 * Processes one interval meter message: stores every 15-minute interval as a data point, recomputes the
 * daily energy sum and interval count of each Prague day the message touches from storage, and returns
 * at most one attribute event per attribute carrying the newest value. Values are stored as received,
 * without unit conversion. Only attributes listed in the target names (those the asset has) are written.
 */
public class IntervalMeterProcessor {

    public static final String POWER = "power_total";
    public static final String ENERGY = "energy_active_interval";
    public static final String DAY_SUM = "energy_consumption_day";
    public static final String DAY_COUNT = "interval_count_day";
    public static final Set<String> ATTRIBUTES = Set.of(POWER, ENERGY, DAY_SUM, DAY_COUNT);

    private final IntervalStore store;

    public IntervalMeterProcessor(IntervalStore store) {
        this.store = store;
    }

    /** Stores the intervals and daily values; returns the attribute events to dispatch. */
    public List<AttributeEvent> process(String assetId, Map<String, Object> message, Set<String> targetNames,
                                        long messageTimestamp, Consumer<String> warn) {
        IntervalReadings.Parsed parsed = IntervalReadings.parse(message, messageTimestamp);
        parsed.warnings().forEach(warn);
        List<IntervalReadings.Interval> intervals = parsed.intervals();
        if (intervals.isEmpty()) {
            return List.of();
        }

        List<AttributeEvent> events = new ArrayList<>();
        storeIntervals(assetId, POWER, IntervalReadings.Interval::powerKw, intervals, targetNames, events);
        storeIntervals(assetId, ENERGY, IntervalReadings.Interval::energyKwh, intervals, targetNames, events);

        if (targetNames.contains(ENERGY) && targetNames.contains(DAY_SUM) && targetNames.contains(DAY_COUNT)) {
            storeDays(assetId, intervals, events);
        }
        return events;
    }

    private void storeIntervals(String assetId, String attribute, Function<IntervalReadings.Interval, Double> value,
                                List<IntervalReadings.Interval> intervals, Set<String> targetNames,
                                List<AttributeEvent> events) {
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
        // Intervals are sorted ascending, so the last point is the newest one carrying a value.
        ValueDatapoint<?> newest = points.get(points.size() - 1);
        events.add(new AttributeEvent(assetId, attribute, newest.getValue(), newest.getTimestamp()));
    }

    private void storeDays(String assetId, List<IntervalReadings.Interval> intervals, List<AttributeEvent> events) {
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

        ValueDatapoint<?> newestSum = sums.get(sums.size() - 1);
        ValueDatapoint<?> newestCount = counts.get(counts.size() - 1);
        events.add(new AttributeEvent(assetId, DAY_SUM, newestSum.getValue(), newestSum.getTimestamp()));
        events.add(new AttributeEvent(assetId, DAY_COUNT, newestCount.getValue(), newestCount.getTimestamp()));
    }
}
