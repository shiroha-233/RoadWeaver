package net.shiroha233.roadweaver.map.atlas;

/** 记录每个分区内可能有地图数据的全精度网格。 */
public final class AtlasCoverage {
  private static final int TILES = 32;
  static final int SIZE = TILES * AtlasTile.SIZE;
  public static final int WORDS = TILES * TILES / Long.SIZE;

  public record Key(int x, int z) {
    public Key {
      if (Math.abs((long) x * SIZE) > 30_000_000 + SIZE
          || Math.abs((long) z * SIZE) > 30_000_000 + SIZE) {
        throw new IllegalArgumentException("Invalid atlas coverage region");
      }
    }

    int minX() { return x * SIZE; }
    int minZ() { return z * SIZE; }

    /** 查找指定档位瓦片所在的覆盖分区。 */
    public static Key at(AtlasTile.Key tile) {
      return new Key(Math.floorDiv(tile.minX(), SIZE), Math.floorDiv(tile.minZ(), SIZE));
    }
  }

  /** 判断掩码是否包含指定瓦片内的任一地表网格。 */
  public static boolean contains(long[] mask, AtlasTile.Key tile) {
    int step = tile.lod().step();
    int x = Math.floorDiv(tile.minX(), AtlasTile.SIZE) & (TILES - 1);
    int z = Math.floorDiv(tile.minZ(), AtlasTile.SIZE) & (TILES - 1);
    long rowMask = (1L << step) - 1;
    for (int row = z; row < z + step; row++) {
      int bit = row * TILES + x;
      if ((mask[bit / Long.SIZE] & (rowMask << (bit % Long.SIZE))) != 0) {
        return true;
      }
    }
    return false;
  }

  final Key key;
  final long[] mask = new long[WORDS];

  AtlasCoverage(Key key) { this.key = key; }

  void addArea(int minX, int minZ, int maxX, int maxZ) {
    int left = Math.max(0, Math.floorDiv(minX - key.minX(), AtlasTile.SIZE));
    int top = Math.max(0, Math.floorDiv(minZ - key.minZ(), AtlasTile.SIZE));
    int right = Math.min(TILES - 1, Math.floorDiv(maxX - key.minX(), AtlasTile.SIZE));
    int bottom = Math.min(TILES - 1, Math.floorDiv(maxZ - key.minZ(), AtlasTile.SIZE));
    for (int z = top; z <= bottom; z++) {
      for (int x = left; x <= right; x++) {
        int bit = x + z * TILES;
        mask[bit / Long.SIZE] |= 1L << (bit % Long.SIZE);
      }
    }
  }

  boolean isFull() {
    for (long word : mask) {
      if (word != -1L) { return false; }
    }
    return true;
  }
}

