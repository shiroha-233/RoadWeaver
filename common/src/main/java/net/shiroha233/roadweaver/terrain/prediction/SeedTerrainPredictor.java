package net.shiroha233.roadweaver.terrain.prediction;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/** 将世界自己的噪声和群系解析为道路与地图共享的逐柱地形。 */
final class SeedTerrainPredictor {
  final int sea;
  final boolean hasFluid;
  final List<Holder<Biome>> palette;

  private final Object2IntOpenHashMap<Holder<Biome>> biomeIds = new Object2IntOpenHashMap<>();
  private final NoiseBasedChunkGenerator generator;
  private final RandomState random;
  private final LevelHeightAccessor worldHeight;
  private final BiomeSource biomeSource;
  private final SurfaceDensity density;
  private final int minY;
  private final int maxY;

  SeedTerrainPredictor(
      NoiseBasedChunkGenerator generator, RandomState random, LevelHeightAccessor worldHeight) {
    this.generator = generator;
    this.random = random;
    this.worldHeight = LevelHeightAccessor.create(worldHeight.getMinY(), worldHeight.getHeight());
    biomeSource = generator.getBiomeSource();
    var settings = generator.generatorSettings().value();
    var bounds = settings.noiseSettings().clampToHeightAccessor(worldHeight);
    minY = bounds.minY();
    maxY = minY + bounds.height();
    sea = settings.seaLevel();
    hasFluid = !settings.defaultFluid().getFluidState().isEmpty();
    density = SurfaceDensity.compile(settings.noiseRouter().finalDensity(), random);
    palette = biomeSource.possibleBiomes().stream()
        .sorted(Comparator.comparing(holder -> holder.unwrapKey().orElseThrow().identifier()))
        .toList();
    biomeIds.defaultReturnValue(-1);
    for (int i = 0; i < palette.size(); i++) {
      biomeIds.put(palette.get(i), i);
    }
  }

  PredictedTile predict(int tileX, int tileZ) {
    int x = tileX * PredictedTile.SIZE;
    int z = tileZ * PredictedTile.SIZE;
    var context = SamplerContext.builder().useBufferArena(new DensityBufferPool(16))
        .enableCaches().build();
    int[] heights = new int[PredictedTile.COLUMNS];
    if (density == null || maxY <= minY) {
      for (int row = 0; row < PredictedTile.SIZE; row++) {
        checkInterrupted();
        for (int col = 0; col < PredictedTile.SIZE; col++) {
          heights[row * PredictedTile.SIZE + col] = generator.getBaseHeight(
              x + col, z + row, Heightmap.Types.OCEAN_FLOOR_WG, worldHeight, random);
        }
      }
    } else {
      new SurfaceLattice(density, context, minY, maxY, sea, x, z).fill(heights);
    }
    var resolver = biomeSource.createResolver(random.createClimateSampler(context));
    return withBiomes(x, z, heights, resolver);
  }

  private PredictedTile withBiomes(int x, int z, int[] heights, BiomeResolver biomes) {
    var tile = new PredictedTile();
    int quart = QuartPos.toBlock(1);
    int[] quartHeights = new int[quart * quart];
    int[] quartBiomes = new int[quartHeights.length];
    for (int row = 0; row < PredictedTile.SIZE; row += quart) {
      checkInterrupted();
      int qz = QuartPos.fromBlock(z + row);
      for (int col = 0; col < PredictedTile.SIZE; col += quart) {
        int qx = QuartPos.fromBlock(x + col);
        Arrays.fill(quartHeights, Integer.MIN_VALUE);
        for (int dz = 0; dz < quart; dz++) {
          int offset = (row + dz) * PredictedTile.SIZE + col;
          for (int dx = 0; dx < quart; dx++) {
            int floor = heights[offset + dx];
            int surface = hasFluid ? Math.max(sea, floor) : floor;
            int qy = QuartPos.fromBlock(surface - 1);
            int slot = Math.floorMod(qy, quartHeights.length);
            if (quartHeights[slot] != qy) {
              quartBiomes[slot] = biomeIds.getInt(biomes.getNoiseBiome(qx, qy, qz));
              quartHeights[slot] = qy;
            }
            tile.set(x + col + dx, z + row + dz, floor, quartBiomes[slot]);
          }
        }
      }
    }
    return tile;
  }

  static void checkInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException("Terrain prediction interrupted");
    }
  }
}
