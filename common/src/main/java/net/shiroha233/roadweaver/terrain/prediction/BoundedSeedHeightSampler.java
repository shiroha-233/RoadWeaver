package net.shiroha233.roadweaver.terrain.prediction;

import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntConsumer;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

/** 从密度上界向下采样，保留所有可能影响原版地面高度的插值和含水层。 */
final class BoundedSeedHeightSampler implements AutoCloseable {
  private static final int MISSING = Integer.MIN_VALUE;
  private static final int SIZE = PredictedTile.SIZE;
  private static final int SEARCH_WIDTH = 8;

  private final RandomState random;
  private final NoiseSettings bounds;
  private final int bottom;
  private final BaseColumnAquifers aquifers;
  private final SeedSurfaceSampler sampler;
  private final int gridOffset;
  private final LongAdder skippedLayers = new LongAdder();

  private BoundedSeedHeightSampler(RandomState random, NoiseGeneratorSettings settings,
      NoiseSettings bounds, int bottom, SeedSurfaceSampler sampler, Aquifer.FluidPicker picker,
      int lavaLevel) {
    this.random = random;
    this.bounds = bounds;
    this.bottom = bottom;
    this.sampler = sampler;
    aquifers = new BaseColumnAquifers(settings, random, sampler.isAccelerated(), picker, lavaLevel);
    gridOffset = settings.aquifers().isPresent() ? BatchedSeedHeightSampler.AQUIFER_GRID_OFFSET : 0;
  }

  static BoundedSeedHeightSampler create(RandomState random, NoiseGeneratorSettings settings,
      NoiseSettings bounds, int bottom, boolean useGpu, DensityFunction density,
      Aquifer.FluidPicker picker, int lavaLevel) {
    var opaque = BatchedSeedHeightSampler.OCEAN_FLOOR;
    if (bounds.height() <= 0 || !opaque.test(settings.defaultBlock())
        || opaque.test(settings.defaultFluid()) || SharedConstants.DEBUG_DISABLE_AQUIFERS
        || SharedConstants.DEBUG_DISABLE_FLUID_GENERATION) {
      return null;
    }
    var sampler = SeedSurfaceSampler.create(random, density,
        settings.aquifers().orElse(null), useGpu, settings.seaLevel());
    return sampler == null ? null : new BoundedSeedHeightSampler(
        random, settings, bounds, bottom, sampler, picker, lavaLevel);
  }

  void fill(int originX, int originZ, int[] heights, int[] surfaces, boolean[] water,
      IntConsumer completedRows, SeedGpuWait wait) {
    if (sampleTile(originX, originZ, heights, surfaces, water, completedRows, wait)
        && !sampler.gpuFloorsEnabled()) {
      sampleTile(originX, originZ, heights, surfaces, water, rows -> {}, wait);
    }
  }

  private boolean sampleTile(int originX, int originZ, int[] heights, int[] surfaces,
      boolean[] water, IntConsumer completedRows, SeedGpuWait wait) {
    SeedTerrainPredictor.checkInterrupted();
    Arrays.fill(heights, MISSING);
    int minY = bounds.minY();
    var tile = new DensityVolume(SIZE, bounds.height(), SIZE, originX, minY, originZ);
    var pool = random.acquireDensityBufferPool();
    try {
      var corners = sampler.corners(pool, tile, wait);
      var context = sampler.context(pool, corners);
      var density = sampler.bind(context);
      var fluids = aquifers.bind(context, random.samplersWithContext(context), tile);
      boolean checkFloors = corners.hasFloors();
      boolean acceptedFloors = false;
      for (int row = 0; row < SIZE;) {
        int z = originZ + row;
        int depth = Math.min(SIZE - row, BatchedSeedHeightSampler.remainingInCell(z, gridOffset));
        for (int col = 0; col < SIZE;) {
          SeedTerrainPredictor.checkInterrupted();
          int x = originX + col;
          int width = Math.min(SIZE - col, BatchedSeedHeightSampler.remainingInCell(x, gridOffset));
          var volume = new DensityVolume(width, bounds.height(), depth, x, minY, z);
          var aquifer = fluids.group(volume);
          int groupOffset = row * SIZE + col;
          int accepted = 0;
          if (corners.hasFloors() && sampler.gpuFloorsEnabled()) {
            int minFloor = minFloor(corners, groupOffset, width, depth);
            if (minFloor != MISSING) {
              int pressure = aquifer.endOfSearch(minFloor);
              if (checkFloors && verifyFloor(volume, density, corners, aquifer, pressure,
                  heights, groupOffset)) {
                checkFloors = false;
              }
              if (!checkFloors && sampler.gpuFloorsEnabled()) {
                accepted = acceptFloors(corners, pressure, heights, groupOffset, width, depth);
                acceptedFloors |= accepted > 0;
              }
            }
          }
          if (accepted == width * depth) {
            fillSurface(volume, aquifer, heights, surfaces, water, groupOffset);
            col += width;
            continue;
          }
          for (int dz = 0; dz < depth; dz += SEARCH_WIDTH) {
            int bandZ = z + dz;
            int bandDepth = Math.min(depth - dz, SEARCH_WIDTH);
            for (int dx = 0; dx < width; dx += SEARCH_WIDTH) {
              int bandX = x + dx;
              int bandWidth = Math.min(width - dx, SEARCH_WIDTH);
              var region = new DensityVolume(bandWidth, bounds.height(), bandDepth,
                  bandX, minY, bandZ);
              sampleGroup(region, density, corners, aquifer, heights,
                  groupOffset + dz * SIZE + dx, accepted > 0);
            }
          }
          fillSurface(volume, aquifer, heights, surfaces, water, groupOffset);
          col += width;
        }
        row += depth;
        completedRows.accept(row);
      }
      skippedLayers.add(corners.skippedLayers());
      return acceptedFloors;
    } finally {
      random.releaseDensityBufferPool(pool);
    }
  }

