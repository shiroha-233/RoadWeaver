package net.shiroha233.roadweaver.terrain.prediction;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/** 按世界插值格对齐的共享角点，逐层读取瓦片内各区块共用的格点。 */
final class SurfaceCornerGrid implements DensitySampler {
  private final DensitySampler.Bound input;
  private final DensityCeiling.Window ceiling;
  private final int cellWidth;
  private final int cellHeight;
  private final int firstX;
  private final int firstY;
  private final int firstZ;
  private final int width;
  private final int depth;
  private final float[][] levels;
  private final float[] upper;
  private final int firstUpper;
  private final float negativeTolerance;
  private final int[] ceilings;
  private final int floorsOffset;
  private final float maximum;
  private long skippedLayers;
  private List<SurfaceCornerGrid> companions;

  SurfaceCornerGrid(RandomState random, DensitySampler.Bound input, DensityCeiling envelope,
      DensityVolume grid, SeedPartialBlend.Tile partial, int firstUpper, float[] upper,
      float negativeTolerance, float maximum) {
    this.input = input;
    cellWidth = grid.stepBlockX();
    cellHeight = grid.stepBlockY();
    firstX = Math.floorDiv(grid.minBlockX(), cellWidth);
    firstY = Math.floorDiv(grid.minBlockY(), cellHeight);
    firstZ = Math.floorDiv(grid.minBlockZ(), cellWidth);
    width = grid.sizeX();
    depth = grid.sizeZ();
    levels = new float[grid.sizeY()][];
    this.upper = upper;
    this.firstUpper = firstUpper;
    this.negativeTolerance = negativeTolerance;
    this.maximum = maximum;
    int corners = (levels.length - firstUpper) * width * depth;
    floorsOffset = upper != null && upper.length > corners ? corners : -1;
    if (upper != null && Float.isFinite(negativeTolerance)) {
      ceiling = null;
      ceilings = prefill();
      return;
    }
    ceilings = null;
    var xz = new DensityVolume(width, 1, depth, grid.minBlockX(), 0, grid.minBlockZ(),
        cellWidth, 1, cellWidth);
    var yRange = new DensityVolume(1, grid.sizeY(), 1, 0, grid.minBlockY(), 0,
        1, cellHeight, 1);
    ceiling = envelope.bind(random, input.context(), xz, yRange, partial);
  }

  boolean hasFloors() {
    return floorsOffset >= 0;
  }

  void addCompanion(SurfaceCornerGrid companion) {
    if (companions == null) {
      companions = new ArrayList<>();
    }
    companions.add(companion);
  }

  void recordSkippedLayers(int count) {
    skippedLayers += count;
  }

  long skippedLayers() {
    return skippedLayers;
  }

  int floor(int column) {
    float value = upper[floorsOffset + column];
    int floor = (int) value;
    return value == floor && floor < Integer.MAX_VALUE ? floor : Integer.MIN_VALUE;
  }

  private int[] prefill() {
    int stride = width * depth;
    int min = (firstY + firstUpper) * cellHeight;
    int[] ends = new int[stride];
    Arrays.fill(ends, min);
    for (int y = firstUpper; y < levels.length; y++) {
      int end = (firstY + y + 1) * cellHeight;
      int offset = (y - firstUpper) * stride;
      for (int i = 0; i < stride; i++) {
        float value = upper[offset + i];
        if (!(value < negativeTolerance)) {
          ends[i] = end;
          if (value <= maximum + (maximum - negativeTolerance)) {
            upper[offset + i] = Float.NaN;
          }
        }
      }
    }
    return ends;
  }

  int firstEmpty(DensityVolume chunk, int firstAir, int endY) {
    int end = firstEmptyGrid(chunk, firstAir, endY);
    if (companions != null) {
      for (var companion : companions) {
        end = Math.max(end, companion.firstEmptyGrid(chunk, firstAir, endY));
      }
    }
    return end;
  }

  private int firstEmptyGrid(DensityVolume chunk, int firstAir, int endY) {
    if (ceilings == null) {
      return ceiling.firstEmpty(chunk, firstAir, endY);
    }
    int fromX = Math.floorDiv(chunk.minBlockX(), cellWidth) - firstX;
    int fromZ = Math.floorDiv(chunk.minBlockZ(), cellWidth) - firstZ;
    int toX = Math.floorDiv(chunk.maxBlockX(), cellWidth) - firstX + 1;
    int toZ = Math.floorDiv(chunk.maxBlockZ(), cellWidth) - firstZ + 1;
    int end = firstAir;
    for (int z = fromZ; z <= toZ; z++) {
      for (int x = fromX; x <= toX; x++) {
        end = Math.max(end, ceilings[z * width + x]);
      }
    }
    return Math.min(end, endY);
  }

  int bandStart(int endY) {
    return Math.floorDiv(endY - 1, cellHeight) * cellHeight;
  }

  boolean isNonPositive(DensityVolume chunk, int bandStart) {
    if (!isGridNonPositive(chunk, bandStart)) {
      return false;
    }
    if (companions != null) {
      int min = Math.max(chunk.minBlockY(), bandStart);
      int end = Math.min(chunk.maxBlockY() + 1, bandStart + cellHeight);
      for (var companion : companions) {
        int start = Math.floorDiv(min, companion.cellHeight) * companion.cellHeight;
        for (int y = start; y < end; y += companion.cellHeight) {
          if (!companion.isGridNonPositive(chunk, y)) {
            return false;
          }
        }
      }
    }
    return true;
  }

