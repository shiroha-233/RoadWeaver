package net.shiroha233.roadweaver.terrain.prediction;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.util.Interval;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;

/** 以密度区间证明插值格上方为空，无法证明时保留完整角点求值。 */
final class DensityCeiling {
  private static final int INTERPOLATION_ULPS = 32;

  private final List<Bounds> nodes = new ArrayList<>();
  private final int root;
  private final float maximum;

  DensityCeiling(DensityFunction density, float maximum) {
    this.maximum = maximum;
    root = compile(density, new IdentityHashMap<>());
  }

  Window bind(RandomState state, SamplerContext context, DensityVolume horizontal,
      DensityVolume vertical, SeedPartialBlend.Tile partial) {
    return new Window(state, context, horizontal, vertical, partial);
  }

  private int compile(DensityFunction density, IdentityHashMap<DensityFunction, Integer> seen) {
    Integer existing = seen.get(density);
    if (existing != null) {
      return existing;
    }
    DensityFunction input = switch (density) {
      case DensityFunctions.HolderHolder holder -> holder.function().value();
      case CacheFunction cache -> cache.input();
      case SeedDensityBranch branch -> branch.function();
      default -> null;
    };
    if (input != null) {
      int index = compile(input, seen);
      seen.put(density, index);
      return index;
    }
    Bounds fn = compileBounds(density, seen);
    int index = nodes.size();
    nodes.add(fn);
    seen.put(density, index);
    return index;
  }

  private Bounds compileBounds(DensityFunction density,
      IdentityHashMap<DensityFunction, Integer> seen) {
    Interval range = density.range();
    if (density instanceof GpuBlendedNoise) {
      return window -> window.blendedRange(range);
    }
    int axes = density.domainAxes();
    if ((axes & DensityFunction.AXIS_Y) == 0 && range.min() != range.max()) {
      return window -> window.horizontal(density);
    }
    if (axes == DensityFunction.AXIS_Y) {
      return window -> window.vertical(density);
    }
    if (density instanceof BinaryFunction binary) {
      int left = compile(binary.left(), seen);
      int right = compile(binary.right(), seen);
      return switch (binary.type()) {
        case ADD -> w -> Interval.add(w.get(left), w.get(right));
        case SUB -> w -> Interval.sub(w.get(left), w.get(right));
        case MUL -> w -> Interval.mul(w.get(left), w.get(right));
        case DIV -> w -> Interval.div(w.get(left), w.get(right));
        case MIN -> w -> Interval.min(w.get(left), w.get(right));
        case MAX -> w -> Interval.max(w.get(left), w.get(right));
      };
    }
    if (density instanceof RangeChoiceFunction choice) {
      int test = compile(choice.input(), seen);
      int in = compile(choice.whenInRange(), seen);
      int out = compile(choice.whenOutOfRange(), seen);
      return window -> {
        var bounds = window.get(test);
        if (bounds.isNaI()) {
          return bounds;
        }
        if (bounds.min() >= choice.minInclusive() && bounds.max() < choice.maxExclusive()) {
          return window.get(in);
        }
        if (bounds.max() < choice.minInclusive() || bounds.min() >= choice.maxExclusive()) {
          return window.get(out);
        }
        return merge(window.get(in), window.get(out));
      };
    }
    if (density instanceof LerpFunction lerp) {
      int alpha = compile(lerp.alpha(), seen);
      int first = compile(lerp.first(), seen);
      int second = compile(lerp.second(), seen);
      return window -> {
        var bounds = window.get(alpha);
        if (bounds.min() == 0 && bounds.max() == 0) {
          return window.get(first);
        }
        if (bounds.min() == 1 && bounds.max() == 1) {
          return window.get(second);
        }
        return Interval.lerp(bounds, window.get(first), window.get(second));
      };
    }
    if (density instanceof ClampFunction clamp) {
      int input = compile(clamp.input(), seen);
      return window -> Interval.clamp(window.get(input), clamp.min(), clamp.max());
    }
    if (density instanceof UnaryFunction unary) {
      int input = compile(unary.input(), seen);
      return switch (unary.type()) {
        case ABS -> window -> Interval.abs(window.get(input));
        case SQUARE -> window -> Interval.square(window.get(input));
        case QUARTER_NEGATIVE -> window -> Interval.mapMonotonic(window.get(input),
            v -> v < 0 ? v * 0.25F : v);
        case HALF_NEGATIVE -> window -> Interval.mapMonotonic(window.get(input),
            v -> v < 0 ? v * 0.5F : v);
        case NEGATE -> window -> Interval.sub(Interval.ofExact(0), window.get(input));
        default -> window -> range;
      };
    }
    return window -> range;
  }

