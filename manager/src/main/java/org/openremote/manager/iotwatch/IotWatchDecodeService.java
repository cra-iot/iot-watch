package org.openremote.manager.iotwatch;

import org.apache.camel.builder.RouteBuilder;
import org.openremote.container.message.MessageBrokerService;
import org.openremote.container.persistence.PersistenceService;
import org.openremote.manager.asset.AssetProcessingService;
import org.openremote.manager.asset.AssetStorageService;
import org.openremote.manager.asset.OutdatedAttributeEvent;
import org.openremote.manager.datapoint.AssetDatapointService;
import org.openremote.manager.event.ClientEventService;
import org.openremote.model.Container;
import org.openremote.model.ContainerService;
import org.openremote.model.PersistenceEvent;
import org.openremote.model.asset.Asset;
import org.openremote.model.asset.AssetFilter;
import org.openremote.model.attribute.Attribute;
import org.openremote.model.attribute.AttributeEvent;
import org.openremote.model.electricityinterval.ElectricityIntervalMeterAsset;
import org.openremote.model.query.AssetQuery;
import org.openremote.model.util.LockByKey;
import org.openremote.model.watermeter.WaterMeterAsset;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Logger;

import static org.openremote.model.util.MapAccess.getInteger;

/**
 * Decodes rawValue changes into typed attributes for IoT Watch asset types, replacing the
 * Manager-UI Groovy decode rules. Reacts to committed rawValue attribute events on the
 * internal event bus (the pattern used by RulesService/AgentService/AssetDatapointService),
 * so it is independent of how rawValue was written. A per-asset decode plan is cached and
 * kept fresh from asset persistence events, keeping the reaction path DB-free in steady state.
 */
public class IotWatchDecodeService implements ContainerService {

    public static final String RAW_VALUE_ATTRIBUTE_NAME = "rawValue";
    public static final String DATA_DECODED_KEY = "data_decoded";
    /** Threads decoding rawValue messages, default 4. */
    public static final String OR_IOTWATCH_DECODE_THREADS = "OR_IOTWATCH_DECODE_THREADS";
    public static final int DECODE_THREADS_DEFAULT = 4;

    private static final Logger LOG = Logger.getLogger(IotWatchDecodeService.class.getName());

    public record CachedPlan(String realm, String devEui,
                             DecoderRegistry.DecodePlan plan, String externalId,
                             Set<String> contestedNames, int intervalMinutes) {}

    protected final DecoderRegistry registry = new DecoderRegistry();
    protected final Map<String, CachedPlan> planCache = new ConcurrentHashMap<>();
    // realm+devEui -> asset ids sharing it, to recompute contested fields across siblings
    protected final Map<String, Set<String>> assetIdsByEuiKey = new ConcurrentHashMap<>();
    protected AssetStorageService assetStorageService;
    protected AssetProcessingService assetProcessingService;
    protected ClientEventService clientEventService;
    protected MessageBrokerService messageBrokerService;
    protected IntervalMeterProcessor intervalProcessor;
    protected AttributeTimestampReset timestampReset;
    protected final LockByKey intervalLocks = new LockByKey();
    protected ExecutorService decodeExecutor;

    @Override
    public void init(Container container) throws Exception {
        assetStorageService = container.getService(AssetStorageService.class);
        assetProcessingService = container.getService(AssetProcessingService.class);
        clientEventService = container.getService(ClientEventService.class);
        messageBrokerService = container.getService(MessageBrokerService.class);
        PersistenceService persistenceService = container.getService(PersistenceService.class);
        intervalProcessor = new IntervalMeterProcessor(new DatapointIntervalStore(
            container.getService(AssetDatapointService.class), persistenceService),
            System::currentTimeMillis, this::withIntervalLock);
        timestampReset = new AttributeTimestampReset(persistenceService, assetStorageService);
        assetProcessingService.addEventInterceptor(
            new IntervalMeterEventInterceptor(DatapointIntervalStore::sumDay));
        int threads = getInteger(container.getConfig(), OR_IOTWATCH_DECODE_THREADS, DECODE_THREADS_DEFAULT);
        decodeExecutor = Executors.newFixedThreadPool(Math.max(1, threads), new DecodeThreadFactory());
    }

