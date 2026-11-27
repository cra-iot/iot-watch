package org.openremote.test.iotwatch

import org.openremote.manager.iotwatch.IntervalDays
import org.openremote.manager.iotwatch.IntervalMeterProcessor
import org.openremote.manager.iotwatch.IntervalStore
import org.openremote.model.datapoint.ValueDatapoint

import java.time.LocalDate

/** In-memory IntervalStore for unit tests: one time-ordered map of points per assetId|attribute. */
class FakeIntervalStore implements IntervalStore {

    final Map<String, TreeMap<Long, Object>> points = [:]
    int upsertCalls = 0

    @Override
    void upsert(String assetId, String attribute, List<ValueDatapoint<?>> values) {
        upsertCalls++
        def series = points.computeIfAbsent(key(assetId, attribute)) { new TreeMap<Long, Object>() }
        values.each { series.put(it.timestamp, it.value) }
    }

    @Override
    IntervalStore.DaySum sumDay(String assetId, LocalDate day) {
        long start = IntervalDays.dayStartMillis(day)
        long end = IntervalDays.dayEndMillis(day)
        def inDay = series(assetId, IntervalMeterProcessor.ENERGY)
            .findAll { at, value -> at > start && at <= end && value instanceof Number }
        double kwh = inDay.values().sum(0d) { ((Number) it).doubleValue() } as double
        return new IntervalStore.DaySum(kwh, inDay.size())
    }

    /** The stored points of one attribute, ordered by timestamp; empty when none were stored. */
    TreeMap<Long, Object> series(String assetId, String attribute) {
        return points.get(key(assetId, attribute)) ?: new TreeMap<Long, Object>()
    }

    boolean has(String assetId, String attribute) {
        return points.containsKey(key(assetId, attribute))
    }

    static String key(String assetId, String attribute) {
        return assetId + "|" + attribute
    }
}
