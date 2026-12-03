package net.shiroha233.roadweaver.terrain.prediction;

import java.util.Arrays;
import net.minecraft.util.Interval;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

/** 用原版混合噪声的高权重八度和剩余振幅界限排除空层。 */
record SeedPartialBlend(Stack lower, Stack upper) {
  private static final int LAYERS = 16;
  private static final int SAMPLED_LAYERS = 5;
  private static final double FIRST_FREQUENCY = Math.scalb(1.0, SAMPLED_LAYERS - LAYERS);
  private static final float FIRST_WEIGHT = Math.scalb(1.0F, -SAMPLED_LAYERS);

  static SeedPartialBlend create(DensitySampler sampler) {
    if (!(sampler instanceof LerpFunction.Sampler blend)
        || !(blend.first() instanceof NoiseFunction.Sampler first)
        || !(blend.second() instanceof NoiseFunction.Sampler second)) {
      return null;
    }
    var lower = Stack.create(first);
    var upper = Stack.create(second);
    return lower == null || upper == null ? null : new SeedPartialBlend(lower, upper);
  }

  Tile bind(DensityVolume grid) {
    return new Tile(grid);
  }

  record Stack(double xzScale, double yScale, SmearedPerlinNoise[] layers, float error) {
    static Stack create(NoiseFunction.Sampler sampler) {
      if (!(sampler.noise() instanceof NoiseStack noise)) {
        return null;
      }
      var sampled = new SmearedPerlinNoise[SAMPLED_LAYERS];
      double omitted = 0;
      double range = 0;
      try {
        for (int i = 0; i < LAYERS; i++) {
          if (!(noise.getLayer(i) instanceof SmearedPerlinNoise layer)) {
            return null;
          }
          var amplitude = layer.range().max() * (double) weight(i);
          range += amplitude;
          if (i < LAYERS - SAMPLED_LAYERS) {
            omitted += amplitude;
          } else {
            sampled[i - LAYERS + SAMPLED_LAYERS] = layer;
          }
        }
      } catch (IndexOutOfBoundsException unsupported) {
        return null;
      }
      float error = Math.nextUp((float) omitted) + 64 * Math.ulp((float) range);
      return new Stack(sampler.xzScale(), sampler.yScale(), sampled, error);
    }

    float sample(int x, int y, int z) {
      double sx = x * xzScale * FIRST_FREQUENCY;
      double sy = y * yScale * FIRST_FREQUENCY;
      double sz = z * xzScale * FIRST_FREQUENCY;
      float value = 0;
      float weight = FIRST_WEIGHT;
      for (var noise : layers) {
        value += noise.get(sx, sy, sz) * weight;
        sx *= 0.5;
        sy *= 0.5;
        sz *= 0.5;
        weight *= 2;
      }
      return value;
    }

    private static float weight(int octave) {
      return Math.scalb(1.0F, octave - LAYERS);
    }
  }

  final class Tile {
    private final DensityVolume grid;
    private final float[][] minima;
    private final float[][] maxima;

    Tile(DensityVolume grid) {
      this.grid = grid;
      minima = new float[grid.sizeY()][];
      maxima = new float[grid.sizeY()][];
    }

    Interval interval(int fromX, int toX, int fromZ, int toZ, int row) {
      float min = Float.POSITIVE_INFINITY;
      float max = Float.NEGATIVE_INFINITY;
      for (int y = row; y <= row + 1; y++) {
        var low = minima[y];
        var high = maxima[y];
        if (low == null) {
          low = new float[grid.sizeX() * grid.sizeZ()];
          Arrays.fill(low, Float.NaN);
          minima[y] = low;
          high = new float[low.length];
          maxima[y] = high;
        }
        for (int z = fromZ; z <= toZ; z++) {
          for (int x = fromX; x <= toX; x++) {
            int i = z * grid.sizeX() + x;
            if (Float.isNaN(low[i])) {
              int bx = grid.blockX(x);
              int by = grid.blockY(y);
              int bz = grid.blockZ(z);
              float a = lower.sample(bx, by, bz);
              float b = upper.sample(bx, by, bz);
              low[i] = Math.nextDown(Math.min(a - lower.error(), b - upper.error()));
              high[i] = Math.nextUp(Math.max(a + lower.error(), b + upper.error()));
            }
            min = Math.min(min, low[i]);
            max = Math.max(max, high[i]);
          }
        }
      }
      return Float.isFinite(min) && Float.isFinite(max) ? Interval.of(min, max) : Interval.NaI;
    }
  }
}

