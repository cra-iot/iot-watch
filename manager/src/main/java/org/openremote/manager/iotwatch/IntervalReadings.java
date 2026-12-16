package org.openremote.manager.iotwatch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Parses the {@code readings} list of an interval meter message: one interval per
 * entry, each with its end time {@code measured_at} (epoch millis), {@code power_total} (kW)
 * and {@code energy_active_interval} (kWh). No unit conversion happens here.
 *
 * <p>A reading with a missing, non-integral or out-of-window {@code measured_at}, or with
 * neither value numeric, is dropped and reported as a warning; the caller logs the warnings.
 * A {@code measured_at} later than the message timestamp is dropped as well: an interval cannot
 * end after it was delivered, and OpenRemote rewrites a future event timestamp to now, which
 * would store a second data point in the same Prague day and count that day twice.
 * For a repeated {@code measured_at} the readings are merged field by field: a value of the later reading
 * in the list wins, a value only the earlier one carries is kept, and a warning is reported.
 *
 * <p>The same routing and failure rules as {@link ReadingRouter} apply: a reading flagged
 * {@code decoded:false} or {@code ok:false} is dropped; a reading tagged with {@code external_id}
 * is kept only when it equals the asset's selector; an untagged reading loses the fields a sibling
 * asset sharing the devEui also claims ({@code contestedNames}).
 */
public final class IntervalReadings {

    public record Interval(long at, Double powerKw, Double energyKwh) {}

    public record Parsed(List<Interval> intervals, List<String> warnings) {}

    private static final String READINGS = "readings";
    private static final String MEASURED_AT = "measured_at";
    private static final String EXTERNAL_ID = "external_id";
    private static final String POWER_TOTAL = "power_total";
    private static final String ENERGY_ACTIVE_INTERVAL = "energy_active_interval";

    /** Longest rendering of a rejected value that reaches the log. */
    private static final int MAX_REPORTED_VALUE_CHARS = 64;

    private IntervalReadings() {
    }

    public static Parsed parse(Map<String, Object> message, long messageTimestamp) {
        return parse(message, messageTimestamp, null, Set.of());
    }

    /**
     * @param selector       the asset's {@code external_id} selector, or {@code null} when it has none
     * @param contestedNames fields a sibling asset sharing the devEui also claims
     */
    public static Parsed parse(Map<String, Object> message, long messageTimestamp, String selector,
                               Set<String> contestedNames) {
        Map<?, ?> decoded = DeviceDecoder.successfulDecodedPayload(message);
        if (decoded == null) {
            return new Parsed(List.of(), List.of());
        }
        List<?> readings = readingList(decoded.get(READINGS));
        if (readings == null) {
            return new Parsed(List.of(), List.of("no readings list in " + IotWatchDecodeService.DATA_DECODED_KEY));
        }

        List<String> warnings = new ArrayList<>();
        TreeMap<Long, Interval> byTime = new TreeMap<>();
        for (Object o : readings) {
            if (!(o instanceof Map<?, ?> reading)) {
                warnings.add("dropped a reading that is not an object");
                continue;
            }
            if (DeviceDecoder.isFailedDecode(reading)) {
                warnings.add("dropped a reading flagged as a failed decode");
                continue;
            }
            Object ext = reading.get(EXTERNAL_ID);
            if (ext != null && (selector == null || !String.valueOf(ext).equals(selector))) {
                continue;
            }
            Long at = measuredAt(reading.get(MEASURED_AT), messageTimestamp, warnings);
            if (at == null) {
                continue;
            }
            Double power = reading.get(POWER_TOTAL) instanceof Number n ? n.doubleValue() : null;
            Double energy = reading.get(ENERGY_ACTIVE_INTERVAL) instanceof Number n ? n.doubleValue() : null;
            if (ext == null && !contestedNames.isEmpty()) {
                List<String> dropped = new ArrayList<>();
                if (power != null && contestedNames.contains(POWER_TOTAL)) {
                    power = null;
                    dropped.add(POWER_TOTAL);
                }
                if (energy != null && contestedNames.contains(ENERGY_ACTIVE_INTERVAL)) {
                    energy = null;
                    dropped.add(ENERGY_ACTIVE_INTERVAL);
                }
                if (!dropped.isEmpty()) {
                    warnings.add("dropped contested field(s) " + dropped + " from an untagged reading at " + at
                        + "; set external_id to route it");
                    if (power == null && energy == null) {
                        continue;
                    }
                }
            }
            if (power == null && energy == null) {
                warnings.add("dropped reading at " + at + " without a numeric " + POWER_TOTAL + " or "
                    + ENERGY_ACTIVE_INTERVAL);
                continue;
            }
            Interval previous = byTime.get(at);
            if (previous != null) {
                warnings.add("repeated reading at " + at + " merged field by field, the later values win");
                power = power != null ? power : previous.powerKw();
                energy = energy != null ? energy : previous.energyKwh();
            }
            byTime.put(at, new Interval(at, power, energy));
        }
        return new Parsed(List.copyOf(byTime.values()), warnings);
    }

    /**
     * The measurement time, or {@code null} (with a warning) when absent, not integral, outside the
     * window or later than the message timestamp.
     */
    private static Long measuredAt(Object raw, long messageTimestamp, List<String> warnings) {
        if (!(raw instanceof Number number)) {
            warnings.add("dropped reading with " + MEASURED_AT + " " + describe(raw)
                + " (not a number of epoch millis)");
            return null;
        }
        double value = number.doubleValue();
        if (!Double.isFinite(value) || value != Math.floor(value)) {
            warnings.add("dropped reading with " + MEASURED_AT + " " + describe(raw)
                + " (not a finite integral number of epoch millis)");
            return null;
        }
        // Checked as double before narrowing so a huge integer cannot wrap into the window.
        if (value < (double) (messageTimestamp - ReadingRouter.MAX_BACKDATE_MILLIS)
            || value > (double) (messageTimestamp + ReadingRouter.MAX_FUTURE_SKEW_MILLIS)) {
            warnings.add("dropped reading with " + MEASURED_AT + " " + describe(raw)
                + " outside the validity window around message timestamp " + messageTimestamp);
            return null;
        }
        if (value > (double) messageTimestamp) {
            warnings.add("dropped reading with " + MEASURED_AT + " " + describe(raw)
                + " later than message timestamp " + messageTimestamp);
            return null;
        }
        return number.longValue();
    }

    /** Both array representations occur: {@code Object[]} from the production JSON mapper, {@code List} in code. */
    private static List<?> readingList(Object value) {
        if (value instanceof Object[] array) {
            return Arrays.asList(array);
        }
        return value instanceof List<?> list ? list : null;
    }

    private static String describe(Object raw) {
        if (raw == null) {
            return "null";
        }
        String text = String.valueOf(raw);
        String shown = text.length() <= MAX_REPORTED_VALUE_CHARS
            ? text
            : text.substring(0, MAX_REPORTED_VALUE_CHARS) + "...(" + text.length() + " chars)";
        return "'" + shown + "' (" + raw.getClass().getSimpleName() + ")";
    }
}
