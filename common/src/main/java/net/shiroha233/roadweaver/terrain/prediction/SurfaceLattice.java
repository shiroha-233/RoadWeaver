package net.shiroha233.roadweaver.terrain.prediction;

import java.util.Arrays;
import java.util.function.IntConsumer;
import net.minecraft.util.Mth;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/** 按世界格点估算地表，再在相邻地表跨越的格层之间还原每根方块柱。 */
final class SurfaceLattice {
  private final int originX;
  private final int originZ;
  private final int cellWidth;
  private final int cellHeight;
  private final float inverseWidth;
  private final float inverseHeight;
  private final float solidAbove;
  private final int firstX;
  private final int firstZ;
  private final int width;
  private final int depth;
  private final int minY;
  private final int maxY;
  private final int sea;
  private final int lowestLevel;
  private final int highestLevel;
  private final DensitySampler.Bound envelope;
  private final DensitySampler.Bound detailed;
  private final int[] estimates;
  private final float[][] levels;

  SurfaceLattice(SurfaceDensity density, SamplerContext context, DensityBufferPool pool,
      int minY, int maxY, int sea, int originX, int originZ, SurfaceDensity.Gpu gpu,
      SeedGpuWait wait) {
    this.originX = originX;
    this.originZ = originZ;
    this.minY = minY;
    this.maxY = maxY;
    this.sea = sea;
    cellWidth = density.width();
    cellHeight = density.height();
    inverseWidth = 1f / cellWidth;
    inverseHeight = 1f / cellHeight;
    solidAbove = density.solidAbove();
    lowestLevel = Math.floorDiv(minY, cellHeight);
    highestLevel = Math.ceilDiv(maxY, cellHeight);
    firstX = Math.floorDiv(originX, cellWidth);
    firstZ = Math.floorDiv(originZ, cellWidth);
    width = Math.floorDiv(originX + PredictedTile.SIZE - 1, cellWidth) - firstX + 2;
    depth = Math.floorDiv(originZ + PredictedTile.SIZE - 1, cellWidth) - firstZ + 2;
    var gpuContext = gpu == null ? null : gpuContext(gpu, pool, wait);
    envelope = gpuContext == null ? density.envelope().bind(context)
        : gpu.envelope().bind(gpuContext);
    detailed = gpuContext == null ? density.detailed().bind(context)
        : gpu.detailed().bind(gpuContext);
    estimates = new int[width * depth];
    levels = new float[highestLevel - lowestLevel + 1][];
  }

  void fill(int[] heights, IntConsumer completedRows) {
    estimateCorners();
    Arrays.fill(heights, Integer.MIN_VALUE);
    for (int cz = 0; cz < depth - 1; cz++) {
      SeedTerrainPredictor.checkInterrupted();
      for (int cx = 0; cx < width - 1; cx++) {
        fillCell(cx, cz, heights);
      }
      completedRows.accept(Math.clamp(
          (firstZ + cz + 1) * cellWidth - originZ, 0, PredictedTile.SIZE));
    }
  }

  private SamplerContext gpuContext(SurfaceDensity.Gpu gpu, DensityBufferPool pool,
      SeedGpuWait wait) {
    int seaLevel = Math.clamp(Math.floorDiv(sea, cellHeight), lowestLevel, highestLevel);
    int bottom = Math.max(lowestLevel, seaLevel - 2);
    int top = Math.min(highestLevel, seaLevel + 3);
    int anchor = Math.floorDiv(firstX, searchSpan()) * searchSpan();
    var grid = new DensityVolume(firstX + width - anchor, top - bottom + 1, depth,
        anchor * cellWidth, bottom * cellHeight, firstZ * cellWidth,
        cellWidth, cellHeight, cellWidth);
    var samples = SeedGpuWait.sample(wait, gpu.noise(), grid, null);
    if (samples == null) {
      return null;
    }
    var lookup = new GpuBlendedNoise.Lookup(grid, samples, gpu.noise().cpu());
    return SamplerContext.builder().enableCaches().useBufferArena(pool)
        .setUserFields(ContextMap.builder().set(GpuBlendedNoise.SAMPLES, lookup).build()).build();
  }

  private int searchSpan() {
    return Integer.highestOneBit(Math.max(1, PredictedTile.SIZE / cellWidth));
  }

  private void estimateCorners() {
    int span = searchSpan();
    int anchor = Math.floorDiv(firstX, span) * span;
    for (int row = 0; row < depth; row++) {
      SeedTerrainPredictor.checkInterrupted();
      int z = (firstZ + row) * cellWidth;
      int hint = sea;
      for (int gx = anchor; gx < firstX + width; gx++) {
        if ((gx & (span - 1)) == 0) {
          hint = sea;
        }
        hint = estimate(gx * cellWidth, z, hint);
        if (gx >= firstX) {
          int index = row * width + gx - firstX;
          int base = baseLevel(hint);
          estimates[index] = hint;
          densityAt(index, base);
          densityAt(index, base + 1);
        }
      }
    }
  }

