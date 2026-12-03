package net.shiroha233.roadweaver.config.sub;

/** 实验性种子地形的采样、规划和寻路配置。 */
public final class ExperimentalRoadConfig {
  /** 种子地形瓦片的采样后端。 */
  public enum SeedSamplingBackend {
    CPU,
    OPENCL
  }

  private volatile boolean enabled = true;
  private volatile SeedSamplingBackend seedSamplingBackend;
  private PlanningConfig planning = new PlanningConfig();
  private PathfindingCostConfig pathfinding = PathfindingCostConfig.forPrediction();

  public boolean enabled() {
    return enabled;
  }

  public void setEnabled(boolean value) {
    enabled = value;
  }

  /** 未保存种子采样选项的配置沿用原先的性能设置。 */
  public SeedSamplingBackend seedSamplingBackend(PerformanceConfig performance) {
    var selected = seedSamplingBackend;
    if (selected != null) {
      return selected;
    }
    return performance.openclAccurateSamplingEnabled()
        && !"CPU".equals(performance.openclDevicePreference())
        ? SeedSamplingBackend.OPENCL : SeedSamplingBackend.CPU;
  }

  /** 设置后续种子瓦片的采样后端。 */
  public void setSeedSamplingBackend(SeedSamplingBackend value) {
    seedSamplingBackend = value;
  }

  public PlanningConfig planning() {
    return planning;
  }

  public PathfindingCostConfig pathfinding() {
    return pathfinding;
  }

  public void sanitize() {
    if (planning == null) {
      planning = new PlanningConfig();
    }
    if (pathfinding == null) {
      pathfinding = PathfindingCostConfig.forPrediction();
    }
    planning.sanitize();
    pathfinding.useBlockSteps();
    pathfinding.sanitize();
  }
}

