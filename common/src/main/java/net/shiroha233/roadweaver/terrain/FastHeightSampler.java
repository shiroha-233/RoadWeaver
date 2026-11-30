package net.shiroha233.roadweaver.terrain;

import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;

/**
 * 快速高度采样器。
 */
public final class FastHeightSampler {

  private final RandomState randomState;
  private final ChunkGenerator generator;
  private final LevelHeightAccessor heightAccessor;
  private final DensityFunction chunkSurfaceLevel;
  private ConcurrentHashMap<Long, Integer> heightCache = new ConcurrentHashMap<>();

  private FastHeightSampler(
      RandomState randomState,
      ChunkGenerator generator,
      LevelHeightAccessor heightAccessor,
      DensityFunction chunkSurfaceLevel) {
    this.randomState = randomState;
    this.generator = generator;
    this.heightAccessor = heightAccessor;
    this.chunkSurfaceLevel = chunkSurfaceLevel;
  }

  public static FastHeightSampler create(ServerLevel level) {
    var chunkSource = level.getChunkSource();
    RandomState randomState = chunkSource.getGeneratorState().randomState();
    ChunkGenerator generator = chunkSource.getGenerator();
    DensityFunction chunkSurfaceLevel = null;
    if (generator instanceof NoiseBasedChunkGenerator noiseGenerator) {
      var generatorSettings = noiseGenerator.generatorSettings().value();
      NoiseRouter router = generatorSettings.noiseRouter();
      chunkSurfaceLevel = router.chunkSurfaceLevel();
    }
    return new FastHeightSampler(randomState, generator, level, chunkSurfaceLevel);
  }

  public int sampleHeight(int x, int z) {
    int alignedX = (x >> 2) << 2;
    int alignedZ = (z >> 2) << 2;
    long key = packXZ(alignedX, alignedZ);
    Integer cached = heightCache.get(key);
    if (cached != null) {
      return cached;
    }

    int height = computeHeight(alignedX, alignedZ);
    heightCache.put(key, height);
    return height;
  }

  public void prewarmRegion(int minX, int minZ, int maxX, int maxZ, int step) {
    for (int x = minX; x <= maxX; x += step) {
      for (int z = minZ; z <= maxZ; z += step) {
        sampleHeight((x >> 2) << 2, (z >> 2) << 2);
      }
    }
  }

  private int computeHeight(int x, int z) {
    if (chunkSurfaceLevel == null) {
      return generator.getBaseHeight(
          x, z, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
    }
    return (int) Math.floor(randomState.sampleBlockValueUncached(chunkSurfaceLevel, x, 0, z));
  }

  private static long packXZ(int x, int z) {
    return ((long) x << 32) | (z & 0xFFFFFFFFL);
  }

  public void clearCache() {
    heightCache = new ConcurrentHashMap<>();
  }

  public int getCacheSize() {
    return heightCache.size();
  }
}
