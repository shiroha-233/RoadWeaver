package net.shiroha233.roadweaver.terrain.prediction;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.shiroha233.roadweaver.terrain.opencl.SeedGridGpu;

/** 每个世界最多为收益可覆盖等待成本的大批次等待一次。 */
final class SeedGpuWait {
  private static final long LIMIT = TimeUnit.SECONDS.toNanos(2);
  private static final long TRANSFER_NANOS = TimeUnit.MILLISECONDS.toNanos(4);
  private static final ScopedValue<Batch> ACTIVE_BATCH = ScopedValue.newInstance();
  private final AtomicBoolean used = new AtomicBoolean();
  private volatile long cpuTileNanos;

  static Batch batch(long count) {
    return count >= 16 ? new Batch(count) : null;
  }

  void completed(long elapsed, boolean cpu) {
    if (cpu) {
      long previous = cpuTileNanos;
      cpuTileNanos = previous == 0 ? elapsed : previous + (elapsed - previous) / 4;
    }
  }

  static float[] sample(SeedGpuWait policy, SeedGridGpu gpu, DensityVolume grid,
      DensityVolume tile) {
    if (policy == null) {
      return gpu.sampleReady(grid, tile);
    }
    float[] values = gpu.sample(grid, tile);
    if (values != null || !gpu.isCompiling()) {
      return values;
    }
    long count = ACTIVE_BATCH.isBound() ? ACTIVE_BATCH.get().remaining.get() : 0;
    long estimatedSaving = policy.cpuTileNanos / 2 - TRANSFER_NANOS;
    if (count < 16 || estimatedSaving < LIMIT / count
        || !policy.used.compareAndSet(false, true)) {
      return null;
    }
    return gpu.sampleReady(grid, tile, LIMIT);
  }

  static final class Batch {
    private final AtomicLong remaining;

    Batch(long count) {
      remaining = new AtomicLong(count);
    }

    void run(Runnable task) {
      ScopedValue.where(ACTIVE_BATCH, this).run(task);
    }

    void tileFinished() {
      remaining.updateAndGet(count -> Math.max(0, count - 1));
    }

    void stop() {
      remaining.set(0);
    }
  }
}

