package net.shiroha233.roadweaver.map.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.api.RoadChangeListener;
import net.shiroha233.roadweaver.persistence.api.RoadChangeNotifier;
import net.shiroha233.roadweaver.util.FileStorageIO;
import net.shiroha233.roadweaver.util.StripedLocks;
import net.shiroha233.roadweaver.util.WorldRootPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 主世界地图生命周期、分区存储与服务端真实区块捕获队列。 */
public final class AtlasWorld {
  private static final Logger LOG = LoggerFactory.getLogger("roadweaver");
  private static final int LEGACY_MAGIC = 0x52575331;
  private static final int MAGIC = 0x52575332;
  private static final Map<ServerLevel, AtlasWorld> WORLDS = new IdentityHashMap<>();
  private static final Map<Path, ExplorationIndex> CLOSING = new HashMap<>();
  private static final ThreadPoolExecutor WRITER = new ThreadPoolExecutor(
      0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
      Thread.ofPlatform().name("RW-Atlas-Writer").factory());
  private static final AtomicInteger PENDING_CAPTURES = new AtomicInteger();

  static {
    RoadChangeNotifier.addListener(new RoadChanges());
  }

  private final ServerLevel level;
  private final Path root;
  final ExplorationIndex exploration;
  final SampleCatalog samples;
  final AtlasLodStore lod;
  final AreaRevisions surfaceRevisions = new AreaRevisions();
  final AreaRevisions roadRevisions = new AreaRevisions();
  final AtlasRequests.Versions versions = new AtlasRequests.Versions();
  final Map<ServerPlayer, Integer> pendingTeleports = new HashMap<>();
  private final Cache<Long, SurfaceSnapshot> surfaces = CacheBuilder.newBuilder()
      .maximumWeight(64L << 20)
      .weigher((Long key, SurfaceSnapshot snapshot) -> snapshot.cacheWeight())
      .build();
  private final Set<Long> observed = ConcurrentHashMap.newKeySet();
  private final LinkedHashSet<Long> dirty = new LinkedHashSet<>();
  private final LinkedHashSet<Long> coarseDirty = new LinkedHashSet<>();
  private final CaptureBudget copies = new CaptureBudget();
  private final AtomicBoolean flushing = new AtomicBoolean();
  private volatile boolean closed;

  private AtlasWorld(ServerLevel level) {
    this.level = level;
    root = WorldRootPaths.root(level).resolve("data/roadweaver/atlas/v1/minecraft/overworld");
    ExplorationIndex previous = CLOSING.remove(root);
    exploration = previous == null ? new ExplorationIndex(root.resolve("players")) : previous;
    samples = new SampleCatalog(level);
    lod = new AtlasLodStore(this, root);
  }

  /** 初始化地图会话，并在服务端线程导入旧存档的结构数据。 */
  public static void start(ServerLevel level) {
    synchronized (AtlasWorld.class) {
      WORLDS.computeIfAbsent(level, AtlasWorld::new);
    }
    var provider = WorldDataProvider.getInstance();
    provider.getStructureLocations(level);
    provider.getStructureConnections(level);
  }

  static synchronized AtlasWorld find(ServerLevel level) {
    return WORLDS.get(level);
  }

  ServerLevel level() {
    return level;
  }

  /** 登记实际发给玩家的区块，并按预算安排地图快照。 */
  public static void sent(ServerPlayer player, ServerLevel level, LevelChunk chunk) {
    if (level.dimension() == Level.OVERWORLD) {
      AtlasWorld world = find(level);
      if (world == null) {
        return;
      }
      var pos = chunk.getPos();
      world.exploration.record(player.getUUID(), pos.x(), pos.z());
      if (world.observed.add(pos.pack())) {
        world.dirty.add(pos.pack());
        world.coarseDirty.add(pos.pack());
        world.surfaceRevisions.change(pos.x(), pos.z());
      }
    }
  }

  /** 登记世界方块变化。相邻瓦片读取共享边界，因此也会看到版本变化。 */
  public static void changed(ServerLevel level, BlockPos pos) {
    if (level.dimension() == Level.OVERWORLD) {
      AtlasWorld world = find(level);
      if (world == null) {
        return;
      }
      int x = pos.getX();
      int z = pos.getZ();
      world.markDirty(x >> 4, z >> 4);
      if ((x & 15) == 0 || (x & 15) == 15) {
        world.markDirty(((x & 15) == 0 ? x - 1 : x + 1) >> 4, z >> 4);
      }
      if ((z & 15) == 0 || (z & 15) == 15) {
        world.markDirty(x >> 4, ((z & 15) == 0 ? z - 1 : z + 1) >> 4);
      }
    }
  }

