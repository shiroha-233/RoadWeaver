package net.shiroha233.roadweaver.terrain.opencl;

import java.util.NoSuchElementException;
import java.util.PrimitiveIterator;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightGridRequest;

final class OpenCLGridColumns implements PrimitiveIterator.OfInt {
  private final AccurateHeightGridRequest request;
  private int minX;
  private int minZ;
  private int endX;
  private int endZ;
  private int x;
  private int z;

  OpenCLGridColumns(AccurateHeightGridRequest request) {
    this.request = request;
    endX = chunkEnd(request.minX(), 0, request.width());
    endZ = chunkEnd(request.minZ(), 0, request.height());
  }

  @Override
  public boolean hasNext() {
    return minZ < request.height();
  }

  @Override
  public int nextInt() {
    if (!hasNext()) {
      throw new NoSuchElementException();
    }
    int index = z * request.width() + x;
    if (++x == endX) {
      x = minX;
      if (++z == endZ) {
        minX = endX;
        if (minX == request.width()) {
          minX = 0;
          minZ = endZ;
          if (hasNext()) {
            endZ = chunkEnd(request.minZ(), minZ, request.height());
          }
        }
        if (hasNext()) {
          endX = chunkEnd(request.minX(), minX, request.width());
        }
        x = minX;
        z = minZ;
      }
    }
    return index;
  }

  private int chunkEnd(int minimum, int from, int size) {
    int block = Math.addExact(minimum, Math.multiplyExact(from, request.step()));
    int columns = (15 - Math.floorMod(block, 16)) / request.step() + 1;
    return from + Math.min(columns, size - from);
  }
}
