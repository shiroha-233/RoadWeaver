package net.shiroha233.roadweaver.client.map.tile;

import java.nio.file.Path;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.client.map.MapView;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.planning.pipeline.TerrainSamplingSessions;
import net.shiroha233.roadweaver.map.tile.core.MapTileCoord;
import net.shiroha233.roadweaver.map.tile.core.MapTileLayer;
import net.shiroha233.roadweaver.map.tile.core.MapTileRect;
import net.shiroha233.roadweaver.map.tile.core.MapTileScheme;
import net.shiroha233.roadweaver.map.tile.storage.ServerMapTileStorage;

/** 单人模式低精度瓦片调度器。 只负责读取已生成的瓦片，不触发任何生成操作。 */
public abstract class AbstractSingleplayerTileManager {
  private ServerLevel level;
  private MapTileRect visibleRect;
  private List<VisibleTile> visibleTiles = List.of();
  private boolean lastRenderHadTexture;

  /** 更新视口内的瓦片路径。 */
  public void request(ServerLevel level, MapView view, int contentW, int contentH) {
    if (level == null || view == null || contentW <= 0 || contentH <= 0) {
      clear();
      return;
    }
    int minX = (int) Math.floor(view.getMinX());
    int minZ = (int) Math.floor(view.getMinZ());
    int maxX = (int) Math.ceil(view.getMaxX());
    int maxZ = (int) Math.ceil(view.getMaxZ());
    int nextZoom = chooseZoom(view, contentW, contentH);
    int tileSize = MapTileScheme.blocksPerTile(nextZoom);
    if (this.level == level
        && visibleRect != null
        && visibleRect.zoom() == nextZoom
        && visibleRect.minTileX() == Math.floorDiv(minX, tileSize)
        && visibleRect.minTileZ() == Math.floorDiv(minZ, tileSize)
        && visibleRect.maxTileX() == Math.floorDiv(maxX, tileSize)
        && visibleRect.maxTileZ() == Math.floorDiv(maxZ, tileSize)) {
      return;
    }
    MapTileRect viewRect =
        MapTileScheme.tileRectForBlockRect(nextZoom, minX, minZ, maxX, maxZ);
    this.level = level;
    this.visibleRect = viewRect;
    MapTileLayer selectedLayer = layer();
    try {
      this.visibleTiles = viewRect.coords().stream()
          .map(coord -> new VisibleTile(coord, ServerMapTileStorage.path(level, selectedLayer, coord)))
          .toList();
    } catch (RuntimeException failure) {
      if (selectedLayer != MapTileLayer.TERRAIN_PREDICTED) {
        throw failure;
      }
      this.visibleTiles = List.of();
      TerrainSamplingSessions.forMode(level, TerrainSamplingMode.SEED_PREDICTION)
          .recordFailure(failure);
    }
  }

  public void render(
      GuiGraphicsExtractor g,
      Minecraft mc,
      MapView view,
      int mapX,
      int mapY,
      int contentW,
      int contentH) {
    if (mc == null || view == null || level == null || visibleRect == null) {
      lastRenderHadTexture = false;
      return;
    }
    lastRenderHadTexture = false;
    long now = System.nanoTime();
    for (int i = 0; i < visibleTiles.size(); i++) {
      VisibleTile tile = visibleTiles.get(i);
      Identifier texture = ClientMapTileTextureCache.getOrLoad(mc, tile.path(), now);
      if (texture == null) {
        continue;
      }

      lastRenderHadTexture = true;
      blitTile(g, texture, tile.coord(), view, mapX, mapY, contentW, contentH);
    }
  }

  public int zoom() {
    return visibleRect == null ? 0 : visibleRect.zoom();
  }

  public MapTileRect visibleRect() {
    return visibleRect;
  }

  public boolean hasRenderableTiles() {
    return lastRenderHadTexture;
  }

  public void clear() {
    this.level = null;
    this.visibleRect = null;
    this.visibleTiles = List.of();
    this.lastRenderHadTexture = false;
  }

  protected abstract MapTileLayer layer();

  private static void blitTile(
      GuiGraphicsExtractor g,
      Identifier texture,
      MapTileCoord coord,
      MapView view,
      int mapX,
      int mapY,
      int contentW,
      int contentH) {
    int worldMinX = MapTileScheme.tileMinBlockX(coord);
    int worldMinZ = MapTileScheme.tileMinBlockZ(coord);
    int worldMaxX = worldMinX + MapTileScheme.blocksPerTile(coord.zoom());
    int worldMaxZ = worldMinZ + MapTileScheme.blocksPerTile(coord.zoom());
    int x0 = view.toScreenX(worldMinX, mapX, 0, contentW);
    int y0 = view.toScreenY(worldMinZ, mapY, 0, contentH);
    int x1 = view.toScreenX(worldMaxX, mapX, 0, contentW);
    int y1 = view.toScreenY(worldMaxZ, mapY, 0, contentH);
    int drawX = Math.min(x0, x1);
    int drawY = Math.min(y0, y1);
    int drawW = Math.max(1, Math.abs(x1 - x0));
    int drawH = Math.max(1, Math.abs(y1 - y0));
    g.blit(texture, drawX, drawY, drawX + drawW, drawY + drawH, 0.0F, 1.0F, 0.0F, 1.0F);
  }

  private int chooseZoom(MapView view, int contentW, int contentH) {
    double ppbX = view.pxPerBlockX(contentW);
    double ppbZ = view.pxPerBlockZ(contentH);
    double ppb = Math.min(ppbX, ppbZ);
    if (ppb <= 0) {
      return layer().minZoom();
    }
    double blocksPerPixel = 1.0 / ppb;
    return MapTileScheme.zoomForBlocksPerPixel(blocksPerPixel, layer().minZoom());
  }

  private record VisibleTile(MapTileCoord coord, Path path) {}
}