  private void markDirty(int cx, int cz) {
    long key = ChunkPos.pack(cx, cz);
    if (observed.contains(key)) {
      dirty.add(key);
      coarseDirty.add(key);
    }
  }

  /** 在正常卸载入口使用同一份服务端快照预算。 */
  public static void unload(ServerLevel level, LevelChunk chunk) {
    if (level.dimension() == Level.OVERWORLD) {
      AtlasWorld world = find(level);
      if (world != null) {
        ChunkPos pos = chunk.getPos();
        long key = pos.pack();
        if (world.observed.remove(key)) {
          world.surfaceRevisions.change(pos.x(), pos.z());
        }
        if (world.dirty.remove(key)) {
          world.tryCapture(chunk, level.getServer().getTickCount());
        }
        if (world.coarseDirty.remove(key) && world.lod.canOffer(key)) {
          world.captureCoarse(chunk);
        }
      }
    }
  }

  /** 只从已经加载的区块复制地图数据。 */
  public static void tick(ServerLevel level) {
    AtlasWorld world = find(level);
    if (world == null) {
      return;
    }
    int tick = level.getServer().getTickCount();
    AtlasRequests.tick(level);
    long start = System.nanoTime();
    for (int i = 0; i < 8 && !world.coarseDirty.isEmpty() && world.lod.hasQueueSpace()
        && System.nanoTime() - start < 750_000; i++) {
      long key = world.coarseDirty.removeFirst();
      var chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
      if (chunk != null && !world.captureCoarse(chunk)) {
        world.coarseDirty.addFirst(key);
        break;
      }
    }
    if (tick % 4 == 0) {
      world.lod.flush();
    }
    if (tick % 20 == 0 && world.flushing.compareAndSet(false, true)) {
      WRITER.execute(() -> {
        try {
          world.exploration.flush();
        } finally {
          world.flushing.set(false);
        }
      });
    }
    while (!world.dirty.isEmpty() && world.copies.available(tick, PENDING_CAPTURES.get())) {
      long key = world.dirty.removeFirst();
      var chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
      if (chunk != null) {
        world.tryCapture(chunk, tick);
      }
    }
  }

  private boolean captureCoarse(LevelChunk chunk) {
    try {
      var summary = AtlasLodStore.capture(chunk);
      return summary == null || lod.offer(chunk.getPos(), summary);
    } catch (RuntimeException failure) {
      LOG.debug("复制地图粗地表失败 {}", chunk.getPos(), failure);
      return true;
    }
  }

  static final class CaptureBudget {
    private int tick;
    private int count;
    private long elapsed;

    boolean available(int currentTick, int pending) {
      if (tick != currentTick) {
        tick = currentTick;
        count = 0;
        elapsed = 0;
      }
      return count < 8 && elapsed < 2_000_000L && pending < 16;
    }

    void spent(long nanos) {
      count++;
      elapsed += nanos;
    }
  }

  private void tryCapture(LevelChunk chunk, int tick) {
    int pending = PENDING_CAPTURES.get();
    if (closed || !copies.available(tick, pending)) {
      return;
    }
    while (!PENDING_CAPTURES.compareAndSet(pending, pending + 1)) {
      pending = PENDING_CAPTURES.get();
      if (!copies.available(tick, pending)) {
        return;
      }
    }
    var pos = chunk.getPos();
    long start = System.nanoTime();
    try {
      var input = SurfaceSnapshot.Input.copy(chunk);
      WRITER.execute(() -> writeSurface(pos, input));
    } catch (RuntimeException failure) {
      PENDING_CAPTURES.decrementAndGet();
      LOG.warn("复制地图地表失败 {}", pos, failure);
      if (observed.contains(pos.pack())) {
        dirty.add(pos.pack());
      }
    } finally {
      copies.spent(System.nanoTime() - start);
    }
  }

