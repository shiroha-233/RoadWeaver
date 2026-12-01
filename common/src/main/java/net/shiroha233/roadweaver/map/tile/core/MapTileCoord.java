package net.shiroha233.roadweaver.map.tile.core;

/**
 * 单张瓦片的离散坐标。
 */
public record MapTileCoord(int zoom, int tileX, int tileZ) {
    public MapTileCoord {
        if (zoom < MapTileScheme.PREDICTION_MIN_ZOOM || zoom > MapTileScheme.MAX_ZOOM) {
            throw new IllegalArgumentException("Invalid tile zoom: " + zoom);
        }
    }

    public String zoomFolder() {
        return "z" + zoom;
    }

    public String tileFileName() {
        return tileZ + ".png";
    }
}
