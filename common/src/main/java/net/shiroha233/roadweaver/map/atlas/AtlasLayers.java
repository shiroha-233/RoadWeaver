package net.shiroha233.roadweaver.map.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.map.data.MapConnectionCollector;
import net.shiroha233.roadweaver.persistence.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.chunk.RoadFootprint;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.PlanningUtils;

/** 按个人探索权限合成地表、路段和结构的空间视图。 */
final class AtlasLayers {
  private static final Cache<RoadData, RoadView> ROAD_LINES =
      CacheBuilder.newBuilder().weakKeys().maximumSize(512).build();

  private record RoadView(List<AtlasTile.Line> lines, Iterable<Long> legacyChunks) {}

  static long[] coverage(AtlasWorld world, UUID player, AtlasCoverage.Key key) {
    AtlasCoverage coverage = new AtlasCoverage(key);
    world.samples.addCoverage(coverage);
    if (coverage.isFull()) { return coverage.mask; }
    world.exploration.addCoverage(player, coverage);
    int minX = key.minX(), minZ = key.minZ();
    overlays(world, player, minX, minZ, AtlasCoverage.SIZE, (info, source) -> {
      BlockPos pos = info.pos();
      coverage.addArea(pos.getX(), pos.getZ(), pos.getX(), pos.getZ());
    }, (line, drape) -> addCoverage(coverage, line.x(), line.z(), line.bx(), line.bz()));
    return coverage.mask;
  }

  private static void addCoverage(AtlasCoverage coverage, int ax, int az, int bx, int bz) {
    coverage.addArea(Math.min(ax, bx) - 1, Math.min(az, bz) - 1,
        Math.max(ax, bx), Math.max(az, bz));
  }

  static AtlasTile read(AtlasWorld world, UUID player, AtlasTile.Key key, long explored,
                        BooleanSupplier cancelled) {
    AtlasTile tile = new AtlasTile(key);
    if (key.lod() != AtlasLod.FULL) {
      world.lod.fill(tile, player);
    }
    if (cancelled.getAsBoolean()) {
      return tile;
    }
    world.samples.fill(tile);
    if (key.lod() == AtlasLod.FULL) {
      addExplored(world, tile, explored, cancelled);
    }
    if (key.overlay() && !cancelled.getAsBoolean()) {
      addOverlays(world, player, tile);
    }
    return tile;
  }

  private static void addOverlays(AtlasWorld world, UUID player, AtlasTile tile) {
    var key = tile.key;
    overlays(world, player, key.minX(), key.minZ(), key.span(), (info, source) -> {
      if (tile.markers.size() >= 4096) {
        return;
      }
      BlockPos pos = info.pos();
      boolean manual = source == StructureFileStorage.SOURCE_MANUAL;
      tile.markers.add(new AtlasTile.Marker(pos.getX(), markerHeight(tile, info, manual),
          pos.getZ(), info.structureId() == null ? "unknown" : info.structureId(),
          manual ? "manual" : "predicted"));
    }, (line, drape) -> addSegment(tile, line, drape));
  }

  static boolean hasVisibleMarker(AtlasWorld world, UUID player, BlockPos target) {
    final var structures = StructureFileStorage.getStructureSnapshot(world.level());
    for (StructureInfo info : structures.locations().structureInfos()) {
      if (info != null && info.pos() != null && info.pos().getX() == target.getX()
          && info.pos().getZ() == target.getZ() && AtlasTile.Marker.showsIcon(info.structureId())) {
        final var visibility = new Visibility(structures.sources(),
            (x, z) -> world.permitsSurface(player, x, z));
        return visibility.endpoint(PlanningUtils.pos2dKey(target));
      }
    }
    return false;
  }

  private static void overlays(AtlasWorld world, UUID player, int minX, int minZ, int size,
      BiConsumer<StructureInfo, Integer> marker, BiConsumer<AtlasTile.Line, Boolean> segment) {
    var level = world.level();
    int maxX = minX + size;
    int maxZ = minZ + size;
    var structures = StructureFileStorage.getStructureSnapshot(level);
    var visibility = new Visibility(structures.sources(),
        (x, z) -> world.permitsSurface(player, x, z));
    for (var info : structures.locations().structureInfos()) {
      if (info == null || info.pos() == null) {
        continue;
      }
      BlockPos pos = info.pos();
      if (pos.getX() >= minX && pos.getX() < maxX && pos.getZ() >= minZ && pos.getZ() < maxZ
          && visibility.endpoint(PlanningUtils.pos2dKey(pos))) {
        marker.accept(info, structures.sourceAt(pos));
      }
    }
    for (var road : RoadShardStorage.queryRect(level, minX, minZ, maxX, maxZ)) {
      if (road.hasOwnerPair() && (!visibility.endpoint(road.ownerA2dKey())
          || !visibility.endpoint(road.ownerB2dKey()))) {
        continue;
      }
      var view = ROAD_LINES.asMap().computeIfAbsent(road, AtlasLayers::prepareRoad);
      if (!road.hasOwnerPair() && !visibility.legacy(road, view.legacyChunks())) {
        continue;
      }
      for (var line : view.lines()) {
        segment.accept(line, false);
      }
    }
    for (var connection : MapConnectionCollector.collect(level, minX, minZ, maxX, maxZ)) {
      BlockPos from = connection.from();
      BlockPos to = connection.to();
      if (connection.status() != ConnectionStatus.COMPLETED
          && visibility.endpoint(PlanningUtils.pos2dKey(from))
          && visibility.endpoint(PlanningUtils.pos2dKey(to))) {
        segment.accept(line(from, to, 1,
            connection.status().name().toLowerCase(Locale.ROOT), 0), true);
      }
    }
  }

