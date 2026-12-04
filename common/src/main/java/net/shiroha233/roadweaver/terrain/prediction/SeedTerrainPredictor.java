package net.shiroha233.roadweaver.terrain.prediction;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.shiroha233.roadweaver.api.SeedTerrainExtensions.ColumnProvider;
import net.shiroha233.roadweaver.mixin.terrain.NoiseGeneratorFluidAccessorMixin;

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
  private final NativeSeedColumns nativeColumns;
  private final BoundedSeedHeightSampler cpuHeights;
  private final BooleanSupplier useGpu;
  private final SeedGpuWait gpuWait;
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
    this(generator, random, worldHeight, useGpu, null);
  }

  SeedTerrainPredictor(ChunkGenerator generator, RandomState random,
      LevelHeightAccessor worldHeight, BooleanSupplier useGpu, ColumnProvider provider) {
    this.random = random;
    this.useGpu = useGpu;
    gpuWait = worldHeight instanceof ServerLevel ? new SeedGpuWait() : null;
    biomeSource = generator.getBiomeSource();
    sea = generator.getSeaLevel();
    var noise = provider == null && generator instanceof NoiseBasedChunkGenerator candidate
        ? candidate : null;
    var picker = noise == null ? null : fluidPicker(noise);
    var lavaLevel = noise == null ? OptionalInt.empty() : lavaLevel(noise, picker);
    if (lavaLevel.isPresent()) {
      var settings = noise.generatorSettings().value();
      var bounds = settings.noiseSettings().clampToHeightAccessor(worldHeight);
      int bottom = worldHeight.getMinY();
      minY = bounds.minY();
      maxY = minY + bounds.height();
      hasFluid = !settings.defaultFluid().getFluidState().isEmpty();
      var graph = SeedDensitySupport.normalize(settings.noiseRouter().finalDensity(), random);
      boolean compactFluid = settings.aquifers().isEmpty()
          && sea > Math.max(minY, lavaLevel.getAsInt()) && sea <= maxY
          && settings.defaultFluid().getFluidState().is(FluidTags.WATER)
          && settings.defaultBlock().getFluidState().isEmpty()
          && BatchedSeedHeightSampler.OCEAN_FLOOR.test(settings.defaultBlock())
          && !BatchedSeedHeightSampler.OCEAN_FLOOR.test(settings.defaultFluid())
          && !SharedConstants.DEBUG_DISABLE_FLUID_GENERATION;
      density = compactFluid ? SurfaceDensity.compileExact(graph, random) : null;
      cpuHeights = density == null
          ? BoundedSeedHeightSampler.create(random, settings, bounds, bottom, false,
              graph, picker, lavaLevel.getAsInt()) : null;
      createGpuHeights = cpuHeights == null ? null
          : () -> BoundedSeedHeightSampler.create(random, settings, bounds, bottom, true,
              graph, picker, lavaLevel.getAsInt());
      createGpuDensity = density == null ? null : () -> density.openGpu(random);
      batchedHeights = density == null && cpuHeights == null
          ? new BatchedSeedHeightSampler(random, settings, bounds, bottom, picker) : null;
      nativeColumns = null;
    } else {
      minY = worldHeight.getMinY();
      maxY = worldHeight.getMaxY() + 1;
      hasFluid = false;
      density = null;
      cpuHeights = null;
      batchedHeights = null;
      nativeColumns = new NativeSeedColumns(generator, random, worldHeight, provider);
    }
    palette = biomeSource.possibleBiomes().stream()
        .sorted(Comparator.comparing(holder -> holder.unwrapKey()
            .map(key -> key.identifier()).orElse(null), Comparator.<Identifier>nullsLast(
                Comparator.naturalOrder())))
        .toList();
    biomeIds.defaultReturnValue(-1);
    for (int i = 0; i < palette.size(); i++) {
      biomeIds.put(palette.get(i), i);
    }
  }

  static Aquifer.FluidPicker fluidPicker(NoiseBasedChunkGenerator noise) {
    return (Object) noise instanceof NoiseGeneratorFluidAccessorMixin access
        ? access.roadweaver$fluidPicker().get()
        : BatchedSeedHeightSampler.fluidPicker(noise.generatorSettings().value());
  }

  static boolean isVanillaPicker(NoiseBasedChunkGenerator noise, Aquifer.FluidPicker picker) {
    if (!((Object) noise instanceof NoiseGeneratorFluidAccessorMixin)) {
      return true;
    }
    Class<?> type = picker.getClass();
    return type.getNestHost() == NoiseBasedChunkGenerator.class
        && type == NoiseGeneratorFluidAccessorMixin
            .roadweaver$vanillaPicker(noise.generatorSettings().value()).getClass();
  }

  static OptionalInt lavaLevel(NoiseBasedChunkGenerator noise, Aquifer.FluidPicker picker) {
    if (isVanillaPicker(noise, picker)) {
      return OptionalInt.of(BatchedSeedHeightSampler.LAVA_LEVEL);
    }
    return (Object) noise instanceof SeedFluidPickerAccess access
        ? access.roadweaver$lavaLevel(picker) : OptionalInt.empty();
  }

  PredictedTile predict(int tileX, int tileZ) {
    return predict(tileX, tileZ, rows -> {});
  }

  PredictedTile predict(int tileX, int tileZ, IntConsumer completedRows) {
    long started = System.nanoTime();
    int x = tileX * PredictedTile.SIZE;
    int z = tileZ * PredictedTile.SIZE;
    var pool = new DensityBufferPool(16);
    var context = SamplerContext.builder().useBufferArena(pool).enableCaches().build();
    int[] heights = new int[PredictedTile.COLUMNS];
    int[] surfaces = null;
    boolean[] water = null;
    if (nativeColumns != null) {
      surfaces = new int[PredictedTile.COLUMNS];
      water = new boolean[PredictedTile.COLUMNS];
      nativeColumns.fill(x, z, heights, surfaces, water, completedRows);
    } else if (density != null) {
      var gpu = useGpu.getAsBoolean() ? gpuDensityOrNull() : null;
      new SurfaceLattice(density, context, pool, minY, maxY, sea, x, z, gpu, gpuWait)
          .fill(heights, completedRows);
    } else if (cpuHeights != null) {
      var sampler = useGpu.getAsBoolean() ? gpuHeightsOrCpu() : cpuHeights;
      surfaces = new int[PredictedTile.COLUMNS];
      water = new boolean[PredictedTile.COLUMNS];
      sampler.fill(x, z, heights, surfaces, water, completedRows, gpuWait);
    } else {
      surfaces = new int[PredictedTile.COLUMNS];
      water = new boolean[PredictedTile.COLUMNS];
      batchedHeights.fill(x, z, heights, surfaces, water, completedRows);
    }
    var resolver = biomeSource.createResolver(random.createClimateSampler(context));
    var tile = withBiomes(x, z, heights, surfaces, water, resolver);
    if (gpuWait != null) {
      gpuWait.completed(System.nanoTime() - started, deviceName().isEmpty());
    }
    return tile;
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

  String samplingPath() {
    if (nativeColumns != null) {
      return "generator";
    }
    if (density != null) {
      return "lattice";
    }
    return cpuHeights == null ? "full_volume" : "bounded";
  }

  long skippedLayers() {
    var gpu = gpuHeights;
    return (gpu == null ? 0 : gpu.skippedLayers())
        + (cpuHeights == null ? 0 : cpuHeights.skippedLayers());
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

  private PredictedTile withBiomes(int x, int z, int[] heights, int[] surfaces,
      boolean[] water, BiomeResolver biomes) {
    boolean explicit = requiresExplicit(heights, surfaces, water);
    var tile = new PredictedTile(explicit);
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
            int surface = surfaces != null ? surfaces[offset + dx]
                : hasFluid ? Math.max(sea, floor) : floor;
            int qy = QuartPos.fromBlock(Math.max(minY, surface - 1));
            int slot = Math.floorMod(qy, quartHeights.length);
            if (quartHeights[slot] != qy) {
              quartBiomes[slot] = biomeIds.getInt(biomes.getNoiseBiome(qx, qy, qz));
              quartHeights[slot] = qy;
            }
            if (!explicit) {
              tile.set(x + col + dx, z + row + dz, floor, quartBiomes[slot]);
            } else {
              tile.set(x + col + dx, z + row + dz, floor, surface, water[offset + dx],
                  quartBiomes[slot]);
            }
          }
        }
      }
    }
    return tile;
  }

  private boolean requiresExplicit(int[] heights, int[] surfaces, boolean[] water) {
    if (surfaces == null) {
      return false;
    }
    for (int i = 0; i < heights.length; i++) {
      int floor = heights[i];
      if (surfaces[i] != (hasFluid ? Math.max(floor, sea) : floor)
          || water[i] != (hasFluid && floor < sea)) {
        return true;
      }
    }
    return false;
  }

  static void checkInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException("Terrain prediction interrupted");
    }
  }
}

