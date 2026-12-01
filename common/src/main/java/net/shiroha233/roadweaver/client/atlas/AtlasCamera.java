package net.shiroha233.roadweaver.client.atlas;

import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import org.joml.Matrix4f;

/** 两种视图共用的正交相机，使用相对瓦片坐标避免远处抖动。 */
public final class AtlasCamera {
  static final double MIN_PITCH = Math.toRadians(25);
  private static final double WIDEST_VIEW_BLOCKS = 6144;
  double x;
  double y;
  double z;
  double scale = 4.0;
  private double targetScale = 4.0;
  private double zoomAnchorX;
  private double zoomAnchorZ;
  private double zoomAnchorScreenX;
  private double zoomAnchorScreenY;
  private double zoomAnchorPlane;
  private int zoomAnchorWidth;
  private int zoomAnchorHeight;
  private long lastZoomUpdateNanos;
  private boolean zooming;
  double yaw = Math.PI / 4;
  double pitch = Math.toRadians(40);
  boolean overhead;

  double angle() { return overhead ? 0 : yaw; }
  double tilt() { return overhead ? Math.PI / 2 : pitch; }

  double screenX(double wx, double wz, int width) {
    return width * 0.5 + scale * ((wx - x) * Math.cos(angle()) - (wz - z) * Math.sin(angle()));
  }

  double screenY(double wx, double wy, double wz, int height) {
    double forward = (wx - x) * Math.sin(angle()) + (wz - z) * Math.cos(angle());
    return height * 0.5 + scale * (forward * Math.sin(tilt()) - (wy - y) * Math.cos(tilt()));
  }

  double worldX(double sx, double sy, double plane, int w, int h) {
    if (overhead) { return x + (sx - w * .5) / scale; }
    double right = (sx - w * 0.5) / scale;
    double forward = ((sy - h * 0.5) / scale + (plane - y) * Math.cos(tilt())) / Math.sin(tilt());
    return x + right * Math.cos(angle()) + forward * Math.sin(angle());
  }

  double worldZ(double sx, double sy, double plane, int w, int h) {
    if (overhead) { return z + (sy - h * .5) / scale; }
    double right = (sx - w * 0.5) / scale;
    double forward = ((sy - h * 0.5) / scale + (plane - y) * Math.cos(tilt())) / Math.sin(tilt());
    return z - right * Math.sin(angle()) + forward * Math.cos(angle());
  }

  void pan(double dx, double dy) {
    cancelZoom();
    double right = dx / scale;
    double forward = dy / (scale * Math.sin(tilt()));
    x -= right * Math.cos(angle()) + forward * Math.sin(angle());
    z -= -right * Math.sin(angle()) + forward * Math.cos(angle());
    clamp();
  }

  void zoom(double amount, double sx, double sy, double plane, int w, int h) {
    cancelZoom();
    double beforeX = worldX(sx, sy, plane, w, h);
    double beforeZ = worldZ(sx, sy, plane, w, h);
    scale = Math.clamp(scale * Math.pow(1.24, amount), minimumScale(w, h), 26.0);
    x += beforeX - worldX(sx, sy, plane, w, h);
    z += beforeZ - worldZ(sx, sy, plane, w, h);
    clamp();
  }

  void zoomSmooth(double amount, double sx, double sy, double plane, int w, int h) {
    zoomAnchorX = worldX(sx, sy, plane, w, h);
    zoomAnchorZ = worldZ(sx, sy, plane, w, h);
    zoomAnchorScreenX = sx;
    zoomAnchorScreenY = sy;
    zoomAnchorPlane = plane;
    zoomAnchorWidth = w;
    zoomAnchorHeight = h;
    targetScale = Math.clamp(targetScale * Math.pow(1.24, amount), minimumScale(w, h), 26.0);
    lastZoomUpdateNanos = System.nanoTime();
    zooming = Math.abs(targetScale - scale) > 1.0e-5;
  }

