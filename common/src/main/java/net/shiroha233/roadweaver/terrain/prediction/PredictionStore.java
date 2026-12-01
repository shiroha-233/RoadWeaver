package net.shiroha233.roadweaver.terrain.prediction;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import org.slf4j.LoggerFactory;

/** 管理一个世界指纹下的预测瓦片，重叠请求共享计算和落盘。 */
final class PredictionStore implements AutoCloseable {
  @FunctionalInterface
  interface Generator {
    PredictedTile predict(int tx, int tz);
  }

  private final Path directory;
  private final String fingerprint;
  private final int biomeCount;
  private final Generator generator;
  private final int workers;
  private final Semaphore permits;
  private final ExecutorService jobs = Executors.newVirtualThreadPerTaskExecutor();
  private final Map<Long, PredictedTile> memory = new LinkedHashMap<>(32, 0.75f, true);
  private final Map<Long, CompletableFuture<PredictedTile>> pending = new HashMap<>();
  private final Map<Long, Long> available = new ConcurrentHashMap<>();
  private final AtomicLong coverageVersion = new AtomicLong();
  private boolean indexed;
  private volatile boolean closed;

  PredictionStore(Path directory, String fingerprint, int biomeCount, Generator generator,
                  int workers) {
    this.directory = directory;
    this.fingerprint = fingerprint;
    this.biomeCount = biomeCount;
    this.generator = generator;
    this.workers = workers;
    permits = new Semaphore(workers, true);
  }

  CompletableFuture<Void> prepare(int minX, int minZ, int maxX, int maxZ, LongConsumer progress) {
    return prepare(minX, minZ, maxX, maxZ, progress, false);
  }

  CompletableFuture<Void> prepare(int minX, int minZ, int maxX, int maxZ, LongConsumer progress,
                                  boolean missingOnly) {
    if (maxX < minX || maxZ < minZ) {
      throw new IllegalArgumentException("Invalid prediction rectangle");
    }
    int x0 = minX >> 8;
    int z0 = minZ >> 8;
    int width = (maxX >> 8) - x0 + 1;
    long total = (long) width * ((maxZ >> 8) - z0 + 1);
    AtomicLong cursor = new AtomicLong();
    var lanes = new CompletableFuture<?>[(int) Math.min(workers, total)];
    for (int i = 0; i < lanes.length; i++) {
      lanes[i] = CompletableFuture.runAsync(() -> {
        try {
          for (long n; (n = cursor.getAndIncrement()) < total; ) {
            int tx = x0 + (int) (n % width);
            int tz = z0 + (int) (n / width);
            if (missingOnly && hasTile(tx, tz)) continue;
            tile(tx, tz);
            int x = tx * PredictedTile.SIZE;
            int z = tz * PredictedTile.SIZE;
            long columns = (long) (Math.min(maxX, x + 255) - Math.max(minX, x) + 1)
                * (Math.min(maxZ, z + 255) - Math.max(minZ, z) + 1);
            progress.accept(columns);
          }
        } catch (RuntimeException failure) {
          cursor.set(total);
          throw failure;
        }
      }, jobs);
    }
    return CompletableFuture.allOf(lanes);
  }

  boolean hasTile(int tx, int tz) {
    return available.containsKey(key(tx, tz));
  }

  boolean hasMissingTile(int minX, int minZ, int maxX, int maxZ) {
    for (int tz = minZ; tz <= maxZ; tz++) {
      for (int tx = minX; tx <= maxX; tx++) {
        if (!hasTile(tx, tz)) return true;
      }
    }
    return false;
  }

  boolean hasAnyTile(int minX, int minZ, int maxX, int maxZ) {
    if ((long) (maxX - minX + 1) * (maxZ - minZ + 1) > available.size()) {
      return available.keySet().stream().anyMatch(pos -> {
        int tx = (int) (pos >> 32);
        int tz = (int) (long) pos;
        return tx >= minX && tx <= maxX && tz >= minZ && tz <= maxZ;
      });
    }
    for (int tz = minZ; tz <= maxZ; tz++) {
      for (int tx = minX; tx <= maxX; tx++) {
        if (hasTile(tx, tz)) return true;
      }
    }
    return false;
  }

  long coverageVersion() {
    return coverageVersion.get();
  }