  static boolean strictlyNegative(float min, float max) {
    return below(min, max, 0);
  }

  static boolean below(float min, float max, float maximum) {
    return Float.isFinite(min) && max < maximum - INTERPOLATION_ULPS * Math.ulp(min);
  }

  private static Interval merge(Interval a, Interval b) {
    return a.isNaI() || b.isNaI() ? Interval.NaI
        : Interval.of(Math.min(a.min(), b.min()), Math.max(a.max(), b.max()));
  }

  private static Interval exactSample(float value) {
    return Float.isFinite(value) ? Interval.ofExact(value) : Interval.NaI;
  }

  private interface Bounds {
    Interval evaluate(Window window);
  }

  final class Window {
    private final RandomState state;
    private final SamplerContext context;
    private final DensityVolume horizontal;
    private final DensityVolume vertical;
    private final SeedPartialBlend.Tile partial;
    private final Interval[] memo = new Interval[nodes.size()];
    private final IdentityHashMap<DensityFunction, float[]> horizontalSamples =
        new IdentityHashMap<>();
    private final IdentityHashMap<DensityFunction, VerticalBounds> verticalBounds =
        new IdentityHashMap<>();
    private final IdentityHashMap<DensityFunction, Interval> columnBounds = new IdentityHashMap<>();
    private int fromX;
    private int toX;
    private int fromZ;
    private int toZ;
    private int start;
    private int previousLimit = -1;
    private boolean band;
    private final GpuBlendedNoise.Lookup blend;
    private final float[] blendMin;
    private final float[] blendMax;

    Window(RandomState state, SamplerContext context, DensityVolume horizontal,
        DensityVolume vertical, SeedPartialBlend.Tile partial) {
      this.state = state;
      this.context = context;
      this.horizontal = horizontal;
      this.vertical = vertical;
      this.partial = partial;
      blend = context.getField(GpuBlendedNoise.SAMPLES) instanceof GpuBlendedNoise.Lookup table
          ? table : null;
      blendMin = blend == null ? null : blend.values().clone();
      blendMax = blend == null ? null : blend.values().clone();
      if (blend != null) {
        int height = vertical.sizeY();
        for (int column = 0; column < blendMin.length; column += height) {
          for (int y = height - 2; y >= 0; y--) {
            int offset = column + y;
            blendMin[offset] = Math.min(blendMin[offset], blendMin[offset + 1]);
            blendMax[offset] = Math.max(blendMax[offset], blendMax[offset + 1]);
          }
        }
      }
    }

    int firstEmpty(DensityVolume group, int firstAirY, int endY) {
      int width = horizontal.stepBlockX();
      int height = vertical.stepBlockY();
      int origin = vertical.minBlockY();
      fromX = Math.floorDiv(group.minBlockX() - horizontal.minBlockX(), width);
      toX = Math.floorDiv(group.maxBlockX() - horizontal.minBlockX(), width) + 1;
      fromZ = Math.floorDiv(group.minBlockZ() - horizontal.minBlockZ(), width);
      toZ = Math.floorDiv(group.maxBlockZ() - horizontal.minBlockZ(), width) + 1;
      columnBounds.clear();
      if (firstAirY >= endY) {
        return endY;
      }
      int low = Math.floorDiv(Math.max(firstAirY, origin) - origin, height);
      int high = vertical.sizeY() - 1;
      int hint = previousLimit;
      if (hint > low && hint < high) {
        if (nonPositive(hint, false)) {
          if (nonPositive(hint - 1, false)) {
            high = hint - 1;
          } else {
            low = hint;
            high = hint;
          }
        } else {
          low = hint + 1;
        }
      }
      while (low < high) {
        int mid = (low + high) >>> 1;
        if (nonPositive(mid, false)) {
          high = mid;
        } else {
          low = mid + 1;
        }
      }
      previousLimit = low;
      return Math.min(endY, Math.max(firstAirY, origin + low * height));
    }

