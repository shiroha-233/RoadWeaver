package net.shiroha233.roadweaver.api;

import com.mojang.serialization.MapCodec;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;

/** 地形模组可在初始化时注册的种子采样扩展。 */
public final class SeedTerrainExtensions {
  private static final ConcurrentHashMap<Identifier, ColumnProvider> GENERATORS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<MapCodec<?>, DensityAdapter> DENSITIES =
      new ConcurrentHashMap<>();

  private SeedTerrainExtensions() {}

  /** 为已注册的区块生成器类型提供基准列批量查询。 */
  public static void registerGenerator(Identifier type, ColumnProvider provider) {
    if (GENERATORS.putIfAbsent(type, provider) != null) {
      throw new IllegalArgumentException("Duplicate seed column provider: " + type);
    }
  }

  /** 为密度类型提供逐点、逐批次语义等价的表达式。 */
  public static void registerDensity(MapCodec<?> type, DensityAdapter adapter) {
    if (DENSITIES.putIfAbsent(type, adapter) != null) {
      throw new IllegalArgumentException("Duplicate seed density adapter: " + type);
    }
  }

  /** 取得指定世界的列查询扩展。 */
  public static Optional<ColumnProvider> generator(ServerLevel level) {
    return GENERATORS.isEmpty() ? Optional.empty()
        : level.getChunkSource().getGenerator().getTypeNameForDataFixer().map(GENERATORS::get);
  }

  /** 取得指定密度类型的扩展。 */
  public static Optional<DensityAdapter> density(DensityFunction function) {
    if (DENSITIES.isEmpty()) {
      return Optional.empty();
    }
    MapCodec<?> codec;
    try {
      codec = function.codec();
    } catch (UnsupportedOperationException unregistered) {
      return Optional.empty();
    }
    return codec == null ? Optional.empty() : Optional.ofNullable(DENSITIES.get(codec));
  }

  /** 描述影响采样和跨会话缓存的扩展版本及构型。 */
  public interface Extension {
    String version();

    Optional<String> configurationFingerprint(ServerLevel level);
  }

  /** 为密度函数提供等价且可分析的表达式。 */
  public interface DensityAdapter extends Extension {
    DensityFunction equivalent(DensityFunction function);

    default boolean supportsParallelQueries() {
      return false;
    }
  }

  /** 按从左至右、从上至下的顺序返回一批基准地形列。 */
  public interface ColumnProvider extends Extension {
    void sample(ServerLevel level, int x, int z, int width, int depth, Column[] output);

    default boolean supportsParallelQueries() {
      return false;
    }
  }

  /** 高度采用原生高度图约定，水体表示地表方块为水。 */
  public record Column(int ground, int surface, boolean water) {}
}

