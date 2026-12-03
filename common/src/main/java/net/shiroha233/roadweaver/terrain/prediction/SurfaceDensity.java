package net.shiroha233.roadweaver.terrain.prediction;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import net.minecraft.core.Direction;
import net.minecraft.util.Interval;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.TilingMode;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.shiroha233.roadweaver.terrain.opencl.SeedGridGpu;

/** 取出控制地表符号的插值格，分别编译去洞穴的搜索密度和含洞穴的角点密度。 */
record SurfaceDensity(int width, int height, float solidAbove,
                      DensityFunction envelopeFunction, DensityFunction detailedFunction,
                      DensitySampler envelope, DensitySampler detailed) {
  private static final DensityFunction CAVE = DensityFunctions.constant(64);
  private static final DfRewriteRule STRIP_CAVES = new DfRewriteRule() {
    @Override
    public DensityFunction rewrite(DensityFunction node) {
      if (cave(node)) {
        return CAVE;
      }
      var stripped = node.rewriteChildren(this);
      if (stripped != node && stripped instanceof BinaryFunction binary
          && (binary.type() == BinaryFunction.Type.MIN
              || binary.type() == BinaryFunction.Type.MAX)) {
        var left = binary.left();
        var right = binary.right();
        boolean minimum = binary.type() == BinaryFunction.Type.MIN;
        if (left.range().max() <= right.range().min()) {
          return minimum ? left : right;
        }
        if (right.range().max() <= left.range().min()) {
          return minimum ? right : left;
        }
      }
      return stripped;
    }
  };

  static SurfaceDensity compile(DensityFunction finalDensity, RandomState random) {
    return compile(finalDensity, random, false);
  }

  static SurfaceDensity compileExact(DensityFunction finalDensity, RandomState random) {
    return compile(finalDensity, random, true);
  }

  private static SurfaceDensity compile(
      DensityFunction finalDensity, RandomState random, boolean exact) {
    // As in DHTurbo, enumerate interpolations across the graph, skipping named cave subgraphs.
    // Visiting the original nodes keeps the exact cave-bearing input paired with its envelope.
    var grids = new ArrayList<InterpolatedFunction>(1);
    new DfRewriteRule() {
      @Override
      public DensityFunction rewrite(DensityFunction node) {
        if (!cave(node)) {
          if (node instanceof InterpolatedFunction grid) {
            grids.add(grid);
          }
          node.rewriteChildren(this);
        }
        return node;
      }
    }.rewrite(finalDensity);
    if (grids.size() != 1) {
      return null;
    }
    var grid = grids.getFirst();
    if (exact && !monotone(grid.input())) {
      return null;
    }
    // Vanilla squeeze can round the smallest positive float to zero.
    for (float threshold : new float[] {0, Float.MIN_VALUE}) {
      if (outputRange(finalDensity, grid, -Float.MAX_VALUE, threshold, exact).max() <= 0
          && outputRange(finalDensity, grid, Math.nextUp(threshold), Float.MAX_VALUE, exact)
              .min() > 0) {
        var input = grid.input();
        var envelope = STRIP_CAVES.rewrite(input);
        return new SurfaceDensity(grid.cellSizeXz(), grid.cellSizeY(), threshold,
            envelope, input, random.getSampler(envelope), random.getSampler(input));
      }
    }
    return null;
  }

  private static boolean monotone(DensityFunction input) {
    return input instanceof ConstantFunction || input instanceof GradientFunction gradient
        && gradient.axis() == Direction.Axis.Y && gradient.tiling() == TilingMode.CLAMP_TO_EDGE
        && gradient.fromCoordinate() < gradient.toCoordinate()
        && gradient.fromValue() >= gradient.toValue();
  }

  Gpu openGpu(RandomState random) {
    var seen = new IdentityHashMap<DensityFunction, Boolean>();
    var blends = new ArrayList<BlendedNoise>(1);
    new DfRewriteRule() {
      @Override
      public DensityFunction rewrite(DensityFunction node) {
        if (seen.put(node, true) == null) {
          if (node instanceof BlendedNoise blend) {
            blends.add(blend);
          } else {
            node.rewriteChildren(this);
          }
        }
        return node;
      }
    }.rewrite(envelopeFunction);
    if (blends.size() != 1) {
      return null;
    }
    var blend = blends.getFirst();
    var replacement = new GpuBlendedNoise(blend);
    var rewritten = new IdentityHashMap<DensityFunction, DensityFunction>();
    var rule = new DfRewriteRule() {
      @Override
      public DensityFunction rewrite(DensityFunction node) {
        if (node == blend) {
          return replacement;
        }
        var result = rewritten.get(node);
        if (result == null) {
          result = node.rewriteChildren(this);
          rewritten.put(node, result);
        }
        return result;
      }
    };
    var gpuEnvelope = random.getSampler(rule.rewrite(envelopeFunction));
    var gpuDetailed = random.getSampler(rule.rewrite(detailedFunction));
    var noise = SeedGridGpu.open(random, blend, false);
    return noise == null ? null : new Gpu(noise, gpuEnvelope, gpuDetailed);
  }

  record Gpu(SeedGridGpu noise, DensitySampler envelope, DensitySampler detailed)
      implements AutoCloseable {
    @Override
    public void close() {
      noise.close();
    }
  }

  // Substitute a probe for the grid throughout the final function. Its declared range covers
  // every value on one side of the crossing, including positions a finite spot check could miss.
  private static Interval outputRange(
      DensityFunction root, InterpolatedFunction grid, float min, float max, boolean exact) {
    var probe = DensityFunctions.yClampedGradient(0, 1, min, max);
    return new DfRewriteRule() {
      @Override
      public DensityFunction rewrite(DensityFunction node) {
        if (node == grid) {
          return probe;
        }
        if (node == DensityFunctions.beardifier()) {
          return DensityFunctions.zero(); // No structure adjustments in a base-height query.
        }
        if (!exact && node instanceof BinaryFunction binary
            && binary.type() == BinaryFunction.Type.MIN) {
          // Named per-block cave caps outside the terrain lattice are removed for the surface.
          if (cave(binary.left())) {
            return rewrite(binary.right());
          }
          if (cave(binary.right())) {
            return rewrite(binary.left());
          }
        }
        return node.rewriteChildren(this);
      }
    }.rewrite(root).range();
  }

  private static boolean cave(DensityFunction node) {
    return node instanceof DensityFunctions.HolderHolder holder && holder.function().unwrapKey()
        .filter(key -> key.identifier().getPath().contains("caves/")).isPresent();
  }
}