    boolean nonPositiveBand(int y) {
      return (partial != null || blend != null) && nonPositive(y, true);
    }

    private boolean nonPositive(int y, boolean band) {
      start = y;
      this.band = band;
      Arrays.fill(memo, null);
      Interval range = get(root);
      return below(range.min(), range.max(), maximum);
    }

    private Interval get(int index) {
      var bounds = memo[index];
      if (bounds == null) {
        bounds = nodes.get(index).evaluate(this);
        memo[index] = bounds;
      }
      return bounds;
    }

    private Interval blendedRange(Interval fallback) {
      if (partial != null && band) {
        return partial.interval(fromX, toX, fromZ, toZ, start);
      }
      if (blend == null) {
        return fallback;
      }
      float low = Float.POSITIVE_INFINITY;
      float high = Float.NEGATIVE_INFINITY;
      var geometry = blend.geometry();
      float[] values = blend.values();
      for (int z = fromZ; z <= toZ; z++) {
        for (int x = fromX; x <= toX; x++) {
          int i = geometry.indexUnchecked(x, start, z);
          if (band) {
            low = Math.min(low, Math.min(values[i], values[i + 1]));
            high = Math.max(high, Math.max(values[i], values[i + 1]));
          } else {
            low = Math.min(low, blendMin[i]);
            high = Math.max(high, blendMax[i]);
          }
        }
      }
      return Float.isFinite(low) && Float.isFinite(high) ? Interval.of(low, high) : Interval.NaI;
    }

    private Interval horizontal(DensityFunction density) {
      Interval cached = columnBounds.get(density);
      if (cached != null) {
        return cached;
      }
      float[] values = horizontalSamples.computeIfAbsent(density,
          key -> sample(density, horizontal));
      float lo = Float.POSITIVE_INFINITY;
      float hi = Float.NEGATIVE_INFINITY;
      for (int z = fromZ; z <= toZ; z++) {
        for (int x = fromX; x <= toX; x++) {
          float value = values[horizontal.indexUnchecked(x, 0, z)];
          lo = Math.min(lo, value);
          hi = Math.max(hi, value);
        }
      }
      var range = Float.isFinite(lo) && Float.isFinite(hi) ? Interval.of(lo, hi) : Interval.NaI;
      columnBounds.put(density, range);
      return range;
    }

    private Interval vertical(DensityFunction density) {
      var bounds = verticalBounds.computeIfAbsent(density, key -> {
        float[] values = sample(density, vertical);
        return new VerticalBounds(values);
      });
      return band ? bounds.band(start) : bounds.suffix[start];
    }

    private float[] sample(DensityFunction density, DensityVolume volume) {
      var result = new float[volume.size()];
      try (var values = state.getSampler(density).bind(context).sampleVolume(volume)) {
        for (int i = 0; i < result.length; i++) {
          result[i] = values.get(i);
        }
      }
      return result;
    }
  }

  private static final class VerticalBounds {
    private final float[] samples;
    private final Interval[] suffix;

    VerticalBounds(float[] samples) {
      this.samples = samples;
      suffix = new Interval[samples.length];
      int last = samples.length - 1;
      suffix[last] = exactSample(samples[last]);
      for (int y = last - 1; y >= 0; y--) {
        suffix[y] = merge(suffix[y + 1], exactSample(samples[y]));
      }
    }

    Interval band(int y) {
      return merge(exactSample(samples[y]), exactSample(samples[y + 1]));
    }
  }
}

