package net.shiroha233.roadweaver.terrain.prediction;

import com.mojang.serialization.MapCodec;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Interval;
import net.minecraft.util.context.ContextKey;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.shiroha233.roadweaver.terrain.opencl.SeedGridGpu;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 从最终密度中提取能够证明上方为空的插值格，由完整密度图采样剩余区间。 */
final class SeedSurfaceSampler implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private static final int MAX_BAND_ALIGNMENT = 64;
  private static final ContextKey<DensitySampler> CORNERS =
      new ContextKey<>(Identifier.fromNamespaceAndPath("roadweaver", "seed_surface_corners"));
  private static final String DENSITY_PACKAGE = DensityFunction.class.getPackageName();

  private final RandomState random;
  private final InterpolatedFunction bound;
  private final DensityFunction cornerDensity;
  private final DensityFunction finalDensity;
  private final DensityCeiling ceiling;
  private final SeedGridGpu gpu;
  private volatile SeedGridGpu blendedGpu;
  private BlendedNoise pendingBlend;
  private final int sea;
  private final int bandAlignment;
  private final SeedPartialBlend partialBlend;
  private final int columnSlots;
  private volatile boolean gpuFloors = true;

  private SeedSurfaceSampler(RandomState random, DensityFunction density,
      InterpolatedFunction bound, BlendedNoise blended, boolean useGpu, int sea,
      int bandAlignment) {
    this.random = random;
    this.bound = bound;
    this.sea = sea;
    this.bandAlignment = bandAlignment;
    var shared = new InterpolatedFunction(new CornerInput(bound.input()),
        bound.cellSizeXz(), bound.cellSizeY());
    finalDensity = new Rewrite(bound, shared, null, false).rewrite(density);
    partialBlend = blended == null ? null : SeedPartialBlend.create(random.getSampler(blended));
    if (useGpu && bound.cellSizeXz() == 4 && bound.cellSizeY() == 4) {
      var floorDensity = new FloorGraph(shared).rewrite(finalDensity);
      gpu = SeedGridGpu.open(random, bound.input(), floorDensity, shared);
    } else {
      gpu = useGpu ? SeedGridGpu.open(random, bound.input(), true) : null;
    }
    blendedGpu = gpu == null && blended != null && useGpu
        ? SeedGridGpu.open(random, blended, false) : null;
    pendingBlend = gpu == null ? null : blended;
    var cornerRewriter = new Rewrite(null, null, blended, true);
    cornerDensity = cornerRewriter.rewrite(bound.input());
    columnSlots = cornerRewriter.columnSlots;
    ceiling = new DensityCeiling(cornerDensity);
  }

  static SeedSurfaceSampler create(RandomState random, DensityFunction density,
      Aquifer.Config aquifers, boolean useGpu, int sea) {
    var support = new GraphSupport();
    support.rewrite(density);
    int bandAlignment = support.bandAlignment;
    if (aquifers != null) {
      List.of(aquifers.surfaceLevel(), aquifers.barrierNoise(), aquifers.exclusion(),
          aquifers.fluidLevelFloodednessNoise(), aquifers.fluidLevelSpreadNoise(),
          aquifers.lavaNoise()).forEach(support::rewrite);
    }
    if (!support.supported || bandAlignment > MAX_BAND_ALIGNMENT) {
      return null;
    }
    var bound = findBound(density);
    if (bound == null || bound.cellSizeXz() < 2
        || bound.cellSizeY() < 2 || bound.cellSizeY() > 32) {
      return null;
    }
    var corners = new GraphSupport();
    corners.rewrite(bound.input());
    if (corners.interpolated) {
      return null;
    }
    var blended = corners.blended.size() == 1 ? corners.blended.iterator().next() : null;
    return new SeedSurfaceSampler(random, density, bound, blended, useGpu, sea, bandAlignment);
  }

  static DensityFunction optimizeBranches(DensityFunction root) {
    return new Rewrite(null, null, null, false).rewrite(root);
  }

  /** 补齐其他插值格的前缀，沿用原版逐方块的浮点累加顺序。 */
  int samplingStart(int bandStart, int minY) {
    return Math.max(minY, bandStart - Math.floorMod(bandStart, bandAlignment));
  }

  SurfaceCornerGrid corners(DensityBufferPool pool, DensityVolume tile) {
    int width = bound.cellSizeXz();
    int height = bound.cellSizeY();
    int x = Math.floorDiv(tile.minBlockX(), width);
    int y = Math.floorDiv(tile.minBlockY(), height);
    int z = Math.floorDiv(tile.minBlockZ(), width);
    var grid = new DensityVolume(
        Math.floorDiv(tile.maxBlockX(), width) - x + 2,
        Math.floorDiv(tile.maxBlockY(), height) - y + 2,
        Math.floorDiv(tile.maxBlockZ(), width) - z + 2,
        x * width, y * height, z * width, width, height, width);
    var fields = ContextMap.builder().set(SeedColumnCache.TABLE,
        new SeedColumnCache.Table(grid, columnSlots));
    int first = Math.clamp(Math.floorDiv(sea - 32, height) - y, 0, grid.sizeY() - 2);
    var upper = new DensityVolume(grid.sizeX(), grid.sizeY() - first, grid.sizeZ(),
        grid.minBlockX(), grid.blockY(first), grid.minBlockZ(), width, height, width);
    var floorTile = gpuFloors ? tile : null;
    float[] samples = gpu == null ? null : gpu.sample(upper, floorTile);
    var fallback = samples == null ? blendedFallback() : null;
    var blendSamples = fallback == null ? null : fallback.sampleReady(grid);
    if (blendSamples != null) {
      fields.set(GpuBlendedNoise.SAMPLES,
          new GpuBlendedNoise.Lookup(grid, blendSamples, fallback.cpu()));
    } else if (samples == null && gpu != null) {
      samples = gpu.sampleReady(upper, floorTile);
    }
    var context = SamplerContext.builder().enableCaches().useBufferArena(pool)
        .setUserFields(fields.build()).build();
    var partial = blendSamples == null && samples == null && partialBlend != null
        ? partialBlend.bind(grid) : null;
    return new SurfaceCornerGrid(random, random.getSampler(cornerDensity).bind(context),
        ceiling, grid, partial, first, samples, gpu == null ? Float.NaN : gpu.negativeTolerance());
  }

  boolean gpuFloorsEnabled() {
    return gpuFloors;
  }

  void disableGpuFloors() {
    if (gpuFloors) {
      gpuFloors = false;
      LOGGER.warn("GPU 种子地面高度与原版不同，逐柱判定回退到 CPU");
    }
  }

  SamplerContext context(DensityBufferPool pool, SurfaceCornerGrid corners) {
    return SamplerContext.builder().enableCaches().useBufferArena(pool)
        .setUserFields(ContextMap.builder().set(CORNERS, corners).build()).build();
  }

  DensitySampler.Bound bind(SamplerContext context) {
    return random.getSampler(finalDensity).bind(context);
  }

  boolean isAccelerated() {
    return gpu != null || blendedGpu != null;
  }

  String deviceName() {
    String device = gpu == null ? "" : gpu.deviceName();
    var fallback = blendedGpu;
    return device.isEmpty() && fallback != null ? fallback.deviceName() : device;
  }

  private synchronized SeedGridGpu blendedFallback() {
    if (pendingBlend != null) {
      blendedGpu = SeedGridGpu.open(random, pendingBlend, false);
      pendingBlend = null;
    }
    return blendedGpu;
  }

  @Override
  public synchronized void close() {
    pendingBlend = null;
    if (gpu != null) {
      gpu.close();
    }
    if (blendedGpu != null) {
      blendedGpu.close();
    }
  }

  private static InterpolatedFunction findBound(DensityFunction function) {
    return switch (function) {
      case DensityFunctions.HolderHolder holder -> findBound(holder.function().value());
      case CacheFunction cache -> findBound(cache.input());
      case BlendDensityFunction blend -> findBound(blend.input());
      case UnaryFunction unary when unary.type() == UnaryFunction.Type.SQUEEZE ->
          findBound(unary.input());
      case ClampFunction clamp when clamp.min() <= 0 -> findBound(clamp.input());
      case BinaryFunction binary -> findBinaryBound(binary);
      case InterpolatedFunction interpolated -> interpolated;
      default -> null;
    };
  }

  private static InterpolatedFunction findBinaryBound(BinaryFunction binary) {
    var left = binary.left();
    var right = binary.right();
    return switch (binary.type()) {
      case MIN -> {
        var bound = findBound(left);
        yield bound == null ? findBound(right) : bound;
      }
      case ADD -> {
        if (nonPositive(left)) {
          yield findBound(right);
        }
        yield nonPositive(right) ? findBound(left) : null;
      }
      case MUL -> {
        if (positive(left)) {
          yield findBound(right);
        }
        yield positive(right) ? findBound(left) : null;
      }
      default -> null;
    };
  }

  private static boolean nonPositive(DensityFunction function) {
    float constant = unblendedConstant(function);
    var range = function.range();
    return constant <= 0 || Float.isFinite(range.min()) && range.max() <= 0;
  }

  private static boolean positive(DensityFunction function) {
    float constant = unblendedConstant(function);
    var range = function.range();
    return constant > 0 || range.min() > 0 && Float.isFinite(range.max());
  }

  private static float unblendedConstant(DensityFunction function) {
    if (function == DensityFunctions.beardifier() || function == DensityFunctions.blendOffset()) {
      return 0;
    }
    if (function == DensityFunctions.blendAlpha()) {
      return 1;
    }
    return switch (function) {
      case ConstantFunction constant -> constant.value();
      case DensityFunctions.HolderHolder holder -> unblendedConstant(holder.function().value());
      case CacheFunction cache -> unblendedConstant(cache.input());
      case BlendDensityFunction blend -> unblendedConstant(blend.input());
      case InterpolatedFunction grid -> unblendedConstant(grid.input());
      case BinaryFunction binary ->
          constantBinary(binary.type(), unblendedConstant(binary.left()),
              unblendedConstant(binary.right()));
      case GradientFunction gradient when gradient.fromValue() == gradient.toValue()
          && gradient.fromCoordinate() != gradient.toCoordinate() -> gradient.fromValue();
      default -> Float.NaN;
    };
  }

  private static float constantBinary(BinaryFunction.Type type, float left, float right) {
    if (!Float.isFinite(left) || !Float.isFinite(right)) {
      return Float.NaN;
    }
    return switch (type) {
      case ADD -> left + right;
      case SUB -> left - right;
      case MUL -> left * right;
      case DIV -> left / right;
      case MIN -> Math.min(left, right);
      case MAX -> Math.max(left, right);
    };
  }

  private static DensityFunction simplify(DensityFunction function) {
    if (function instanceof InterpolatedFunction grid
        && grid.input() instanceof ConstantFunction constant
        && Float.floatToRawIntBits(constant.value()) != Integer.MIN_VALUE
        && Float.isFinite(constant.value())) {
      return constant;
    }
    if (function instanceof LerpFunction lerp && lerp.alpha() instanceof ConstantFunction alpha) {
      if (alpha.value() == 0) {
        return lerp.first();
      }
      if (alpha.value() == 1) {
        return lerp.second();
      }
    }
    if (function instanceof BinaryFunction binary) {
      if (binary.left() instanceof ConstantFunction left
          && binary.right() instanceof ConstantFunction right) {
        float value = constantBinary(binary.type(), left.value(), right.value());
        if (Float.isFinite(value)) {
          return DensityFunctions.constant(value);
        }
      }
      if (binary.type() == BinaryFunction.Type.MUL) {
        if (binary.left() instanceof ConstantFunction left && left.value() == 1) {
          return binary.right();
        }
        if (binary.right() instanceof ConstantFunction right && right.value() == 1) {
          return binary.left();
        }
      }
    }
    return SeedDensityBranch.optimize(function);
  }

  private static final class Rewrite implements DfRewriteRule {
    private final IdentityHashMap<DensityFunction, DensityFunction> memo = new IdentityHashMap<>();
    private final DensityFunction source;
    private final DensityFunction shared;
    private final BlendedNoise blended;
    private final boolean cacheColumns;
    private int columnSlots;

    Rewrite(DensityFunction source, DensityFunction shared, BlendedNoise blended,
        boolean cacheColumns) {
      this.source = source;
      this.shared = shared;
      this.blended = blended;
      this.cacheColumns = cacheColumns;
    }

    @Override
    public DensityFunction rewrite(DensityFunction function) {
      if (function == source) {
        return shared;
      }
      if (function == blended) {
        return new GpuBlendedNoise(blended);
      }
      var result = memo.get(function);
      if (result == null) {
        if (function instanceof BlendDensityFunction blend) {
          result = rewrite(blend.input());
        } else if (function == DensityFunctions.beardifier()
            || function == DensityFunctions.blendOffset()) {
          result = DensityFunctions.zero();
        } else if (function == DensityFunctions.blendAlpha()) {
          result = DensityFunctions.constant(1);
        } else if (function instanceof GradientFunction gradient
            && Float.floatToRawIntBits(gradient.fromValue())
                == Float.floatToRawIntBits(gradient.toValue())
            && Float.floatToRawIntBits(gradient.fromValue()) != Integer.MIN_VALUE
            && gradient.fromCoordinate() != gradient.toCoordinate()) {
          result = DensityFunctions.constant(gradient.fromValue());
        } else {
          result = simplify(function.rewriteChildren(this));
        }
        if (cacheColumns && result.domainAxes() != 0
            && (result.domainAxes() & DensityFunction.AXIS_Y) == 0) {
          if (result instanceof CacheFunction cache) {
            result = new SeedColumnCache(cache.input(), columnSlots++);
          } else if (result instanceof SliceFunction || result instanceof SplineFunction
              || result instanceof NoiseFunction || result instanceof ShiftNoiseFunction) {
            result = new SeedColumnCache(result, columnSlots++);
          }
        }
        memo.put(function, result);
      }
      return result;
    }
  }

  private record CornerInput(DensityFunction input) implements DensityFunction {
    @Override
    public DensitySampler compileSampler(CompileContext context) {
      return new ContextBoundSampler(CORNERS, input.compileSampler(context));
    }

    @Override
    public DensityFunction rewriteChildren(DfRewriteRule rule) {
      var replacement = rule.rewrite(input);
      return replacement == input ? this : new CornerInput(replacement);
    }

    @Override
    public Interval range() {
      return input.range();
    }

    @Override
    public int domainAxes() {
      return input.domainAxes();
    }

    @Override
    public MapCodec<? extends DensityFunction> codec() {
      throw new UnsupportedOperationException("Seed surface corners");
    }
  }

  private record FloorGraph(InterpolatedFunction primary) implements DfRewriteRule {
    @Override
    public DensityFunction rewrite(DensityFunction input) {
      if (input == primary) {
        return input;
      }
      var density = input instanceof SeedDensityBranch branch ? branch.function() : input;
      return density.rewriteChildren(this);
    }
  }

  private static final class GraphSupport implements DfRewriteRule {
    private final Set<DensityFunction> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<BlendedNoise> blended = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean supported = true;
    private boolean interpolated;
    private int bandAlignment = 1;

    @Override
    public DensityFunction rewrite(DensityFunction function) {
      if (supported && seen.add(function)) {
        if (function instanceof BlendedNoise noise) {
          blended.add(noise);
          return function;
        }
        String namespace = function.getClass().getPackageName();
        supported =
            namespace.equals(DENSITY_PACKAGE) || namespace.startsWith(DENSITY_PACKAGE + ".");
        if (supported) {
          if (function instanceof InterpolatedFunction grid) {
            interpolated = true;
            bandAlignment = combinedAlignment(bandAlignment, grid.cellSizeY());
          }
          function.rewriteChildren(this);
        }
      }
      return function;
    }

    private static int combinedAlignment(int alignment, int height) {
      for (int next = alignment; next <= MAX_BAND_ALIGNMENT; next += alignment) {
        if (next % height == 0) {
          return next;
        }
      }
      return MAX_BAND_ALIGNMENT + 1;
    }
  }
}

