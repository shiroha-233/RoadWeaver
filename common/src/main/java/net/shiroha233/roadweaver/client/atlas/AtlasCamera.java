package net.shiroha233.roadweaver.client.atlas;

import net.shiroha233.roadweaver.map.atlas.AtlasLod;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import org.joml.Matrix4f;

/** 两种视图共用的正交相机，使用相对瓦片坐标避免远处抖动。 */
public final class AtlasCamera {
  static final double MIN_PITCH = Math.toRadians(25);
  private static final double OPEN_VIEW_BLOCKS = 1536;
  private static final double WIDEST_VIEW_BLOCKS = 12_288;
  private static final double MAX_SCALE = 26;
  private static final long FINE_ZOOM_DELAY = 120_000_000L;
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
  private long fineAt;
  private boolean zooming;
  private boolean sized;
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
    scale = targetScale = Math.clamp(scale * Math.pow(1.24, amount), minimumScale(w, h), MAX_SCALE);
    x += beforeX - worldX(sx, sy, plane, w, h);
    z += beforeZ - worldZ(sx, sy, plane, w, h);
    clamp();
  }

  void zoomSmooth(double amount, double sx, double sy, double plane, int w, int h) {
    zoomSmooth(amount, sx, sy, plane, w, h, System.nanoTime());
  }

  void zoomSmooth(double amount, double sx, double sy, double plane, int w, int h, long now) {
    zoomAnchorX = worldX(sx, sy, plane, w, h);
    zoomAnchorZ = worldZ(sx, sy, plane, w, h);
    zoomAnchorScreenX = sx;
    zoomAnchorScreenY = sy;
    zoomAnchorPlane = plane;
    zoomAnchorWidth = w;
    zoomAnchorHeight = h;
    targetScale = Math.clamp(targetScale * Math.pow(1.24, amount), minimumScale(w, h), MAX_SCALE);
    lastZoomUpdateNanos = now;
    fineAt = now + FINE_ZOOM_DELAY;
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
    if (!sized && w > 0 && h > 0) {
      scale = targetScale = Math.min(viewSize(w, h) / OPEN_VIEW_BLOCKS, MAX_SCALE);
      sized = true;
    }
    scale = Math.max(scale, minimumScale(w, h));
    targetScale = Math.max(targetScale, minimumScale(w, h));
  }

  double viewSpan(int w, int h) {
    return viewSize(w, h) / scale;
  }

  AtlasLod currentLod(AtlasLod previous, int w, int h) {
    return AtlasLod.select(viewSpan(w, h), previous);
  }

  AtlasLod requestLod(AtlasLod current, int w, int h, long now) {
    AtlasLod target = AtlasLod.select(viewSize(w, h) / targetScale, current);
    if (target.ordinal() > current.ordinal()) {
      return target;
    }
    return current == AtlasLod.FULL && fineAt != 0 && now - fineAt < 0 ? AtlasLod.FOUR : current;
  }

  private static double viewSize(int w, int h) {
    return Math.max(1, Math.max(w, h * 1.4));
  }

  private static double minimumScale(int w, int h) {
    return Math.min(viewSize(w, h) / WIDEST_VIEW_BLOCKS, MAX_SCALE);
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
    double end = maxY - minY;
    for (double entry = 0; entry <= end; ) {
      int bx = rayBlock(startX, dx, entry);
      int bz = rayBlock(startZ, dz, entry);
      AtlasTile tile = tiles.at(bx, bz);
      int step = tile == null ? AtlasTile.SIZE : tile.key.lod().step();
      double exit = Math.min(rayExit(startX, dx, bx, step), rayExit(startZ, dz, bz, step));
      if (tile != null && entry < exit) {
        int i = tile.columnAt(bx, bz);
        if (tile.source[i] != AtlasTile.MISSING) {
          double hit = AtlasHeightfield.smooth(tile) && tile.surface[i] == tile.ground[i]
              ? AtlasHeightfield.intersect(tile, i, startX, startZ, dx, dz, maxY,
                  entry, Math.min(exit, end))
              : Math.max(entry, maxY - tile.surface[i]);
          if (hit < exit && hit <= end) {
            return new Hit(rayBlock(startX, dx, hit), rayBlock(startZ, dz, hit), maxY - hit,
                tile, i);
          }
        }
      }
      entry = exit;
    }
    return null;
  }

  private static int rayBlock(double start, double slope, double at) {
    return (int) Math.floor(start + slope * at + Math.signum(slope) * 1e-7);
  }

  private static double rayExit(double start, double slope, int block, int step) {
    if (slope == 0) {
      return Double.POSITIVE_INFINITY;
    }
    int edge = Math.floorDiv(block, step) * step + (slope > 0 ? step : 0);
    return (edge - start) / slope;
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

