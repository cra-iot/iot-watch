package org.openremote.manager.iotwatch;

import java.util.List;
import java.util.Optional;

/**
 * Checks that the readings of one interval meter message are spaced by the asset's configured interval
 * length. A mismatch usually means {@code interval_minutes} is not set to what the device sends. The
 * check only reports; no reading is dropped because of it.
 */
public final class IntervalSpacing {

    private static final long MINUTE_MILLIS = 60_000L;
    /** Fewer spacings cannot tell a coarser device from a gap in the data. */
    private static final int MIN_SPACINGS_FOR_COARSE = 3;

    private IntervalSpacing() {
    }

    /**
     * Returns a warning when a spacing between consecutive readings is not a positive multiple of the
     * interval length, or when at least three spacings are all longer than the interval length (readings
     * coarser than configured). Gaps made of whole intervals are not reported.
     *
     * @param intervals the readings, ascending by time
     */
    public static Optional<String> check(List<IntervalReadings.Interval> intervals, int intervalMinutes) {
        int spacings = intervals.size() - 1;
        if (spacings < 1) {
            return Optional.empty();
        }
        long length = intervalMinutes * MINUTE_MILLIS;
        long smallest = Long.MAX_VALUE;
        Long offGridSpacing = null;
        for (int i = 1; i < intervals.size(); i++) {
            long spacing = intervals.get(i).at() - intervals.get(i - 1).at();
            smallest = Math.min(smallest, spacing);
            if (offGridSpacing == null && (spacing <= 0 || spacing % length != 0)) {
                offGridSpacing = spacing;
            }
        }
        Long mismatch = offGridSpacing != null ? offGridSpacing
            : (spacings >= MIN_SPACINGS_FOR_COARSE && smallest > length ? (Long) smallest : null);
        if (mismatch != null) {
            return Optional.of("reading spacing of " + minutes(mismatch)
                + " min does not match interval_minutes " + intervalMinutes);
        }
        return Optional.empty();
    }

    private static String minutes(long millis) {
        return millis % MINUTE_MILLIS == 0 ? Long.toString(millis / MINUTE_MILLIS)
            : Double.toString(millis / (double) MINUTE_MILLIS);
    }
}
