package net.shiroha233.roadweaver.client.atlas;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.CRC32C;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.DynamicGpuData;
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Prepared;
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Version;
import net.shiroha233.roadweaver.map.atlas.AtlasCoverage;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;
import net.shiroha233.roadweaver.network.platform.ClientNetBridge;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.LoggerFactory;

/** 固定分辨率地图的视口请求、后台网格与客户端资源生命周期。 */
final class AtlasScene implements AutoCloseable {
  private static final AtomicInteger SEQUENCE = new AtomicInteger();
  private static final Vector4f WHITE = new Vector4f(1);
  private static final Vector3f NO_OFFSET = new Vector3f();
  private static final Matrix4f IDENTITY = new Matrix4f();
  private static final int REFRESH_TICKS = 400;
  private static final int SURFACE_REFRESH_TICKS = 20;
  private static final int RETRY_TICKS = 4;
  private static final int FIRST_TILES_WITHOUT_COVERAGE = 4;
  private static final int MAX_IN_PROGRESS = 32;
  private static final int MAX_LOCAL_WORK = MAX_IN_PROGRESS - AtlasPackets.MAX_TILE_REQUESTS;
  private static final int MAX_CACHED_REGIONS = 96;
  private static final int MAX_OFFSCREEN_TILES = 384;
  private static final long CACHED_PAYLOAD_BYTES = 128L << 20;
  private static final long CACHED_MESH_BYTES = 96L << 20;
  private static final int UPLOAD_BYTES_PER_FRAME = 6 << 20;
  private static final long GPU_HISTORY_BYTES = 96L << 20;
  private static final long READY_BYTES = 48L << 20;

  static final class Slot {
    final AtlasTile.Key key;
    final Matrix4f modelView = new Matrix4f();
    final DynamicGpuData.Transform uniform = new DynamicGpuData.Transform(modelView, WHITE, NO_OFFSET, IDENTITY);
    final List<AtlasCanvas.Draw> geometry = new ArrayList<>(1);
    Prepared ready;
    boolean loaded;
    boolean preparing;
    boolean empty;
    float minY;
    float maxY;
    Version version;
    boolean resident;
    long retryAt;
    int terrainOffset;
    int roadOffset;
    long next;
    int seq;
    int retryTicks = RETRY_TICKS;
    byte[][] parts;
    long responseRevision;
    long requestRevision;
    int received;

    Slot(AtlasTile.Key key) { this.key = key; }

    boolean active() { return seq != 0 || preparing || ready != null; }

    DynamicGpuData.Transform transform(AtlasCamera camera, int w, int h) {
      camera.transform(modelView, key.minX(), key.minZ(), w, h);
      return uniform;
    }

    void releaseGeometry() {
      geometry.forEach(AtlasCanvas.Draw::close);
      geometry.clear();
      resident = false;
    }
  }

  private record Wanted(AtlasTile.Key key, CoverageSlot region) {}
  private record Frame(double x, double y, double z, double scale, double yaw, double pitch,
                       int width, int height, boolean roads) {}

  private static final class CoverageSlot {
    final AtlasCoverage.Key key;
    long[] mask;
    int seq;
    long next;

    CoverageSlot(AtlasCoverage.Key key) { this.key = key; }
  }