  private void writeSurface(ChunkPos pos, SurfaceSnapshot.Input input) {
    try {
      SurfaceSnapshot snapshot = SurfaceSnapshot.capture(input);
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(bytes)))) {
        out.writeInt(MAGIC);
        out.writeInt(pos.x());
        out.writeInt(pos.z());
        snapshot.writeStored(out);
      }
      Path path = surfacePath(pos.x(), pos.z());
      synchronized (StripedLocks.lockForPath(path)) {
        FileStorageIO.writeBytesAtomic(path, bytes.toByteArray());
        publishSurface(root, pos, snapshot);
      }
      lod.backfill(pos, snapshot);
    } catch (IOException | RuntimeException failure) {
      LOG.warn("保存地表快照失败 {}", pos, failure);
      if (!closed) {
        level.getServer().execute(() -> {
          if (observed.contains(pos.pack())) {
            dirty.add(pos.pack());
          }
        });
      }
    } finally {
      PENDING_CAPTURES.decrementAndGet();
    }
  }

  static synchronized void publishCoarse(Path root, int x, int z) {
    for (AtlasWorld world : WORLDS.values()) {
      if (world.lod.sameRoot(root)) {
        world.lod.changed(x, z);
      }
    }
  }

  private static synchronized void publishSurface(
      Path root, ChunkPos pos, SurfaceSnapshot snapshot) {
    for (AtlasWorld world : WORLDS.values()) {
      if (world.root.equals(root)) {
        world.surfaces.put(pos.pack(), snapshot);
        world.surfaceRevisions.change(pos.x(), pos.z());
      }
    }
  }

  private static synchronized Collection<AtlasWorld> currentWorlds() {
    return List.copyOf(WORLDS.values());
  }

  long explored(UUID player, int chunkX, int chunkZ) {
    int width = AtlasTile.CHUNKS + 2;
    return exploration.mask(player, chunkX - 1, chunkZ - 1, width);
  }

  long surfaceRevision(long explored, int chunkX, int chunkZ) {
    int width = AtlasTile.CHUNKS + 2;
    return surfaceRevisions.atMask(explored, chunkX - 1, chunkZ - 1, width);
  }

  boolean permitsSurface(UUID player, int cx, int cz) {
    try {
      return exploration.permits(player, cx, cz);
    } catch (IOException invalid) {
      LOG.debug("读取地图探索记录失败 {},{}", cx, cz, invalid);
      return false;
    }
  }

  boolean isObserved(int cx, int cz) {
    return observed.contains(ChunkPos.pack(cx, cz));
  }

  SurfaceSnapshot readExploredSurface(int cx, int cz, boolean detail) {
    try {
      long key = ChunkPos.pack(cx, cz);
      SurfaceSnapshot cached = surfaces.getIfPresent(key);
      if (cached != null) { return cached; }
      Path path = surfacePath(cx, cz);
      synchronized (StripedLocks.lockForPath(path)) {
        cached = surfaces.getIfPresent(key);
        if (cached != null) { return cached; }
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(
            Files.newInputStream(path))))) {
          int magic = in.readInt();
          if ((magic != MAGIC && magic != LEGACY_MAGIC)
              || in.readInt() != cx || in.readInt() != cz) {
            return null;
          }
          var value = SurfaceSnapshot.readStored(in, detail, magic == MAGIC);
          if (detail) {
            if (in.read() != -1) { return null; }
            surfaces.put(key, value);
          }
          return value;
        }
      }
    } catch (NoSuchFileException missing) {
      return null;
    } catch (IOException invalid) {
      LOG.debug("读取地表快照失败 {},{}", cx, cz, invalid);
      return null;
    }
  }

  Path surfacePath(int cx, int cz) {
    return root.resolve("surface").resolve((cx >> 5) + "." + (cz >> 5))
        .resolve(((cx & 31) + (cz & 31) * 32) + ".rws");
  }

  /** 将已复制的工作留给后台顺序写入，未捕获区域在下次到访时补齐。 */
  public static synchronized void close(ServerLevel level) {
    AtlasWorld world = WORLDS.remove(level);
    if (world != null) {
      AtlasRequests.close(level);
      world.closed = true;
      world.lod.close();
      world.dirty.clear();
      world.coarseDirty.clear();
      world.observed.clear();
      world.surfaces.invalidateAll();
      CLOSING.put(world.root, world.exploration);
      WRITER.execute(() -> finishClosing(world.root, world.exploration));
    }
  }

  private static void finishClosing(Path root, ExplorationIndex exploration) {
    try {
      exploration.flush();
    } finally {
      synchronized (AtlasWorld.class) {
        CLOSING.remove(root, exploration);
      }
    }
  }

  private static final class RoadChanges implements RoadChangeListener {
    @Override
    public void onChunksChanged(ServerLevel level, Collection<Long> chunkKeys) {
      AtlasWorld world = find(level);
      if (world != null) {
        for (long key : chunkKeys) {
          int x = (int) (key >> 32);
          int z = (int) key;
          world.roadRevisions.change((x - 1) >> 2, (z - 1) >> 2, (x + 1) >> 2, (z + 1) >> 2);
        }
      }
    }

    @Override
    public void onPlansInvalidated(ServerLevel level) {
      AtlasWorld world = find(level);
      if (world != null) {
        world.roadRevisions.invalidate();
      }
    }

    @Override
    public void onLevelCleared(ServerLevel level) {
      onPlansInvalidated(level);
    }

    @Override
    public void onAllCleared() {
      for (AtlasWorld world : currentWorlds()) {
        world.roadRevisions.invalidate();
      }
    }
  }
}