  private static void fillSurface(DensityVolume volume, BaseColumnAquifers.Tile.Group aquifer,
      int[] floors, int[] surfaces, boolean[] water, int offset) {
    for (int z = 0; z < volume.sizeZ(); z++) {
      int row = offset + z * SIZE;
      for (int x = 0; x < volume.sizeX(); x++) {
        int column = row + x;
        aquifer.surface(volume, floors[column], volume.blockX(x), volume.blockZ(z), column,
            surfaces, water);
      }
    }
  }

  private static int minFloor(SurfaceCornerGrid corners, int offset, int width, int depth) {
    int min = Integer.MAX_VALUE;
    for (int z = 0; z < depth; z++) {
      int row = offset + z * SIZE;
      for (int x = 0; x < width; x++) {
        int floor = corners.floor(row + x);
        if (floor != MISSING) {
          min = Math.min(min, floor);
        }
      }
    }
    return min == Integer.MAX_VALUE ? MISSING : min;
  }

  private boolean verifyFloor(DensityVolume volume, DensitySampler.Bound density,
      SurfaceCornerGrid corners, BaseColumnAquifers.Tile.Group aquifer, int pressure,
      int[] heights, int offset) {
    int width = volume.sizeX();
    int depth = volume.sizeZ();
    for (int row = 0; row < depth; row++) {
      int z = (row + 1) % depth;
      for (int col = 0; col < width; col++) {
        int x = (col + 1) % width;
        int column = offset + z * SIZE + x;
        int floor = corners.floor(column);
        if (floor == MISSING || floor < pressure) {
          continue;
        }
        var slice = new DensityVolume(1, volume.sizeY(), 1,
            volume.blockX(x), volume.minBlockY(), volume.blockZ(z));
        sampleGroup(slice, density, corners, aquifer, heights, column, false);
        if (floor != heights[column]) {
          sampler.disableGpuFloors();
        }
        heights[column] = MISSING;
        return true;
      }
    }
    return false;
  }

  private static int acceptFloors(SurfaceCornerGrid corners, int pressure, int[] heights,
      int offset, int width, int depth) {
    int accepted = 0;
    for (int z = 0; z < depth; z++) {
      int row = offset + z * SIZE;
      for (int x = 0; x < width; x++) {
        int floor = corners.floor(row + x);
        if (floor >= pressure) {
          heights[row + x] = floor;
          accepted++;
        }
      }
    }
    return accepted;
  }

  private void sampleGroup(DensityVolume volume, DensitySampler.Bound density,
      SurfaceCornerGrid corners, BaseColumnAquifers.Tile.Group aquifer, int[] heights, int offset,
      boolean hasAcceptedFloors) {
    int width = volume.sizeX();
    int depth = volume.sizeZ();
    int minY = volume.minBlockY();
    int remaining = width * depth;
    if (hasAcceptedFloors) {
      for (int z = 0; z < depth; z++) {
        for (int x = 0; x < width; x++) {
          if (heights[offset + z * SIZE + x] != MISSING) {
            remaining--;
          }
        }
      }
      if (remaining == 0) {
        return;
      }
    }
    int terrainEnd = corners.firstEmpty(volume, minY, volume.maxBlockY() + 1);
    int first = aquifer.endOfSearch(terrainEnd);
    corners.recordSkippedLayers(volume.maxBlockY() + 1 - first);
    for (int end = first;
        end > minY && remaining > 0;) {
      int start = Math.max(minY, corners.bandStart(end));
      long pressure = aquifer.solidMask(start, end);
      if (pressure != 0 || !corners.isNonPositive(volume, start)) {
        int samplingStart = sampler.samplingStart(start, minY);
        var band = new DensityVolume(width, end - samplingStart, depth,
            volume.minBlockX(), samplingStart, volume.minBlockZ());
        remaining -= sampleBand(band, start, density, aquifer, pressure, heights, offset);
      } else {
        corners.recordSkippedLayers(end - start);
      }
      end = start;
    }
    if (remaining > 0) {
      for (int row = 0; row < depth; row++) {
        int start = offset + row * SIZE;
        for (int column = start; column < start + width; column++) {
          if (heights[column] == MISSING) {
            heights[column] = bottom;
          }
        }
      }
    }
  }

  long skippedLayers() {
    return skippedLayers.sum();
  }

  private static int sampleBand(DensityVolume band, int start, DensitySampler.Bound density,
      BaseColumnAquifers.Tile.Group aquifer, long pressure, int[] heights, int offset) {
    int found = 0;
    try (var values = density.sampleVolume(band)) {
      for (int z = 0; z < band.sizeZ(); z++) {
        for (int x = 0; x < band.sizeX(); x++) {
          int column = offset + z * SIZE + x;
          if (heights[column] != MISSING) {
            continue;
          }
          int index = band.indexUnchecked(x, band.sizeY() - 1, z);
          for (int y = band.maxBlockY(); y >= start; y--) {
            float value = values.get(index--);
            if (value > 0 || ((pressure >>> (y - start)) & 1L) != 0
                && aquifer.aquifer().computeSubstance(band.blockX(x), y, band.blockZ(z), value)
                    == null) {
              heights[column] = y + 1;
              found++;
              break;
            }
          }
        }
      }
    }
    return found;
  }

  String deviceName() {
    String device = sampler.deviceName();
    return device.isEmpty() ? aquifers.deviceName() : device;
  }

  @Override
  public void close() {
    sampler.close();
    aquifers.close();
  }
}

