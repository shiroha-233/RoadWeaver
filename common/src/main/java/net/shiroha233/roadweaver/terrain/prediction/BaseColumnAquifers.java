package net.shiroha233.roadweaver.terrain.prediction;

import it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.shiroha233.roadweaver.terrain.opencl.SeedGridGpu;

/** 共享原版含水层的地表密度和液面状态，仅在含水层可能产生实心方块时逐柱查询。 */
final class BaseColumnAquifers {
  private static final int WIDTH = BatchedSeedHeightSampler.GRID_SIZE;
  private static final int OFFSET = BatchedSeedHeightSampler.AQUIFER_GRID_OFFSET;
  private static final int HEIGHT = 12;
  private static final int HORIZONTAL_JITTER = 10;
  private static final int VERTICAL_JITTER = 9;
  private static final int PRESSURE_PADDING = 5;
  private static final int UNKNOWN = Integer.MIN_VALUE;

  private final Aquifer.Config config;
  private final Aquifer.FluidPicker fluids;
  private final PositionalRandomFactory random;
  private final DensityFunction surface;
  private final int lavaCutoff;
  private final boolean defaultBlockWater;
  private final int globalSurface;
  private final SeedGridGpu gpu;

  BaseColumnAquifers(NoiseGeneratorSettings settings, RandomState state, boolean useGpu) {
    this(settings, state, useGpu, BatchedSeedHeightSampler.fluidPicker(settings),
        BatchedSeedHeightSampler.LAVA_LEVEL);
  }

  BaseColumnAquifers(NoiseGeneratorSettings settings, RandomState state, boolean useGpu,
      Aquifer.FluidPicker fluids, int lavaLevel) {
    config = settings.aquifers().orElse(null);
    this.fluids = fluids;
    defaultBlockWater = settings.defaultBlock().getFluidState().is(FluidTags.WATER);
    random = state.getOrCreateRandomFactory(Identifier.withDefaultNamespace("aquifer"));
    surface = config == null ? null : SeedSurfaceSampler.optimizeBranches(config.surfaceLevel());
    gpu = config != null && useGpu
        ? SeedGridGpu.openSurfaceLevels(state, config.surfaceLevel()) : null;
    lavaCutoff = Math.min(lavaLevel, settings.seaLevel());
    globalSurface = settings.defaultFluid().isAir() ? lavaCutoff : settings.seaLevel();
  }

  String deviceName() {
    return gpu == null ? "" : gpu.deviceName();
  }

  void close() {
    if (gpu != null) {
      gpu.close();
    }
  }

  Tile bind(SamplerContext context, DensitySamplerSet samplers, DensityVolume volume) {
    return new Tile(volume, samplers, context);
  }

  private static int gridXZ(int coordinate) {
    return Math.floorDiv(coordinate - OFFSET, WIDTH);
  }

  private static int gridY(int y) {
    return Math.floorDiv(y + 1, HEIGHT);
  }

  final class Tile {
    private final DensitySamplerSet samplers;
    private final int firstX;
    private final int firstY;
    private final int firstZ;
    private final int width;
    private final int depth;
    private final long[] positions;
    private final Aquifer.FluidStatus[] statuses;

    Tile(DensityVolume volume, DensitySamplerSet samplers, SamplerContext context) {
      firstX = gridXZ(volume.minBlockX());
      firstY = gridY(volume.minBlockY()) - 1;
      firstZ = gridXZ(volume.minBlockZ());
      width = gridXZ(volume.maxBlockX()) - firstX + 2;
      depth = gridXZ(volume.maxBlockZ()) - firstZ + 2;
      int height = gridY(volume.maxBlockY()) - firstY + 2;
      int count = config == null ? 0 : width * depth * height;
      positions = new long[count];
      statuses = new Aquifer.FluidStatus[count];
      this.samplers = config == null ? samplers : shareSurface(samplers, context);
    }

    private DensitySamplerSet shareSurface(DensitySamplerSet samplers, SamplerContext context) {
      var volume = new DensityVolume(
          QuartPos.fromBlock((width - 1) * WIDTH + HORIZONTAL_JITTER - 1) + 1, 1,
          QuartPos.fromBlock((depth - 1) * WIDTH + HORIZONTAL_JITTER - 1) + 1,
          firstX * WIDTH, 0, firstZ * WIDTH, 4, 1, 4);
      var levels = new SurfaceLevels(samplers.get(surface), volume, gpu).bind(context);
      return function -> function == config.surfaceLevel() ? levels : samplers.get(function);
    }

