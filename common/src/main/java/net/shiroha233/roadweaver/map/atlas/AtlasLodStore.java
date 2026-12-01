package net.shiroha233.roadweaver.map.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.util.FileStorageIO;
import net.shiroha233.roadweaver.util.StripedLocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 保存按区块对齐的地图粗采样，并在后台补齐旧的实景快照。 */
final class AtlasLodStore {
  private static final Logger LOG = LoggerFactory.getLogger("roadweaver");
  private static final int MAGIC = 0x52574c31;
  private static final int PAGE_SIZE = 32;
  private static final int CHUNKS_PER_PAGE = PAGE_SIZE * PAGE_SIZE;
  private static final int SAMPLES = 21;
  private static final int PENDING_LIMIT = 256;
  private static final int MAX_MIGRATIONS = 24;
  private static final int MIGRATION_BATCH = 64;
  private static final ThreadPoolExecutor WRITES = new ThreadPoolExecutor(
      0, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
      Thread.ofPlatform().name("RW-Atlas-Lod-Writer").factory());
  private static final ThreadPoolExecutor MIGRATIONS = new ThreadPoolExecutor(
      0, 1, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_MIGRATIONS),
      Thread.ofPlatform().daemon().name("RW-Atlas-Lod-Migrate").factory());
  private static final Cache<Path, Page> PAGES = CacheBuilder.newBuilder()
      .maximumWeight(24L << 20).weigher((Path path, Page page) -> page.bytes()).build();
  private static final Page EMPTY = new Page(new long[CHUNKS_PER_PAGE][], false, 0);

  private record Region(int x, int z) {
    static Region atChunk(int x, int z) {
      return new Region(x >> 5, z >> 5);
    }
  }

  private record Page(long[][] chunks, boolean migrated, int count) {
    int bytes() {
      return 16 + chunks.length * Long.BYTES + count * (16 + SAMPLES * Long.BYTES);
    }
  }

  private record View(Region region, Page page, BitSet allowed) {}

  private record Capture(long[] columns, boolean fallback) {}

  private final Path root;
  private final AtlasWorld world;
  private final AreaRevisions revisions = new AreaRevisions();
  private final Map<Long, Capture> pending = new LinkedHashMap<>();
  private final Set<Region> migrating = ConcurrentHashMap.newKeySet();
  private boolean writing;
  private volatile boolean closed;

  AtlasLodStore(AtlasWorld world, Path root) {
    this.world = world;
    this.root = root.resolve("lod");
  }

  static long[] capture(LevelChunk chunk) {
    if (!chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE)
        || !chunk.hasPrimedHeightmap(Heightmap.Types.OCEAN_FLOOR)) {
      return null;
    }
    var pos = new BlockPos.MutableBlockPos();
    long[] samples = new long[SAMPLES];
    int minX = chunk.getPos().x() << 4, minZ = chunk.getPos().z() << 4;
    for (int z = 0; z < 4; z++) {
      for (int x = 0; x < 4; x++) {
        int sx = 2 + x * 4, sz = 2 + z * 4;
        int y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, sx, sz);
        pos.set(minX + sx, y, minZ + sz);
        var state = chunk.getBlockState(pos);
        boolean fluid = !state.getFluidState().isEmpty();
        int floor = fluid ? chunk.getHeight(Heightmap.Types.OCEAN_FLOOR, sx, sz) + 1 : y + 1;
        int color = 0xff000000 | state.getMapColor(EmptyBlockGetter.INSTANCE, pos).col;
        samples[x + z * 4] = pack(floor, y + 1, color);
      }
    }
    summarize(samples);
    return samples;
  }

  static long[] fromSnapshot(SurfaceSnapshot snapshot) {
    long[] samples = new long[SAMPLES];
    for (int z = 0; z < 4; z++) {
      for (int x = 0; x < 4; x++) {
        int source = 2 + x * 4 + (2 + z * 4) * 16;
        samples[x + z * 4] =
            pack(snapshot.floor[source], snapshot.top[source], snapshot.colors[source]);
      }
    }
    summarize(samples);
    return samples;
  }

  private static void summarize(long[] data) {
    for (int z = 0; z < 2; z++) {
      for (int x = 0; x < 2; x++) {
        data[16 + x + z * 2] = average(data, x * 2 + z * 8, 4);
      }
    }
    data[20] = average(data, 16, 2);
  }

  private static long average(long[] data, int start, int row) {
    long a = data[start], b = data[start + 1], c = data[start + row], d = data[start + row + 1];
    int floor = Math.floorDiv(floor(a) + floor(b) + floor(c) + floor(d), 4);
    int level = Math.floorDiv(top(a) + top(b) + top(c) + top(d), 4);
    int rgb = ((color(a) & 0x00fcfcfc) + (color(b) & 0x00fcfcfc)
        + (color(c) & 0x00fcfcfc) + (color(d) & 0x00fcfcfc)) >>> 2;
    return pack(floor, level, 0xff000000 | rgb);
  }

  private static long pack(int floor, int surface, int color) {
    return (long) color << 32 | (long) (surface & 0xffff) << 16 | floor & 0xffffL;
  }

  private static short floor(long sample) {
    return (short) sample;
  }

  private static short top(long sample) {
    return (short) (sample >>> 16);
  }

  private static int color(long sample) {
    return (int) (sample >>> 32);
  }

  private static int chunkIndex(int x, int z) {
    return (x & 31) + (z & 31) * PAGE_SIZE;
  }

  static int sampleIndex(int x, int z, AtlasLod lod) {
    return switch (lod) {
      case FOUR -> ((x & 15) >> 2) + ((z & 15) >> 2) * 4;
      case EIGHT -> 16 + ((x & 15) >> 3) + ((z & 15) >> 3) * 2;
      case SIXTEEN -> 20;
      default -> throw new IllegalArgumentException("粗地表不包含全精度数据");
    };
  }

  synchronized boolean hasQueueSpace() {
    return !closed && pending.size() < PENDING_LIMIT;
  }

  synchronized boolean canOffer(long key) {
    return !closed && (pending.size() < PENDING_LIMIT || pending.containsKey(key));
  }

  synchronized boolean offer(ChunkPos pos, long[] samples) {
    long key = pos.pack();
    if (!canOffer(key)) {
      return false;
    }
    pending.put(key, new Capture(samples, false));
    return true;
  }

  synchronized void backfill(ChunkPos pos, SurfaceSnapshot snapshot) {
    if (pending.size() >= PENDING_LIMIT || pending.containsKey(pos.pack())) {
      return;
    }
    Region region = Region.atChunk(pos.x(), pos.z());
    Page cached = PAGES.getIfPresent(path(region));
    if (cached == null || cached.chunks[chunkIndex(pos.x(), pos.z())] == null) {
      pending.put(pos.pack(), new Capture(fromSnapshot(snapshot), true));
      if (closed) {
        flush();
      }
    }
  }

  synchronized void flush() {
    if ((!writing || closed) && !pending.isEmpty()) {
      writing = true;
      var batch = new LinkedHashMap<>(pending);
      pending.clear();
      WRITES.execute(() -> saveBatch(batch));
    }
  }

  private void saveBatch(Map<Long, Capture> batch) {
    var pages = new LinkedHashMap<Region, Map<Integer, Capture>>();
    batch.forEach((key, data) -> {
      int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
      pages.computeIfAbsent(Region.atChunk(x, z), unused -> new HashMap<>())
          .put(chunkIndex(x, z), data);
    });
    try {
      for (var entry : pages.entrySet()) {
        save(entry.getKey(), entry.getValue(), false);
      }
    } finally {
      synchronized (this) {
        writing = false;
        if (closed) {
          flush();
        }
      }
    }
  }

  synchronized void close() {
    closed = true;
    flush();
  }

  long revision(AtlasTile.Key key) {
    int step = key.lod().step();
    return revisions.at((key.minX() - step) >> 9, (key.minZ() - step) >> 9,
        (key.minX() + key.span() + step - 1) >> 9, (key.minZ() + key.span() + step - 1) >> 9);
  }

  void changed(int x, int z) {
    revisions.change(x, z);
  }

  void fill(AtlasTile tile, UUID player) {
    var key = tile.key;
    int step = key.lod().step();
    int x0 = key.minX() + step / 2, z0 = key.minZ() + step / 2;
    var views = new HashMap<Region, View>();
    View view = null;
    for (int z = -1; z <= AtlasTile.SIZE; z++) {
      int wz = z0 + z * step, cz = wz >> 4;
      for (int x = -1; x <= AtlasTile.SIZE; x++) {
        int wx = x0 + x * step, cx = wx >> 4;
        if (view == null || view.region.x != cx >> 5 || view.region.z != cz >> 5) {
          view = views.computeIfAbsent(Region.atChunk(cx, cz), region -> view(player, region));
        }
        int index = chunkIndex(cx, cz);
        if (!view.allowed.get(index)) {
          continue;
        }
        long[] columns = view.page.chunks[index];
        if (columns == null) {
          tile.awaitingSurface |= !view.page.migrated || world.isObserved(cx, cz);
          continue;
        }
        long sample = columns[sampleIndex(wx, wz, key.lod())];
        tile.set(AtlasTile.index(x, z), floor(sample), top(sample), color(sample),
            AtlasTile.EXPLORED, step);
      }
    }
  }

  private View view(UUID player, Region region) {
    BitSet allowed = world.exploration.regionMask(player, region.x, region.z);
    if (allowed.isEmpty()) {
      return new View(region, EMPTY, allowed);
    }
    Page page = page(region);
    if (!page.migrated && !closed && migrating.size() < MAX_MIGRATIONS && migrating.add(region)) {
      try {
        MIGRATIONS.execute(() -> migrate(region, allowed));
      } catch (RejectedExecutionException ignored) {
        migrating.remove(region);
      }
    }
    return new View(region, page, allowed);
  }

  private void migrate(Region region, BitSet priority) {
    try {
      if (closed) {
        return;
      }
      Page existing = page(region);
      var additions = new HashMap<Integer, Capture>();
      int x = region.x << 5, z = region.z << 5;
      Path folder = world.surfacePath(x, z).getParent();
      if (Files.isDirectory(folder)) {
        for (int index = priority.nextSetBit(0); index >= 0 && !closed;
            index = priority.nextSetBit(index + 1)) {
          readLegacy(region, existing, additions, x, z, index);
        }
        if (!additions.isEmpty() && !closed) {
          save(region, additions, false);
          additions.clear();
        }
        try (var files = Files.newDirectoryStream(folder, "*.rws")) {
          for (Path file : files) {
            if (closed) {
              return;
            }
            int index = surfaceIndex(file.getFileName().toString());
            if (index >= 0 && !priority.get(index)) {
              readLegacy(region, existing, additions, x, z, index);
            }
          }
        }
      }
      if (!closed) {
        save(region, additions, true);
      }
    } catch (IOException invalid) {
      LOG.debug("回填地图粗地表页失败 {}", path(region), invalid);
    } finally {
      migrating.remove(region);
    }
  }

  private void readLegacy(Region region, Page existing, Map<Integer, Capture> additions,
                          int x, int z, int index) {
    if (existing.chunks[index] != null) {
      return;
    }
    var snapshot = world.readExploredSurface(x + index % PAGE_SIZE, z + index / PAGE_SIZE, false);
    if (snapshot != null) {
      additions.put(index, new Capture(fromSnapshot(snapshot), true));
      if (additions.size() >= MIGRATION_BATCH) {
        save(region, additions, false);
        additions.clear();
      }
    }
  }

  private static int surfaceIndex(String file) {
    try {
      int index = Integer.parseInt(file.substring(0, file.length() - 4));
      return index >= 0 && index < CHUNKS_PER_PAGE ? index : -1;
    } catch (NumberFormatException invalid) {
      return -1;
    }
  }

  private Page page(Region region) {
    Path path = path(region);
    var cached = PAGES.getIfPresent(path);
    if (cached != null) {
      return cached;
    }
    synchronized (StripedLocks.lockForPath(path)) {
      return PAGES.asMap().computeIfAbsent(path, unused -> read(path, region));
    }
  }

  private static Page read(Path path, Region region) {
    try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
      if (in.readInt() != MAGIC || in.readInt() != region.x || in.readInt() != region.z) {
        throw new IOException("无效粗地表页");
      }
      boolean migrated = in.readBoolean();
      int count = AtlasTile.count(in, CHUNKS_PER_PAGE);
      long[][] data = new long[CHUNKS_PER_PAGE][];
      for (int i = 0; i < count; i++) {
        int index = in.readUnsignedShort();
        if (index >= data.length || data[index] != null) {
          throw new IOException("无效粗地表区块索引");
        }
        long[] columns = new long[SAMPLES];
        for (int n = 0; n < columns.length; n++) {
          columns[n] = in.readLong();
        }
        data[index] = columns;
      }
      if (in.read() != -1) {
        throw new IOException("粗地表页包含多余数据");
      }
      return new Page(data, migrated, count);
    } catch (NoSuchFileException absent) {
      return EMPTY;
    } catch (IOException invalid) {
      LOG.debug("读取地图粗地表页失败 {}", path, invalid);
      return EMPTY;
    }
  }

  private void save(Region region, Map<Integer, Capture> updates, boolean migrated) {
    Path path = path(region);
    synchronized (StripedLocks.lockForPath(path)) {
      Page old = page(region);
      var columns = old.chunks.clone();
      int count = old.count;
      for (var entry : updates.entrySet()) {
        int index = entry.getKey();
        if (columns[index] == null) {
          count++;
        } else if (entry.getValue().fallback || Arrays.equals(columns[index],
            entry.getValue().columns)) {
          continue;
        }
        columns[index] = entry.getValue().columns;
      }
      if (count == old.count && (!migrated || old.migrated)
          && Arrays.equals(columns, old.chunks)) {
        return;
      }
      Page page = new Page(columns, migrated || old.migrated, count);
      try {
        FileStorageIO.writeBytesAtomic(path, encode(region, page));
      } catch (IOException failure) {
        LOG.debug("保存地图粗地表页失败 {}", path, failure);
        return;
      }
      PAGES.put(path, page);
      AtlasWorld.publishCoarse(root, region.x, region.z);
    }
  }

  boolean sameRoot(Path path) {
    return root.equals(path);
  }

  private static byte[] encode(Region region, Page page) throws IOException {
    var bytes = new ByteArrayOutputStream(17 + page.count * (2 + SAMPLES * Long.BYTES));
    try (var out = new DataOutputStream(bytes)) {
      out.writeInt(MAGIC);
      out.writeInt(region.x);
      out.writeInt(region.z);
      out.writeBoolean(page.migrated);
      out.writeInt(page.count);
      for (int index = 0; index < page.chunks.length; index++) {
        long[] data = page.chunks[index];
        if (data != null) {
          out.writeShort(index);
          for (long sample : data) {
            out.writeLong(sample);
          }
        }
      }
    }
    return bytes.toByteArray();
  }

  private Path path(Region region) {
    return root.resolve(region.x + "." + region.z + ".rwl");
  }
}

