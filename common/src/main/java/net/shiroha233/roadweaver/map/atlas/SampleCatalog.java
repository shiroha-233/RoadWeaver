package net.shiroha233.roadweaver.map.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.persistence.files.FileBackedAccurateSampleStore;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightSample;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainTile;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainTileFileStorage;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.terrain.palette.TerrainTilePalette;
import net.shiroha233.roadweaver.terrain.prediction.PredictedTerrainField;
import net.shiroha233.roadweaver.terrain.prediction.SeedTerrainService;
import net.shiroha233.roadweaver.util.FileStoragePathResolver;

/** 直接索引已有数值采样文件，视口只能读取已落盘的源分辨率。 */
public final class SampleCatalog {
  private record Grid(int chunks, int step) {}
  private record Region(int x, int z) {}
  private record PageKey(Region region, long revision) {}
  private record Page(List<CoarseTerrainTile> coarse, Map<Integer, AccurateHeightSample> exact) {}
  private final ServerLevel level;
  private final List<Grid> grids = new ArrayList<>();
  private final Cache<PageKey, Page> pages = CacheBuilder.newBuilder()
      .maximumSize(48).expireAfterWrite(10, TimeUnit.SECONDS).build();
  private final AreaRevisions revisions = new AreaRevisions();
  private FileBackedAccurateSampleStore accurate;
  private boolean indexed;

  SampleCatalog(ServerLevel level) {
    this.level = level;
  }

  /** 标记已落盘的普通采样范围。 */
  public static void published(ServerLevel level, CoarseTerrainTileKey key) {
    AtlasWorld world = AtlasWorld.find(level);
    if (world == null) {
      return;
    }
    SampleCatalog catalog = world.samples;
    synchronized (catalog) {
      catalog.addGrid(key.tileSizeChunks(), key.step());
      int size = key.tileSizeChunks() * 16;
      int x = key.tileX() * size;
      int z = key.tileZ() * size;
      catalog.revisions.change(x >> 8, z >> 8, (x + size - 1) >> 8, (z + size - 1) >> 8);
    }
  }

  /** 标记已落盘的 256 格精确样本。 */
  public static void published(ServerLevel level, int tileX, int tileZ) {
    AtlasWorld world = AtlasWorld.find(level);
    if (world != null) {
      world.samples.revisions.change(tileX, tileZ);
    }
  }

  /** 普通地形缓存被清理时，使相关地图页重新读取。 */
  public static void invalidated(ServerLevel level) {
    AtlasWorld world = AtlasWorld.find(level);
    if (world != null) {
      world.samples.revisions.invalidate();
    }
  }

  record Revision(long samples, long seed) {}

  Revision revision(AtlasTile.Key key) {
    int step = key.lod().step();
    int minX = (key.minX() - step) >> 8;
    int minZ = (key.minZ() - step) >> 8;
    int maxX = (key.minX() + key.span() + step - 1) >> 8;
    int maxZ = (key.minZ() + key.span() + step - 1) >> 8;
    var seed = seedTerrain();
    return new Revision(revisions.at(minX, minZ, maxX, maxZ), seed == null ? 0
        : seed.cachedRevision(minX, minZ, maxX, maxZ));
  }

  private SeedTerrainService seedTerrain() {
    return level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator
        ? SeedTerrainService.forLevel(level) : null;
  }

  private void addGrid(int chunks, int step) {
    Grid grid = new Grid(chunks, step);
    if (chunks >= 1 && chunks <= 256 && step >= 1 && step <= 256 && !grids.contains(grid)) {
      grids.add(grid);
      grids.sort(Comparator.comparingInt(Grid::step));
    }
  }

  private void discover(Path parent) {
    if (!Files.isDirectory(parent)) { return; }
    try (var sizes = Files.newDirectoryStream(parent)) {
      for (Path size : sizes) {
        int chunks = number(size);
        if (chunks != RoadConstants.COARSE_TERRAIN_TILE_SIZE_CHUNKS || !Files.isDirectory(size)) {
          continue;
        }
        try (var steps = Files.newDirectoryStream(size)) {
          for (Path step : steps) { addGrid(chunks, number(step)); }
        }
      }
    } catch (IOException ignored) {
      // 已采样区域仍可通过本次会话的写入登记访问。
    }
  }