  @FunctionalInterface
  interface Explored {
    boolean contains(int chunkX, int chunkZ);
  }

  static final class Visibility {
    private final Map<Long, Integer> sources;
    private final Explored explored;
    private final Long2BooleanOpenHashMap chunks = new Long2BooleanOpenHashMap();

    Visibility(Map<Long, Integer> sources, Explored explored) {
      this.sources = sources;
      this.explored = explored;
    }

    private boolean explored(int x, int z) {
      return chunks.computeIfAbsent(ChunkPos.pack(x, z),
          key -> explored.contains(ChunkPos.getX(key), ChunkPos.getZ(key)));
    }

    boolean endpoint(long key) {
      return sources.getOrDefault(key, -1) == StructureFileStorage.SOURCE_PREDICTED
          || explored((int) (key >> 32) >> 4, (int) key >> 4);
    }

    boolean legacy(RoadData road, Iterable<Long> footprint) {
      if ((road.ownerA2dKey() != RoadData.NO_OWNER_2D && !endpoint(road.ownerA2dKey()))
          || (road.ownerB2dKey() != RoadData.NO_OWNER_2D && !endpoint(road.ownerB2dKey()))) {
        return false;
      }
      for (long key : footprint) {
        if (!explored((int) (key >> 32), (int) key)) {
          return false;
        }
      }
      return true;
    }
  }

  private static void addExplored(AtlasWorld world, AtlasTile tile, long explored,
                                  BooleanSupplier cancelled) {
    int baseX = tile.key.minX() >> 4;
    int baseZ = tile.key.minZ() >> 4;
    int n = AtlasTile.CHUNKS;
    int width = n + 2;
    var snapshots = new SurfaceSnapshot[width * width];
    for (int cz = -1; cz <= n; cz++) {
      for (int cx = -1; cx <= n; cx++) {
        if (cancelled.getAsBoolean()) {
          return;
        }
        int index = cx + 1 + (cz + 1) * width;
        if ((explored & 1L << index) == 0) {
          continue;
        }
        int chunkX = baseX + cx, chunkZ = baseZ + cz;
        boolean interior = cx >= 0 && cz >= 0 && cx < n && cz < n;
        var snapshot = world.readExploredSurface(chunkX, chunkZ, interior);
        if (snapshot == null) {
          tile.awaitingSurface |= interior && world.isObserved(chunkX, chunkZ);
          continue;
        }
        snapshots[index] = snapshot;
        int x0 = cx * 16, z0 = cz * 16;
        for (int z = Math.max(-1, z0); z < Math.min(AtlasTile.SIZE + 1, z0 + 16); z++) {
          for (int x = Math.max(-1, x0); x < Math.min(AtlasTile.SIZE + 1, x0 + 16); x++) {
            int col = x - x0 + (z - z0) * 16;
            tile.set(AtlasTile.index(x, z), snapshot.floor[col], snapshot.top[col],
                snapshot.colors[col], AtlasTile.EXPLORED, 1);
          }
        }
      }
    }
    var neighbors = new SurfaceSnapshot[4];
    for (int cz = 0; cz < n; cz++) {
      for (int cx = 0; cx < n; cx++) {
        if (cancelled.getAsBoolean()) {
          return;
        }
        int i = cx + 1 + (cz + 1) * width;
        if (snapshots[i] == null) {
          continue;
        }
        neighbors[Direction.NORTH.get2DDataValue()] = snapshots[i - width];
        neighbors[Direction.SOUTH.get2DDataValue()] = snapshots[i + width];
        neighbors[Direction.WEST.get2DDataValue()] = snapshots[i - 1];
        neighbors[Direction.EAST.get2DDataValue()] = snapshots[i + 1];
        tile.details[cx + cz * n] = snapshots[i].visible(tile, cx * 16, cz * 16, neighbors);
      }
    }
  }

