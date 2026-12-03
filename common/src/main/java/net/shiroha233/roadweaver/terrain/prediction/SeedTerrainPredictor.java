package net.shiroha233.roadweaver.terrain.prediction;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/** 将世界自己的噪声和群系解析为道路与地图共享的逐柱地形。 */
final class SeedTerrainPredictor implements AutoCloseable {
  final int sea;
  final boolean hasFluid;
  final List<Holder<Biome>> palette;

  private final Object2IntOpenHashMap<Holder<Biome>> biomeIds = new Object2IntOpenHashMap<>();
  private final RandomState random;
  private final BiomeSource biomeSource;
  private final SurfaceDensity density;
  private final BatchedSeedHeightSampler batchedHeights;
  private final BoundedSeedHeightSampler cpuHeights;
  private final BooleanSupplier useGpu;
  private final int minY;
  private final int maxY;
  private Supplier<BoundedSeedHeightSampler> createGpuHeights;
  private Supplier<SurfaceDensity.Gpu> createGpuDensity;
  private volatile BoundedSeedHeightSampler gpuHeights;
  private volatile SurfaceDensity.Gpu gpuDensity;

  SeedTerrainPredictor(
      NoiseBasedChunkGenerator generator, RandomState random, LevelHeightAccessor worldHeight) {
    this(generator, random, worldHeight, () -> false);
  }

  SeedTerrainPredictor(NoiseBasedChunkGenerator generator, RandomState random,
      LevelHeightAccessor worldHeight, BooleanSupplier useGpu) {
    this.random = random;
    this.useGpu = useGpu;
    biomeSource = generator.getBiomeSource();
    var settings = generator.generatorSettings().value();
    var bounds = settings.noiseSettings().clampToHeightAccessor(worldHeight);
    int bottom = worldHeight.getMinY();
    minY = bounds.minY();
    maxY = minY + bounds.height();
    sea = settings.seaLevel();
    hasFluid = !settings.defaultFluid().getFluidState().isEmpty();
    density = bounds.height() > 0
        ? SurfaceDensity.compile(settings.noiseRouter().finalDensity(), random) : null;
    cpuHeights = density == null
        ? BoundedSeedHeightSampler.create(random, settings, bounds, bottom, false) : null;
    createGpuHeights = cpuHeights == null ? null
        : () -> BoundedSeedHeightSampler.create(random, settings, bounds, bottom, true);
    createGpuDensity = density == null ? null : () -> density.openGpu(random);
    batchedHeights = density == null && cpuHeights == null
        ? new BatchedSeedHeightSampler(random, settings, bounds, bottom) : null;
    palette = biomeSource.possibleBiomes().stream()
        .sorted(Comparator.comparing(holder -> holder.unwrapKey().orElseThrow().identifier()))
        .toList();
    biomeIds.defaultReturnValue(-1);
    for (int i = 0; i < palette.size(); i++) {
      biomeIds.put(palette.get(i), i);
    }
  }

  PredictedTile predict(int tileX, int tileZ) {
    return predict(tileX, tileZ, rows -> {});
  }

  PredictedTile predict(int tileX, int tileZ, IntConsumer completedRows) {
    int x = tileX * PredictedTile.SIZE;
    int z = tileZ * PredictedTile.SIZE;
    var pool = new DensityBufferPool(16);
    var context = SamplerContext.builder().useBufferArena(pool).enableCaches().build();
    int[] heights = new int[PredictedTile.COLUMNS];
    if (density != null) {
      var gpu = useGpu.getAsBoolean() ? gpuDensityOrNull() : null;
      new SurfaceLattice(density, context, pool, minY, maxY, sea, x, z, gpu)
          .fill(heights, completedRows);
    } else if (cpuHeights != null) {
      var sampler = useGpu.getAsBoolean() ? gpuHeightsOrCpu() : cpuHeights;
      sampler.fill(x, z, heights, completedRows);
    } else {
      batchedHeights.fill(x, z, heights, completedRows);
    }
    var resolver = biomeSource.createResolver(random.createClimateSampler(context));
    return withBiomes(x, z, heights, resolver);
  }

  String deviceName() {
    if (!useGpu.getAsBoolean()) {
      return "";
    }
    var surface = gpuDensity;
    if (surface != null) {
      return surface.noise().deviceName();
    }
    var sampler = gpuHeights;
    return sampler == null ? "" : sampler.deviceName();
  }

  boolean usesBoundedSampling() {
    return cpuHeights != null;
  }

  private synchronized BoundedSeedHeightSampler gpuHeightsOrCpu() {
    if (createGpuHeights != null) {
      gpuHeights = createGpuHeights.get();
      createGpuHeights = null;
    }
    return gpuHeights != null ? gpuHeights : cpuHeights;
  }

  private synchronized SurfaceDensity.Gpu gpuDensityOrNull() {
    if (createGpuDensity != null) {
      gpuDensity = createGpuDensity.get();
      createGpuDensity = null;
    }
    return gpuDensity;
  }

  @Override
  public synchronized void close() {
    createGpuHeights = null;
    createGpuDensity = null;
    if (gpuDensity != null) {
      gpuDensity.close();
      gpuDensity = null;
    }
    if (gpuHeights != null) {
      gpuHeights.close();
      gpuHeights = null;
    }
    if (cpuHeights != null) {
      cpuHeights.close();
    }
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

