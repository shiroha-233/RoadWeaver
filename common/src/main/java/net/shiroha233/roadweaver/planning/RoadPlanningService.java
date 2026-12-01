package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.map.StructureIndexService;
import net.shiroha233.roadweaver.persistence.ConnectionListUpdater;
import net.shiroha233.roadweaver.persistence.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.path.RawPathDebugService;
import net.shiroha233.roadweaver.planning.pipeline.AutomaticPlanningSamplingActivities;
import net.shiroha233.roadweaver.planning.pipeline.AutomaticPlanningSamplingBounds;
import net.shiroha233.roadweaver.planning.pipeline.RoadTerrainPlanningPipeline;
import net.shiroha233.roadweaver.planning.pipeline.SeedRoadPlanning;
import net.shiroha233.roadweaver.planning.pipeline.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.planning.pipeline.TerrainSamplingSessions;
import net.shiroha233.roadweaver.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.runtime.ComputeService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainRegion;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainRegionSampler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.shiroha233.roadweaver.terrain.prediction.SeedTerrainService;
import net.shiroha233.roadweaver.util.PlanningUtils;

/**
 * 道路规划服务
 */
public final class RoadPlanningService {
    private RoadPlanningService() {}

    private static final String INITIAL_REGION = "initial";
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final Set<Long> ROAD_BACKFILL_PLAN_TILES = ConcurrentHashMap.newKeySet();
    private record PredictionTile(ServerLevel level, String scope, long key) {}
    private static final Map<PredictionTile, Long> PREDICTION_RUNNING = new ConcurrentHashMap<>();
    private static final Map<ServerLevel, Long> PREDICTION_RETRY_AFTER = new ConcurrentHashMap<>();
    private static final Set<Long> PLANNING_TILES = ConcurrentHashMap.newKeySet();
    private static final RoadTerrainPlanningPipeline TERRAIN_PLANNING = new RoadTerrainPlanningPipeline();

    private static void prunePlannedIfTooLarge(Level level) {
        WorldDataProvider.getInstance()
                .prunePlannedTilesIfTooLarge((ServerLevel) level, RoadConstants.MAX_PLANNED_KEYS);
    }

    public static void initialPlan(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        RegionPlan saved = StructureFileStorage.pendingRegions(level).get(INITIAL_REGION);
        RegionPlan plan = saved == null ? initialRegion(level) : saved;
        InitialGenerationProgressTracker.enterStage(
                InitialGenerationStage.PLANNING, "discovering_structures");
        StructureFileStorage.saveRegion(level, INITIAL_REGION, plan);
        long epoch = ThreadPoolManager.currentEpoch();
        try {
            var incoming = computeRegion(level, plan,
                    WorldDataProvider.getInstance().getStructureConnections(level), epoch, true, false);
            commitConnections(level, incoming);
            finishRegion(level, INITIAL_REGION, plan);
        } catch (RuntimeException failure) {
            if (cancelled(epoch, failure)) {
                throw failure;
            }
            StructureFileStorage.saveRegion(level, INITIAL_REGION, null);
            if (!plan.settings().predicted()) {
                throw failure;
            }
            LOGGER.error("初始种子地形规划失败", failure);
            reportPlanningFailure(level, plan, failure);
        }
    }

    /** 共享池积压超过该值时暂停提交新的规划任务，形成提交端背压。 */
    private static final int SHARED_BACKLOG_LIMIT = 256;

