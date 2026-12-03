package net.shiroha233.roadweaver.terrain.prediction;

import com.mojang.serialization.MapCodec;
import net.minecraft.util.Interval;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;

/** 按批次求值实际命中的分支，保留密度图的选择条件和插值。 */
record SeedDensityBranch(DensityFunction function) implements DensityFunction {
  static DensityFunction optimize(DensityFunction function) {
    if (function instanceof LerpFunction lerp) {
      return new SeedDensityBranch(lerp);
    }
    return function instanceof RangeChoiceFunction ? new SeedDensityBranch(function) : function;
  }

  @Override
  public DensitySampler compileSampler(CompileContext context) {
    if (function instanceof LerpFunction lerp) {
      return new Sampler(lerp.alpha().compileSampler(context), lerp.first().compileSampler(context),
          lerp.second().compileSampler(context), true, 0, 1);
    }
    var choice = (RangeChoiceFunction) function;
    return new Sampler(choice.input().compileSampler(context),
        choice.whenInRange().compileSampler(context),
        choice.whenOutOfRange().compileSampler(context),
        false, choice.minInclusive(), choice.maxExclusive());
  }

  @Override
  public DensityFunction rewriteChildren(DfRewriteRule rule) {
    var replacement = function.rewriteChildren(rule);
    return replacement == function ? this : new SeedDensityBranch(replacement);
  }

  @Override
  public Interval range() {
    return function.range();
  }

  @Override
  public int domainAxes() {
    return function.domainAxes();
  }

  @Override
  public MapCodec<? extends DensityFunction> codec() {
    throw new UnsupportedOperationException("Seed density branch sampler");
  }

  private record Sampler(DensitySampler selector, DensitySampler first, DensitySampler second,
      boolean lerp, float min, float max) implements DensitySampler {
    private static final int FIRST = 1;
    private static final int SECOND = 2;
    private static final int BOTH = FIRST | SECOND;

    @Override
    public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
      selector.sampleVolume(context, output, volume);
      int branches = 0;
      for (int i = 0; i < output.size() && branches != BOTH; i++) {
        branches |= branches(output.get(i));
      }
      if (branches == FIRST) {
        first.sampleVolume(context, output, volume);
      } else if (branches == SECOND) {
        second.sampleVolume(context, output, volume);
      } else {
        try (var a = context.acquireBuffer(volume); var b = context.acquireBuffer(volume)) {
          first.sampleVolume(context, a, volume);
          second.sampleVolume(context, b, volume);
          for (int i = 0; i < output.size(); i++) {
            float value = output.get(i);
            output.set(i, switch (branches(value)) {
              case FIRST -> a.get(i);
              case SECOND -> b.get(i);
              default -> Mth.lerp(value, a.get(i), b.get(i));
            });
          }
        }
      }
    }

    @Override
    public float sampleValue(SamplerContext context, int x, int y, int z) {
      float value = selector.sampleValue(context, x, y, z);
      return switch (branches(value)) {
        case FIRST -> first.sampleValue(context, x, y, z);
        case SECOND -> second.sampleValue(context, x, y, z);
        default -> Mth.lerp(value, first.sampleValue(context, x, y, z),
            second.sampleValue(context, x, y, z));
      };
    }

    private int branches(float value) {
      if (!lerp) {
        return value >= min && value < max ? FIRST : SECOND;
      }
      if (value == 0) {
        return FIRST;
      }
      return value == 1 ? SECOND : BOTH;
    }
  }
}

