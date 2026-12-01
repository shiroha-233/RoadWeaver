package net.shiroha233.roadweaver.map.atlas;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import net.minecraft.world.level.ChunkPos;

/** 有界的空间版本表，移出的版本成为整体失效下限。 */
final class AreaRevisions {
  private static final int MAX_ENTRIES = 8192;
  private final Long2LongLinkedOpenHashMap revisions = new Long2LongLinkedOpenHashMap();
  private long sequence;
  private long baseline;

  synchronized void change(int x, int z) {
    change(x, z, x, z);
  }

  synchronized void change(int minX, int minZ, int maxX, int maxZ) {
    long revision = ++sequence;
    for (int z = minZ; z <= maxZ; z++) {
      for (int x = minX; x <= maxX; x++) {
        revisions.putAndMoveToLast(ChunkPos.pack(x, z), revision);
      }
    }
    while (revisions.size() > MAX_ENTRIES) {
      baseline = revisions.removeFirstLong();
    }
  }

  synchronized long at(int minX, int minZ, int maxX, int maxZ) {
    long revision = baseline;
    for (int z = minZ; z <= maxZ; z++) {
      for (int x = minX; x <= maxX; x++) {
        revision = Math.max(revision, revisions.get(ChunkPos.pack(x, z)));
      }
    }
    return revision;
  }

  synchronized long atMask(long mask, int minX, int minZ, int width) {
    long revision = mask == 0 ? 0 : baseline;
    while (mask != 0) {
      int offset = Long.numberOfTrailingZeros(mask);
      long key = ChunkPos.pack(minX + offset % width, minZ + offset / width);
      revision = Math.max(revision, revisions.get(key));
      mask &= mask - 1;
    }
    return revision;
  }

  synchronized void invalidate() {
    revisions.clear();
    baseline = ++sequence;
  }
}

