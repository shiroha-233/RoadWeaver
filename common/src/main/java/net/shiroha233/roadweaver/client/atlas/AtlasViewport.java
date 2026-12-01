package net.shiroha233.roadweaver.client.atlas;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.map.atlas.AtlasTile.Key;

/** Orthographic screen footprint on the fixed world-aligned tile grid. */
record AtlasViewport(double x, double z, double sinYaw, double cosYaw,
                     double halfRight, double halfForward, double front, double back) {
  private static final int WORLD_LIMIT = 30_000_000;
  private static final int SIZE = AtlasTile.SIZE;

  static AtlasViewport of(AtlasCamera camera, double width, double height, int minY, int maxY) {
    double padding = SIZE / 4.0;
    double halfRight = width / (2 * camera.scale) + padding;
    double halfForward = height / (2 * camera.scale * Math.sin(camera.tilt())) + padding;
    double heightOffset = camera.overhead ? 0 : 1 / Math.tan(camera.tilt());
    return new AtlasViewport(camera.x, camera.z, Math.sin(camera.angle()), Math.cos(camera.angle()),
        halfRight, halfForward, halfForward + (maxY - camera.y) * heightOffset,
        -halfForward + (minY - camera.y) * heightOffset);
  }

  private double halfTile() {
    return SIZE * .5 * (Math.abs(sinYaw) + Math.abs(cosYaw));
  }

  private boolean includes(double right, double forward) {
    double tile = halfTile();
    return Math.abs(right) <= halfRight + tile && forward >= back - tile && forward <= front + tile;
  }

  boolean includes(Key key) {
    double dx = key.minX() + SIZE * .5 - x;
    double dz = key.minZ() + SIZE * .5 - z;
    return includes(dx * cosYaw - dz * sinYaw, dx * sinYaw + dz * cosYaw);
  }

  List<Key> requests() {
    double centerX = x + (front + back) * .5 * sinYaw;
    double centerZ = z + (front + back) * .5 * cosYaw;
    double extentX = halfRight * Math.abs(cosYaw) + (front - back) * .5 * Math.abs(sinYaw);
    double extentZ = halfRight * Math.abs(sinYaw) + (front - back) * .5 * Math.abs(cosYaw);
    int left = bound(centerX - extentX);
    int right = bound(centerX + extentX);
    int top = bound(centerZ - extentZ);
    int bottom = bound(centerZ + extentZ);
    List<Candidate> candidates = new ArrayList<>();
    for (int tz = top; tz <= bottom; tz++) {
      double dz = (tz + .5) * SIZE - z;
      for (int tx = left; tx <= right; tx++) {
        double dx = (tx + .5) * SIZE - x;
        double r = dx * cosYaw - dz * sinYaw;
        double f = dx * sinYaw + dz * cosYaw;
        if (includes(r, f)) {
          // First fill the center and the footprint near the camera height, then the outer relief.
          double priority = Math.max(Math.abs(r / halfRight), Math.abs(f / halfForward));
          candidates.add(new Candidate(new Key(tx, tz), priority));
        }
      }
    }
    candidates.sort(Comparator.comparingDouble(Candidate::priority));
    return candidates.stream().map(Candidate::key).toList();
  }

  private static int bound(double block) {
    return Math.floorDiv((int) Math.floor(Math.clamp(block, -WORLD_LIMIT, WORLD_LIMIT)), SIZE);
  }

  private record Candidate(Key key, double priority) {}
}