  void advanceZoom(long nowNanos) {
    if (!zooming) {
      return;
    }
    double elapsedSeconds = Math.max(0, nowNanos - lastZoomUpdateNanos) / 1_000_000_000.0;
    lastZoomUpdateNanos = nowNanos;
    double blend = 1 - Math.exp(-elapsedSeconds / 0.14);
    double scaleRatio = Math.log(targetScale / scale);
    if (Math.abs(scaleRatio) < 0.002) {
      scale = targetScale;
      zooming = false;
    } else {
      scale *= Math.exp(scaleRatio * blend);
    }
    x += zoomAnchorX - worldX(zoomAnchorScreenX, zoomAnchorScreenY, zoomAnchorPlane,
        zoomAnchorWidth, zoomAnchorHeight);
    z += zoomAnchorZ - worldZ(zoomAnchorScreenX, zoomAnchorScreenY, zoomAnchorPlane,
        zoomAnchorWidth, zoomAnchorHeight);
    clamp();
  }

  void cancelZoom() {
    targetScale = scale;
    zooming = false;
  }

  void resize(int w, int h) {
    scale = Math.max(scale, minimumScale(w, h));
    targetScale = Math.max(targetScale, minimumScale(w, h));
  }

  private static double minimumScale(int w, int h) {
    return Math.min(Math.max(1, Math.max(w, h * 1.4)) / WIDEST_VIEW_BLOCKS, 26.0);
  }

  private void clamp() {
    x = Math.clamp(x, -29_999_984, 29_999_984);
    z = Math.clamp(z, -29_999_984, 29_999_984);
  }

  record Hit(int x, int z, double height, AtlasTile tile, int column) {}
  interface Tiles { AtlasTile at(int x, int z); }

  Hit ground(double sx, double sy, int w, int h, int minY, int maxY, Tiles tiles) {
    double startX = worldX(sx, sy, maxY, w, h);
    double startZ = worldZ(sx, sy, maxY, w, h);
    double slope = overhead ? 0 : -1 / Math.tan(tilt());
    double dx = slope * Math.sin(angle());
    double dz = slope * Math.cos(angle());
    int bx = (int) Math.floor(startX), bz = (int) Math.floor(startZ);
    int stepX = (int) Math.signum(dx), stepZ = (int) Math.signum(dz);
    double nextX = dx == 0 ? Double.POSITIVE_INFINITY : (bx + (dx > 0 ? 1 : 0) - startX) / dx;
    double nextZ = dz == 0 ? Double.POSITIVE_INFINITY : (bz + (dz > 0 ? 1 : 0) - startZ) / dz;
    double deltaX = dx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dx);
    double deltaZ = dz == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dz);
    // Traverse every crossed column, including the vertical face hit at its entry boundary.
    for (double entry = 0; entry <= maxY - minY; ) {
      double exit = Math.min(nextX, nextZ);
      AtlasTile tile = tiles.at(bx, bz);
      if (tile != null && entry < exit) {
        int i = tile.columnAt(bx, bz);
        double hit = Math.max(entry, maxY - tile.surface[i]);
        if (tile.source[i] != AtlasTile.MISSING && hit < exit && hit <= maxY - minY) {
          return new Hit(bx, bz, maxY - hit, tile, i);
        }
      }
      if (nextX == exit) { bx += stepX; nextX += deltaX; }
      if (nextZ == exit) { bz += stepZ; nextZ += deltaZ; }
      entry = exit;
    }
    return null;
  }

  Matrix4f transform(Matrix4f matrix, int originX, int originZ, int w, int h) {
    float a = (float) (2 * scale / w);
    float b = (float) (2 * scale / h);
    float c = (float) Math.cos(angle());
    float s = (float) Math.sin(angle());
    float e = (float) Math.sin(tilt());
    float f = (float) Math.cos(tilt());
    float d = -1f / 131072;
    return matrix.set(a*c, -b*e*s, d*f*s, 0, 0, b*f, d*e, 0,
        -a*s, -b*e*c, d*f*c, 0, 0, 0, 0.5f, 1)
        .translate((float) (originX - x), (float) -y, (float) (originZ - z));
  }

  boolean onScreen(int x, int z, int size, float minY, float maxY, int width, int height) {
    double cx = x + size * .5;
    double cz = z + size * .5;
    double halfWidth = scale * (size * .5 + 1)
        * (Math.abs(Math.cos(angle())) + Math.abs(Math.sin(angle())));
    double halfHeight = halfWidth * Math.sin(tilt())
        + scale * (maxY - minY) * .5 * Math.cos(tilt());
    return Math.abs(screenX(cx, cz, width) - width * .5) <= width * .5 + halfWidth + 5
        && Math.abs(screenY(cx, (minY + maxY) * .5, cz, height) - height * .5)
            <= height * .5 + halfHeight + 5;
  }
}

