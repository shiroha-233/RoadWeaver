package net.shiroha233.roadweaver.client.atlas;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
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
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Payload;
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Prepared;
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Version;
import net.shiroha233.roadweaver.map.atlas.AtlasCoverage;
import net.shiroha233.roadweaver.map.atlas.AtlasLod;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;
import net.shiroha233.roadweaver.network.platform.ClientNetBridge;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 调度地图分档请求和网格上传，并保留可绘制的地表直到替代瓦片就绪。 */
final class AtlasScene implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger("roadweaver");
  private static final AtomicInteger SEQUENCE = new AtomicInteger();
  private static final Vector4f WHITE = new Vector4f(1);
  private static final Vector3f NO_OFFSET = new Vector3f();
  private static final Matrix4f IDENTITY = new Matrix4f();
  private static final int MIB = 1 << 20;
  private static final int REFRESH_TICKS = 400;
  private static final int COVERAGE_REFRESH_TICKS = 100;
  private static final int SURFACE_REFRESH_TICKS = 20;
  private static final int RETRY_TICKS = 4;
  private static final int MAX_CACHED_REGIONS = 96;
  private static final int MAX_IDLE_SLOTS = 384;
  private static final int PREVIEW_REQUESTS = 12;
  private static final int DETAIL_REQUESTS = 8;
  private static final int OVERLAY_REQUESTS = 3;
  private static final int UPLOAD_WORDS = 6 * MIB / Integer.BYTES;
  private static final int UPLOAD_CHUNK_WORDS = MIB / Integer.BYTES;
  private static final int SEAM_GPU_RESERVE = MIB;
  private static final int COARSE_GPU_RESERVE = 12 * MIB;
  private static final int COARSE_CPU_RESERVE = 4 * MIB;

  static final class Slot {
    final AtlasTile.Key key;
    final Matrix4f modelView = new Matrix4f();
    final DynamicGpuData.Transform uniform =
        new DynamicGpuData.Transform(modelView, WHITE, NO_OFFSET, IDENTITY);
    final BitSet drawn = new BitSet();
    AtlasTile tile;
    AtlasCanvas.Draw draw;
    int[] sections;
    int[] coverage;
    float minY;
    float maxY;
    long gpuBytes;
    long decodedBytes;
    Version version;
    boolean empty;
    long next;
    long retryAt;
    int retryTicks = RETRY_TICKS;
    int wantedEpoch;
    int seq;
    long requestRevision;
    byte[][] parts;
    long responseRevision;
    int received;
    int wireBytes;
    Arrival arrival;
    Job job;
    Prepared ready;
    long readyBytes;
    AtlasCanvas.Draw uploading;
    int terrainOffset;
    int roadOffset;

    Slot(AtlasTile.Key key) {
      this.key = key;
    }

    boolean active() {
      return seq != 0 || arrival != null || job != null || ready != null;
    }

    boolean reusable() {
      return empty || tile != null;
    }

    DynamicGpuData.Transform transform(AtlasCamera camera, int w, int h) {
      camera.transform(modelView, key.minX(), key.minZ(), w, h);
      return uniform;
    }
  }

  private record Wanted(AtlasTile.Key key, CoverageSlot region) {}

  private record Frame(double x, double y, double z, double scale, double yaw, double pitch,
                       int width, int height, boolean roads, boolean places) {}

  private record Arrival(byte[][] parts, int bytes, Version cached, long revision) {}

  private static final class Job {
    final Arrival arrival;
    final int work;
    volatile boolean cancelled;

    Job(Arrival arrival, int work) {
      this.arrival = arrival;
      this.work = work;
    }
  }

  private static final class CoverageSlot {
    final AtlasCoverage.Key key;
    long[] mask;
    int seq;
    long next;

    CoverageSlot(AtlasCoverage.Key key) {
      this.key = key;
    }
  }

  private final Map<AtlasTile.Key, Slot> slots = new LinkedHashMap<>(64, .75f, true);
  private final Map<Integer, Slot> requests = new HashMap<>();
  private final Map<AtlasCoverage.Key, CoverageSlot> regions = new LinkedHashMap<>(16, .75f, true);
  private final Map<Integer, CoverageSlot> coverageRequests = new HashMap<>();
  private final List<Slot> visible = new ArrayList<>();
  private final List<Slot> arrivals = new ArrayList<>();
  private final List<Slot> ready = new ArrayList<>();
  private final AtlasCanvas canvas = new AtlasCanvas();
  private final AtlasTerrainSelection selection = new AtlasTerrainSelection();
  private final AtlasTileCache cache = new AtlasTileCache(32L * MIB);
  private final AtlasResidency decoded = new AtlasResidency(32L * MIB);
  private final AtlasResidency gpu = new AtlasResidency(96L * MIB);
  private final AtlasResidency previewWire = new AtlasResidency(MIB);
  private final AtlasResidency detailWire = new AtlasResidency(7L * MIB);
  private final AtlasResidency previewWork = new AtlasResidency(3L * MIB);
  private final AtlasResidency detailWork = new AtlasResidency(21L * MIB);
  private final ExecutorService previewMeshes = Executors.newSingleThreadExecutor(
      Thread.ofPlatform().name("RW-Atlas-Preview-Mesh").daemon().factory());
  private final ExecutorService detailMeshes = Executors.newFixedThreadPool(2,
      Thread.ofPlatform().name("RW-Atlas-Detail-Mesh-", 1).daemon().factory());
  private final AtlasMesh.Materials materials = new AtlasMesh.Materials();
  private final Matrix4f seamMatrix = new Matrix4f();
  private final DynamicGpuData.Transform seamTransform =
      new DynamicGpuData.Transform(seamMatrix, WHITE, NO_OFFSET, IDENTITY);
  private AtlasCanvas.Draw seamDraw;
  private long seamBytes;
  private List<Wanted> previews = List.of();
  private List<Wanted> details = List.of();
  private List<Wanted> overlays = List.of();
  private List<CoverageSlot> wantedRegions = List.of();
  private AtlasViewport viewport;
  private AtlasViewport.Bounds selectionBounds;
  private AtlasLod lod = AtlasLod.FOUR;
  private AtlasLod requestedLod;
  private Frame frame;
  private long viewportTick = -1;
  private long clock;
  private long refreshTick = -1;
  private int epoch;
  private boolean overlaysEnabled;
  private boolean selectionDirty;
  private boolean redraw;
  private boolean closed;

  void tick() {
    clock++;
    if (viewport == null) {
      return;
    }
    var pending = requests.values().iterator();
    while (pending.hasNext()) {
      Slot slot = pending.next();
      if (slot.next <= clock) {
        pending.remove();
        cancelNetwork(slot);
        retry(slot);
      }
    }
    pumpBuilds();
    requestTiles();
    tickCoverage();
    if (clock % 10 == 0) {
      trimHistory();
    }
  }

  private void requestTiles() {
    requestLane(previews, PREVIEW_REQUESTS);
    requestLane(overlays, OVERLAY_REQUESTS);
    requestLane(details, DETAIL_REQUESTS);
    if (clock % 2 == 0 && refreshTick != clock) {
      refreshTick = clock;
      refresh(previews, PREVIEW_REQUESTS);
      refresh(overlays, OVERLAY_REQUESTS);
      refresh(details, DETAIL_REQUESTS);
    }
  }

  private void requestLane(List<Wanted> lane, int limit) {
    if (lane.isEmpty()) {
      return;
    }
    int available = limit - inFlight(lane.getFirst().key);
    for (var item : lane) {
      if (available <= 0) {
        return;
      }
      Slot slot = slots.get(item.key);
      if (slot != null && (slot.active() || slot.reusable() || slot.retryAt > clock)) {
        continue;
      }
      if (!canRequest(item)) {
        continue;
      }
      if (slot == null) {
        slot = slots.computeIfAbsent(item.key, Slot::new);
        slot.wantedEpoch = epoch;
      }
      Payload payload = cache.payload(item.key);
      if (payload != null) {
        int bytes = AtlasTileCache.bytes(payload.parts());
        if (wire(slot).reserve(bytes)) {
          enqueue(slot, new Arrival(payload.parts(), bytes, payload.version(),
              payload.version().revision));
          available--;
        }
      } else {
        request(slot);
        available--;
      }
    }
  }

  private int inFlight(AtlasTile.Key key) {
    int count = 0;
    for (var slot : requests.values()) {
      if (sameLane(slot.key, key)) {
        count++;
      }
    }
    for (var slot : arrivals) {
      if (sameLane(slot.key, key)) {
        count++;
      }
    }
    return count;
  }

  private static boolean sameLane(AtlasTile.Key a, AtlasTile.Key b) {
    return preview(a) && preview(b) || a.overlay() && b.overlay()
        || a.lod() == AtlasLod.FULL && b.lod() == AtlasLod.FULL;
  }

  private boolean canRequest(Wanted item) {
    AtlasTile.Key key = item.key;
    long[] mask = item.region.mask;
    if (mask != null && !AtlasCoverage.contains(mask, key)) {
      return false;
    }
    if (!key.overlay() && key.lod() == AtlasLod.SIXTEEN) {
      return true;
    }
    Slot root = slots.get(key.atLod(AtlasLod.SIXTEEN));
    return root != null && (root.reusable() || root.retryTicks > RETRY_TICKS)
        && (mask != null || root.tile != null);
  }

  private void refresh(List<Wanted> lane, int limit) {
    if (lane.isEmpty() || inFlight(lane.getFirst().key) >= limit) {
      return;
    }
    Slot next = null;
    for (var item : lane) {
      Slot slot = slots.get(item.key);
      if (slot == null || slot.version == null || slot.active() || !slot.reusable()
          || slot.next > clock || slot.retryAt > clock || slot.empty && !canRequest(item)) {
        continue;
      }
      if (next == null || slot.next < next.next) {
        next = slot;
      }
    }
    if (next != null) {
      request(next);
    }
  }

  private void updateWanted(boolean wantOverlays) {
    epoch++;
    var activeRegions = new LinkedHashSet<CoverageSlot>();
    List<Wanted> coarse = new ArrayList<>();
    addWanted(coarse, activeRegions, AtlasLod.SIXTEEN, false);
    if (requestedLod == AtlasLod.EIGHT) {
      addWanted(coarse, activeRegions, AtlasLod.EIGHT, false);
    }
    if (requestedLod.ordinal() <= AtlasLod.FOUR.ordinal()) {
      addWanted(coarse, activeRegions, AtlasLod.FOUR, false);
    }
    previews = coarse;
    if (requestedLod == AtlasLod.FULL) {
      var fine = new ArrayList<Wanted>();
      addWanted(fine, activeRegions, AtlasLod.FULL, false);
      details = fine;
    } else {
      details = List.of();
    }
    if (wantOverlays) {
      var labels = new ArrayList<Wanted>();
      addWanted(labels, activeRegions, AtlasLod.EIGHT, true);
      overlays = labels;
    } else {
      overlays = List.of();
    }
    wantedRegions = List.copyOf(activeRegions);
    var history = regions.values().iterator();
    while (history.hasNext() && regions.size() > MAX_CACHED_REGIONS) {
      var region = history.next();
      if (region.seq == 0 && !activeRegions.contains(region)) {
        history.remove();
      }
    }
    cancelObsolete();
  }

  private void addWanted(List<Wanted> wanted, LinkedHashSet<CoverageSlot> activeRegions,
                         AtlasLod level, boolean overlay) {
    for (var key : viewport.requests(level, overlay)) {
      var region = regions.computeIfAbsent(AtlasCoverage.Key.at(key), CoverageSlot::new);
      activeRegions.add(region);
      wanted.add(new Wanted(key, region));
      var slot = slots.get(key);
      if (slot != null) {
        slot.wantedEpoch = epoch;
      }
    }
  }

  private boolean wanted(Slot slot) {
    return slot.wantedEpoch == epoch;
  }

  private void cancelObsolete() {
    var pending = requests.values().iterator();
    while (pending.hasNext()) {
      Slot slot = pending.next();
      if (!wanted(slot)) {
        pending.remove();
        cancelNetwork(slot);
      }
    }
    arrivals.removeIf(slot -> {
      if (wanted(slot)) {
        return false;
      }
      releaseArrival(slot);
      return true;
    });
    ready.removeIf(slot -> {
      if (wanted(slot)) {
        return false;
      }
      discardReady(slot);
      return true;
    });
    for (var slot : slots.values()) {
      if (!wanted(slot) && slot.job != null) {
        slot.job.cancelled = true;
      }
      if (slot.tile != null && (!viewport.includes(slot.key)
          || slot.key.overlay() && !overlaysEnabled)) {
        releaseResident(slot);
        selectionDirty = true;
      }
    }
  }

  private void tickCoverage() {
    coverageRequests.values().removeIf(region -> {
      if (region.next > clock) {
        return false;
      }
      region.seq = 0;
      return true;
    });
    if (coverageRequests.size() >= AtlasPackets.MAX_COVERAGE_REQUESTS) {
      return;
    }
    CoverageSlot refresh = null;
    for (var region : wantedRegions) {
      if (region.seq != 0 || region.next > clock) {
        continue;
      }
      if (region.mask == null) {
        requestCoverage(region);
        if (coverageRequests.size() >= AtlasPackets.MAX_COVERAGE_REQUESTS) {
          return;
        }
      } else if (refresh == null || region.next < refresh.next) {
        refresh = region;
      }
    }
    if (refresh != null && clock % 10 == 0) {
      requestCoverage(refresh);
    }
  }

  private void requestCoverage(CoverageSlot region) {
    region.seq = sequence();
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
        region.mask = coverage.mask();
        region.next = clock + COVERAGE_REFRESH_TICKS;
      }
    }
  }

  private static int sequence() {
    int next = SEQUENCE.incrementAndGet();
    return next == 0 ? SEQUENCE.incrementAndGet() : next;
  }

  private void request(Slot slot) {
    int seq = sequence();
    slot.seq = seq;
    slot.next = clock + 160;
    requests.put(seq, slot);
    slot.requestRevision = slot.version != null && slot.reusable()
        ? slot.version.revision : AtlasPackets.NO_REVISION;
    ClientNetBridge.requestAtlas(new AtlasPackets.Request(seq, slot.key, slot.requestRevision));
  }

  void accept(AtlasPackets.Part part) {
    Slot slot = requests.get(part.seq());
    if (slot == null) {
      return;
    }
    if (part.retry() || part.unchanged()) {
      requests.remove(slot.seq);
      resetRequest(slot);
      if (part.unchanged() && slot.version != null && slot.version.revision == slot.requestRevision
          && slot.reusable()) {
        validated(slot, slot.version);
      } else {
        retry(slot);
      }
      return;
    }
    if (slot.parts == null) {
      int bytes = 64 + part.count() * 32
          + (part.count() == 1 ? part.bytes().length : part.count() * AtlasPackets.PART);
      if (!wire(slot).reserve(bytes)) {
        requests.remove(slot.seq);
        cancelNetwork(slot);
        retry(slot);
        return;
      }
      slot.wireBytes = bytes;
      slot.parts = new byte[part.count()][];
      slot.responseRevision = part.revision();
    }
    if (slot.responseRevision != part.revision() || slot.parts.length != part.count()
        || slot.parts[part.index()] != null) {
      return;
    }
    slot.parts[part.index()] = part.bytes();
    if (++slot.received == slot.parts.length) {
      requests.remove(slot.seq);
      enqueue(slot, new Arrival(slot.parts, slot.wireBytes, null, slot.responseRevision));
      slot.wireBytes = 0;
      resetRequest(slot);
      pumpBuilds();
    }
  }

  private void cancelNetwork(Slot slot) {
    ClientNetBridge.cancelAtlas(new AtlasPackets.Cancel(slot.seq));
    resetRequest(slot);
  }

  private void resetRequest(Slot slot) {
    wire(slot).release(slot.wireBytes);
    slot.wireBytes = 0;
    slot.seq = 0;
    slot.parts = null;
    slot.received = 0;
  }

  private void enqueue(Slot slot, Arrival arrival) {
    slot.arrival = arrival;
    arrivals.add(slot);
  }

  private void releaseArrival(Slot slot) {
    wire(slot).release(slot.arrival.bytes());
    slot.arrival = null;
  }

  private void pumpBuilds() {
    pumpBuilds(true, false);
    pumpBuilds(false, true);
    pumpBuilds(false, false);
  }

  private void pumpBuilds(boolean coarse, boolean overlay) {
    var queue = arrivals.iterator();
    while (queue.hasNext()) {
      Slot slot = queue.next();
      if (preview(slot.key) != coarse || slot.key.overlay() != overlay) {
        continue;
      }
      int amount = coarse ? 2 * MIB : overlay ? 5 * MIB : 20 * MIB;
      if (!work(slot).reserve(amount)) {
        return;
      }
      var job = new Job(slot.arrival, amount);
      slot.arrival = null;
      queue.remove();
      slot.job = job;
      Version previous = slot.reusable() ? slot.version : null;
      var workers = coarse ? previewMeshes : detailMeshes;
      workers.execute(() -> prepare(slot, job, previous));
    }
  }

  private void prepare(Slot slot, Job job, Version previous) {
    var client = Minecraft.getInstance();
    var arrival = job.arrival;
    try {
      if (job.cancelled) {
        client.execute(() -> finish(slot, job, null, null));
        return;
      }
      Version cached = arrival.cached();
      long checksum = cached == null ? checksum(arrival.parts()) : cached.checksum;
      if (previous != null && checksum == previous.checksum) {
        client.execute(() -> finish(slot, job, null, previous));
        return;
      }
      AtlasTile tile;
      int decodedLimit = slot.key.overlay() ? 3 * MIB : 4 * MIB;
      try (var in = AtlasTileCache.open(arrival.parts())) {
        tile = AtlasTile.read(slot.key, in, decodedLimit);
        if (in.read() != -1) {
          throw new IOException("地图瓦片包含多余数据");
        }
      }
      if (job.cancelled) {
        client.execute(() -> finish(slot, job, null, null));
        return;
      }
      int maxWords = (preview(slot.key) ? MIB : 6 * MIB) / Integer.BYTES;
      var mesh = AtlasMesh.build(tile, materials, maxWords);
      Arrays.fill(tile.details, null);
      var version = cached == null ? new Version(arrival.revision(), checksum, tile.awaitingSurface)
          : cached;
      var data = new Prepared(version, tile, mesh, AtlasRoadMesh.build(tile));
      client.execute(() -> finish(slot, job, data, null));
    } catch (IOException | RuntimeException invalid) {
      LOG.debug("读取地图瓦片失败 {}", slot.key, invalid);
      client.execute(() -> finish(slot, job, null, null));
    }
  }

  private static long checksum(byte[][] parts) {
    var hash = new CRC32C();
    for (var bytes : parts) {
      hash.update(bytes);
    }
    return hash.getValue();
  }

  private void finish(Slot slot, Job job, Prepared data, Version unchanged) {
    var arrival = job.arrival;
    slot.job = null;
    work(slot).release(job.work);
    wire(slot).release(arrival.bytes());
    if (closed || job.cancelled || !wanted(slot)) {
      return;
    }
    if (unchanged != null) {
      unchanged.revision = arrival.revision();
      cache.remember(slot.key, unchanged, arrival.parts());
      validated(slot, unchanged);
    } else if (data != null && work(slot).reserve(data.uploadBytes() + data.decodedBytes())) {
      if (arrival.cached() == null) {
        validated(slot, data.version());
        cache.remember(slot.key, data.version(), arrival.parts());
      }
      slot.ready = data;
      slot.readyBytes = data.uploadBytes() + data.decodedBytes();
      ready.add(slot);
    } else {
      if (arrival.cached() != null) {
        cache.forget(slot.key);
      }
      retry(slot);
    }
    pumpBuilds();
  }

  private static boolean preview(AtlasTile.Key key) {
    return key.lod() != AtlasLod.FULL && !key.overlay();
  }

  private AtlasResidency wire(Slot slot) {
    return preview(slot.key) ? previewWire : detailWire;
  }

  private AtlasResidency work(Slot slot) {
    return preview(slot.key) ? previewWork : detailWork;
  }

  private void retry(Slot slot) {
    slot.next = slot.retryAt = clock + slot.retryTicks;
    slot.retryTicks = Math.min(slot.retryTicks * 2, 80);
  }

  private void validated(Slot slot, Version version) {
    slot.retryTicks = RETRY_TICKS;
    slot.retryAt = 0;
    int interval = version.awaitingSurface ? SURFACE_REFRESH_TICKS : REFRESH_TICKS;
    version.refreshAt = clock + interval;
    slot.next = version.refreshAt;
  }

  void render(GuiGraphicsExtractor graphics, Minecraft mc, AtlasCamera camera, int width,
      int height, int bottom, boolean roads, boolean places, int minY, int maxY, float partial) {
    int tw = mc.getWindow().getWidth(), th = mc.getWindow().getHeight();
    if (tw < 1 || th < 1 || width < 1 || height < 1) {
      return;
    }
    AtlasLod nextLod = camera.currentLod(lod, width, height);
    boolean resized = canvas.resize(tw, th);
    boolean pipelinesChanged = canvas.updatePipelines();
    AtlasLod want = camera.requestLod(nextLod, width, height, System.nanoTime());
    boolean wantOverlays = roads || places;
    if (viewportTick != clock || nextLod != lod || want != requestedLod
        || wantOverlays != overlaysEnabled) {
      var footprint = AtlasViewport.of(camera, width, height, minY, maxY);
      if (nextLod != lod || want != requestedLod || !footprint.equals(viewport)
          || wantOverlays != overlaysEnabled) {
        var bounds = footprint.bounds(AtlasTile.SIZE);
        selectionDirty |= nextLod != lod || !bounds.equals(selectionBounds)
            || frame != null && (frame.pitch == Math.PI / 2) != camera.overhead;
        selectionBounds = bounds;
        lod = nextLod;
        requestedLod = want;
        viewport = footprint;
        overlaysEnabled = wantOverlays;
        updateWanted(wantOverlays);
        requestTiles();
        tickCoverage();
      }
      viewportTick = clock;
    }
    uploadReady();
    var next = new Frame(camera.x, camera.y, camera.z, camera.scale, camera.angle(),
        camera.tilt(), width, height, roads, places);
    if (selectionDirty) {
      rebuildSelection(camera.overhead);
      redraw = true;
    }
    if (resized || pipelinesChanged || redraw || !next.equals(frame)) {
      visible.clear();
      for (var slot : slots.values()) {
        if (slot.tile != null && (slot.key.overlay() || !slot.drawn.isEmpty())
            && onScreen(slot, camera, width, height)) {
          visible.add(slot);
        }
      }
      if (seamDraw != null) {
        int x = selection.originX();
        int z = selection.originZ();
        camera.transform(seamMatrix, x, z, width, height);
      }
      canvas.draw(visible, camera, width, height, roads, seamDraw, seamTransform);
      redraw = false;
      frame = next;
    }
    pumpBuilds();
    canvas.blit(graphics, mc, camera, width, height, bottom, partial);
  }

  private void rebuildSelection(boolean overhead) {
    selection.update(viewport, lod, slots.values());
    for (var slot : slots.values()) {
      if (slot.tile != null && !slot.key.overlay() && !wanted(slot) && slot.drawn.isEmpty()) {
        releaseResident(slot);
      }
    }
    releaseSeams();
    if (!overhead) {
      buildSeams();
    }
    selectionDirty = false;
  }

  private void buildSeams() {
    var mesh = selection.seams();
    int length = mesh.data.size();
    long bytes = (long) length * Integer.BYTES;
    if (length == 0 || !gpu.reserve(bytes)) {
      return;
    }
    seamBytes = bytes;
    try {
      seamDraw = AtlasCanvas.allocate(length, mesh.faceCount(), 0);
      AtlasCanvas.upload(seamDraw.terrain(), mesh.data.elements(), 0, length);
    } catch (RuntimeException failed) {
      releaseSeams();
      LOG.debug("上传地图接缝失败", failed);
    }
  }

  private void releaseSeams() {
    if (seamDraw != null) {
      seamDraw.close();
      seamDraw = null;
    }
    gpu.release(seamBytes);
    seamBytes = 0;
  }

  private void uploadReady() {
    int remaining = UPLOAD_WORDS;
    remaining = uploadLane(remaining, true, false);
    remaining = uploadLane(remaining, false, true);
    uploadLane(remaining, false, false);
  }

  private int uploadLane(int remaining, boolean coarse, boolean overlay) {
    int uploads = 0;
    var pending = ready.iterator();
    while (pending.hasNext() && uploads < 8 && remaining >= AtlasRoadMesh.WORDS_PER_LINE) {
      Slot slot = pending.next();
      if (preview(slot.key) != coarse || slot.key.overlay() != overlay) {
        continue;
      }
      Prepared data = slot.ready;
      try {
        if (!allocate(slot, data)) {
          discardReady(slot);
          pending.remove();
          slot.retryAt = clock + SURFACE_REFRESH_TICKS * 2;
          continue;
        }
        int terrain = Math.min(data.mesh().words().length - slot.terrainOffset,
            Math.min(UPLOAD_CHUNK_WORDS, remaining) / AtlasMesh.WORDS_PER_FACE
                * AtlasMesh.WORDS_PER_FACE);
        int roads = Math.min(data.roads().length - slot.roadOffset,
            (remaining - terrain) / AtlasRoadMesh.WORDS_PER_LINE * AtlasRoadMesh.WORDS_PER_LINE);
        AtlasCanvas.upload(slot.uploading.terrain(), data.mesh().words(), slot.terrainOffset,
            terrain);
        AtlasCanvas.upload(slot.uploading.roads(), data.roads(), slot.roadOffset, roads);
        slot.terrainOffset += terrain;
        slot.roadOffset += roads;
        remaining -= terrain + roads;
        uploads++;
        if (slot.terrainOffset == data.mesh().words().length
            && slot.roadOffset == data.roads().length) {
          install(slot, data);
          pending.remove();
        }
      } catch (RuntimeException failed) {
        LOG.debug("上传地图瓦片失败 {}", slot.key, failed);
        discardReady(slot);
        pending.remove();
        retry(slot);
      }
    }
    return remaining;
  }

  private boolean allocate(Slot slot, Prepared data) {
    if (slot.uploading != null) {
      return true;
    }
    long bytes = data.uploadBytes(), cpuBytes = data.decodedBytes();
    long gpuReserve = SEAM_GPU_RESERVE + (preview(slot.key) ? 0 : COARSE_GPU_RESERVE);
    long cpuReserve = preview(slot.key) ? 0 : COARSE_CPU_RESERVE;
    if (!gpu.fits(bytes + gpuReserve) || !decoded.fits(cpuBytes + cpuReserve)) {
      return false;
    }
    gpu.reserve(bytes);
    decoded.reserve(cpuBytes);
    try {
      slot.uploading = AtlasCanvas.allocate(data.mesh().words().length,
          data.mesh().opaqueFaces(), data.roads().length);
      return true;
    } catch (RuntimeException failure) {
      gpu.release(bytes);
      decoded.release(cpuBytes);
      throw failure;
    }
  }

  private void install(Slot slot, Prepared data) {
    releaseResident(slot);
    slot.draw = slot.uploading;
    slot.uploading = null;
    slot.gpuBytes = data.uploadBytes();
    slot.decodedBytes = data.decodedBytes();
    slot.minY = data.mesh().minY();
    slot.maxY = data.mesh().maxY();
    slot.sections = data.mesh().sections();
    slot.coverage = data.mesh().coverage();
    slot.empty = !data.mesh().drawable();
    slot.tile = slot.empty ? null : data.tile();
    slot.version = data.version();
    slot.next = data.version().refreshAt;
    discardReady(slot);
    selectionDirty = true;
    redraw = true;
  }

  private void discardReady(Slot slot) {
    if (slot.uploading != null) {
      gpu.release(slot.ready.uploadBytes());
      decoded.release(slot.ready.decodedBytes());
      slot.uploading.close();
      slot.uploading = null;
    }
    work(slot).release(slot.readyBytes);
    slot.ready = null;
    slot.readyBytes = 0;
    slot.terrainOffset = 0;
    slot.roadOffset = 0;
  }

  private void releaseResident(Slot slot) {
    if (slot.draw != null) {
      slot.draw.close();
      slot.draw = null;
    }
    gpu.release(slot.gpuBytes);
    decoded.release(slot.decodedBytes);
    slot.gpuBytes = 0;
    slot.decodedBytes = 0;
    slot.tile = null;
    slot.sections = null;
    slot.coverage = null;
    slot.drawn.clear();
  }

  private static boolean onScreen(Slot slot, AtlasCamera camera, int width, int height) {
    return camera.onScreen(slot.key.minX(), slot.key.minZ(), slot.key.span(), slot.minY,
        slot.maxY, width, height);
  }

  AtlasTile at(int x, int z) {
    if (Math.abs((long) x) > 30_000_000 || Math.abs((long) z) > 30_000_000) {
      return null;
    }
    return selection.at(x, z);
  }

  void forEachMarker(Consumer<AtlasTile.Marker> sink) {
    for (Slot slot : visible) {
      if (slot.key.overlay() && slot.tile != null) {
        slot.tile.markers.forEach(sink);
      }
    }
  }

  void forEachRoadNear(AtlasCamera camera, int width, int height, double x, double y,
                       Consumer<AtlasTile.Line> sink) {
    for (Slot slot : visible) {
      if (!slot.key.overlay() || slot.tile == null) {
        continue;
      }
      double span = slot.key.span();
      double cx = slot.key.minX() + span * .5;
      double cz = slot.key.minZ() + span * .5;
      double size = camera.scale * (span * .75 + 1) + 8;
      double heightRange = size * Math.sin(camera.tilt())
          + camera.scale * (slot.maxY - slot.minY) * .5 * Math.cos(camera.tilt());
      if (Math.abs(camera.screenX(cx, cz, width) - x) <= size
          && Math.abs(camera.screenY(cx, (slot.minY + slot.maxY) * .5, cz, height) - y)
              <= heightRange) {
        slot.tile.roads.forEach(sink);
      }
    }
  }

  private void trimHistory() {
    int offscreen = 0;
    for (Slot slot : slots.values()) {
      if (!wanted(slot) && !slot.active() && slot.tile == null) {
        offscreen++;
      }
    }
    var history = slots.values().iterator();
    while (history.hasNext() && offscreen > MAX_IDLE_SLOTS) {
      var slot = history.next();
      if (!wanted(slot) && !slot.active() && slot.tile == null) {
        history.remove();
        offscreen--;
      }
    }
  }

  @Override
  public void close() {
    closed = true;
    for (var slot : requests.values()) {
      if (Minecraft.getInstance().getConnection() != null) {
        cancelNetwork(slot);
      } else {
        resetRequest(slot);
      }
    }
    for (var slot : slots.values()) {
      if (slot.job != null) {
        slot.job.cancelled = true;
        slot.job = null;
      }
      releaseResident(slot);
    }
    previewMeshes.shutdownNow();
    detailMeshes.shutdownNow();
    releaseSeams();
    ready.forEach(this::discardReady);
    ready.clear();
    arrivals.forEach(this::releaseArrival);
    arrivals.clear();
    canvas.close();
    slots.clear();
    cache.clear();
    requests.clear();
    regions.clear();
    coverageRequests.clear();
    visible.clear();
  }
}