  private final Map<AtlasTile.Key, Slot> slots = new LinkedHashMap<>(64, .75f, true);
  private final AtlasTileCache cache = new AtlasTileCache(CACHED_PAYLOAD_BYTES, CACHED_MESH_BYTES);
  private final Map<Integer, Slot> requests = new HashMap<>();
  private final Map<AtlasCoverage.Key, CoverageSlot> regions = new LinkedHashMap<>(16, .75f, true);
  private final Map<Integer, CoverageSlot> coverageRequests = new HashMap<>();
  private final List<Slot> readyUploads = new ArrayList<>();
  private final List<Slot> visible = new ArrayList<>();
  private final List<Slot> batch = new ArrayList<>();
  private final AtlasCanvas canvas = new AtlasCanvas();
  private final AtlasResidency<Slot> gpu =
      new AtlasResidency<>(GPU_HISTORY_BYTES, 512, Slot::releaseGeometry);
  private final ExecutorService meshes = Executors.newFixedThreadPool(
      Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4),
      Thread.ofPlatform().name("RW-Atlas-Mesh-", 1).daemon().factory());
  private final AtlasMesh.Materials materials = new AtlasMesh.Materials();
  private AtlasViewport viewport;
  private List<Wanted> wanted = List.of();
  private List<CoverageSlot> wantedRegions = List.of();
  private int cacheCursor;
  private int wantedCursor;
  private int preparing;
  private long readyBytes;
  private long retryWantedAt = Long.MAX_VALUE;
  private long refreshTick = -1;
  private Frame frame;
  private long viewportTick = -1;
  private boolean redraw;
  private long clock;
  private boolean closed;

  void tick() {
    clock++;
    if (viewport == null) {
      return;
    }
    requests.values().removeIf(s -> {
      if (s.next > clock) { return false; }
      s.seq = 0;
      s.parts = null;
      restartWanted();
      return true;
    });
    if (retryWantedAt <= clock) { restartWanted(); }
    requestTiles();
    tickCoverage();
    if (clock % 10 == 0) { trimHistory(); }
  }

  private void requestTiles() {
    restoreCachedTiles();
    if (workQueueFull()) { return; }
    if (requests.size() < AtlasPackets.MAX_TILE_REQUESTS && clock % 2 == 0 && refreshTick != clock) {
      refreshTick = clock;
      refreshTile();
    }
    while (wantedCursor < cacheCursor && !workQueueFull()
        && requests.size() < AtlasPackets.MAX_TILE_REQUESTS) {
      var tile = wanted.get(wantedCursor++);
      var key = tile.key();
      Slot s = slots.get(key);
      if (s != null && (s.active() || reusable(s))) { continue; }
      long[] mask = tile.region().mask;
      // The first screenful starts with the tiles nearest the center while coverage is in flight.
      boolean probe = mask == null && wantedCursor <= FIRST_TILES_WITHOUT_COVERAGE;
      if (!probe && (mask == null || !AtlasCoverage.contains(mask, key))) { continue; }
      if (s == null) { s = slots.computeIfAbsent(key, Slot::new); }
      if (s.retryAt > clock) {
        retryWantedAt = Math.min(retryWantedAt, s.retryAt);
      } else {
        request(s);
      }
    }
  }

  private void restoreCachedTiles() {
    // Leave room for local restores even when all network request slots are in use.
    while (cacheCursor < wanted.size() && preparing + readyUploads.size() < MAX_LOCAL_WORK
        && readyBytes < READY_BYTES) {
      var key = wanted.get(cacheCursor++).key();
      Slot slot = slots.get(key);
      if (slot != null && (slot.active() || reusable(slot))) { continue; }
      Prepared mesh = cache.mesh(key);
      if (mesh != null) {
        queueUpload(slots.computeIfAbsent(key, Slot::new), mesh);
      } else {
        var payload = cache.payload(key);
        if (payload != null) {
          prepare(slots.computeIfAbsent(key, Slot::new), payload.parts(), payload.version(),
              payload.version().revision);
        }
      }
    }
  }

  private void refreshTile() {
    Slot refresh = null;
    for (var tile : wanted) {
      Slot s = slots.get(tile.key());
      if (s == null || !s.loaded || s.active() || s.next > clock || !reusable(s)) {
        continue;
      }
      if (s.version.awaitingSurface) {
        request(s);
        return;
      }
      long[] mask = tile.region().mask;
      if (s.empty && (mask == null || !AtlasCoverage.contains(mask, tile.key()))) { continue; }
      if (refresh == null || s.next < refresh.next) { refresh = s; }
    }
    if (refresh != null && wantedCursor >= wanted.size()) { request(refresh); }
  }

  private boolean workQueueFull() {
    return requests.size() + preparing + readyUploads.size() >= MAX_IN_PROGRESS
        || readyBytes >= READY_BYTES;
  }

  private boolean reusable(Slot slot) {
    return slot.empty || slot.resident;
  }

  private void restartWanted() {
    wantedCursor = 0;
    retryWantedAt = Long.MAX_VALUE;
  }

  private void updateWanted() {
    var keys = viewport.requests();
    List<Wanted> tiles = new ArrayList<>(keys.size());
    var activeRegions = new LinkedHashSet<CoverageSlot>();
    for (var key : keys) {
      var region = regions.computeIfAbsent(AtlasCoverage.Key.at(key), CoverageSlot::new);
      tiles.add(new Wanted(key, region));
      activeRegions.add(region);
    }
    wanted = tiles;
    cacheCursor = 0;
    restartWanted();
    wantedRegions = List.copyOf(activeRegions);
    var history = regions.values().iterator();
    while (regions.size() > MAX_CACHED_REGIONS && history.hasNext()) {
      var region = history.next();
      if (region.seq == 0 && !activeRegions.contains(region)) { history.remove(); }
    }
  }

  private void tickCoverage() {
    coverageRequests.values().removeIf(region -> {
      if (region.next > clock) { return false; }
      region.seq = 0;
      return true;
    });
    if (coverageRequests.size() >= AtlasPackets.MAX_COVERAGE_REQUESTS) { return; }
    CoverageSlot refresh = null;
    for (var region : wantedRegions) {
      if (region.seq != 0 || region.next > clock) { continue; }
      if (region.mask == null) {
        requestCoverage(region);
        if (coverageRequests.size() >= AtlasPackets.MAX_COVERAGE_REQUESTS) { return; }
      } else if (refresh == null || region.next < refresh.next) {
        refresh = region;
      }
    }
    if (refresh != null && clock % 10 == 0) { requestCoverage(refresh); }
  }

  private void requestCoverage(CoverageSlot region) {
    region.seq = SEQUENCE.incrementAndGet();
    region.next = clock + 100;
    coverageRequests.put(region.seq, region);
    ClientNetBridge.requestAtlasCoverage(new AtlasPackets.CoverageRequest(region.seq, region.key));
  }

  void accept(AtlasPackets.Coverage coverage) {
    var region = coverageRequests.remove(coverage.seq());
    if (region != null) {
      region.seq = 0;
      if (coverage.retry()) {
        region.next = clock + 10;
      } else {
        if (!Arrays.equals(region.mask, coverage.mask())) { restartWanted(); }
        region.mask = coverage.mask();
        region.next = clock + REFRESH_TICKS;
      }
    }
  }

  private void request(Slot s) {
    int seq = SEQUENCE.incrementAndGet();
    s.seq = seq;
    s.next = clock + 160;
    s.parts = null;
    s.received = 0;
    requests.put(seq, s);
    s.requestRevision = s.version != null && reusable(s)
        ? s.version.revision : AtlasPackets.NO_REVISION;
    ClientNetBridge.requestAtlas(new AtlasPackets.Request(seq, s.key, s.requestRevision));
  }

  void accept(AtlasPackets.Part part) {
    int seq = part.seq();
    Slot s = requests.get(seq);
    if (s == null) { return; }
    if (part.retry()) {
      releaseRequest(s);
      retry(s);
      return;
    }
    if (part.unchanged()) {
      releaseRequest(s);
      if (s.version != null && s.version.revision == s.requestRevision) {
        validated(s);
        if (!reusable(s)) {
          restartRestore();
        }
      } else {
        retry(s);
      }
      return;
    }
    if (s.parts == null) {
      s.parts = new byte[part.count()][];
      s.responseRevision = part.revision();
    }
    if (s.responseRevision != part.revision() || s.parts.length != part.count()
        || s.parts[part.index()] != null) {
      return;
    }
    s.parts[part.index()] = part.bytes();
    if (++s.received != s.parts.length) { return; }
    byte[][] chunks = s.parts;
    releaseRequest(s);
    prepare(s, chunks, null, s.responseRevision);
  }

  private void releaseRequest(Slot s) {
    requests.remove(s.seq);
    s.seq = 0;
    s.parts = null;
  }

  private void prepare(Slot s, byte[][] chunks, Version cached, long revision) {
    s.preparing = true;
    preparing++;
    var mc = Minecraft.getInstance();
    Version previous = cached == null && reusable(s) ? s.version : null;
    meshes.execute(() -> {
      try {
        CRC32C hash = cached == null ? new CRC32C() : null;
        if (hash != null) {
          for (byte[] bytes : chunks) {
            hash.update(bytes);
          }
        }
        long checksum = hash == null ? cached.checksum : hash.getValue();
        if (previous != null && checksum == previous.checksum) {
          mc.execute(() -> {
            if (finishPreparing(s)) {
              previous.revision = revision;
              cache.rememberPayload(s.key, previous, chunks);
              validated(s);
              if (!reusable(s)) {
                restartRestore();
              }
            }
          });
          return;
        }
        AtlasTile tile;
        try (var in = AtlasTileCache.open(chunks)) {
          tile = AtlasTile.read(s.key, in);
          if (in.read() != -1) { throw new IOException("Trailing map data"); }
        }
        AtlasMesh mesh = AtlasMesh.build(tile, materials);
        Arrays.fill(tile.details, null);
        int[] roads = AtlasRoadMesh.build(tile);
        Version version = cached == null ? new Version(revision, checksum, tile.awaitingSurface)
            : cached;
        Prepared data = new Prepared(version, mesh.drawable() ? tile : null, mesh, roads);
        mc.execute(() -> {
          if (!finishPreparing(s)) { return; }
          if (viewport.includes(s.key)) {
            queueUpload(s, data);
          } else {
            replaceVersion(s, version);
          }
          if (cached == null) {
            validated(s);
            cache.remember(s.key, data, chunks);
          } else {
            cache.rememberMesh(s.key, data);
          }
        });
      } catch (IOException | RuntimeException invalid) {
        LoggerFactory.getLogger("roadweaver").debug("读取地图响应失败", invalid);
        mc.execute(() -> {
          if (!finishPreparing(s)) { return; }
          if (cached != null) { cache.forget(s.key); }
          retry(s);
        });
      }
    });
  }

  private boolean finishPreparing(Slot s) {
    if (closed) { return false; }
    s.preparing = false;
    preparing--;
    return true;
  }

  private void queueUpload(Slot s, Prepared data) {
    replaceVersion(s, data.version());
    s.next = s.version.refreshAt;
    s.ready = data;
    s.terrainOffset = 0;
    s.roadOffset = 0;
    readyBytes += data.uploadBytes();
    readyUploads.add(s);
  }

  private void replaceVersion(Slot slot, Version version) {
    if (slot.version != null && slot.version.checksum != version.checksum) {
      if (slot.resident) {
        redraw = true;
        gpu.remove(slot.key);
      }
      slot.empty = false;
    }
    slot.version = version;
  }

  private void restartRestore() {
    cacheCursor = 0;
    restartWanted();
  }

  private void retry(Slot s) {
    s.next = s.retryAt = clock + s.retryTicks;
    s.retryTicks = Math.min(s.retryTicks * 2, 80);
    restartWanted();
  }

  private void validated(Slot s) {
    s.retryTicks = RETRY_TICKS;
    s.retryAt = 0;
    s.next = clock + (s.version.awaitingSurface ? SURFACE_REFRESH_TICKS : REFRESH_TICKS);
    s.version.refreshAt = s.next;
  }

  void render(GuiGraphicsExtractor graphics, Minecraft mc, AtlasCamera camera, int width,
              int height, boolean roads, int minY, int maxY) {
    int tw = mc.getWindow().getWidth();
    int th = mc.getWindow().getHeight();
    if (tw < 1 || th < 1 || width < 1 || height < 1) {
      return;
    }
    var next = new Frame(camera.x, camera.y, camera.z, camera.scale, camera.angle(),
        camera.tilt(), width, height, roads);
    boolean cameraChanged = !next.equals(frame);
    boolean resized = canvas.resize(tw, th);
    if (viewport == null || viewportTick != clock) {
      var footprint = AtlasViewport.of(camera, width, height, minY, maxY);
      if (!footprint.equals(viewport)) {
        viewport = footprint;
        updateWanted();
        gpu.trim(viewport::includes);
      }
      viewportTick = clock;
    }
    restoreCachedTiles();
    uploadReady(camera, width, height);
    if (cameraChanged || resized || redraw) {
      visible.clear();
      batch.clear();
      gpu.forEach(slot -> {
        if (onScreen(slot, camera, width, height)) {
          batch.add(slot);
          visible.add(slot);
        }
      });
      canvas.draw(batch, camera, width, height, roads, true);
      canvas.composite();
      redraw = false;
      frame = next;
    } else if (!batch.isEmpty()) {
      visible.addAll(batch);
      canvas.draw(batch, camera, width, height, roads, false);
      canvas.composite();
    }
    batch.clear();
    requestTiles();
    canvas.blit(graphics, width, height);
  }

  private void uploadReady(AtlasCamera camera, int width, int height) {
    int remaining = UPLOAD_BYTES_PER_FRAME / Integer.BYTES;
    int uploads = 0;
    var pending = readyUploads.iterator();
    while (pending.hasNext() && uploads < 6 && remaining >= AtlasRoadMesh.WORDS_PER_LINE) {
      Slot slot = pending.next();
      var data = slot.ready;
      var mesh = data.mesh();
      slot.minY = mesh.minY();
      slot.maxY = mesh.maxY();
      if (data.uploadBytes() > 0 && !viewport.includes(slot.key)) {
        slot.releaseGeometry();
        clearReady(slot, data);
        pending.remove();
        restartRestore();
        continue;
      }
      int faces = AtlasMesh.WORDS_PER_FACE;
      int segments = AtlasRoadMesh.WORDS_PER_LINE;
      int terrain = Math.min(mesh.words().length - slot.terrainOffset, remaining / faces * faces);
      int roads = Math.min(data.roads().length - slot.roadOffset,
          (remaining - terrain) / segments * segments);
      if (terrain + roads > 0) {
        slot.geometry.add(upload(slot, data, terrain, roads));
        slot.terrainOffset += terrain;
        slot.roadOffset += roads;
        remaining -= terrain + roads;
        uploads++;
      }
      if (slot.terrainOffset == mesh.words().length && slot.roadOffset == data.roads().length) {
        clearReady(slot, data);
        pending.remove();
        slot.loaded = true;
        slot.empty = !mesh.drawable();
        if (!slot.empty) {
          slot.resident = true;
          gpu.add(slot.key, slot, data.uploadBytes());
          if (onScreen(slot, camera, width, height)) {
            batch.add(slot);
          }
        }
      }
    }
    if (uploads > 0) {
      gpu.trim(viewport::includes);
    }
  }

  private static AtlasCanvas.Draw upload(Slot slot, Prepared data, int terrain, int roads) {
    var mesh = data.mesh();
    int firstFace = slot.terrainOffset / AtlasMesh.WORDS_PER_FACE;
    int faces = terrain / AtlasMesh.WORDS_PER_FACE;
    int opaque = Math.clamp(mesh.opaqueFaces() - firstFace, 0, faces);
    GpuBuffer buffer = AtlasCanvas.upload(
        "RoadWeaver terrain", mesh.words(), slot.terrainOffset, terrain);
    try {
      GpuBuffer roadBuffer = AtlasCanvas.upload(
          "RoadWeaver roads", data.roads(), slot.roadOffset, roads);
      return new AtlasCanvas.Draw(buffer, faces, opaque,
          roadBuffer, roads / AtlasRoadMesh.WORDS_PER_LINE);
    } catch (RuntimeException failure) {
      if (buffer != null) {
        buffer.close();
      }
      throw failure;
    }
  }

  private void clearReady(Slot slot, Prepared data) {
    readyBytes -= data.uploadBytes();
    slot.ready = null;
  }

  private static boolean onScreen(Slot slot, AtlasCamera camera, int width, int height) {
    return camera.onScreen(slot.key.minX(), slot.key.minZ(), AtlasTile.SIZE, slot.minY,
        slot.maxY, width, height);
  }

  AtlasTile at(int x, int z) {
    if (Math.abs((long) x) > 30_000_000 || Math.abs((long) z) > 30_000_000) {
      return null;
    }
    var key = AtlasTile.Key.at(x, z);
    Slot slot = slots.get(key);
    return slot == null || slot.empty ? null : cache.columns(key);
  }

  void forEachMarker(Consumer<AtlasTile.Marker> sink) {
    for (Slot slot : visible) {
      var data = cache.overlays(slot.key);
      if (data != null && slot.resident) {
        data.markers().forEach(sink);
      }
    }
  }

  void forEachRoadNear(AtlasCamera camera, int width, int height, double x, double y,
                       Consumer<AtlasTile.Line> sink) {
    for (Slot slot : visible) {
      double cx = slot.key.minX() + AtlasTile.SIZE * .5;
      double cz = slot.key.minZ() + AtlasTile.SIZE * .5;
      double size = camera.scale * (AtlasTile.SIZE * .75 + 1) + 8;
      double heightRange = size * Math.sin(camera.tilt())
          + camera.scale * (slot.maxY - slot.minY) * .5 * Math.cos(camera.tilt());
      if (Math.abs(camera.screenX(cx, cz, width) - x) > size
          || Math.abs(camera.screenY(cx, (slot.minY + slot.maxY) * .5, cz, height) - y)
              > heightRange) {
        continue;
      }
      var data = cache.overlays(slot.key);
      if (data != null && slot.resident) {
        data.roads().forEach(sink);
      }
    }
  }

  private void trimHistory() {
    int offscreen = 0;
    for (Slot slot : slots.values()) {
      if (!slot.active() && !slot.resident && !viewport.includes(slot.key)) {
        offscreen++;
      }
    }
    var iterator = slots.values().iterator();
    while (iterator.hasNext() && offscreen > MAX_OFFSCREEN_TILES) {
      Slot slot = iterator.next();
      if (!slot.active() && !slot.resident && !viewport.includes(slot.key)) {
        iterator.remove();
        offscreen--;
      }
    }
  }

  @Override
  public void close() {
    closed = true;
    meshes.shutdownNow();
    gpu.clear();
    canvas.close();
    slots.clear();
    cache.clear();
    requests.clear();
    regions.clear();
    coverageRequests.clear();
    readyUploads.forEach(Slot::releaseGeometry);
    readyUploads.clear();
    visible.clear();
    batch.clear();
  }
}

