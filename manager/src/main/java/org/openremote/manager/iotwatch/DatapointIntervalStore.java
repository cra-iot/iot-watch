package org.openremote.manager.iotwatch;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.openremote.container.persistence.PersistenceService;
import org.openremote.manager.datapoint.AssetDatapointService;
import org.openremote.model.datapoint.ValueDatapoint;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * IntervalStore on OpenRemote's asset_datapoint table: upserts go through AssetDatapointService (one JDBC
 * batch with ON CONFLICT ... DO UPDATE), the daily sum is one raw SQL query. The timestamp column holds
 * JVM-default-zone local time, bound via {@link PeriodValueRepository#stored(Instant)}.
 */
public class DatapointIntervalStore implements IntervalStore {

    private static final String SUM_DAY_SQL =
            "SELECT coalesce(sum((value #>> '{}')::numeric), 0) AS kwh, count(*) AS n "
                    + "FROM asset_datapoint "
                    + "WHERE entity_id = ? AND attribute_name = '" + IntervalMeterProcessor.ENERGY + "' "
                    + "AND jsonb_typeof(value) = 'number' AND timestamp > ? AND timestamp <= ?";

    private final AssetDatapointService datapoints;
    private final PersistenceService persistence;

    public DatapointIntervalStore(AssetDatapointService datapoints, PersistenceService persistence) {
        this.datapoints = datapoints;
        this.persistence = persistence;
    }

    @Override
    public void upsert(String assetId, String attribute, List<ValueDatapoint<?>> points) {
        if (points.isEmpty()) {
            return;
        }
        datapoints.upsertValues(assetId, attribute, points);
    }

    @Override
    public DaySum sumDay(String assetId, LocalDate day) {
        return persistence.doReturningTransaction(em -> sumDay(em, assetId, day));
    }

    /** As {@link #sumDay(String, LocalDate)}, inside the caller's transaction. */
    public static DaySum sumDay(EntityManager em, String assetId, LocalDate day) {
        Instant start = Instant.ofEpochMilli(IntervalDays.dayStartMillis(day));
        Instant end = Instant.ofEpochMilli(IntervalDays.dayEndMillis(day));
        return em.unwrap(Session.class).doReturningWork(connection -> {
            try (PreparedStatement st = connection.prepareStatement(SUM_DAY_SQL)) {
                st.setString(1, assetId);
                st.setObject(2, PeriodValueRepository.stored(start));
                st.setObject(3, PeriodValueRepository.stored(end));
                try (ResultSet rs = st.executeQuery()) {
                    rs.next();
                    return new DaySum(rs.getBigDecimal("kwh").doubleValue(), rs.getInt("n"));
                }
            }
        });
    }
}
