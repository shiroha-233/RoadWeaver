package net.shiroha233.roadweaver.terrain.prediction;

import java.util.IdentityHashMap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.shiroha233.roadweaver.api.SeedTerrainExtensions;
import org.slf4j.LoggerFactory;

/** 保留未知节点的原生实现，并复用游戏已编译的等价节点。 */
final class SeedDensitySupport {
  private static final String PACKAGE = DensityFunction.class.getPackageName();

  private SeedDensitySupport() {}

  static boolean isNative(DensityFunction node) {
    String name = node.getClass().getPackageName();
    return node instanceof BlendedNoise || name.equals(PACKAGE) || name.startsWith(PACKAGE + ".");
  }

  static DensityFunction normalize(DensityFunction root, RandomState random) {
    return new DfRewriteRule() {
      private final IdentityHashMap<DensityFunction, DensityFunction> memo =
          new IdentityHashMap<>();

      @Override
      public DensityFunction rewrite(DensityFunction node) {
        var result = memo.get(node);
        if (result != null) {
          return result;
        }
        memo.put(node, node);
        if (node instanceof BlendDensityFunction blend) {
          result = rewrite(blend.input());
        } else if (node == DensityFunctions.blendAlpha()) {
          result = DensityFunctions.constant(1);
        } else if (node == DensityFunctions.blendOffset() || node == DensityFunctions.beardifier()) {
          result = DensityFunctions.zero();
        } else if (node instanceof LerpFunction lerp
            && rewrite(lerp.alpha()) instanceof ConstantFunction alpha
            && (alpha.value() == 0 || alpha.value() == 1)) {
          result = rewrite(alpha.value() == 0 ? lerp.first() : lerp.second());
        } else if (isNative(node)) {
          result = node.rewriteChildren(this);
        } else {
          result = normalizeOpaque(node, random, this);
        }
        memo.put(node, result);
        return result;
      }
    }.rewrite(root);
  }

  private static DensityFunction normalizeOpaque(
      DensityFunction node, RandomState random, DfRewriteRule rule) {
    try {
      var adapter = SeedTerrainExtensions.density(node).orElse(null);
      if (adapter != null) {
        return rule.rewrite(adapter.equivalent(node));
      }
      var sampler = random.getSampler(node);
      if (sampler instanceof ConstantFunction.Sampler constant
          && Float.isFinite(constant.value())
          && Float.floatToRawIntBits(constant.value()) != Integer.MIN_VALUE) {
        return DensityFunctions.constant(constant.value());
      }
      if (sampler instanceof ClampFunction.Sampler) {
        var rewritten = node.rewriteChildren(rule);
        if (rewritten instanceof ClampFunction) {
          return rewritten;
        }
      }
    } catch (RuntimeException | LinkageError failure) {
      LoggerFactory.getLogger("roadweaver").debug(
          "使用密度节点的原生执行路径 {}", node.getClass().getName(), failure);
    }
    return node;
  }
}