  private static int number(Path path) {
    try {
      return Integer.parseInt(path.getFileName().toString());
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }

  private void initialize() {
    if (!indexed) {
      Path path = FileStoragePathResolver.categoryRoot(level, "terrain");
      discover(path);
      discover(path.resolve(Integer.toString(RoadConstants.COARSE_TERRAIN_TILE_SCHEMA_VERSION)));
      accurate = FileBackedAccurateSampleStore.reader(level);
      indexed = true;
    }
  }

  void addCoverage(AtlasCoverage coverage) {
    FileBackedAccurateSampleStore existing;
    List<Grid> indexedGrids;
    synchronized (this) {
      initialize();
      existing = accurate;
      indexedGrids = List.copyOf(grids);
    }
    int minX = coverage.key.minX(), minZ = coverage.key.minZ();
    int endX = minX + AtlasCoverage.SIZE, endZ = minZ + AtlasCoverage.SIZE;
    var seed = seedTerrain();
    for (int z = minZ; z < endZ; z += 256) {
      for (int x = minX; x < endX; x += 256) {
        boolean predicted = false;
        if (seed != null) {
          try {
            predicted = seed.hasCachedTerrain(x, z, x + 255, z + 255);
          } catch (UncheckedIOException unreadableIndex) {
            predicted = true; // The fixed tile reader can still try the source file directly.
          }
        }
        if (predicted || existing.hasExistingTile(x >> 8, z >> 8)) {
          coverage.addArea(x, z, x + 255, z + 255);
        }
      }
    }
    if (coverage.isFull()) { return; }
    for (Grid grid : indexedGrids) {
      int size = grid.chunks * 16;
      for (int z = Math.floorDiv(minZ, size) * size; z < endZ; z += size) {
        for (int x = Math.floorDiv(minX, size) * size; x < endX; x += size) {
          if (CoarseTerrainTileFileStorage.hasExistingTile(level, gridKey(grid, x, z))) {
            coverage.addArea(x, z, x + size - 1, z + size - 1);
          }
        }
      }
    }
  }

  private CoarseTerrainTileKey gridKey(Grid grid, int x, int z) {
    int size = grid.chunks * 16;
    return new CoarseTerrainTileKey(level.dimension().identifier(), Math.floorDiv(x, size),
        Math.floorDiv(z, size), grid.chunks, grid.step,
        RoadConstants.COARSE_TERRAIN_TILE_SCHEMA_VERSION);
  }

  private Page page(int x, int z) {
    Region region = new Region(x >> 8, z >> 8);
    PageKey key;
    FileBackedAccurateSampleStore existing;
    List<Grid> indexedGrids;
    synchronized (this) {
      initialize();
      key = new PageKey(region, revisions.at(region.x, region.z, region.x, region.z));
      Page cached = pages.getIfPresent(key);
      if (cached != null) { return cached; }
      existing = accurate;
      indexedGrids = List.copyOf(grids);
    }
    return pages.asMap().computeIfAbsent(key, ignored -> {
      List<CoarseTerrainTile> tiles = new ArrayList<>();
      for (Grid grid : indexedGrids) {
        var tile = CoarseTerrainTileFileStorage.readExisting(level, gridKey(grid, x, z));
        if (tile != null) { tiles.add(tile); }
      }
      return new Page(tiles, existing.readExisting(region.x, region.z));
    });
  }

  void fill(AtlasTile tile) {
    var key = tile.key;
    int step = key.lod().step(), offset = step / 2;
    int minX = key.minX() - step + offset, minZ = key.minZ() - step + offset;
    int maxX = key.minX() + key.span() + offset, maxZ = key.minZ() + key.span() + offset;
    var service = seedTerrain();
    PredictedTerrainField seed = service == null ? null
        : service.cachedField(minX, minZ, maxX, maxZ);
    for (int z = minZ; z <= maxZ; z = (z | 255) + 1 + offset) {
      for (int x = minX; x <= maxX; x = (x | 255) + 1 + offset) {
        int endX = Math.min(maxX, x | 255), endZ = Math.min(maxZ, z | 255);
        if (step != 1 && !missing(tile, x, z, endX, endZ, step)) {
          continue;
        }
        if (seed != null && seed.contains(x, z)) {
          fillSeed(tile, seed, x, z, endX, endZ, step);
        } else {
          fillGrid(tile, page(x, z), x, z, endX, endZ, step);
        }
      }
    }
  }

  private static boolean missing(AtlasTile tile, int minX, int minZ,
                                 int maxX, int maxZ, int step) {
    for (int z = minZ; z <= maxZ; z += step) {
      for (int x = minX; x <= maxX; x += step) {
        if (tile.source[tile.columnAt(x, z)] == AtlasTile.MISSING) {
          return true;
        }
      }
    }
    return false;
  }

  private static void fillSeed(AtlasTile tile, PredictedTerrainField seed,
                               int minX, int minZ, int maxX, int maxZ, int step) {
    for (int z = minZ; z <= maxZ; z += step) {
      for (int x = minX; x <= maxX; x += step) {
        int column = tile.columnAt(x, z);
        if (tile.source[column] == AtlasTile.EXPLORED) {
          continue;
        }
        int floor = seed.oceanFloor(x, z);
        int top = seed.height(x, z);
        int rgb = TerrainTilePalette.colorFor(seed.biome(x, z), floor, seed.seaLevel(),
            floor, false, top > floor, 1.0);
        tile.set(column, floor, top, rgb, AtlasTile.SEED, step);
      }
    }
  }

  private static void fillGrid(AtlasTile tile, Page region, int minX, int minZ, int maxX,
                               int maxZ, int step) {
    boolean hasExact = !region.exact.isEmpty();
    if (region.coarse.isEmpty() && !hasExact) { return; }
    for (int z = minZ; z <= maxZ; z += step) {
      for (int x = minX; x <= maxX; x += step) {
        int i = tile.columnAt(x, z);
        if (tile.source[i] == AtlasTile.EXPLORED) {
          continue;
        }
        for (var grid : region.coarse) {
          if (grid.contains(x, z)) {
            tile.set(i, grid.oceanFloor(x, z), grid.height(x, z), grid.terrainArgb(x, z),
                AtlasTile.GRID, Math.max(step, grid.key().step()));
            break;
          }
        }
        var sample = hasExact ? region.exact.get((z & 255) * 256 + (x & 255)) : null;
        if (sample != null) {
          int rgb = tile.source[i] == AtlasTile.MISSING ? 0xff87a16d : tile.color[i];
          tile.set(i, sample.oceanFloorWg(), sample.worldSurfaceWg(), rgb, AtlasTile.GRID, step);
        }
      }
    }
    if (step > 1 && hasExact && missing(tile, minX, minZ, maxX, maxZ, step)) {
      fillSparseSamples(tile, region.exact, minX, minZ, maxX, maxZ, step);
    }
  }

  private static void fillSparseSamples(AtlasTile tile, Map<Integer, AccurateHeightSample> exact,
                                        int minX, int minZ, int maxX, int maxZ, int step) {
    int regionX = minX & ~255, regionZ = minZ & ~255;
    int half = step / 2;
    int left = minX - half, top = minZ - half;
    int right = maxX - Math.floorMod(maxX - minX, step) + half;
    int bottom = maxZ - Math.floorMod(maxZ - minZ, step) + half;
    int[] nearest = new int[tile.source.length];
    Arrays.fill(nearest, Integer.MAX_VALUE);
    for (var entry : exact.entrySet()) {
      int index = entry.getKey();
      int x = regionX + (index & 255);
      int z = regionZ + (index >>> 8);
      if (x < left || z < top || x >= right || z >= bottom) {
        continue;
      }
      int column = tile.columnAt(x, z);
      if (tile.source[column] == AtlasTile.MISSING) {
        int dx = Math.floorMod(x, step) - half, dz = Math.floorMod(z, step) - half;
        int candidate = (dx * dx + dz * dz) << 16 | index;
        nearest[column] = Math.min(nearest[column], candidate);
      }
    }
    for (int column = 0; column < nearest.length; column++) {
      if (nearest[column] != Integer.MAX_VALUE) {
        var sample = exact.get(nearest[column] & 65535);
        tile.set(column, sample.oceanFloorWg(), sample.worldSurfaceWg(), 0xff87a16d,
            AtlasTile.GRID, step);
      }
    }
  }
}

