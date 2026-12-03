package net.shiroha233.roadweaver.terrain.prediction;

import com.mojang.serialization.MapCodec;
import java.util.ArrayList;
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

  private final RandomState random;
  private final InterpolatedFunction bound;
  private final float maximum;
  private final DensityFunction cornerDensity;
  private final DensityFunction finalDensity;
  private final DensityCeiling ceiling;
  private final SeedGridGpu gpu;
  private volatile SeedGridGpu blendedGpu;
  private BlendedNoise pendingBlend;
  private final int sea;
  private final int bandAlignment;
  private final boolean opaqueVertical;
  private final SeedPartialBlend partialBlend;
  private final int columnSlots;
  private final List<SecondaryBound> secondaryBounds;
  private volatile boolean gpuFloors = true;

  private SeedSurfaceSampler(RandomState random, DensityFunction density,
      Bound proof, BlendedNoise blended, boolean useGpu, int sea,
      int bandAlignment, boolean opaqueVertical) {
    this.random = random;
    bound = proof.grid();
    maximum = proof.maximum();
    secondaryBounds = proof.others().stream()
        .map(other -> new SecondaryBound(other.grid(),
            new DensityCeiling(other.grid().input(), other.maximum()), other.maximum()))
        .toList();
    this.sea = sea;
    this.bandAlignment = bandAlignment;
    this.opaqueVertical = opaqueVertical;
    var shared = new InterpolatedFunction(new CornerInput(bound.input()),
        bound.cellSizeXz(), bound.cellSizeY());
    finalDensity = new Rewrite(bound, shared, null, false).rewrite(density);
    partialBlend = blended == null ? null : SeedPartialBlend.create(random.getSampler(blended));
    if (useGpu && maximum == 0 && secondaryBounds.isEmpty()
        && bound.cellSizeXz() == 4 && bound.cellSizeY() == 4) {
      var floorDensity = new FloorGraph(shared).rewrite(finalDensity);
      gpu = SeedGridGpu.open(random, bound.input(), floorDensity, shared);
    } else {
      gpu = useGpu ? SeedGridGpu.openSeedCorners(random, bound.input(), maximum) : null;
    }
    blendedGpu = gpu == null && blended != null && useGpu
        ? SeedGridGpu.open(random, blended, false) : null;
    pendingBlend = gpu == null ? null : blended;
    var cornerRewriter = new Rewrite(null, null, blended, true);
    cornerDensity = cornerRewriter.rewrite(bound.input());
    columnSlots = cornerRewriter.columnSlots;
    ceiling = new DensityCeiling(cornerDensity, maximum);
  }

  static SeedSurfaceSampler create(RandomState random, DensityFunction density,
      Aquifer.Config aquifers, boolean useGpu, int sea) {
    var support = new GraphSupport();
    support.rewrite(density);
    int bandAlignment = support.bandAlignment;
    boolean opaqueVertical = support.opaqueVertical;
    if (aquifers != null) {
      List.of(aquifers.surfaceLevel(), aquifers.barrierNoise(), aquifers.exclusion(),
          aquifers.fluidLevelFloodednessNoise(), aquifers.fluidLevelSpreadNoise(),
          aquifers.lavaNoise()).forEach(support::rewrite);
    }
    if (bandAlignment > MAX_BAND_ALIGNMENT) {
      return null;
    }
    var proof = findBound(density, 0, false);
    if (proof == null) {
      proof = findBound(density, 0, true);
    }
    if (proof == null || !usableGrid(proof.grid())
        || proof.others().stream().anyMatch(other -> !usableGrid(other.grid()))) {
      return null;
    }
    var corners = new GraphSupport();
    corners.rewrite(proof.grid().input());
    if (corners.interpolated) {
      return null;
    }
    LOGGER.debug("种子裁剪计划：插值格 {}×{}，上界 {}，附加格 {}，不透明节点补齐 {}",
        proof.grid().cellSizeXz(), proof.grid().cellSizeY(), proof.maximum(),
        proof.others().size(), opaqueVertical);
    var blended = corners.blended.size() == 1 ? corners.blended.iterator().next() : null;
    return new SeedSurfaceSampler(
        random, density, proof, blended, useGpu, sea, bandAlignment, opaqueVertical);
  }

  private static boolean usableGrid(InterpolatedFunction grid) {
    return grid.cellSizeXz() >= 2 && grid.cellSizeY() >= 2 && grid.cellSizeY() <= 32;
  }

  static DensityFunction optimizeBranches(DensityFunction root) {
    return new Rewrite(null, null, null, false).rewrite(root);
  }

  /** 补齐其他插值格的前缀，沿用原版逐方块的浮点累加顺序。 */
  int samplingStart(int bandStart, int minY) {
    return opaqueVertical ? minY
        : Math.max(minY, bandStart - Math.floorMod(bandStart, bandAlignment));
  }

  SurfaceCornerGrid corners(DensityBufferPool pool, DensityVolume tile, SeedGpuWait wait) {
    var grid = cornerVolume(tile, bound);
    int height = grid.stepBlockY();
    int width = grid.stepBlockX();
    int y = Math.floorDiv(grid.minBlockY(), height);
    var fields = ContextMap.builder().set(SeedColumnCache.TABLE,
        new SeedColumnCache.Table(grid, columnSlots));
    int first = Math.clamp(Math.floorDiv(sea - 32, height) - y, 0, grid.sizeY() - 2);
    var upper = new DensityVolume(grid.sizeX(), grid.sizeY() - first, grid.sizeZ(),
        grid.minBlockX(), grid.blockY(first), grid.minBlockZ(), width, height, width);
    var floorTile = gpuFloors ? tile : null;
    float[] samples = gpu == null ? null : gpu.sample(upper, floorTile);
    var fallback = samples == null ? blendedFallback() : null;
    var blendSamples = fallback == null ? null : SeedGpuWait.sample(wait, fallback, grid, null);
    if (blendSamples != null) {
      fields.set(GpuBlendedNoise.SAMPLES,
          new GpuBlendedNoise.Lookup(grid, blendSamples, fallback.cpu()));
    } else if (samples == null && gpu != null) {
      samples = SeedGpuWait.sample(wait, gpu, upper, floorTile);
    }
    var context = SamplerContext.builder().enableCaches().useBufferArena(pool)
        .setUserFields(fields.build()).build();
    var partial = blendSamples == null && samples == null && partialBlend != null
        ? partialBlend.bind(grid) : null;
    var primary = new SurfaceCornerGrid(random, random.getSampler(cornerDensity).bind(context),
        ceiling, grid, partial, first, samples, gpu == null ? Float.NaN : gpu.negativeTolerance(),
        maximum);
    for (var proof : secondaryBounds) {
      var volume = cornerVolume(tile, proof.grid());
      primary.addCompanion(new SurfaceCornerGrid(random,
          random.getSampler(proof.grid().input()).bind(context), proof.ceiling(), volume,
          null, 0, null, Float.NaN, proof.maximum()));
    }
    return primary;
  }

  private static DensityVolume cornerVolume(DensityVolume tile, InterpolatedFunction bound) {
    int width = bound.cellSizeXz();
    int height = bound.cellSizeY();
    int x = Math.floorDiv(tile.minBlockX(), width);
    int y = Math.floorDiv(tile.minBlockY(), height);
    int z = Math.floorDiv(tile.minBlockZ(), width);
    return new DensityVolume(
        Math.floorDiv(tile.maxBlockX(), width) - x + 2,
        Math.floorDiv(tile.maxBlockY(), height) - y + 2,
        Math.floorDiv(tile.maxBlockZ(), width) - z + 2,
        x * width, y * height, z * width, width, height, width);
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

  private record SecondaryBound(InterpolatedFunction grid, DensityCeiling ceiling, float maximum) {}

  private record Bound(InterpolatedFunction grid, float maximum, List<Bound> others) {
    Bound and(Bound other) {
      var companions = new ArrayList<>(others);
      companions.add(other);
      companions.addAll(other.others());
      return new Bound(grid, maximum, List.copyOf(companions));
    }
  }

  private static Bound findBound(DensityFunction function, float maximum, boolean extended) {
    if (!Float.isFinite(maximum)) {
      return null;
    }
    return switch (function) {
      case DensityFunctions.HolderHolder holder ->
          findBound(holder.function().value(), maximum, extended);
      case CacheFunction cache -> findBound(cache.input(), maximum, extended);
      case BlendDensityFunction blend -> findBound(blend.input(), maximum, extended);
      case UnaryFunction unary when unary.type() == UnaryFunction.Type.SQUEEZE ->
          maximum >= -0.25F ? findBound(unary.input(), maximum * 4, extended) : null;
      case ClampFunction clamp when clamp.min() <= maximum ->
          findBound(clamp.input(), maximum, extended);
      case BinaryFunction binary -> findBinaryBound(binary, maximum, extended);
      case InterpolatedFunction interpolated -> new Bound(interpolated, maximum, List.of());
      default -> null;
    };
  }

  private static Bound findBinaryBound(BinaryFunction binary, float maximum, boolean extended) {
    var left = binary.left();
    var right = binary.right();
    return switch (binary.type()) {
      case MIN -> {
        var bound = findBound(left, maximum, extended);
        yield bound == null ? findBound(right, maximum, extended) : bound;
      }
      case MAX -> {
        var first = extended ? findBound(left, maximum, true) : null;
        var second = first == null ? null : findBound(right, maximum, true);
        yield second == null ? null : first.and(second);
      }
      case ADD -> {
        float rightLimit = maxAfterAdd(left, maximum);
        float leftLimit = maxAfterAdd(right, maximum);
        if (!extended) {
          if (rightLimit == 0) {
            yield findBound(right, maximum, false);
          }
          yield leftLimit == 0 ? findBound(left, maximum, false) : null;
        }
        var bound = findBound(left, leftLimit, true);
        yield bound == null ? findBound(right, rightLimit, true) : bound;
      }
      case MUL -> {
        if (maximum == 0 && positive(left)) {
          yield findBound(right, maximum, extended);
        }
        yield maximum == 0 && positive(right) ? findBound(left, maximum, extended) : null;
      }
      default -> null;
    };
  }

  private static float maxAfterAdd(DensityFunction function, float maximum) {
    float constant = unblendedConstant(function);
    var range = function.range();
    float upper = Float.isFinite(constant) ? constant : range.max();
    if (!Float.isFinite(upper) || !Float.isFinite(range.min()) && !Float.isFinite(constant)) {
      return Float.NaN;
    }
    return upper <= 0 ? maximum : Math.nextDown(maximum - upper);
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
        } else if (SeedDensitySupport.isNative(function)) {
          result = simplify(function.rewriteChildren(this));
        } else {
          result = function;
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
    private boolean interpolated;
    private boolean opaqueVertical;
    private int bandAlignment = 1;

    @Override
    public DensityFunction rewrite(DensityFunction function) {
      if (seen.add(function)) {
        if (function instanceof BlendedNoise noise) {
          blended.add(noise);
          return function;
        }
        if (SeedDensitySupport.isNative(function)) {
          if (function instanceof InterpolatedFunction grid) {
            interpolated = true;
            bandAlignment = combinedAlignment(bandAlignment, grid.cellSizeY());
          }
          function.rewriteChildren(this);
        } else if ((function.domainAxes() & DensityFunction.AXIS_Y) != 0) {
          opaqueVertical = true;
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

