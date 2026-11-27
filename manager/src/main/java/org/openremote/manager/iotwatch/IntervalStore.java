package org.openremote.manager.iotwatch;

import org.openremote.model.datapoint.ValueDatapoint;

import java.time.LocalDate;
import java.util.List;

/** Data point storage of an interval meter: batch upserts and the daily energy sum read back from storage. */
public interface IntervalStore {

    record DaySum(double kwh, int count) {}

    /** Inserts the points, replacing the value of a point that already exists at the same timestamp. */
    void upsert(String assetId, String attribute, List<ValueDatapoint<?>> points);

    /** Sum and count of energy_active_interval points with dayStartMillis &lt; timestamp &lt;= dayEndMillis. */
    DaySum sumDay(String assetId, LocalDate day);
}
