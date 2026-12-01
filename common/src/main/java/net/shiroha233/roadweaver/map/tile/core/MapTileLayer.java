package net.shiroha233.roadweaver.map.tile.core;

/**
 * 地图瓦片图层类型。
 */
public enum MapTileLayer {
    TERRAIN_COARSE("terrain_coarse"),
    TERRAIN_ACCURATE("terrain_accurate"),
    TERRAIN_PREDICTED("terrain_predicted"),
    OVERLAY("overlay");

    private final String folderName;

    MapTileLayer(String folderName) {
        this.folderName = folderName;
    }

    public int minZoom() {
        return this == TERRAIN_PREDICTED ? MapTileScheme.PREDICTION_MIN_ZOOM : MapTileScheme.MIN_ZOOM;
    }

    public String folderName() {
        return folderName;
    }

    public boolean isTerrainLayer() {
        return this != OVERLAY;
    }
}