    Group group(DensityVolume volume) {
      var aquifer = config == null ? null : config.create(samplers, random, volume, fluids);
      return new Group(aquifer, volume);
    }

    private Aquifer.FluidStatus status(SeedAquiferAccess aquifer, int gx, int gy, int gz) {
      int index = ((gy - firstY) * depth + gz - firstZ) * width + gx - firstX;
      var status = statuses[index];
      long position;
      if (status == null) {
        var source = random.at(gx, gy, gz);
        int x = gx * WIDTH + source.nextInt(HORIZONTAL_JITTER);
        int y = gy * HEIGHT + source.nextInt(VERTICAL_JITTER);
        int z = gz * WIDTH + source.nextInt(HORIZONTAL_JITTER);
        position = BlockPos.asLong(x, y, z);
        status = aquifer.roadweaver$computeFluid(
            BlockPos.getX(position), BlockPos.getY(position), BlockPos.getZ(position));
        positions[index] = position;
        statuses[index] = status;
      } else {
        position = positions[index];
      }
      int local = aquifer.roadweaver$getIndex(gx, gy, gz);
      aquifer.roadweaver$getAquiferLocationCache()[local] = position;
      aquifer.roadweaver$getAquiferCache()[local] = status;
      return status;
    }

    final class Group {
      private final Aquifer aquifer;
      private final SeedAquiferAccess access;
      private final int gx;
      private final int gz;
      private final int minGridY;
      private final int firstAirY;
      private final int[] pressureCeilings;
      private final int[] fluidCeilings;
      private final Aquifer.FluidStatus[] uniformFluids;

      Group(Aquifer aquifer, DensityVolume volume) {
        this.aquifer = aquifer;
        access = aquifer instanceof SeedAquiferAccess seedAquifer ? seedAquifer : null;
        gx = gridXZ(volume.minBlockX());
        gz = gridXZ(volume.minBlockZ());
        minGridY = gridY(volume.minBlockY());
        firstAirY = aquifer == null ? volume.minBlockY() : access == null ? volume.maxBlockY() + 1
            : (int) Math.clamp((long) access.roadweaver$getSkipSamplingAboveY() + 1,
                volume.minBlockY(), (long) volume.maxBlockY() + 1);
        pressureCeilings = access == null ? null : new int[gridY(firstAirY) - minGridY + 1];
        fluidCeilings = access == null ? null : new int[pressureCeilings.length];
        uniformFluids = access == null ? null : new Aquifer.FluidStatus[pressureCeilings.length];
        if (pressureCeilings != null) {
          Arrays.fill(pressureCeilings, UNKNOWN);
        }
      }

      int endOfSearch(int terrainEnd) {
        int y = firstAirY - 1;
        if (access == null) {
          return Math.max(terrainEnd, firstAirY);
        }
        while (y >= Math.max(terrainEnd, lavaCutoff)) {
          int ceiling = pressureCeilingAt(y);
          int highestPossible = Math.min(y, ceiling - 1);
          if (highestPossible >= Math.max(terrainEnd, lavaCutoff)
              && gridY(highestPossible) == gridY(y)) {
            return highestPossible + 1;
          }
          y = gridY(y) * HEIGHT - 2;
        }
        return terrainEnd;
      }

      Aquifer aquifer() {
        return aquifer;
      }

      void surface(DensityVolume volume, int floor, int x, int z, int index, int[] surfaces,
          boolean[] water) {
        int top = Math.min(volume.maxBlockY(), Math.max(globalSurface, firstAirY) - 1);
        for (int y = top; y >= Math.max(floor, volume.minBlockY());) {
          BlockState state = null;
          if (access != null && y < firstAirY) {
            int gy = gridY(y);
            pressureCeilingAt(y);
            int layer = gy - minGridY;
            int ceiling = Math.max(fluidCeilings[layer], lavaCutoff);
            if (y >= ceiling) {
              y = Math.max(ceiling - 1, gy * HEIGHT - 2);
              continue;
            }
            var uniform = uniformFluids[layer];
            if (uniform != null) {
              state = y < lavaCutoff ? fluids.computeFluid(x, y, z).at(y) : uniform.at(y);
              if (state.isAir() && y >= lavaCutoff) {
                y = Math.max(lavaCutoff - 1, gy * HEIGHT - 2);
                continue;
              }
            }
          }
          if (state == null) {
            state = aquifer == null ? fluids.computeFluid(x, y, z).at(y)
                : aquifer.computeSubstance(x, y, z, Double.NEGATIVE_INFINITY);
          }
          if (state != null && !state.isAir()) {
            surfaces[index] = y + 1;
            water[index] = state.getFluidState().is(FluidTags.WATER);
            return;
          }
          y--;
        }
        surfaces[index] = floor;
        water[index] = floor > volume.minBlockY() && defaultBlockWater;
      }

