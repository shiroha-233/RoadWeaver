package net.shiroha233.roadweaver.client.map.tile;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.map.tile.core.MapTileLayer;
import net.shiroha233.roadweaver.map.tile.core.MapTileRect;
import net.shiroha233.roadweaver.map.tile.writer.AccurateTerrainPngWriter;
import net.shiroha233.roadweaver.planning.pipeline.TerrainSamplingSessionSnapshot;
import net.shiroha233.roadweaver.planning.pipeline.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.ComputeService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.terrain.prediction.SeedTerrainService;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 单人地图瓦片，以及可见预测地形的后台出图。
 */
public final class SingleplayerTerrainTileManager extends AbstractSingleplayerTileManager {
    private volatile MapTileLayer terrainLayer = MapTileLayer.TERRAIN_COARSE;
    private volatile PredictionView predictionView;
    private CompletableFuture<Void> rendering;
    private long nextCheck;
    private PredictionView drawnView;
    private long drawnVersion;

    @Override
    public void request(ServerLevel level, MapView view, int contentW, int contentH) {
        super.request(level, view, contentW, contentH);
        if (terrainLayer != MapTileLayer.TERRAIN_PREDICTED || visibleRect() == null) return;
        var requested = new PredictionView(level, visibleRect());
        if (!requested.equals(predictionView)) {
            predictionView = requested;
            nextCheck = 0;
        }
        long now = System.nanoTime();
        if ((rendering != null && !rendering.isDone()) || (nextCheck != 0 && now - nextCheck < 0)) return;
        nextCheck = now + TimeUnit.SECONDS.toNanos(1);
        long epoch = ThreadPoolManager.currentEpoch();
        try {
            rendering = ComputeService.runMapAsync(() -> renderPrediction(requested, epoch));
        } catch (RejectedExecutionException ignored) {
            // The world can close while the map screen is still rendering.
        }
    }

    private void renderPrediction(PredictionView view, long epoch) {
        try {
            if (!isCurrent(view, epoch)) return;
            var service = SeedTerrainService.forLevel(view.level());
            long version = service.coverageVersion();
            if (view.equals(drawnView) && version == drawnVersion) return;
            for (var coord : view.rect().coords()) {
                if (!isCurrent(view, epoch)) return;
                AccurateTerrainPngWriter.writeCachedPredictionTile(view.level(), service, coord);
            }
            drawnView = view;
            drawnVersion = version;
        } catch (CancellationException ignored) {
            // World closed.
        } catch (RuntimeException failure) {
            if (isCurrent(view, epoch)) {
                TerrainSamplingSessions.forMode(view.level(), TerrainSamplingMode.SEED_PREDICTION)
                        .recordFailure(failure);
            }
        }
    }

    private boolean isCurrent(PredictionView view, long epoch) {
        return view.equals(predictionView) && ThreadPoolManager.isEpoch(epoch)
                && !Thread.currentThread().isInterrupted();
    }

    @Override
    public void clear() {
        predictionView = null;
        super.clear();
    }

    private record PredictionView(ServerLevel level, MapTileRect rect) {}

    public void selectTerrainLayer(MapTileLayer layer) {
        MapTileLayer nextLayer = Objects.requireNonNull(layer, "layer");
        if (!nextLayer.isTerrainLayer()) {
            throw new IllegalArgumentException("terrain layer required: " + nextLayer);
        }
        if (terrainLayer != nextLayer) {
            terrainLayer = nextLayer;
            clear();
        }
    }

    public TerrainSamplingSessionSnapshot syncSamplingLayer(ServerLevel level) {
        if (level == null) {
            return null;
        }
        TerrainSamplingSessionSnapshot session = TerrainSamplingSessions.activeSnapshot(level);
        selectTerrainLayer(session.effectiveMode() == TerrainSamplingMode.SEED_PREDICTION
                ? MapTileLayer.TERRAIN_PREDICTED : session.effectiveMode() == TerrainSamplingMode.FULL_REGION
                ? MapTileLayer.TERRAIN_ACCURATE
                : MapTileLayer.TERRAIN_COARSE);
        return session;
    }

    public MapTileLayer selectedTerrainLayer() {
        return terrainLayer;
    }

    @Override
    protected MapTileLayer layer() {
        return terrainLayer;
    }
}
