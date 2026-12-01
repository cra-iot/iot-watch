package org.openremote.manager.iotwatch;

import org.hibernate.Session;
import org.openremote.container.persistence.PersistenceService;
import org.openremote.manager.asset.AssetStorageService;

import java.sql.PreparedStatement;
import java.util.Set;

/**
 * Resets the stored timestamp of value-less attributes to 0, so that the first event carrying an older
 * timestamp is not treated as outdated by OpenRemote.
 *
 * <p>Why raw SQL: OpenRemote (checked on 1.32.1) stamps every attribute of a new or saved asset with the
 * current time, even without a value, and {@code AttributeEvent.isOutdated()} rejects any event older
 * than that timestamp, whether or not the attribute holds a value. {@code AssetStorageService.merge}
 * cannot lower a timestamp (it bumps it to {@code max(existing + 1, now)}, and a timestamp of 0 counts as
 * unset and becomes now), and the attribute event path also turns 0 into now. This statement mirrors
 * OpenRemote's own {@code AssetStorageService.updateAttributeValue} and runs under the asset lock that
 * attribute event processing takes. It touches an attribute only while its value is still null, and it
 * publishes no persistence or attribute event, so it cannot trigger itself.
 *
 * <p>Depends on OpenRemote internals (the {@code asset.attributes} jsonb layout and the outdated check):
 * re-verify on every OpenRemote upgrade with {@code IntervalMeterTimestampResetTest}.
 */
public class AttributeTimestampReset {

    static final String RESET_SQL =
            "UPDATE asset SET attributes[?] = (attributes -> ?) || '{\"timestamp\":0}'::jsonb "
                    + "WHERE id = ? AND delete_pending IS FALSE AND attributes -> ? IS NOT NULL "
                    + "AND coalesce(attributes -> ? -> 'value', 'null'::jsonb) = 'null'::jsonb";

    private final PersistenceService persistence;
    private final AssetStorageService assetStorage;

    public AttributeTimestampReset(PersistenceService persistence, AssetStorageService assetStorage) {
        this.persistence = persistence;
        this.assetStorage = assetStorage;
    }

    /** Resets the named attributes of the asset that still have no value; returns how many were reset. */
    public int resetNullAttributes(String assetId, Set<String> names) {
        if (names.isEmpty()) {
            return 0;
        }
        return assetStorage.withAssetLock(assetId, () -> persistence.doReturningTransaction(em ->
                em.unwrap(Session.class).doReturningWork(connection -> {
                    int updated = 0;
                    try (PreparedStatement st = connection.prepareStatement(RESET_SQL)) {
                        for (String name : names) {
                            st.setString(1, name);
                            st.setString(2, name);
                            st.setString(3, assetId);
                            st.setString(4, name);
                            st.setString(5, name);
                            updated += st.executeUpdate();
                        }
                    }
                    return updated;
                })));
    }
}
