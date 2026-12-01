package net.shiroha233.roadweaver.planning.pipeline;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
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

/** 实验性区域规划，整区数据和派生地图可独立于连接复用。 */
public final class SeedRoadPlanning {
  public static void prepare(ServerLevel level, RegionPlan plan, boolean initial) {
    long columns = ((long) plan.maxX() - plan.minX() + 1) * ((long) plan.maxZ() - plan.minZ() + 1);
    if (initial) {
      InitialGenerationProgressTracker.enterStage(InitialGenerationStage.SEED_SAMPLING,
          "predicting_seed_terrain");
      InitialGenerationProgressTracker.setExactSamplingPlan(columns, "predicting_seed_terrain");
      InitialGenerationProgressTracker.setBackend("CPU", "", "");
    }
    var service = SeedTerrainService.forLevel(level);
    service.prepare(plan.minX(), plan.minZ(), plan.maxX(), plan.maxZ(), count -> {
      if (initial) {
        InitialGenerationProgressTracker.recordExactSampleBatch((int) count, 0, "CPU", "");
      }
    }).join();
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
