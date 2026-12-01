package net.shiroha233.roadweaver.client.atlas;

import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** One instance per road segment, with the original target heights and dash phase. */
final class AtlasRoadMesh {
  static final int WORDS_PER_LINE = 10;

  static int[] build(AtlasTile tile) {
    int[] data = new int[tile.roads.size() * WORDS_PER_LINE];
    int i = 0;
    int minX = tile.key.minX();
    int minZ = tile.key.minZ();
    for (var line : tile.roads) {
      data[i++] = Float.floatToRawIntBits(line.x() - minX);
      data[i++] = Float.floatToRawIntBits(line.y());
      data[i++] = Float.floatToRawIntBits(line.z() - minZ);
      data[i++] = Float.floatToRawIntBits(line.bx() - minX);
      data[i++] = Float.floatToRawIntBits(line.by());
      data[i++] = Float.floatToRawIntBits(line.bz() - minZ);
      boolean solid = "road".equals(line.kind()) || "bridge".equals(line.kind());
      data[i++] = Float.floatToRawIntBits(solid ? line.width() : -line.width());
      data[i++] = Float.floatToRawIntBits(line.distance());
      data[i++] = Float.floatToRawIntBits(line.endDistance());
      int argb = switch (line.kind()) {
        case "road" -> 0xffd4b48b;
        case "bridge" -> 0xffffcf85;
        case "tunnel" -> 0xffac9dbd;
        case "failed" -> 0xffda857d;
        case "generating" -> 0xffd9bb6f;
        default -> 0xffa6b9bd;
      };
      data[i++] = argb & 0xff00ff00 | (argb & 255) << 16 | argb >>> 16 & 255;
    }
    return data;
  }

  private AtlasRoadMesh() {}
}