    public static void planAroundPlayer(ServerPlayer player) {
        if (player == null) return;
        ServerLevel level = player.level();
        if (!Level.OVERWORLD.equals(level.dimension())) return;
        ModConfig cfg = ConfigService.get();
        boolean predicted = cfg.experimental().enabled();
        var planning = predicted ? cfg.experimental().planning() : cfg.planning();
        if (!planning.dynamicPlanEnabled()) return;
        if (ThreadPoolManager.sharedBacklog() > SHARED_BACKLOG_LIMIT) return;
        int radiusChunks = Math.max(1, planning.dynamicPlanRadiusChunks());
        int stride = Math.max(1, planning.dynamicPlanStrideChunks());
        int tile = tileSize(stride);
        int pcx = player.chunkPosition().x();
        int pcz = player.chunkPosition().z();
        int kx = floorDiv(pcx, tile);
        int kz = floorDiv(pcz, tile);
        long key = (((long) kx) << 32) ^ (kz & 0xffffffffL);
        int minX = (pcx - radiusChunks) * 16;
        int maxX = (pcx + radiusChunks) * 16 - (predicted ? 1 : 0);
        int minZ = (pcz - radiusChunks) * 16;
        int maxZ = (pcz + radiusChunks) * 16 - (predicted ? 1 : 0);
        if (predicted) {
            var anchor = seedAnchor(radiusChunks, tile, pcx, pcz);
            Long retryAfter = PREDICTION_RETRY_AFTER.get(level);
            if ((retryAfter != null && System.nanoTime() - retryAfter < 0)
                    || hasNearbySeedPlan(level, anchor, kx, kz, pcx, pcz)) {
                return;
            }
            RegionPlan plan = RegionPlan.capture(minX, minZ, maxX, maxZ, cfg, true).withSeedAnchor(anchor);
            try {
                enqueueRegion(level, UUID.randomUUID().toString(), plan);
            } catch (RuntimeException failure) {
                delaySeedRetry(level);
                reportPlanningFailure(level, plan, failure);
                LOGGER.warn("无法提交种子地形动态规划", failure);
            }
            return;
        }
        WorldDataProvider provider0 = WorldDataProvider.getInstance();
        boolean alreadyPlanned = provider0.isPlannedTile(level, key);
        boolean hasExistingRoads = RoadShardStorage.hasRoadInRect(level, minX, minZ, maxX, maxZ);
        boolean backfillPlan = hasExistingRoads && markRoadBackfillPlanTile(level, key);
        boolean shouldPlan = !alreadyPlanned || backfillPlan;
        if (!shouldPlan) {
            return;
        }
        if (!markPlanningTile(level, key)) {
            if (backfillPlan) unmarkRoadBackfillPlanTile(level, key);
            return;
        }
        AutomaticPlanningSamplingActivities.Activity samplingActivity = null;
        try {
            samplingActivity = beginDynamicPlanningSampling(level, minX, minZ, maxX, maxZ,
                    cfg.planning().terrainSamplingMode());
            AutomaticPlanningSamplingActivities.Activity activity = samplingActivity;
            long epoch = ThreadPoolManager.currentEpoch();
            RegionPlan plan = RegionPlan.capture(minX, minZ, maxX, maxZ, cfg, false);
            enqueueRegion(level, UUID.randomUUID().toString(), plan).whenComplete((ignored, error) -> {
                try {
                    if (error != null || !ThreadPoolManager.isEpoch(epoch)) {
                        if (backfillPlan) unmarkRoadBackfillPlanTile(level, key);
                        if (error != null && !(error instanceof CancellationException)
                                && !(error.getCause() instanceof CancellationException)) {
                            LOGGER.warn("动态规划 tile 失败，保留重试机会 dimension={} tile=[{},{}]", level.dimension().identifier(), kx, kz, error);
                        }
                        return;
                    }
                    markPlannedTile(level, key, pcx, pcz);
                    prunePlannedIfTooLarge(level);
                } finally {
                    unmarkPlanningTile(level, key);
                    finishDynamicPlanningSampling(level, activity);
                }
            });
        } catch (RuntimeException submissionFailure) {
            unmarkPlanningTile(level, key);
            if (backfillPlan) {
                unmarkRoadBackfillPlanTile(level, key);
            }
            finishDynamicPlanningSampling(level, samplingActivity);
            throw submissionFailure;
        }
    }

    private static int tileSize(int stride) {
        return Math.clamp(stride, RoadConstants.PLAN_TILE_MIN, RoadConstants.PLAN_TILE_MAX);
    }

    private static long packedPair(int x, int z) {
        return ((long) x << 32) | Integer.toUnsignedLong(z);
    }

    private static RegionPlan.SeedAnchor seedAnchor(int radius, int stride, int cx, int cz) {
        return new RegionPlan.SeedAnchor(radius, stride,
                packedPair(floorDiv(cx, stride), floorDiv(cz, stride)), packedPair(cx, cz));
    }

