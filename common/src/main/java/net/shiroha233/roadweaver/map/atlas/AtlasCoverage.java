package net.shiroha233.roadweaver.map.atlas;

/** Compact index of potentially populated fixed-resolution tiles in a 2048-block region. */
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

    public static Key at(AtlasTile.Key tile) {
      return new Key(Math.floorDiv(tile.x(), TILES), Math.floorDiv(tile.z(), TILES));
    }
  }

  public static boolean contains(long[] mask, AtlasTile.Key tile) {
    int bit = (tile.x() & (TILES - 1)) + (tile.z() & (TILES - 1)) * TILES;
    return (mask[bit / Long.SIZE] & (1L << (bit % Long.SIZE))) != 0;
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