  synchronized long cachedRevision(int minX, int minZ, int maxX, int maxZ) {
    long revision = 0;
    for (int tz = minZ; tz <= maxZ; tz++) {
      for (int tx = minX; tx <= maxX; tx++) {
        revision = Math.max(revision, available.getOrDefault(key(tx, tz), 0L));
      }
    }
    return revision;
  }

  synchronized void indexExistingTiles() {
    if (indexed) return;
    checkActive();
    if (Files.isDirectory(directory)) {
      try (var files = Files.find(directory, 2, (path, attrs) ->
          attrs.isRegularFile() && path.getFileName().toString().endsWith(".rwt"))) {
        files.forEach(path -> {
          String name = path.getFileName().toString();
          try {
            int tx = Integer.parseInt(path.getParent().getFileName().toString());
            int tz = Integer.parseInt(name.substring(0, name.length() - 4));
            available.putIfAbsent(key(tx, tz), 0L);
          } catch (NumberFormatException ignored) {
            // This file does not follow the prediction tile naming scheme.
          }
        });
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }
    indexed = true;
    coverageVersion.incrementAndGet();
  }

  private static long key(int tx, int tz) {
    return ((long) tx << 32) | Integer.toUnsignedLong(tz);
  }

  /** 只读取完整的已发布瓦片，缺失、损坏或仍在写入时返回空。 */
  PredictedTile readExisting(int tx, int tz) {
    long key = key(tx, tz);
    synchronized (this) {
      checkActive();
      PredictedTile cached = memory.get(key);
      if (cached != null) {
        return cached;
      }
    }
    Path file = directory.resolve(Integer.toString(tx)).resolve(tz + ".rwt");
    try {
      PredictedTile value = PredictedTile.load(file, fingerprint, tx, tz, biomeCount);
      synchronized (this) {
        checkActive();
        memory.putIfAbsent(key, value);
        if (memory.size() > 32) {
          memory.remove(memory.keySet().iterator().next());
        }
      }
      return value;
    } catch (IOException unreadable) {
      return null;
    }
  }

  PredictedTile tile(int tx, int tz) {
    long key = key(tx, tz);
    CompletableFuture<PredictedTile> future;
    boolean owner;
    synchronized (this) {
      checkActive();
      PredictedTile cached = memory.get(key);
      if (cached != null) {
        return cached;
      }
      future = pending.get(key);
      owner = future == null;
      if (owner) {
        future = new CompletableFuture<>();
        pending.put(key, future);
      }
    }
    if (!owner) {
      try {
        return future.get();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new CancellationException("Terrain prediction interrupted");
      } catch (ExecutionException failure) {
        throw new java.util.concurrent.CompletionException(failure.getCause());
      }
    }
    try {
      permits.acquire();
      try {
        checkActive();
        PredictedTile result = loadOrPredict(tx, tz);
        synchronized (this) {
          checkActive();
          memory.put(key, result);
          if (memory.size() > 32) {
            memory.remove(memory.keySet().iterator().next());
          }
        }
        future.complete(result);
        return result;
      } finally {
        permits.release();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      CancellationException cancelled = new CancellationException("Terrain prediction interrupted");
      future.completeExceptionally(cancelled);
      throw cancelled;
    } catch (RuntimeException | Error failure) {
      future.completeExceptionally(failure);
      throw failure;
    } finally {
      synchronized (this) {
        pending.remove(key, future);
      }
    }
  }

  private PredictedTile loadOrPredict(int tx, int tz) {
    Path file = directory.resolve(Integer.toString(tx)).resolve(tz + ".rwt");
    try {
      return PredictedTile.load(file, fingerprint, tx, tz, biomeCount);
    } catch (NoSuchFileException missing) {
    } catch (IOException invalid) {
      if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
        throw new UncheckedIOException(invalid);
      }
      LoggerFactory.getLogger("roadweaver").warn("重新生成损坏的预测瓦片 {}", file, invalid);
    }
    PredictedTile result = generator.predict(tx, tz);
    checkActive();
    try {
      result.save(file, fingerprint, tx, tz);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
    synchronized (this) {
      available.put(key(tx, tz), coverageVersion.incrementAndGet());
    }
    return result;
  }

  private void checkActive() {
    if (closed || Thread.currentThread().isInterrupted()) {
      throw new CancellationException("Terrain prediction session closed");
    }
  }

  @Override
  public synchronized void close() {
    closed = true;
    jobs.shutdownNow();
    memory.clear();
    for (var task : pending.values()) {
      task.cancel(false);
    }
  }
}