    private static boolean hasNearbySeedPlan(ServerLevel level, RegionPlan.SeedAnchor anchor,
                                              int kx, int kz, int cx, int cz) {
        String scope = anchor.scope();
        for (int z = kz - 1; z <= kz + 1; z++) {
            for (int x = kx - 1; x <= kx + 1; x++) {
                long key = packedPair(x, z);
                if (nearSeedCenter(PREDICTION_RUNNING.get(new PredictionTile(level, scope, key)), cx, cz, anchor.stride())
                        || nearSeedCenter(StructureFileStorage.getSeedPlanningCenter(level, scope, key),
                                cx, cz, anchor.stride())) return true;
            }
        }
        return false;
    }

    static boolean nearSeedCenter(Long center, int cx, int cz, int stride) {
        return center != null && Math.abs((long) cx - (int) (center >> 32)) < stride
                && Math.abs((long) cz - center.intValue()) < stride;
    }

    private static void delaySeedRetry(ServerLevel level) {
        PREDICTION_RETRY_AFTER.put(level, System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
    }

    private static boolean markRoadBackfillPlanTile(ServerLevel level, long tileKey) {
        return ROAD_BACKFILL_PLAN_TILES.add(tileKey);
    }

    private static void unmarkRoadBackfillPlanTile(ServerLevel level, long tileKey) {
        ROAD_BACKFILL_PLAN_TILES.remove(tileKey);
    }

    private static boolean markPlanningTile(ServerLevel level, long tileKey) {
        return PLANNING_TILES.add(tileKey);
    }

    private static void unmarkPlanningTile(ServerLevel level, long tileKey) {
        PLANNING_TILES.remove(tileKey);
    }

    private static AutomaticPlanningSamplingActivities.Activity beginDynamicPlanningSampling(
            ServerLevel level,
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ,
            TerrainSamplingMode mode) {
        if (mode == null || mode == TerrainSamplingMode.LEGACY_DIRECT) {
            return null;
        }
        AutomaticPlanningSamplingActivities.Activity activity = AutomaticPlanningSamplingActivities.begin(
                level,
                new AutomaticPlanningSamplingBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ));
        return activity;
    }

    private static void finishDynamicPlanningSampling(ServerLevel level,
                                                       AutomaticPlanningSamplingActivities.Activity activity) {
        if (activity == null) {
            return;
        }
        activity.close();
    }

    private static void markPlannedTile(ServerLevel level, long tileKey, int centerChunkX, int centerChunkZ) {
        WorldDataProvider.getInstance().markPlannedTile(level, tileKey, centerChunkX, centerChunkZ);
    }

    private static void collectStructurePointsInto(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, List<BlockPos> out, Set<Long> seenPos) {
        StructureIndexService.predictAndVerifyInRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        List<StructureInfo> cached = StructureFileStorage.queryRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        if (cached == null || cached.isEmpty()) return;
        for (StructureInfo info : cached) {
            if (info == null || info.pos() == null) continue;
            BlockPos p = info.pos();
            int x = p.getX(), z = p.getZ();
            if (x < minBlockX || x > maxBlockX || z < minBlockZ || z > maxBlockZ) continue;
            BlockPos q = new BlockPos(x, 0, z);
            long key = PlanningUtils.pos2dKey(q);
            if (seenPos.add(key)) out.add(q);
        }
    }

    private static RegionPlan initialRegion(ServerLevel level) {
        ModConfig cfg = ConfigService.get();
        boolean predicted = cfg.experimental().enabled();
        var planning = predicted ? cfg.experimental().planning() : cfg.planning();
        int radiusChunks = Math.max(1, planning.initialPlanRadiusChunks());
        BlockPos spawn = level.getRespawnData().pos();
        int cx = spawn.getX() >> 4;
        int cz = spawn.getZ() >> 4;
        int endOffset = predicted ? 1 : 0;
        RegionPlan plan = RegionPlan.capture((cx - radiusChunks) * 16, (cz - radiusChunks) * 16,
                (cx + radiusChunks) * 16 - endOffset, (cz + radiusChunks) * 16 - endOffset,
                cfg, predicted);
        if (predicted && radiusChunks >= planning.dynamicPlanRadiusChunks()) {
            return plan.withSeedAnchor(seedAnchor(planning.dynamicPlanRadiusChunks(),
                    tileSize(planning.dynamicPlanStrideChunks()), cx, cz));
        }
        return plan;
    }

