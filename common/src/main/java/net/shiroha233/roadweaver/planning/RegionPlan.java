package net.shiroha233.roadweaver.planning;

import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.RoadTaskSettings;
import net.shiroha233.roadweaver.config.sub.PlanningConfig.PlanningAlgorithm;

/** 区域任务提交时的闭区间边界、路网算法和道路配置。 */
public record RegionPlan(int minX, int minZ, int maxX, int maxZ,
                         PlanningAlgorithm algorithm, RoadTaskSettings settings,
                         SeedAnchor seedAnchor) {
  public RegionPlan(int minX, int minZ, int maxX, int maxZ,
                    PlanningAlgorithm algorithm, RoadTaskSettings settings) {
    this(minX, minZ, maxX, maxZ, algorithm, settings, null);
  }

  public record SeedAnchor(int radius, int stride, long tile, long center) {
    public String scope() {
      return scope(radius, stride);
    }

    static String scope(int radius, int stride) {
      return radius + ":" + stride;
    }
  }

  RegionPlan withSeedAnchor(SeedAnchor anchor) {
    return new RegionPlan(minX, minZ, maxX, maxZ, algorithm, settings, anchor);
  }

  public static RegionPlan capture(int x0, int z0, int x1, int z1, ModConfig config,
                                   boolean predicted) {
    if (x1 < x0 || z1 < z0) {
      throw new IllegalArgumentException("Invalid road planning rectangle");
    }
    var planning = predicted ? config.experimental().planning() : config.planning();
    return new RegionPlan(x0, z0, x1, z1, planning.planningAlgorithm(),
        RoadTaskSettings.capture(config, predicted));
  }
}
