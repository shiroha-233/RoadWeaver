package net.shiroha233.roadweaver.config;

import com.google.gson.Gson;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Dynamic;
import com.mojang.serialization.JsonOps;
import java.util.Objects;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;

/** 提交连接时冻结的道路配置，与连接共同持久化。 */
public record RoadTaskSettings(TerrainSamplingMode mode, boolean roadsEnabled,
                               RoadGenerationConfig generation) {
  private static final Gson JSON = new Gson();

  public static final Codec<RoadTaskSettings> CODEC = Codec.PASSTHROUGH.comapFlatMap(data -> {
    try {
      return DataResult.success(JSON.fromJson(
          data.convert(JsonOps.INSTANCE).getValue(), RoadTaskSettings.class));
    } catch (RuntimeException invalid) {
      return DataResult.error(() -> "Invalid road task settings: " + invalid.getMessage());
    }
  }, settings -> new Dynamic<>(JsonOps.INSTANCE, JSON.toJsonTree(settings)));

  public RoadTaskSettings {
    Objects.requireNonNull(mode);
    Objects.requireNonNull(generation);
    generation.sanitize();
    generation = generation.snapshot();
    if (mode == TerrainSamplingMode.SEED_PREDICTION) {
      generation.pathfinding().useBlockSteps();
    }
  }

  @Override
  public RoadGenerationConfig generation() {
    return generation.snapshot();
  }

  public boolean predicted() {
    return mode == TerrainSamplingMode.SEED_PREDICTION;
  }

  public static RoadTaskSettings capture(ModConfig config) {
    return capture(config, config.experimental().enabled());
  }

  public static RoadTaskSettings capture(ModConfig config, boolean predicted) {
    PathfindingCostConfig costs =
        predicted ? config.experimental().pathfinding() : config.pathfindingCost();
    TerrainSamplingMode mode = predicted
        ? TerrainSamplingMode.SEED_PREDICTION : config.planning().terrainSamplingMode();
    return new RoadTaskSettings(mode, config.roadAppearance().roadsEnabled(),
        config.resolvedRoadGeneration(costs));
  }
}
