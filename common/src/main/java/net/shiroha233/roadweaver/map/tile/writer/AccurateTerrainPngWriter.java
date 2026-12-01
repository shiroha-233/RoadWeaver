package net.shiroha233.roadweaver.map.tile.writer;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.map.tile.core.MapTileCoord;
import net.shiroha233.roadweaver.map.tile.core.MapTileLayer;
import net.shiroha233.roadweaver.map.tile.core.MapTileScheme;
import net.shiroha233.roadweaver.terrain.api.PathTerrainField;
import net.shiroha233.roadweaver.terrain.prediction.SeedTerrainService;
import net.shiroha233.roadweaver.terrain.palette.HeightShader;
import net.shiroha233.roadweaver.terrain.palette.TerrainTilePalette;
import net.shiroha233.roadweaver.map.tile.storage.ServerMapTileStorage;
import net.shiroha233.roadweaver.map.tile.storage.TerrainTileWritePlan;
import net.shiroha233.roadweaver.util.StripedLocks;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.shiroha233.roadweaver.terrain.accurate.AccurateRegionBounds;
import net.shiroha233.roadweaver.terrain.accurate.AccurateTerrainRegion;

/**
 * 精确地形区域地图瓦片写入器。
 */
public final class AccurateTerrainPngWriter {
    private static final MapTileLayer TARGET_LAYER = MapTileLayer.TERRAIN_ACCURATE;

    private AccurateTerrainPngWriter() {}

    public static void writeTerrainTiles(ServerLevel level, AccurateTerrainRegion region) {
        writeTerrainTiles(level, region, TerrainPngWriteProgress.NONE);
    }

    public static void writeTerrainTiles(ServerLevel level,
                                         AccurateTerrainRegion region,
                                         TerrainPngWriteProgress progress) {
        if (level == null || region == null || region.isDisposed()) {
            return;
        }
        TerrainPngWriteProgress progressSink = progress == null ? TerrainPngWriteProgress.NONE : progress;
        AccurateRegionBounds bounds = region.bounds();
        writeRegion(level, TARGET_LAYER, region, bounds.minX(), bounds.minZ(), bounds.maxX(),
                bounds.maxZ(), progressSink);
    }

    public static void writePredicted(ServerLevel level, int minX, int minZ, int maxX, int maxZ,
                                      TerrainPngWriteProgress progress) {
        if (level.getServer().isDedicatedServer()) {
            return;
        }
        var field = SeedTerrainService.forLevel(level).field(minX, minZ, maxX, maxZ);
        writeRegion(level, MapTileLayer.TERRAIN_PREDICTED, field, minX, minZ, maxX, maxZ, progress);
    }

    public static void writeCachedPredictionTile(ServerLevel level, SeedTerrainService service,
                                                 MapTileCoord coord) {
        int minX = MapTileScheme.tileMinBlockX(coord);
        int minZ = MapTileScheme.tileMinBlockZ(coord);
        int maxX = MapTileScheme.tileMaxBlockX(coord);
        int maxZ = MapTileScheme.tileMaxBlockZ(coord);
        MapTileLayer layer = MapTileLayer.TERRAIN_PREDICTED;
        if (!service.hasCachedTerrain(minX, minZ, maxX, maxZ)) return;
        synchronized (StripedLocks.lockForPath(ServerMapTileStorage.path(level, layer, coord))) {
            if (!ServerMapTileStorage.hasCoverage(level, layer, coord, minX, minZ, maxX, maxZ)) {
                var field = service.cachedField(minX, minZ, maxX, maxZ);
                ServerMapTileStorage.writePng(level, layer, coord, renderTile(level, layer, field, coord));
            }
        }
    }

    private static void writeRegion(ServerLevel level, MapTileLayer layer, PathTerrainField region,
                                    int minX, int minZ, int maxX, int maxZ,
                                    TerrainPngWriteProgress progressSink) {
        List<MapTileCoord> missingTiles = TerrainTileWritePlan.missingTiles(
                level,
                layer, minX, minZ, maxX, maxZ);
        long totalTiles = missingTiles.size();
        long completedTiles = 0L;
        for (MapTileCoord coord : missingTiles) {
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("Map writing interrupted");
            }
            writeTile(level, layer, region, coord);
            progressSink.onTileCompleted(++completedTiles, totalTiles);
        }
    }

    public static void writeTerrainTile(ServerLevel level,
                                        AccurateTerrainRegion region,
                                        MapTileCoord coord) {
        if (level == null || region == null || region.isDisposed() || coord == null) return;
        writeTile(level, TARGET_LAYER, region, coord);
    }

    private static void writeTile(ServerLevel level, MapTileLayer layer, PathTerrainField region,
                                  MapTileCoord coord) {
        synchronized (StripedLocks.lockForPath(ServerMapTileStorage.path(level, layer, coord))) {
            ServerMapTileStorage.writePng(level, layer, coord,
                    renderTile(level, layer, region, coord));
        }
    }

    private static BufferedImage renderTile(ServerLevel level, MapTileLayer layer,
                                            PathTerrainField region,
                                            MapTileCoord coord) {
        BufferedImage image = loadExistingTile(level, layer, coord);
        int shadeDistance = Math.max(region.step(), MapTileScheme.blocksPerPixel(coord.zoom()));
        for (int pixelZ = 0; pixelZ < MapTileScheme.TILE_SIZE_PX; pixelZ++) {
            int worldZ = MapTileScheme.sampleBlockZ(coord, pixelZ);
            for (int pixelX = 0; pixelX < MapTileScheme.TILE_SIZE_PX; pixelX++) {
                int worldX = MapTileScheme.sampleBlockX(coord, pixelX);
                if (!region.contains(worldX, worldZ)) {
                    continue;
                }
                int height = region.height(worldX, worldZ);
                int neighborX = worldX - shadeDistance;
                double shade = region.contains(neighborX, worldZ)
                        ? HeightShader.simpleShade(height, region.height(neighborX, worldZ), shadeDistance)
                        : 1.0;
                boolean columnWater = region.isColumnWater(worldX, worldZ);
                boolean nearWater = region.isNearWater(worldX, worldZ, shadeDistance);
                int color = TerrainTilePalette.colorFor(
                        region.biome(worldX, worldZ),
                        height,
                        region.seaLevel(),
                        region.oceanFloor(worldX, worldZ),
                        columnWater,
                        nearWater,
                        shade);
                image.setRGB(pixelX, pixelZ, color);
            }
        }
        return image;
    }

    private static BufferedImage loadExistingTile(ServerLevel level, MapTileLayer layer, MapTileCoord coord) {
        Path path = ServerMapTileStorage.path(level, layer, coord);
        if (Files.exists(path)) {
            try {
                BufferedImage image = ImageIO.read(path.toFile());
                if (image != null && image.getWidth() == MapTileScheme.TILE_SIZE_PX
                        && image.getHeight() == MapTileScheme.TILE_SIZE_PX) {
                    return image;
                }
            } catch (IOException failure) {
                deleteCorruptTile(path);
            }
        }
        return new BufferedImage(
                MapTileScheme.TILE_SIZE_PX,
                MapTileScheme.TILE_SIZE_PX,
                BufferedImage.TYPE_INT_ARGB);
    }

    private static void deleteCorruptTile(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {}
    }
}
