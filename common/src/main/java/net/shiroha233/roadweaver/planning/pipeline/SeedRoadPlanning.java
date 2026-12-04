package net.shiroha233.roadweaver.planning.pipeline;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.RegionPlan;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.terrain.TerrainSamplingCache;
import net.shiroha233.roadweaver.terrain.prediction.SeedTerrainService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 实验性区域规划，整区数据和派生地图可独立于连接复用。 */
public final class SeedRoadPlanning {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

  public static void prepare(ServerLevel level, RegionPlan plan, boolean initial) {
    long started = System.nanoTime();
    long columns = ((long) plan.maxX() - plan.minX() + 1) * ((long) plan.maxZ() - plan.minZ() + 1);
    if (initial) {
      InitialGenerationProgressTracker.enterStage(InitialGenerationStage.SEED_SAMPLING,
          "predicting_seed_terrain");
      InitialGenerationProgressTracker.setExactSamplingPlan(columns, "predicting_seed_terrain");
    }
    var service = SeedTerrainService.forLevel(level);
    if (initial) {
      String device = service.deviceName();
      String backend = service.requestsOpenCl()
          ? InitialGenerationProgressTracker.OPENCL_PREPARING : "CPU";
      InitialGenerationProgressTracker.setBackend(device.isEmpty() ? backend : "OpenCL",
          device.isEmpty() ? "-" : device, "");
    }
    var prepared = service.prepare(plan.minX(), plan.minZ(), plan.maxX(), plan.maxZ(), count -> {
      if (initial) {
        String device = service.deviceName();
        InitialGenerationProgressTracker.recordExactSampleBatch(
            (int) count, 0, device.isEmpty() ? "CPU" : "OpenCL",
            device.isEmpty() ? "-" : device);
      }
    });
    awaitTerrain(prepared);
    recordBackend(level, service);
    if (initial) {
      var diagnostics = service.diagnostics();
      long elapsed = System.nanoTime() - started;
      LOGGER.info("种子地形采样完成 columns={} timeMs={} path={} device={}", columns,
          TimeUnit.NANOSECONDS.toMillis(elapsed), diagnostics.path(),
          diagnostics.device().isEmpty() ? "CPU" : diagnostics.device());
    }
  }

  /** 进入世界后的规划只采样本次需要且尚未缓存的瓦片。 */
  public static void prepareMissing(ServerLevel level, RegionPlan plan) {
    var service = SeedTerrainService.forLevel(level);
    int minX = plan.minX();
    int minZ = plan.minZ();
    int maxX = plan.maxX();
    int maxZ = plan.maxZ();
    if (!service.hasMissingTerrain(minX, minZ, maxX, maxZ)) {
      return;
    }
    var bounds = new AutomaticPlanningSamplingBounds(minX, minZ, maxX, maxZ);
    try (var activity = AutomaticPlanningSamplingActivities.begin(level, bounds)) {
      awaitTerrain(service.prepareMissing(minX, minZ, maxX, maxZ));
      recordBackend(level, service);
    }
  }

  private static void recordBackend(ServerLevel level, SeedTerrainService service) {
    var session = TerrainSamplingSessions.forMode(level, TerrainSamplingMode.SEED_PREDICTION);
    String device = service.deviceName();
    session.recordBackend(device.isEmpty() ? "CPU" : "OpenCL",
        device.isEmpty() ? "CPU" : device);
  }

  private static void awaitTerrain(CompletableFuture<Void> prepared) {
    try {
      prepared.get();
    } catch (InterruptedException interrupted) {
      prepared.cancel(true);
      Thread.currentThread().interrupt();
      throw new CancellationException("Seed terrain sampling interrupted");
    } catch (ExecutionException failure) {
      throw new CompletionException(failure.getCause());
    }
  }

  public static List<StructureConnection> search(ServerLevel level, RegionPlan plan,
                                                List<StructureConnection> edges, boolean initial) {
    var costs = plan.settings().generation().pathfinding();
    int step = costs.effectiveAStarStep();
    var field = SeedTerrainService.forLevel(level).field(
        Math.floorDiv(plan.minX(), step) * step, Math.floorDiv(plan.minZ(), step) * step,
        plan.maxX(), plan.maxZ());
    if (initial) {
      InitialGenerationProgressTracker.enterStage(InitialGenerationStage.SEED_PATHING,
          "searching_seed_roads");
      InitialGenerationProgressTracker.setExactPathPlan(edges.size(), "searching_seed_roads");
    }
    var results = new ArrayList<StructureConnection>(edges.size());
    var cache = new TerrainSamplingCache();
    try {
      for (var edge : edges) {
        var path = RawPathSearch.findPredicted(level, edge, costs, cache, field, initial);
        if (Thread.currentThread().isInterrupted()) {
          throw new CancellationException("Seed terrain search interrupted");
        }
        if (path == null || path.isEmpty()) {
          results.add(edge.withStatus(ConnectionStatus.FAILED));
        } else {
          PlannedPathCache.register(level, TerrainSamplingMode.SEED_PREDICTION, costs,
              Map.of(edge, path));
          results.add(edge);
        }
        if (initial) {
          InitialGenerationProgressTracker.recordExactPathDone();
        }
      }
      return results;
    } finally {
      cache.clear();
    }
  }

  private SeedRoadPlanning() {}
}

