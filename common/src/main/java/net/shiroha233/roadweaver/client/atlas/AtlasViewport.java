package net.shiroha233.roadweaver.client.atlas;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.shiroha233.roadweaver.map.atlas.AtlasLod;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.map.atlas.AtlasTile.Key;

/** 正交相机在各档世界坐标网格上的可见范围。 */
record AtlasViewport(double x, double z, double sinYaw, double cosYaw,
                     double halfRight, double halfForward, double front, double back) {
  private static final int WORLD_LIMIT = 30_000_000;

  record Bounds(int left, int right, int top, int bottom) {}

  static AtlasViewport of(AtlasCamera camera, double width, double height, int minY, int maxY) {
    double padding = AtlasTile.SIZE / 4.0;
    double halfRight = width / (2 * camera.scale) + padding;
    double halfForward = height / (2 * camera.scale * Math.sin(camera.tilt())) + padding;
    double heightOffset = camera.overhead ? 0 : 1 / Math.tan(camera.tilt());
    return new AtlasViewport(camera.x, camera.z, Math.sin(camera.angle()), Math.cos(camera.angle()),
        halfRight, halfForward, halfForward + (maxY - camera.y) * heightOffset,
        -halfForward + (minY - camera.y) * heightOffset);
  }

  Bounds bounds(int span) {
    double centerX = x + (front + back) * .5 * sinYaw;
    double centerZ = z + (front + back) * .5 * cosYaw;
    double extentX = halfRight * Math.abs(cosYaw) + (front - back) * .5 * Math.abs(sinYaw);
    double extentZ = halfRight * Math.abs(sinYaw) + (front - back) * .5 * Math.abs(cosYaw);
    return new Bounds(bound(centerX - extentX, span), bound(centerX + extentX, span),
        bound(centerZ - extentZ, span), bound(centerZ + extentZ, span));
  }

  boolean includes(Key key) {
    double dx = key.minX() + key.span() * .5 - x;
    double dz = key.minZ() + key.span() * .5 - z;
    return includes(dx * cosYaw - dz * sinYaw, dx * sinYaw + dz * cosYaw, key.span());
  }

  private boolean includes(double right, double forward, int span) {
    double tile = span * .5 * (Math.abs(sinYaw) + Math.abs(cosYaw));
    return Math.abs(right) <= halfRight + tile && forward >= back - tile && forward <= front + tile;
  }

  List<Key> requests() {
    return requests(AtlasLod.FULL, false);
  }

  List<Key> requests(AtlasLod lod, boolean overlay) {
    int span = lod.span();
    var limits = bounds(span);
    List<Candidate> candidates = new ArrayList<>();
    for (int tz = limits.top(); tz <= limits.bottom(); tz++) {
      double dz = (tz + .5) * span - z;
      for (int tx = limits.left(); tx <= limits.right(); tx++) {
        double dx = (tx + .5) * span - x;
        double right = dx * cosYaw - dz * sinYaw;
        double forward = dx * sinYaw + dz * cosYaw;
        if (includes(right, forward, span)) {
          double priority = Math.max(Math.abs(right / halfRight), Math.abs(forward / halfForward));
          candidates.add(new Candidate(new Key(tx, tz, lod, overlay), priority));
        }
      }
    }
    candidates.sort(Comparator.comparingDouble(Candidate::priority));
    return candidates.stream().map(Candidate::key).toList();
  }

  private static int bound(double block, int span) {
    return Math.floorDiv((int) Math.floor(Math.clamp(block, -WORLD_LIMIT, WORLD_LIMIT)), span);
  }

  private record Candidate(Key key, double priority) {}
}