    public static CompletableFuture<Void> initialPlanAsync(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) {
            return CompletableFuture.completedFuture(null);
        }
        if (StructureFileStorage.pendingRegions(level).containsKey(INITIAL_REGION)) {
            return CompletableFuture.completedFuture(null);
        }
        return enqueueRegion(level, INITIAL_REGION, initialRegion(level));
    }

    public static CompletableFuture<Void> planRectAsync(ServerLevel level, int minBlockX,
            int minBlockZ, int maxBlockX, int maxBlockZ) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) {
            return CompletableFuture.completedFuture(null);
        }
        ModConfig config = ConfigService.get();
        var plan = RegionPlan.capture(minBlockX, minBlockZ, maxBlockX, maxBlockZ, config,
                config.experimental().enabled());
        return enqueueRegion(level, UUID.randomUUID().toString(), plan);
    }

    public static void resumePending(ServerLevel level) {
        StructureFileStorage.pendingRegions(level).forEach((id, plan) -> submitRegion(level, id, plan));
    }

    private static CompletableFuture<Void> enqueueRegion(ServerLevel level, String id, RegionPlan plan) {
        StructureFileStorage.saveRegion(level, id, plan);
        try {
            return submitRegion(level, id, plan);
        } catch (RuntimeException failure) {
            StructureFileStorage.saveRegion(level, id, null);
            throw failure;
        }
    }

    private static CompletableFuture<Void> submitRegion(ServerLevel level, String id, RegionPlan plan) {
        long epoch = ThreadPoolManager.currentEpoch();
        var existing = WorldDataProvider.getInstance().getStructureConnections(level);
        List<StructureConnection> snapshot = existing == null ? List.of() : List.copyOf(existing);
        var anchor = plan.seedAnchor();
        PredictionTile location = anchor == null ? null : new PredictionTile(level, anchor.scope(), anchor.tile());
        if (location != null) PREDICTION_RUNNING.put(location, anchor.center());
        CompletableFuture<List<StructureConnection>> computed;
        try {
            computed = ComputeService.supplyAsync(() -> computeRegion(level, plan, snapshot, epoch,
                    false, anchor != null && !INITIAL_REGION.equals(id)));
        } catch (RuntimeException failure) {
            if (location != null) PREDICTION_RUNNING.remove(location, anchor.center());
            throw failure;
        }
        return computed
                .thenCompose(edges -> publishIncomingConnections(level, epoch, edges))
                .whenComplete((ignored, failure) -> {
                    if (!ThreadPoolManager.isEpoch(epoch)) return;
                    try {
                        if (location != null && failure != null) delaySeedRetry(level);
                        if (cancelled(epoch, failure)) return;
                        if (failure == null) {
                            finishRegion(level, id, plan);
                        } else {
                            StructureFileStorage.saveRegion(level, id, null);
                            LOGGER.error("区域道路规划失败 mode={} rect=[{},{} → {},{}]", plan.settings().mode(),
                                    plan.minX(), plan.minZ(), plan.maxX(), plan.maxZ(), failure);
                            reportPlanningFailure(level, plan, failure);
                        }
                    } finally {
                        if (location != null) PREDICTION_RUNNING.remove(location, anchor.center());
                    }
                });
    }

    private static void finishRegion(ServerLevel level, String id, RegionPlan plan) {
        if (plan.seedAnchor() == null) {
            StructureFileStorage.saveRegion(level, id, null);
        } else {
            StructureFileStorage.finishSeedRegion(level, id, plan.seedAnchor(), RoadConstants.MAX_PLANNED_KEYS);
        }
    }

    private static boolean cancelled(long epoch, Throwable error) {
        if (Thread.currentThread().isInterrupted() || !ThreadPoolManager.isEpoch(epoch)) {
            return true;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof CancellationException) {
                return true;
            }
        }
        return false;
    }

    private static void reportPlanningFailure(ServerLevel level, RegionPlan plan, Throwable error) {
        if (plan.settings().predicted()) {
            TerrainSamplingSessions.forMode(level, TerrainSamplingMode.SEED_PREDICTION)
                    .recordFailure(error);
        }
    }

    private static List<StructureConnection> computeRegion(ServerLevel level, RegionPlan plan,
            List<StructureConnection> existingSnapshot, long epoch, boolean initial, boolean dynamicSeed) {
        if (cancelled(epoch, null)) {
            throw new CancellationException("Road planning session ended");
        }
        int minBlockX = plan.minX(), minBlockZ = plan.minZ();
        int maxBlockX = plan.maxX(), maxBlockZ = plan.maxZ();
        if (plan.settings().predicted() && !dynamicSeed) {
            SeedRoadPlanning.prepare(level, plan, initial);
            if (cancelled(epoch, null)) {
                throw new CancellationException("Road planning session ended");
            }
        }
        if (existingSnapshot == null) {
            existingSnapshot = List.of();
        }
        ArrayList<BlockPos> points = new ArrayList<>();
        HashSet<Long> seenPos = new HashSet<>();
        collectStructurePointsInto(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, points, seenPos);
        for (StructureConnection c : existingSnapshot) {
            BlockPos f = new BlockPos(c.from().getX(), 0, c.from().getZ());
            BlockPos t = new BlockPos(c.to().getX(), 0, c.to().getZ());
            if (inRect2d(f, minBlockX, minBlockZ, maxBlockX, maxBlockZ)) {
                long kf = PlanningUtils.pos2dKey(f);
                if (seenPos.add(kf)) points.add(f);
            }
            if (inRect2d(t, minBlockX, minBlockZ, maxBlockX, maxBlockZ)) {
                long kt = PlanningUtils.pos2dKey(t);
                if (seenPos.add(kt)) points.add(t);
            }
        }
        if (points.size() < 2) return List.of();

        ArrayList<StructureConnection> existingInRect = new ArrayList<>();
        HashSet<PlannedPathKey> existingEdgeKeys = new HashSet<>();
        for (StructureConnection c : existingSnapshot) {
            if (inRect2d(c.from(), minBlockX, minBlockZ, maxBlockX, maxBlockZ) &&
                    inRect2d(c.to(), minBlockX, minBlockZ, maxBlockX, maxBlockZ)) {
                existingInRect.add(c);
                existingEdgeKeys.add(PlannedPathKey.of(c));
            }
        }

        NetworkPlanner planner = NetworkPlannerFactory.create(plan.algorithm());
        List<StructureConnection> primaryEdges = planner.plan(points, RoadConstants.DEFAULT_PLAN_MAX_EDGE_LEN_BLOCKS);
        if (primaryEdges.isEmpty() && existingInRect.isEmpty()) return List.of();

        ArrayList<StructureConnection> filteredPrimary = new ArrayList<>();
        for (StructureConnection c : primaryEdges) {
            if (!existingEdgeKeys.contains(PlannedPathKey.of(c))) filteredPrimary.add(c);
        }

        ArrayList<StructureConnection> base = new ArrayList<>(existingInRect);
        base.addAll(filteredPrimary);
        ArrayList<BlockPos> componentPoints = collectComponentPoints(points, existingInRect, filteredPrimary);
        List<StructureConnection> bridges = KNNPlanner.connectComponents(
                componentPoints, base,
                RoadConstants.DEFAULT_BRIDGE_JOIN_LEN_BLOCKS,
                RoadConstants.DEFAULT_COMPONENT_MIN_ANGLE_DEG,
                RoadConstants.DEFAULT_COMPONENT_DEGREE_CAP
        );

        ArrayList<StructureConnection> incoming = new ArrayList<>(filteredPrimary);
        incoming.addAll(bridges);
        incoming.replaceAll(connection -> connection.withSettings(plan.settings()));
        if (plan.settings().predicted()) {
            if (dynamicSeed && !incoming.isEmpty()) {
                prepareDynamicSeedTerrain(level, plan);
            }
            return SeedRoadPlanning.search(level, plan, incoming, initial);
        }
        planRoadTerrain(level, plan, incoming);
        if (Thread.currentThread().isInterrupted() || !ThreadPoolManager.isEpoch(epoch)) {
            throw new CancellationException("road planning session ended");
        }
        return incoming;
    }

    private static void prepareDynamicSeedTerrain(ServerLevel level, RegionPlan plan) {
        var seed = SeedTerrainService.forLevel(level);
        int minX = plan.minX(), minZ = plan.minZ(), maxX = plan.maxX(), maxZ = plan.maxZ();
        if (!seed.hasMissingTerrain(minX, minZ, maxX, maxZ)) return;
        var activity = beginDynamicPlanningSampling(level, minX, minZ, maxX, maxZ,
                TerrainSamplingMode.SEED_PREDICTION);
        try {
            seed.prepareMissing(minX, minZ, maxX, maxZ).join();
        } finally {
            finishDynamicPlanningSampling(level, activity);
        }
    }

    private static CompletableFuture<Void> publishIncomingConnections(ServerLevel level, long epoch,
                                                                       List<StructureConnection> incoming) {
        if (!ThreadPoolManager.isEpoch(epoch)) {
            return CompletableFuture.failedFuture(new CancellationException("road planning session ended"));
        }
        if (incoming.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        var server = level.getServer();
        if (server == null) {
            return CompletableFuture.failedFuture(new CancellationException("road planning server unavailable"));
        }
        ArrayList<StructureConnection> snapshot = new ArrayList<>(incoming);
        CompletableFuture<Void> committed = new CompletableFuture<>();
        try {
            server.execute(() -> {
                if (!ThreadPoolManager.isEpoch(epoch)) {
                    committed.completeExceptionally(new CancellationException("road planning session ended"));
                    return;
                }
                try {
                    commitConnections(level, snapshot);
                    committed.complete(null);
                } catch (Throwable failure) {
                    committed.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException schedulingFailure) {
            committed.completeExceptionally(schedulingFailure);
        }
        return committed;
    }

    private static void commitConnections(ServerLevel level, List<StructureConnection> snapshot) {
        AtomicReference<List<StructureConnection>> before = new AtomicReference<>();
        boolean changed = ConnectionListUpdater.update(level, existing -> {
            List<StructureConnection> merged = mergeConnections(existing, snapshot);
            if (merged.size() == existing.size()) return Optional.empty();
            before.set(new ArrayList<>(existing));
            existing.clear();
            existing.addAll(merged);
            return Optional.of(Boolean.TRUE);
        }) != null;
        if (changed) publishNewConnections(level, before.get(), snapshot);
    }

    private static List<StructureConnection> mergeConnections(List<StructureConnection> existing, List<StructureConnection> incoming) {
        HashSet<PlannedPathKey> seen = new HashSet<>();
        ArrayList<StructureConnection> out = new ArrayList<>();
        if (existing != null) {
            for (StructureConnection c : existing) {
                if (seen.add(PlannedPathKey.of(c))) out.add(c);
            }
        }
        for (StructureConnection c : incoming) {
            if (seen.add(PlannedPathKey.of(c))) {
                out.add(c);
            }
        }
        return out;
    }

    private static void publishNewConnections(ServerLevel level,
                                              List<StructureConnection> existing,
                                              List<StructureConnection> incoming) {
        if (level == null || incoming == null || incoming.isEmpty()) return;
        HashSet<PlannedPathKey> existingKeys = new HashSet<>();
        if (existing != null) {
            for (StructureConnection connection : existing) {
                if (connection != null) {
                    existingKeys.add(PlannedPathKey.of(connection));
                }
            }
        }
        for (StructureConnection connection : incoming) {
            if (connection == null) continue;
            if (existingKeys.add(PlannedPathKey.of(connection))) {
                MapPatchService.publishConnection(level, connection);
            }
        }
    }

    private static void planRoadTerrain(ServerLevel level, RegionPlan plan,
                                        List<StructureConnection> connections) {
        if (connections.isEmpty()) return;
        var costs = plan.settings().generation().pathfinding();
        TerrainSamplingMode mode = plan.settings().mode();
        if (mode == null || mode == TerrainSamplingMode.LEGACY_DIRECT) {
            return;
        }
        RoadTerrainPlanningPort.Request request = new RoadTerrainPlanningPort.Request(
                level,
                new RoadTerrainPlanningPort.Bounds(plan.minX(), plan.minZ(), plan.maxX(), plan.maxZ()),
                connections,
                costs);
        RoadTerrainPlanningPort.Result result = TERRAIN_PLANNING.plan(request, TerrainSamplingSessions.forMode(level, mode));
        PlannedPathCache.register(level, result.mode(), costs, result.paths());
        if (RawPathDebugService.enabled() && result.mode() == TerrainSamplingMode.FULL_REGION) {
            result.paths().forEach((connection, path) ->
                    RawPathDebugService.captureSearch(level, connection, result.mode(), path));
        }
    }

    private static ArrayList<BlockPos> collectComponentPoints(List<BlockPos> seed,
                                                              List<StructureConnection> existingInRect,
                                                              List<StructureConnection> incomingEdges) {
        ArrayList<BlockPos> out = new ArrayList<>();
        HashSet<Long> seen = new HashSet<>();
        if (seed != null) {
            for (BlockPos p : seed) addUnique2d(out, seen, p);
        }
        if (existingInRect != null) {
            for (StructureConnection c : existingInRect) {
                if (c == null) continue;
                addUnique2d(out, seen, c.from());
                addUnique2d(out, seen, c.to());
            }
        }
        if (incomingEdges != null) {
            for (StructureConnection c : incomingEdges) {
                if (c == null) continue;
                addUnique2d(out, seen, c.from());
                addUnique2d(out, seen, c.to());
            }
        }
        return out;
    }

    private static void addUnique2d(List<BlockPos> out, Set<Long> seen, BlockPos p) {
        if (p == null) return;
        BlockPos q = new BlockPos(p.getX(), 0, p.getZ());
        long k = PlanningUtils.pos2dKey(q);
        if (seen.add(k)) out.add(q);
    }

    private static boolean inRect2d(BlockPos p, int minX, int minZ, int maxX, int maxZ) {
        if (p == null) return false;
        int x = p.getX();
        int z = p.getZ();
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    private static int floorDiv(int a, int b) {
        int r = a / b;
        if ((a ^ b) < 0 && (r * b != a)) r--;
        return r;
    }

    public static Set<Long> getPlannedTiles(ServerLevel level) {
        if (ConfigService.get().experimental().enabled()) {
            return getPlannedTileCenters(level).keySet();
        }
        Set<Long> s = WorldDataProvider.getInstance().getPlannedTileKeys(level);
        return s == null ? Set.of() : Set.copyOf(s);
    }

    public static Map<Long, Long> getPlannedTileCenters(ServerLevel level) {
        if (ConfigService.get().experimental().enabled()) {
            int radius = getDynamicPlanRadiusChunks();
            int stride = getStrideTileSizeChunks();
            return StructureFileStorage.getSeedPlanningCenters(level, RegionPlan.SeedAnchor.scope(radius, stride));
        }
        Map<Long, Long> m = WorldDataProvider.getInstance().getPlannedTileCenters(level);
        if (m == null || m.isEmpty()) return Map.of();
        return Map.copyOf(m);
    }

    public static int getStrideTileSizeChunks() {
        ModConfig cfg = ConfigService.get();
        int stride = Math.max(1, cfg.activePlanning().dynamicPlanStrideChunks());
        return tileSize(stride);
    }

    public static int getDynamicPlanRadiusChunks() {
        ModConfig cfg = ConfigService.get();
        return Math.max(1, cfg.activePlanning().dynamicPlanRadiusChunks());
    }

    public static void resetAll() {
        ROAD_BACKFILL_PLAN_TILES.clear();
        PREDICTION_RUNNING.clear();
        PREDICTION_RETRY_AFTER.clear();
        PLANNING_TILES.clear();
        AutomaticPlanningSamplingActivities.clearAll();
    }

}