  private int estimate(int x, int z, int hint) {
    int level = Math.clamp(Math.floorDiv(hint, cellHeight), lowestLevel, highestLevel);
    float value = envelope.sampleValue(x, level * cellHeight, z);
    int direction = value > solidAbove ? 1 : -1;
    for (int next = level + direction; next >= lowestLevel && next <= highestLevel;
        next += direction) {
      float other = envelope.sampleValue(x, next * cellHeight, z);
      if ((other > solidAbove) != (value > solidAbove)) {
        float low = direction > 0 ? value : other;
        float high = direction > 0 ? other : value;
        double fraction = ((double) low - solidAbove) / ((double) low - high);
        int y = Math.min(level, next) * cellHeight + (int) Math.ceil(fraction * cellHeight);
        return Math.clamp(y, minY, maxY);
      }
      level = next;
      value = other;
    }
    return direction > 0 ? maxY : minY;
  }

  private int baseLevel(int height) {
    return Math.clamp(Math.floorDiv(height - 1, cellHeight), lowestLevel, highestLevel - 1);
  }

  private void fillCell(int cx, int cz, int[] heights) {
    int origin = cz * width + cx;
    int nw = estimates[origin];
    int ne = estimates[origin + 1];
    int sw = estimates[origin + width];
    int se = estimates[origin + width + 1];
    int top = baseLevel(Math.max(Math.max(nw, ne), Math.max(sw, se))) + 1;
    int x0 = (firstX + cx) * cellWidth - originX;
    int z0 = (firstZ + cz) * cellWidth - originZ;
    int endX = Math.min(PredictedTile.SIZE, x0 + cellWidth);
    int endZ = Math.min(PredictedTile.SIZE, z0 + cellWidth);
    int startX = Math.max(0, x0);
    int startZ = Math.max(0, z0);
    int remaining = (endX - startX) * (endZ - startZ);
    Plane upper = plane(origin, top);
    while (top < highestLevel && upper.hasSolidCorner(solidAbove)) {
      upper = plane(origin, ++top);
    }
    for (int level = top - 1; level >= lowestLevel && remaining > 0; level--) {
      Plane lower = plane(origin, level);
      if (lower.hasSolidCorner(solidAbove) || level == highestLevel - 1 || level == lowestLevel) {
        for (int row = startZ; row < endZ; row++) {
          float fz = (row - z0) * inverseWidth;
          for (int col = startX; col < endX; col++) {
            int index = row * PredictedTile.SIZE + col;
            if (heights[index] == Integer.MIN_VALUE) {
              float fx = (col - x0) * inverseWidth;
              int height = columnHeight(level, lower, upper, fx, fz);
              if (height != Integer.MIN_VALUE) {
                heights[index] = height;
                remaining--;
              }
            }
          }
        }
      }
      upper = lower;
    }
  }

  private int columnHeight(int level, Plane lower, Plane upper, float fx, float fz) {
    int height = level == lowestLevel ? minY : Integer.MIN_VALUE;
    float low = lower.sample(fx, fz);
    if (low <= solidAbove && level != highestLevel - 1) {
      return height;
    }
    // Minecraft fills a vertical cell by adding the rounded float increment at each block.
    int cellY = level * cellHeight;
    int start = Math.max(0, minY - cellY);
    int end = Math.min(cellHeight, maxY - cellY);
    float increment = (upper.sample(fx, fz) - low) * inverseHeight;
    float value = low + increment * start;
    for (int dy = start; dy < end; dy++, value += increment) {
      if (value > solidAbove) {
        if (increment >= 0) {
          return cellY + end;
        }
        height = cellY + dy + 1;
      } else if (increment <= 0) {
        break;
      }
    }
    return height;
  }

  private Plane plane(int origin, int level) {
    return new Plane(densityAt(origin, level), densityAt(origin + 1, level),
        densityAt(origin + width, level), densityAt(origin + width + 1, level));
  }

  private record Plane(float northwest, float northeast, float southwest, float southeast) {
    boolean hasSolidCorner(float threshold) {
      return northwest > threshold || northeast > threshold
          || southwest > threshold || southeast > threshold;
    }

    float sample(float fx, float fz) {
      return Mth.lerp(fx, Mth.lerp(fz, northwest, southwest), Mth.lerp(fz, northeast, southeast));
    }
  }

  private float densityAt(int index, int level) {
    int slot = level - lowestLevel;
    float[] samples = levels[slot];
    if (samples == null) {
      samples = new float[estimates.length];
      Arrays.fill(samples, Float.NaN);
      levels[slot] = samples;
    }
    float value = samples[index];
    if (Float.isNaN(value)) {
      int x = (firstX + index % width) * cellWidth;
      int z = (firstZ + index / width) * cellWidth;
      value = detailed.sampleValue(x, level * cellHeight, z);
      samples[index] = value;
    }
    return value;
  }

}

