package org.openremote.manager.iotwatch;

import org.openremote.model.asset.Asset;
import org.openremote.model.attribute.AttributeEvent;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Marks the whole-message decode path of interval meters: {@link IotWatchDecodeService} hands the
 * complete message to {@link IntervalMeterProcessor} instead of routing single readings, so
 * {@link #decode} is never called.
 */
public class IntervalMeterDecoder implements DeviceDecoder {

    @Override
    public Set<String> candidateAttributeNames(Asset<?> asset) {
        return IntervalMeterProcessor.ATTRIBUTES;
    }

    @Override
    public List<AttributeEvent> decode(String assetId, Map<String, Object> message,
                                       Set<String> targetNames, long timestamp) {
        return List.of();
    }
}
