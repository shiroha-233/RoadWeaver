package net.shiroha233.roadweaver.client.atlas;

import net.shiroha233.roadweaver.map.atlas.AtlasLod;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 远景网格与地表拾取共用的高度场，角点由四个相邻采样单元共享。 */
final class AtlasHeightfield {
  static boolean smooth(AtlasTile tile) {
    return tile.key.lod().step() >= AtlasLod.EIGHT.step();
  }

  static float corner(AtlasTile tile, int column) {
    int sum = 0;
    int count = 0;
    int ceiling = Integer.MAX_VALUE;
    for (int row = column - AtlasTile.EDGE; row <= column; row += AtlasTile.EDGE) {
      for (int i = row - 1; i <= row; i++) {
        if (tile.source[i] == AtlasTile.MISSING) {
          continue;
        }
        int floor = tile.ground[i];
        sum += floor;
        count++;
        if (tile.surface[i] > floor) {
          ceiling = Math.min(ceiling, tile.surface[i] - 1);
        }
      }
    }
    return count == 0 ? 0 : Math.min((float) sum / count, ceiling);
  }

  static double height(AtlasTile tile, int column, double u, double v) {
    float ne = corner(tile, column + 1);
    float sw = corner(tile, column + AtlasTile.EDGE);
    if (u + v <= 1) {
      return corner(tile, column) * (1 - u - v) + ne * u + sw * v;
    }
    float se = corner(tile, column + AtlasTile.EDGE + 1);
    return ne * (1 - v) + sw * (1 - u) + se * (u + v - 1);
  }

  static float edge(AtlasTile tile, int column, int cellX, int cellZ, int x, int z) {
    if (!smooth(tile)) {
      return tile.ground[column];
    }
    int step = tile.key.lod().step();
    double u = (double) (x - cellX + Math.floorMod(cellX, step)) / step;
    double v = (double) (z - cellZ + Math.floorMod(cellZ, step)) / step;
    return (float) height(tile, column, u, v);
  }

  static double intersect(AtlasTile tile, int column, double x, double z, double dx, double dz,
                          int top, double entry, double exit) {
    int step = tile.key.lod().step();
    int cellX = tile.key.minX() + (column % AtlasTile.EDGE - 1) * step;
    int cellZ = tile.key.minZ() + (column / AtlasTile.EDGE - 1) * step;
    double u = (x - cellX) / step;
    double v = (z - cellZ) / step;
    double du = dx / step;
    double dv = dz / step;
    double gap = top - entry - height(tile, column, u + du * entry, v + dv * entry);
    if (gap <= 0) {
      return entry;
    }
    double diagonal = (1 - u - v) / (du + dv);
    if (diagonal > entry && diagonal < exit) {
      double diagonalGap = top - diagonal
          - height(tile, column, u + du * diagonal, v + dv * diagonal);
      if (diagonalGap <= 0) {
        return entry + (diagonal - entry) * gap / (gap - diagonalGap);
      }
      entry = diagonal;
      gap = diagonalGap;
    }
    double exitGap = top - exit - height(tile, column, u + du * exit, v + dv * exit);
    return exitGap <= 0 ? entry + (exit - entry) * gap / (gap - exitGap)
        : Double.POSITIVE_INFINITY;
  }

  private AtlasHeightfield() {}
}