  private boolean isGridNonPositive(DensityVolume chunk, int bandStart) {
    int fromX = Math.floorDiv(chunk.minBlockX(), cellWidth) - firstX;
    int fromZ = Math.floorDiv(chunk.minBlockZ(), cellWidth) - firstZ;
    int toX = Math.floorDiv(chunk.maxBlockX(), cellWidth) - firstX + 1;
    int toZ = Math.floorDiv(chunk.maxBlockZ(), cellWidth) - firstZ + 1;
    int fromY = Math.floorDiv(bandStart, cellHeight) - firstY;
    if (ceilings != null && fromY >= firstUpper) {
      return gpuBandIsNegative(fromX, toX, fromZ, toZ, fromY);
    }
    if (ceiling != null && ceiling.nonPositiveBand(fromY)) {
      return true;
    }
    float lowest = 0;
    float highest = Float.NEGATIVE_INFINITY;
    for (int y = fromY; y <= fromY + 1; y++) {
      int base = levelOffset(y);
      float[] plane = level(y, fromX, toX, fromZ, toZ);
      for (int z = fromZ; z <= toZ; z++) {
        for (int x = fromX; x <= toX; x++) {
          float value = plane[base + z * width + x];
          if (!Float.isFinite(value) || value >= maximum) {
            return false;
          }
          lowest = Math.min(lowest, value);
          highest = Math.max(highest, value);
        }
      }
    }
    return DensityCeiling.below(lowest, highest, maximum);
  }

  private boolean gpuBandIsNegative(int fromX, int toX, int fromZ, int toZ, int y) {
    for (int layer = y; layer <= y + 1; layer++) {
      int base = levelOffset(layer);
      for (int z = fromZ; z <= toZ; z++) {
        for (int x = fromX; x <= toX; x++) {
          if (!(upper[base + z * width + x] < negativeTolerance)) {
            return false;
          }
        }
      }
    }
    return true;
  }

  @Override
  public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
    int x = volume.minBlockX() / cellWidth - firstX;
    int y = volume.minBlockY() / cellHeight - firstY;
    int z = volume.minBlockZ() / cellWidth - firstZ;
    if (!covers(volume.minBlockX(), volume.stepBlockX(), volume.sizeX(), cellWidth, x, width)
        || !covers(volume.minBlockY(), volume.stepBlockY(), volume.sizeY(), cellHeight,
            y, levels.length)
        || !covers(volume.minBlockZ(), volume.stepBlockZ(), volume.sizeZ(), cellWidth,
            z, depth)) {
      input.sampleVolume(output, volume);
      return;
    }
    for (int dy = 0; dy < volume.sizeY(); dy++) {
      int base = levelOffset(y + dy);
      float[] plane = level(y + dy, x, x + volume.sizeX() - 1, z, z + volume.sizeZ() - 1);
      for (int dz = 0; dz < volume.sizeZ(); dz++) {
        int offset = base + (z + dz) * width + x;
        for (int dx = 0; dx < volume.sizeX(); dx++) {
          output.set(volume.indexUnchecked(dx, dy, dz), plane[offset + dx]);
        }
      }
    }
  }

  @Override
  public float sampleValue(SamplerContext context, int blockX, int blockY, int blockZ) {
    int x = blockX / cellWidth - firstX;
    int y = blockY / cellHeight - firstY;
    int z = blockZ / cellWidth - firstZ;
    if (covers(blockX, 1, 1, cellWidth, x, width)
        && covers(blockY, 1, 1, cellHeight, y, levels.length)
        && covers(blockZ, 1, 1, cellWidth, z, depth)) {
      return level(y, x, x, z, z)[levelOffset(y) + z * width + x];
    }
    return input.sampleValue(blockX, blockY, blockZ);
  }

  private static boolean covers(
      int block, int step, int size, int cell, int start, int limit) {
    return (step == cell || size == 1) && block % cell == 0
        && start >= 0 && start + size <= limit;
  }

  private int levelOffset(int y) {
    return upper != null && y >= firstUpper ? (y - firstUpper) * width * depth : 0;
  }

  private float[] level(int y, int fromX, int toX, int fromZ, int toZ) {
    boolean prefetched = upper != null && y >= firstUpper;
    float[] plane = prefetched ? upper : levels[y];
    if (plane == null) {
      plane = new float[width * depth];
      Arrays.fill(plane, Float.NaN);
      levels[y] = plane;
    }
    int py = (firstY + y) * cellHeight;
    int base = levelOffset(y);
    for (int z = fromZ; z <= toZ; z++) {
      for (int x = fromX; x <= toX; x++) {
        int index = base + z * width + x;
        if (Float.isNaN(plane[index]) || prefetched && plane[index] == Float.NEGATIVE_INFINITY) {
          plane[index] = input.sampleValue((firstX + x) * cellWidth, py, (firstZ + z) * cellWidth);
        }
      }
    }
    return plane;
  }
}