  private static RoadView prepareRoad(RoadData road) {
    var segments = road.roadSegmentList();
    if (segments.size() < 2) {
      return new RoadView(List.of(), List.of());
    }
    String[] spans = new String[segments.size()];
    if (!road.spans().isEmpty()) {
      Map<Long, Integer> indices = new HashMap<>();
      for (int i = 0; i < segments.size(); i++) {
        indices.put(segments.get(i).middlePos().asLong(), i);
      }
      for (var span : road.spans()) {
        Integer a = indices.get(span.start().asLong());
        Integer b = indices.get(span.end().asLong());
        if (a != null && b != null) {
          java.util.Arrays.fill(spans, Math.min(a, b), Math.max(a, b) + 1,
              span.type().name().toLowerCase(Locale.ROOT));
        }
      }
    }
    List<AtlasTile.Line> result = new ArrayList<>(segments.size() - 1);
    boolean targetHeights = road.targetY().size() == segments.size();
    int width = Math.max(1, road.width());
    BlockPos prev = null;
    String prevKind = null;
    float phase = 0;
    for (int i = 0; i < segments.size(); i++) {
      BlockPos pos = segments.get(i).middlePos();
      if (targetHeights) {
        pos = new BlockPos(pos.getX(), road.targetY().get(i), pos.getZ());
      }
      if (prev != null) {
        String kind = spans[i] == null ? "road" : spans[i];
        if (!kind.equals(prevKind)) { phase = 0; }
        var line = line(prev, pos, width, kind, phase);
        result.add(line);
        phase = line.endDistance();
        prevKind = kind;
      }
      prev = pos;
    }
    return new RoadView(List.copyOf(result),
        road.hasOwnerPair() ? List.of() : RoadFootprint.from(road).chunkKeys());
  }

  private static AtlasTile.Line line(BlockPos a, BlockPos b, int width, String kind, float phase) {
    double dx = b.getX() - a.getX(), dy = b.getY() - a.getY(), dz = b.getZ() - a.getZ();
    return new AtlasTile.Line(a.getX(), a.getY(), a.getZ(), b.getX(), b.getY(), b.getZ(),
        width, kind, phase, phase + (float) Math.sqrt(dx * dx + dy * dy + dz * dz));
  }

  private static int height(AtlasTile tile, BlockPos pos) {
    var key = tile.key;
    int x = Math.clamp(pos.getX(), key.minX() - 1, key.minX() + key.span());
    int z = Math.clamp(pos.getZ(), key.minZ() - 1, key.minZ() + key.span());
    int i = tile.columnAt(x, z);
    return tile.source[i] == AtlasTile.MISSING ? pos.getY() : tile.surface[i];
  }

  static int markerHeight(AtlasTile tile, StructureInfo info, boolean manual) {
    BlockPos pos = info.pos();
    if (manual && (info.hasAnchorY() || pos.getY() != 0)) {
      return pos.getY();
    }
    return height(tile, pos);
  }

  private static void addSegment(AtlasTile tile, AtlasTile.Line line, boolean drape) {
    if (tile.roads.size() >= 16384) { return; }
    var key = tile.key;
    int ax = line.x(), az = line.z(), bx = line.bx(), bz = line.bz();
    int minX = key.minX(), minZ = key.minZ();
    int maxX = minX + key.span(), maxZ = minZ + key.span();
    if (ax == maxX && bx == maxX || az == maxZ && bz == maxZ) {
      return;
    }
    if (Math.min(ax, bx) > maxX || Math.max(ax, bx) < minX
        || Math.min(az, bz) > maxZ || Math.max(az, bz) < minZ) { return; }
    if (!drape && ax >= minX && ax <= maxX && bx >= minX && bx <= maxX
        && az >= minZ && az <= maxZ && bz >= minZ && bz <= maxZ) {
      tile.roads.add(line);
      return;
    }
    int dx = bx - ax, dz = bz - az;
    double[] t = {0, 1};
    if (!clip(-dx, ax - minX, t) || !clip(dx, maxX - ax, t)
        || !clip(-dz, az - minZ, t) || !clip(dz, maxZ - az, t)
        || t[0] >= t[1]) { return; }
    BlockPos start = point(line, t[0]);
    BlockPos end = point(line, t[1]);
    int y = drape ? height(tile, start) : start.getY();
    int by = drape ? height(tile, end) : end.getY();
    float distance = line.endDistance() - line.distance();
    tile.roads.add(new AtlasTile.Line(start.getX(), y, start.getZ(), end.getX(), by,
        end.getZ(), line.width(), line.kind(), line.distance() + (float) (distance * t[0]),
        line.distance() + (float) (distance * t[1])));
  }

  private static boolean clip(int p, int q, double[] t) {
    if (p == 0) { return q >= 0; }
    double r = (double) q / p;
    if (p < 0) { t[0] = Math.max(t[0], r); } else { t[1] = Math.min(t[1], r); }
    return t[0] <= t[1];
  }

  private static BlockPos point(AtlasTile.Line line, double t) {
    return new BlockPos((int) Math.round(line.x() + (line.bx() - line.x()) * t),
        (int) Math.round(line.y() + (line.by() - line.y()) * t),
        (int) Math.round(line.z() + (line.bz() - line.z()) * t));
  }

  private AtlasLayers() {}
}

