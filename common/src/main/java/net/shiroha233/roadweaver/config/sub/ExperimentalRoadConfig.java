package net.shiroha233.roadweaver.config.sub;

/** 实验性道路的独立规划和寻路参数。 */
public final class ExperimentalRoadConfig {
  private volatile boolean enabled;
  private PlanningConfig planning = new PlanningConfig();
  private PathfindingCostConfig pathfinding = PathfindingCostConfig.forPrediction();

  public boolean enabled() {
    return enabled;
  }

  public void setEnabled(boolean value) {
    enabled = value;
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