      private int pressureCeilingAt(int y) {
        int gy = gridY(y);
        int index = gy - minGridY;
        int ceiling = pressureCeilings[index];
        if (ceiling == UNKNOWN) {
          ceiling = pressureCeiling(gy);
          pressureCeilings[index] = ceiling;
        }
        return ceiling;
      }

      long solidMask(int start, int end) {
        int y = Math.max(start, lavaCutoff);
        int limit = Math.min(end, firstAirY);
        long mask = 0;
        while (y < limit) {
          int next = Math.min(limit, (gridY(y) + 1) * HEIGHT - 1);
          int ceiling = access == null ? next : Math.min(next, pressureCeilingAt(y));
          if (ceiling > y) {
            mask |= ((1L << (ceiling - y)) - 1) << (y - start);
          }
          y = next;
        }
        return mask;
      }

      private int pressureCeiling(int gridY) {
        var first = status(access, gx, gridY - 1, gz);
        int highest = first.fluidLevel();
        boolean uniform = true;
        for (int gy = gridY - 1; gy <= gridY + 1; gy++) {
          for (int z = gz; z <= gz + 1; z++) {
            for (int x = gx; x <= gx + 1; x++) {
              var fluid = status(access, x, gy, z);
              uniform &= first.equals(fluid);
              highest = Math.max(highest, fluid.fluidLevel());
            }
          }
        }
        int layer = gridY - minGridY;
        fluidCeilings[layer] = highest;
        if (uniform) {
          uniformFluids[layer] = first;
        }
        return uniform ? UNKNOWN + 1 : (int) Math.min(Integer.MAX_VALUE,
            (long) highest + PRESSURE_PADDING);
      }
    }
  }

  private static final class SurfaceLevels implements DensitySampler {
    private final DensitySampler.Bound source;
    private final DensityVolume window;
    private final Long2FloatOpenHashMap outside = new Long2FloatOpenHashMap();
    private final SeedGridGpu gpu;
    private float[] levels;

    SurfaceLevels(DensitySampler.Bound source, DensityVolume window, SeedGridGpu gpu) {
      this.source = source;
      this.window = window;
      this.gpu = gpu;
    }

    @Override
    public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
      if (volume.minBlockY() != 0 || volume.sizeY() != 1
          || volume.stepBlockX() != 4 || volume.stepBlockZ() != 4
          || !covers(volume.minBlockX(), volume.minBlockZ())
          || !covers(volume.blockX(volume.sizeX() - 1), volume.blockZ(volume.sizeZ() - 1))) {
        source.sampleVolume(output, volume);
        return;
      }
      float[] values = levels();
      int x0 = QuartPos.fromBlock(volume.minBlockX() - window.minBlockX());
      int z0 = QuartPos.fromBlock(volume.minBlockZ() - window.minBlockZ());
      for (int z = 0; z < volume.sizeZ(); z++) {
        int offset = (z0 + z) * window.sizeX() + x0;
        for (int x = 0; x < volume.sizeX(); x++) {
          output.set(volume.indexUnchecked(x, 0, z), values[offset + x]);
        }
      }
    }

    @Override
    public float sampleValue(SamplerContext context, int x, int y, int z) {
      if (y != 0 || ((x | z) & 3) != 0) {
        return source.sampleValue(x, y, z);
      }
      if (covers(x, z)) {
        return levels()[window.indexUnchecked(QuartPos.fromBlock(x - window.minBlockX()), 0,
            QuartPos.fromBlock(z - window.minBlockZ()))];
      }
      return outside.computeIfAbsent(ChunkPos.pack(x, z),
          key -> source.sampleValue(ChunkPos.getX(key), 0, ChunkPos.getZ(key)));
    }

    private boolean covers(int x, int z) {
      return ((x | z) & 3) == 0
          && x >= window.minBlockX() && x <= window.maxBlockX()
          && z >= window.minBlockZ() && z <= window.maxBlockZ();
    }

    private float[] levels() {
      if (levels == null && gpu != null) {
        levels = gpu.sample(window);
      }
      if (levels == null) {
        try (var values = source.sampleVolume(window)) {
          var grid = new float[window.size()];
          for (int i = 0; i < grid.length; i++) {
            grid[i] = values.get(i);
          }
          levels = grid;
        }
      }
      return levels;
    }
  }
}

