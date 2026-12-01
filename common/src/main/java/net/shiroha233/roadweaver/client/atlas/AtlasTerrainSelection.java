package net.shiroha233.roadweaver.client.atlas;

import java.util.Arrays;
import java.util.Collection;
import net.minecraft.core.Direction;
import net.shiroha233.roadweaver.map.atlas.AtlasLod;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 每片地表只保留一个绘制来源，并连接不同采样间距的边缘。 */
final class AtlasTerrainSelection {
  private static final int SIZE = AtlasTile.SIZE;
  private static final AtlasLod[] LEVELS = AtlasLod.values();
  private static final int MAX_SEAM_WORDS = (1 << 20) / Integer.BYTES;

  private AtlasScene.Slot[] owners = new AtlasScene.Slot[0];
  private int left;
  private int top;
  private int width;
  private int height;
  private final AtlasMesh.Builder seams = new AtlasMesh.Builder();

  void update(AtlasViewport viewport, AtlasLod desired, Collection<AtlasScene.Slot> slots) {
    var bounds = viewport.bounds(SIZE);
    left = bounds.left();
    top = bounds.top();
    width = bounds.right() - left + 1;
    height = bounds.bottom() - top + 1;
    int count = width * height;
    if (owners.length < count) {
      owners = new AtlasScene.Slot[count];
    } else {
      Arrays.fill(owners, null);
    }
    for (var slot : slots) {
      slot.drawn.clear();
    }
    for (int i = 0; i < desired.ordinal(); i++) {
      select(LEVELS[i], slots);
    }
    for (int i = LEVELS.length - 1; i >= desired.ordinal(); i--) {
      select(LEVELS[i], slots);
    }
    for (int i = 0; i < count; i++) {
      var slot = owners[i];
      if (slot != null) {
        slot.drawn.set(section(slot, left + i % width, top + i / width));
      }
    }
  }

  private void select(AtlasLod level, Collection<AtlasScene.Slot> slots) {
    int step = level.step();
    for (var slot : slots) {
      if (slot.tile == null || slot.key.overlay() || slot.key.lod() != level) {
        continue;
      }
      int x0 = slot.key.x() * step, z0 = slot.key.z() * step;
      int maxX = Math.min(left + width, x0 + step);
      int maxZ = Math.min(top + height, z0 + step);
      for (int z = Math.max(top, z0); z < maxZ; z++) {
        for (int x = Math.max(left, x0); x < maxX; x++) {
          int coverage = slot.coverage[(z - z0) * step + x - x0];
          if (coverage == 0) {
            continue;
          }
          int index = (z - top) * width + x - left;
          var previous = owners[index];
          if (previous == null || covers(coverage, previous.coverage[section(previous, x, z)])) {
            owners[index] = slot;
          }
        }
      }
    }
  }

  private static boolean covers(int available, int required) {
    return (available & required) == required;
  }

  private static int section(AtlasScene.Slot slot, int x, int z) {
    int step = slot.key.lod().step();
    return (z - slot.key.z() * step) * step + x - slot.key.x() * step;
  }

  AtlasTile at(int blockX, int blockZ) {
    int x = Math.floorDiv(blockX, SIZE) - left;
    int z = Math.floorDiv(blockZ, SIZE) - top;
    if (x < 0 || x >= width || z < 0 || z >= height) {
      return null;
    }
    var slot = owners[z * width + x];
    return slot == null ? null : slot.tile;
  }

  int originX() {
    return left * SIZE;
  }

  int originZ() {
    return top * SIZE;
  }

  AtlasMesh.Builder seams() {
    seams.data.clear();
    for (int z = 0; z < height; z++) {
      for (int x = 0; x < width; x++) {
        int i = z * width + x;
        var here = owners[i];
        if (here == null) {
          continue;
        }
        if (x + 1 < width) {
          join(here, owners[i + 1], (left + x + 1) * SIZE, (top + z) * SIZE, true);
        }
        if (z + 1 < height) {
          join(here, owners[i + width], (left + x) * SIZE, (top + z + 1) * SIZE, false);
        }
      }
    }
    return seams;
  }

  private void join(AtlasScene.Slot near, AtlasScene.Slot far, int x, int z, boolean crossesX) {
    if (far == null || near.key.lod() == far.key.lod()) {
      return;
    }
    int step = Math.min(near.key.lod().step(), far.key.lod().step());
    int originX = originX();
    int originZ = originZ();
    AtlasTile first = near.tile;
    AtlasTile second = far.tile;
    for (int offset = 0; offset < SIZE
        && seams.data.size() <= MAX_SEAM_WORDS - 2 * AtlasMesh.WORDS_PER_FACE; offset += step) {
      int wx = crossesX ? x : x + offset;
      int wz = crossesX ? z + offset : z;
      int ax = crossesX ? wx - 1 : wx;
      int az = crossesX ? wz : wz - 1;
      int a = first.columnAt(ax, az);
      int b = second.columnAt(wx, wz);
      if (first.source[a] == AtlasTile.MISSING || second.source[b] == AtlasTile.MISSING) {
        continue;
      }
      int endX = crossesX ? wx : wx + step;
      int endZ = crossesX ? wz + step : wz;
      float a0 = AtlasHeightfield.edge(first, a, ax, az, wx, wz);
      float a1 = AtlasHeightfield.edge(first, a, ax, az, endX, endZ);
      float b0 = AtlasHeightfield.edge(second, b, wx, wz, wx, wz);
      float b1 = AtlasHeightfield.edge(second, b, wx, wz, endX, endZ);
      if (a0 == b0 && a1 == b1) {
        continue;
      }
      boolean nearHigher = a0 + a1 > b0 + b1;
      AtlasTile tile = nearHigher ? first : second;
      int i = nearHigher ? a : b;
      int base = AtlasPalette.terrainTop(tile.color[i], tile.surface[i] > tile.ground[i]);
      Direction face = crossesX ? (nearHigher ? Direction.EAST : Direction.WEST)
          : (nearHigher ? Direction.SOUTH : Direction.NORTH);
      int color = AtlasPalette.lit(AtlasPalette.terrainSide(base), face, 1);
      seams.connect(wx - originX, wz - originZ, step, !crossesX, a0, a1, b0, b1, color);
    }
  }
}

