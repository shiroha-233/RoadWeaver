package net.shiroha233.roadweaver.terrain.opencl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.NoSuchElementException;
import java.util.Set;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightGridRequest;
import org.junit.jupiter.api.Test;

class OpenCLGridColumnsTest {
  @Test
  void preservesOutputIndicesAcrossNegativeChunkBoundaries() {
    var cursor = new OpenCLGridColumns(new AccurateHeightGridRequest(-1, -1, 3, 3, 1));
    int[] indices = new int[9];
    for (int i = 0; i < indices.length; i++) {
      indices[i] = cursor.nextInt();
    }
    assertArrayEquals(new int[] {0, 1, 2, 3, 6, 4, 5, 7, 8}, indices);
    assertFalse(cursor.hasNext());
    assertThrows(NoSuchElementException.class, cursor::nextInt);
  }

  @Test
  void visitsEachColumnOnceAndFinishesEachChunkBeforeLeaving() {
    for (int origin : new int[] {-33, -17, -1, 0, 7, 16}) {
      for (int step : new int[] {1, 3, 4, 7, 16, 17, 32}) {
        verifyCoverage(new AccurateHeightGridRequest(origin, -origin, 35, 19, step));
      }
    }
    // More than the old 64-chunk cache limit in each row.
    verifyCoverage(new AccurateHeightGridRequest(0, 0, 260, 16, 4));
  }

  @Test
  void skipsEmptyChunksForVerySparseGrids() {
    verifyCoverage(new AccurateHeightGridRequest(-30000000, -30000000, 61, 61, 1000000));
    verifyCoverage(new AccurateHeightGridRequest(Integer.MAX_VALUE, Integer.MIN_VALUE, 1, 1, 1));
  }

  private static void verifyCoverage(AccurateHeightGridRequest request) {
    boolean[] visited = new boolean[request.sampleCount()];
    Set<Long> finishedChunks = new HashSet<>();
    Long previous = null;
    int count = 0;
    var cursor = new OpenCLGridColumns(request);
    while (cursor.hasNext()) {
      int index = cursor.nextInt();
      assertTrue(index >= 0 && index < visited.length);
      assertFalse(visited[index], "column repeated: " + index);
      visited[index] = true;
      long key = ChunkPos.pack(request.blockX(index) >> 4, request.blockZ(index) >> 4);
      if (previous != null && previous.longValue() != key) {
        finishedChunks.add(previous);
        assertFalse(finishedChunks.contains(key), "chunk revisited: " + key);
      }
      previous = key;
      count++;
    }
    assertEquals(request.sampleCount(), count);
    assertThrows(NoSuchElementException.class, cursor::nextInt);
  }
}
