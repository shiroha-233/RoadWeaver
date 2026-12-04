package net.shiroha233.roadweaver.terrain.opencl;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 按插值格批量计算密度，并用原版采样器校验驱动的浮点结果。 */
public final class SeedGridGpu implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private static final int CHECK_COUNT = 64;
  private final OpenCLRuntime runtime;
  private final OpenCLDensitySampler program;
  private final DensitySampler cpu;
  private final String densityType;
  private final Map<Integer, DensitySampler> cpuColumns;
  private final int columns;
  private final boolean partitioned;
  private final float negativeTolerance;
  private final boolean hasFloors;
  private boolean compilationStarted;
  private volatile boolean disabled;
  private volatile boolean warming;
  private volatile boolean sampled;

  private SeedGridGpu(OpenCLRuntime runtime, DensityGraphCompiler.SeedGrid grid,
      RandomState state, DensityFunction density) {
    this.runtime = runtime;
    program = new OpenCLDensitySampler(grid);
    partitioned = grid.partitioned();
    negativeTolerance = grid.negativeTolerance();
    hasFloors = grid.hasFloors();
    cpu = state.getSampler(density);
    densityType = density.getClass().getSimpleName();
    columns = grid.columns();
    var inputs = new HashMap<Integer, DensitySampler>();
    grid.cpuColumns().forEach((index, function) -> inputs.put(index, state.getSampler(function)));
    cpuColumns = Map.copyOf(inputs);
  }

  /** 为指定世界的密度图创建 OpenCL 采样器。 */
  public static SeedGridGpu open(RandomState state, DensityFunction noise, boolean partitioned) {
    return open(state, noise, partitioned, null, null, 0, false);
  }

  /** 用原版采样器提供 GPU 无法编译的水平噪声输入。 */
  public static SeedGridGpu openSurfaceLevels(RandomState state, DensityFunction surface) {
    return open(state, surface, false, null, null, 0, true);
  }

  /** 编译可包含原生 CPU 列输入的插值角点程序。 */
  public static SeedGridGpu openSeedCorners(
      RandomState state, DensityFunction noise, float maximum) {
    return open(state, noise, true, null, null, maximum, false);
  }

  public static SeedGridGpu open(RandomState state, DensityFunction noise,
      DensityFunction floorDensity, InterpolatedFunction shared) {
    return open(state, noise, true, floorDensity, shared, 0, false);
  }

  private static SeedGridGpu open(RandomState state, DensityFunction noise, boolean partitioned,
      DensityFunction floorDensity, InterpolatedFunction shared, float maximum,
      boolean surfaceLevels) {
    if (SharedConstants.DEBUG_ENABLE_FARLANDS) {
      return null;
    }
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    if (runtime == null) {
      return null;
    }
    try {
      var grid = surfaceLevels ? compileSurfaceLevels(state, noise)
          : compile(state, noise, partitioned, floorDensity, shared, maximum);
      var sampler = new SeedGridGpu(runtime, grid, state, noise);
      if (!runtime.hasCachedProgram(grid.source())) {
        sampler.startCompilation();
      }
      return sampler;
    } catch (RuntimeException | LinkageError failure) {
      LOGGER.info("种子密度使用 CPU：{}", failure.getMessage());
      return null;
    }
  }

  private static DensityGraphCompiler.SeedGrid compileSurfaceLevels(
      RandomState state, DensityFunction surface) {
    try {
      return new DensityGraphCompiler(state).compileSeedGrid(surface, false);
    } catch (UnsupportedOperationException unsupported) {
      return new DensityGraphCompiler(state).compileSeedSurface(surface);
    }
  }

  private static DensityGraphCompiler.SeedGrid compile(RandomState state, DensityFunction noise,
      boolean partitioned, DensityFunction floorDensity, InterpolatedFunction shared,
      float maximum) {
    if (floorDensity != null) {
      try {
        return new DensityGraphCompiler(state).compileSeedFloors(noise, floorDensity, shared);
      } catch (UnsupportedOperationException unsupported) {
        LOGGER.debug("GPU 仅计算种子密度角点：{}", unsupported.getMessage());
      }
    }
    return new DensityGraphCompiler(state).compileSeedGrid(noise, partitioned, maximum);
  }

  public float[] sample(DensityVolume grid) {
    return sample(grid, null);
  }

  public float[] sample(DensityVolume grid, DensityVolume tile) {
    if (disabled || warming) {
      return null;
    }
    try {
      var values = program.sampleGrid(runtime, grid, hasFloors ? tile : null, cpuInputs(grid));
      if (values == null) {
        startCompilation();
        return null;
      }
      if (!disabled) {
        var mismatch = validationFailure(grid, values);
        if (mismatch == null) {
          sampled = true;
          return values;
        }
        disable(mismatch);
      }
    } catch (CancellationException cancelled) {
      throw cancelled;
    } catch (RuntimeException | LinkageError failure) {
      if (Thread.currentThread().isInterrupted()) {
        throw new CancellationException("Seed noise sampling interrupted");
      }
      disable(failure.getMessage());
    }
    return null;
  }

  private int[] cpuInputs(DensityVolume grid) {
    if (cpuColumns.isEmpty()) {
      return null;
    }
    var plane = new DensityVolume(grid.sizeX(), 1, grid.sizeZ(),
        grid.minBlockX(), 0, grid.minBlockZ(), grid.stepBlockX(), 1, grid.stepBlockZ());
    var context = SamplerContext.builder().enableCaches().build();
    var inputs = new int[Math.multiplyExact(plane.size(), columns)];
    cpuColumns.forEach((slot, sampler) -> {
      try (var values = sampler.bind(context).sampleVolume(plane)) {
        for (int i = 0; i < plane.size(); i++) {
          inputs[slot * plane.size() + i] = Float.floatToRawIntBits(values.get(i));
        }
      }
    });
    return inputs;
  }

  /** 等待首次程序编译，随后对整批格点采样。 */
  public float[] sampleReady(DensityVolume grid) {
    return sampleReady(grid, null);
  }

  /** 等待首次程序编译，有地面判定内核时同时处理瓦片。 */
  public float[] sampleReady(DensityVolume grid, DensityVolume tile) {
    var values = sample(grid, tile);
    if (values != null || disabled) {
      return values;
    }
    awaitCompilation();
    return sample(grid, tile);
  }

  private synchronized void awaitCompilation() {
    while (warming && !disabled) {
      try {
        wait();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new CancellationException("Seed OpenCL compilation wait interrupted");
      }
    }
  }

  /** 仅在后台编译尚未完成时报告正在准备。 */
  public boolean isCompiling() {
    return warming && !disabled;
  }

  /** 在给定的纳秒预算内等待后台准备完成。 */
  public float[] sampleReady(DensityVolume grid, DensityVolume tile, long waitNanos) {
    long deadline = System.nanoTime() + waitNanos;
    synchronized (this) {
      while (isCompiling() && waitNanos > 0) {
        try {
          TimeUnit.NANOSECONDS.timedWait(this, waitNanos);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new CancellationException("Seed OpenCL compilation wait interrupted");
        }
        waitNanos = deadline - System.nanoTime();
      }
    }
    return sample(grid, tile);
  }

  private synchronized void startCompilation() {
    if (disabled || compilationStarted) {
      return;
    }
    compilationStarted = true;
    warming = true;
    Thread.ofPlatform().daemon().name("RoadWeaver seed OpenCL").start(() -> {
      try {
        if (!disabled) {
          program.prepareGrid(runtime);
        }
      } catch (RuntimeException | LinkageError failure) {
        disable(failure.getMessage());
      } finally {
        finishCompilation();
      }
    });
  }

  private synchronized void finishCompilation() {
    warming = false;
    notifyAll();
    if (disabled) {
      program.close();
    }
  }

  private String validationFailure(DensityVolume grid, float[] values) {
    var context = SamplerContext.builder().enableCaches().build();
    int plane = grid.sizeX() * grid.sizeZ();
    int checks = Math.min(grid.size(), CHECK_COUNT);
    for (int i = 0; i < checks; i++) {
      int position = (int) ((long) (grid.size() - 1) * i / Math.max(1, checks - 1));
      int column = partitioned ? position % plane : position / grid.sizeY();
      int layer = partitioned ? position / plane : position % grid.sizeY();
      int x = grid.blockX(column % grid.sizeX());
      int y = grid.blockY(layer);
      int z = grid.blockZ(column / grid.sizeX());
      float expected = cpu.sampleValue(context, x, y, z);
      float actual = values[position];
      if (!Float.isFinite(expected) || (actual == Float.NEGATIVE_INFINITY
          && Float.isFinite(negativeTolerance)
          ? expected >= negativeTolerance
          : Float.floatToRawIntBits(expected) != Float.floatToRawIntBits(actual))) {
        return "GPU 与原版密度的浮点结果不一致 %s (%d, %d, %d) CPU=%s GPU=%s"
            .formatted(densityType, x, y, z, expected, actual);
      }
    }
    return null;
  }

  private synchronized void disable(String reason) {
    if (!disabled) {
      LOGGER.warn("种子密度回退到 CPU：{}", reason);
      close();
    }
  }

  public float negativeTolerance() {
    return negativeTolerance;
  }

  public DensitySampler cpu() {
    return cpu;
  }

  public String deviceName() {
    return sampled && !disabled ? runtime.deviceName() : "";
  }

  @Override
  public synchronized void close() {
    disabled = true;
    notifyAll();
    if (!warming) {
      program.close();
    }
  }
}

