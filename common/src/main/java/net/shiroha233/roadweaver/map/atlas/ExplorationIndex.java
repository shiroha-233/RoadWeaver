package net.shiroha233.roadweaver.map.atlas;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import net.shiroha233.roadweaver.util.FileStorageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 每个玩家每个区域一个 1024 位探索掩码，与共享地表数据分开保存。 */
final class ExplorationIndex {
  private static final Logger LOG = LoggerFactory.getLogger("roadweaver");
  private static final int MASK_BYTES = 128;

  private static final class InvalidMask extends IOException {}

  record Region(UUID player, int x, int z) {
    static Region at(UUID player, int cx, int cz) {
      return new Region(player, cx >> 5, cz >> 5);
    }
  }

  private final Path root;
  private final Map<Region, BitSet> cached = new LinkedHashMap<>(32, 0.75f, true);
  private final Map<Region, BitSet> pending = new HashMap<>();
  private final Map<UUID, Long> revisions = new LinkedHashMap<>(32, 0.75f, true);
  private final Cache<Region, Boolean> unreadable = CacheBuilder.newBuilder().maximumSize(2048)
      .expireAfterWrite(10, TimeUnit.SECONDS).build();
  private final Object writer = new Object();
  private long sequence;

  ExplorationIndex(Path root) {
    this.root = root;
  }

  synchronized void record(UUID player, int cx, int cz) {
    var region = Region.at(player, cx, cz);
    int bit = (cx & 31) + (cz & 31) * 32;
    var known = cached.get(region);
    if (known == null || !known.get(bit)) {
      var fresh = pending.computeIfAbsent(region, ignored -> new BitSet(1024));
      if (!fresh.get(bit)) {
        fresh.set(bit);
        revisions.put(player, ++sequence);
        if (revisions.size() > 2048) {
          revisions.remove(revisions.keySet().iterator().next());
        }
      }
    }
  }

  synchronized long revision(UUID player) {
    long revision = revisions.computeIfAbsent(player, ignored -> ++sequence);
    if (revisions.size() > 2048) {
      revisions.remove(revisions.keySet().iterator().next());
    }
    return revision;
  }

  boolean permits(UUID player, int cx, int cz) throws IOException {
    var region = Region.at(player, cx, cz);
    int bit = (cx & 31) + (cz & 31) * 32;
    synchronized (this) {
      var fresh = pending.get(region);
      if (fresh != null && fresh.get(bit)) {
        return true;
      }
    }
    if (unreadable.getIfPresent(region) != null) {
      return false;
    }
    try {
      return load(region).get(bit);
    } catch (IOException invalid) {
      unreadable.put(region, true);
      throw invalid;
    }
  }

  long mask(UUID player, int minX, int minZ, int width) {
    long mask = 0;
    int maxX = minX + width - 1;
    int maxZ = minZ + width - 1;
    for (int rz = minZ >> 5; rz <= maxZ >> 5; rz++) {
      for (int rx = minX >> 5; rx <= maxX >> 5; rx++) {
        BitSet bits = merged(new Region(player, rx, rz));
        int originX = rx << 5;
        int originZ = rz << 5;
        for (int z = Math.max(minZ, originZ); z <= Math.min(maxZ, originZ + 31); z++) {
          for (int x = Math.max(minX, originX); x <= Math.min(maxX, originX + 31); x++) {
            if (bits.get((x & 31) + (z & 31) * 32)) {
              mask |= 1L << ((x - minX) + (z - minZ) * width);
            }
          }
        }
      }
    }
    return mask;
  }

  BitSet regionMask(UUID player, int x, int z) {
    return merged(new Region(player, x, z));
  }

  private BitSet merged(Region region) {
    BitSet stored;
    try {
      stored = unreadable.getIfPresent(region) != null ? new BitSet(1024) : load(region);
    } catch (IOException invalid) {
      unreadable.put(region, true);
      stored = new BitSet(1024);
    }
    synchronized (this) {
      BitSet bits = cached.getOrDefault(region, stored);
      var fresh = pending.get(region);
      if (fresh == null) {
        return bits;
      }
      BitSet union = (BitSet) bits.clone();
      union.or(fresh);
      return union;
    }
  }

  void addCoverage(UUID player, AtlasCoverage coverage) {
    int firstX = coverage.key.minX() >> 9;
    int firstZ = coverage.key.minZ() >> 9;
    int count = AtlasCoverage.SIZE >> 9;
    for (int rz = firstZ; rz < firstZ + count; rz++) {
      for (int rx = firstX; rx < firstX + count; rx++) {
        BitSet bits = merged(new Region(player, rx, rz));
        for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
          int x = (rx << 9) + ((i & 31) << 4);
          int z = (rz << 9) + ((i >> 5) << 4);
          coverage.addArea(x, z, x, z);
        }
      }
    }
  }

  void flush() {
    synchronized (writer) {
      Map<Region, BitSet> batch = new HashMap<>();
      synchronized (this) {
        pending.forEach((r, bits) -> batch.put(r, (BitSet) bits.clone()));
      }
      for (var entry : batch.entrySet()) {
        try {
          save(entry.getKey(), entry.getValue());
        } catch (IOException failure) {
          LOG.warn("保存地图探索记录失败 {}", path(entry.getKey()), failure);
        }
      }
    }
  }

  private void save(Region region, BitSet updates) throws IOException {
    Path path = path(region);
    BitSet union;
    try {
      union = (BitSet) load(region).clone();
    } catch (InvalidMask invalid) {
      FileStorageIO.quarantineCorrupt(path, LOG, "地图探索记录损坏，已隔离");
      if (!Files.notExists(path)) {
        throw invalid;
      }
      union = new BitSet(1024);
    }
    union.or(updates);
    FileStorageIO.writeBytesAtomic(path, union.toByteArray());
    unreadable.invalidate(region);
    synchronized (this) {
      cache(region, union);
      BitSet remaining = pending.get(region);
      remaining.andNot(union);
      if (remaining.isEmpty()) {
        pending.remove(region);
      }
    }
  }

  private BitSet load(Region region) throws IOException {
    synchronized (this) {
      var bits = cached.get(region);
      if (bits != null) {
        return bits;
      }
    }
    BitSet bits;
    try (var input = Files.newInputStream(path(region))) {
      byte[] data = input.readNBytes(MASK_BYTES + 1);
      if (data.length > MASK_BYTES) {
        throw new InvalidMask();
      }
      bits = BitSet.valueOf(data);
    } catch (NoSuchFileException absent) {
      bits = new BitSet(1024);
    }
    synchronized (this) {
      var current = cached.get(region);
      if (current != null) {
        return current;
      }
      cache(region, bits);
      return bits;
    }
  }

  private void cache(Region region, BitSet bits) {
    cached.put(region, bits);
    if (cached.size() > 2048) {
      cached.remove(cached.keySet().iterator().next());
    }
  }

  private Path path(Region region) {
    return root.resolve(region.player.toString()).resolve(region.x + "." + region.z + ".bits");
  }
}