    @Override
    public void start(Container container) throws Exception {
        assetStorageService.findAll(new AssetQuery().types(
                registry.assetClasses().toArray(new Class[0])))
            .forEach(this::cacheAsset);
        LOG.info("IoT Watch decode plan cache warmed up (" + planCache.size() + " assets)");

        clientEventService.addSubscription(AttributeEvent.class,
            new AssetFilter<AttributeEvent>()
                .setAttributeNames(RAW_VALUE_ATTRIBUTE_NAME)
                .setAssetClasses(registry.assetClasses()),
            event -> decodeAsync(() -> onRawValue(event)));
        clientEventService.addSubscription(OutdatedAttributeEvent.class,
            outdated -> decodeAsync(() -> onOutdatedRawValue(outdated)));

        messageBrokerService.getContext().addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from(PersistenceService.PERSISTENCE_TOPIC)
                    .routeId("Persistence-IotWatchDecodePlan")
                    .filter(PersistenceService.isPersistenceEventForEntityType(Asset.class))
                    .process(exchange -> {
                        @SuppressWarnings("unchecked")
                        PersistenceEvent<Asset<?>> event =
                            exchange.getIn().getBody(PersistenceEvent.class);
                        onAssetChange(event);
                    });
            }
        });
    }

    @Override
    public void stop(Container container) throws Exception {
        if (decodeExecutor != null) {
            decodeExecutor.shutdown();
            if (!decodeExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                decodeExecutor.shutdownNow();
            }
        }
    }

    /**
     * Hands a subscriber callback to the decode executor. OpenRemote may deliver an event on the thread that
     * still holds that asset's lock (its executor runs rejected tasks on the caller), and decoding sends new
     * attribute events for the same asset, which take that lock again: decoding there would block the thread
     * on its own lock. The executor never runs a task on the caller (unbounded queue).
     */
    protected void decodeAsync(Runnable task) {
        try {
            decodeExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            LOG.warning("IoT Watch decode skipped, service stopping: " + e.getMessage());
        }
    }

    /**
     * Serialises the interval storage per asset with a lock owned by IoT Watch, never OpenRemote's asset lock,
     * so it cannot meet a thread that holds that lock. One manager instance only.
     */
    protected List<AttributeEvent> withIntervalLock(String assetId, Supplier<List<AttributeEvent>> action) {
        intervalLocks.lock(assetId);
        try {
            return action.get();
        } finally {
            intervalLocks.unlock(assetId);
        }
    }

    protected void onAssetChange(PersistenceEvent<Asset<?>> event) {
        Asset<?> asset = event.getEntity();
        switch (event.getCause()) {
            case DELETE -> removeAsset(asset.getId());
            case CREATE, UPDATE -> {
                cacheAsset(asset);
                resetStampedNullMeasurements(asset);
            }
        }
    }

    /**
     * OpenRemote stamps every attribute of a created or saved asset with the current time, even without a
     * value, and then treats every older event as outdated, so a new interval meter (whose data always
     * arrives with past timestamps) would keep null current values until a newer day is delivered. Resets
     * the timestamp of the measurement attributes that still have no value but carry such a stamp. The
     * reset publishes no persistence event; attributes already at timestamp 0 are skipped, so it cannot loop.
     */
    protected void resetStampedNullMeasurements(Asset<?> asset) {
        if (!(asset instanceof ElectricityIntervalMeterAsset)) {
            return;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String name : IntervalMeterProcessor.ATTRIBUTES) {
            asset.getAttribute(name)
                .filter(attribute -> attribute.getValue().isEmpty() && attribute.hasExplicitTimestamp())
                .map(Attribute::getName)
                .ifPresent(names::add);
        }
        if (names.isEmpty()) {
            return;
        }
        try {
            resetMeasurementTimestamps(asset.getId(), names);
        } catch (Exception e) {
            LOG.warning("IoT Watch timestamp reset failed [" + asset.getId() + "]: " + e.getMessage());
        }
    }

    protected void cacheAsset(Asset<?> asset) {
        removeAsset(asset.getId());   // drop any stale grouping first (devEui may have changed)
        registry.planFor(asset).ifPresent(plan -> {
            String realm = asset.getRealm();
            String devEui = normaliseEui(asset.getAttributes()
                .get(IotWatchIngestService.DEV_EUI_ATTRIBUTE_NAME)
                .flatMap(a -> a.getValue(String.class)).orElse(null));
            String externalId = asset.getAttributes()
                .get(WaterMeterAsset.EXTERNAL_ID_ATTRIBUTE_DESCRIPTOR.getName())
                .flatMap(a -> a.getValue(String.class)).orElse(null);
            planCache.put(asset.getId(), new CachedPlan(realm, devEui, plan, externalId, Set.of(),
                intervalMinutesOf(asset)));
            if (devEui != null) {
                assetIdsByEuiKey.computeIfAbsent(key(realm, devEui), k -> ConcurrentHashMap.newKeySet())
                    .add(asset.getId());
                recomputeContested(realm, devEui);
            }
        });
    }

    /** The interval length of an interval meter (15 for a missing or invalid setting and for other types). */
    private static int intervalMinutesOf(Asset<?> asset) {
        if (!(asset instanceof ElectricityIntervalMeterAsset)) {
            return IntervalDays.DEFAULT_INTERVAL_MINUTES;
        }
        Object value = asset.getAttributes()
            .get(ElectricityIntervalMeterAsset.INTERVAL_MINUTES_ATTRIBUTE_DESCRIPTOR.getName())
            .flatMap(a -> a.getValue()).orElse(null);
        Integer configured = value instanceof Number n ? Integer.valueOf(n.intValue()) : null;
        if (configured != null && !IntervalDays.isValidMinutes(configured)) {
            LOG.warning("IoT Watch interval meter [" + asset.getId() + "]: interval_minutes " + configured
                + " does not divide 60, using " + IntervalDays.DEFAULT_INTERVAL_MINUTES);
        }
        return IntervalDays.effectiveMinutes(configured);
    }

    protected void removeAsset(String assetId) {
        CachedPlan previous = planCache.remove(assetId);
        if (previous == null || previous.devEui() == null) {
            return;
        }
        String k = key(previous.realm(), previous.devEui());
        Set<String> ids = assetIdsByEuiKey.get(k);
        if (ids != null) {
            ids.remove(assetId);
            if (ids.isEmpty()) {
                assetIdsByEuiKey.remove(k, ids);
            }
        }
        recomputeContested(previous.realm(), previous.devEui());
    }

    // Recompute contestedNames for every asset sharing this realm+devEui: a field is contested
    // for asset A when at least one sibling B also has it in targetNames.
    protected void recomputeContested(String realm, String devEui) {
        Set<String> ids = assetIdsByEuiKey.getOrDefault(key(realm, devEui), Set.of());
        for (String id : ids) {
            CachedPlan cp = planCache.get(id);
            if (cp == null) {
                continue;
            }
            Set<String> contested = new HashSet<>();
            for (String other : ids) {
                if (!other.equals(id)) {
                    CachedPlan sibling = planCache.get(other);
                    if (sibling != null) {
                        for (String name : cp.plan().targetNames()) {
                            if (sibling.plan().targetNames().contains(name)) {
                                contested.add(name);
                            }
                        }
                    }
                }
            }
            planCache.put(id, new CachedPlan(cp.realm(), cp.devEui(), cp.plan(), cp.externalId(),
                Set.copyOf(contested), cp.intervalMinutes()));
        }
    }

    private static String key(String realm, String devEui) {
        return realm + "|" + devEui;
    }

    private static String normaliseEui(String eui) {
        return (eui == null || eui.isBlank()) ? null : DevEuiCache.normalize(eui);
    }

    /**
     * OpenRemote publishes a rawValue whose message timestamp is older than the last one only as an
     * {@link OutdatedAttributeEvent}, so a late or re-sent interval message would otherwise be lost. Interval
     * meters decode it anyway: storage is an upsert, the daily values are recomputed from storage, and the
     * resulting events are older than the current values, so OpenRemote stores them only as history. Other
     * asset types keep ignoring outdated messages. Only the plan cache is consulted, never the database,
     * because this subscription sees outdated events of every asset.
     */
    protected void onOutdatedRawValue(OutdatedAttributeEvent outdated) {
        AttributeEvent event = outdated.getEvent();
        if (event == null || !RAW_VALUE_ATTRIBUTE_NAME.equals(event.getName())) {
            return;
        }
        if (!isIntervalMeter(event)) {
            return;
        }
        onRawValue(event);
    }

    /**
     * Whether the event's asset is decoded as an interval meter, without the database: from the asset class of
     * the enriched event, else from the plan cache (briefly empty while an asset save re-caches it).
     */
    protected boolean isIntervalMeter(AttributeEvent event) {
        if (IntervalMeterEventInterceptor.isIntervalMeter(event)) {
            return true;
        }
        CachedPlan cp = planCache.get(event.getId());
        return cp != null && cp.plan().decoder() instanceof IntervalMeterDecoder;
    }

    private static final class DecodeThreadFactory implements ThreadFactory {
        private final AtomicInteger count = new AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            Thread thread = new Thread(r, "IotWatchDecode-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    protected void onRawValue(AttributeEvent event) {
        CachedPlan cp = planCache.get(event.getId());
        if (cp == null) {
            cp = loadPlan(event.getId());
        }
        if (cp == null) {
            return;
        }
        Object raw = event.getValue().orElse(null);
        if (!(raw instanceof Map)) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> message = (Map<String, Object>) raw;
        try {
            if (cp.plan().decoder() instanceof IntervalMeterDecoder) {
                intervalProcessor.process(event.getId(), message, cp.plan().targetNames(), cp.externalId(),
                        cp.contestedNames(), cp.intervalMinutes(), event.getTimestamp(),
                        w -> LOG.warning("IoT Watch interval decode [" + event.getId() + "]: " + w))
                    .forEach(this::dispatch);
                return;
            }
            ReadingRouter.RouteResult rr = ReadingRouter.route(
                message, cp.externalId(), cp.plan().targetNames(), cp.contestedNames(),
                event.getTimestamp());
            rr.warnings().forEach(w -> LOG.warning("IoT Watch decode [" + event.getId() + "]: " + w));
            for (ReadingRouter.Routed routed : rr.routed()) {
                cp.plan().decoder()
                    .decode(event.getId(), routed.message(), routed.effectiveTargets(), routed.timestamp())
                    .forEach(this::dispatch);
            }
        } catch (Exception e) {
            LOG.warning("IoT Watch decode error [" + event.getId() + "]: " + e.getMessage());
        }
    }

    // Cache miss (rawValue arriving before the asset's persistence event): fetch, build, cache
    // via cacheAsset so the sibling grouping/contested set is populated too.
    protected CachedPlan loadPlan(String assetId) {
        Asset<?> asset = assetStorageService.find(assetId, true);
        if (asset == null) {
            return null;
        }
        cacheAsset(asset);
        return planCache.get(assetId);
    }

    protected void dispatch(AttributeEvent event) {
        assetProcessingService.sendAttributeEvent(event);
    }

    protected void resetMeasurementTimestamps(String assetId, Set<String> names) {
        int reset = timestampReset.resetNullAttributes(assetId, names);
        LOG.fine("IoT Watch reset " + reset + " measurement timestamp(s) [" + assetId + "]");
    }
}
