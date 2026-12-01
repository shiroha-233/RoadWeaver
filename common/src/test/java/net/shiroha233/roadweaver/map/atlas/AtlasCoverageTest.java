package net.shiroha233.roadweaver.map.atlas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AtlasCoverageTest {
  @Test void aDamagedMaskDoesNotBlockAnotherPlayerOrLoseNewExploration(@TempDir Path dir)
      throws Exception {
    var index = new ExplorationIndex(dir);
    var damagedPlayer = UUID.randomUUID();
    var blockedPlayer = UUID.randomUUID();
    var otherPlayer = UUID.randomUUID();
    var bad = dir.resolve(damagedPlayer.toString()).resolve("-1.0.bits");
    Files.createDirectories(bad.getParent());
    Files.write(bad, new byte[129]);
    Files.createFile(dir.resolve(blockedPlayer.toString()));
    index.record(damagedPlayer, -1, 7);
    index.record(blockedPlayer, -2, 7);
    index.record(otherPlayer, -3, 7);
    index.flush();

    var loaded = new ExplorationIndex(dir);
    assertTrue(loaded.permits(damagedPlayer, -1, 7));
    assertFalse(loaded.permits(damagedPlayer, -2, 7));
    assertTrue(loaded.permits(otherPlayer, -3, 7));
    assertTrue(index.permits(blockedPlayer, -2, 7));
    Files.delete(dir.resolve(blockedPlayer.toString()));
    index.flush();
    assertTrue(new ExplorationIndex(dir).permits(blockedPlayer, -2, 7));
  }

  @Test void writesOutsideAuthorizedBoundaryKeepTheSameSurfaceVersion() {
    var revisions = new AreaRevisions();
    long adjacent = 1L << 31;
    revisions.change(-1, -5);
    assertTrue(revisions.atMask(adjacent, -2, -10, 6) > 0);
    long before = revisions.atMask(adjacent, -2, -10, 6);
    revisions.change(0, -5);
    assertEquals(before, revisions.atMask(adjacent, -2, -10, 6));
    revisions.change(-1, -5);
    assertTrue(revisions.atMask(adjacent, -2, -10, 6) > before);
  }

  @Test void snapshotEntriesShareCountTimeAndPendingBudgetsAcrossTheTick() {
    var budget = new AtlasWorld.CaptureBudget();
    for (int i = 0; i < 8; i++) {
      assertTrue(budget.available(12, 0));
      budget.spent(0);
    }
    assertFalse(budget.available(12, 0));
    assertFalse(budget.available(13, 16));
    assertTrue(budget.available(13, 15));
    budget.spent(2_000_000);
    assertFalse(budget.available(13, 0));
    assertTrue(budget.available(14, 0));
  }

  @Test void negativeIndicesStayInsideTheirRegion() {
    var covered = AtlasTile.Key.at(-1, -1);
    var adjacent = AtlasTile.Key.at(-65, -1);
    var key = AtlasCoverage.Key.at(covered);
    assertEquals(new AtlasCoverage.Key(-1, -1), key);
    var region = new AtlasCoverage(key);
    region.addArea(-20, -1, 150, 100);
    assertTrue(AtlasCoverage.contains(region.mask, covered));
    assertFalse(AtlasCoverage.contains(region.mask, adjacent));
    assertFalse(region.isFull());
  }

  @Test void explorationOnlyAddsTheCurrentPlayersTiles(@TempDir Path dir) throws Exception {
    var index = new ExplorationIndex(dir);
    UUID alex = UUID.randomUUID(), steve = UUID.randomUUID();
    var visited = AtlasTile.Key.at(-17, 32);
    var other = AtlasTile.Key.at(-120, 32);
    index.record(alex, -2, 2);
    index.flush();
    index.record(steve, -8, 2);
    var key = AtlasCoverage.Key.at(visited);
    var a = new AtlasCoverage(key);
    var b = new AtlasCoverage(key);
    index.addCoverage(alex, a);
    index.addCoverage(steve, b);
    assertTrue(AtlasCoverage.contains(a.mask, visited));
    assertFalse(AtlasCoverage.contains(a.mask, other));
    assertFalse(AtlasCoverage.contains(b.mask, visited));
    assertTrue(AtlasCoverage.contains(b.mask, other));
    assertTrue(index.regionMask(alex, -1, 0).get(30 + 2 * 32));
    assertFalse(index.regionMask(steve, -1, 0).get(30 + 2 * 32));
  }

  @Test
  void coarseTilesUseWorldAlignedCoverageAcrossNegativeRegionBoundaries() {
    var coarse = AtlasTile.Key.at(-2000, 5, AtlasLod.SIXTEEN, false);
    assertEquals(new AtlasCoverage.Key(-1, 0), AtlasCoverage.Key.at(coarse));
    var region = new AtlasCoverage(AtlasCoverage.Key.at(coarse));
    region.addArea(-1040, 1000, -1040, 1000);
    assertTrue(AtlasCoverage.contains(region.mask, coarse));
    assertFalse(AtlasCoverage.contains(region.mask,
        AtlasTile.Key.at(-1024, 5, AtlasLod.SIXTEEN, false)));
    assertEquals(-2048, coarse.minX());
    assertEquals(20, AtlasLodStore.sampleIndex(-1, -1, AtlasLod.SIXTEEN));
    assertEquals(19, AtlasLodStore.sampleIndex(-1, -1, AtlasLod.EIGHT));
    assertEquals(15, AtlasLodStore.sampleIndex(-1, -1, AtlasLod.FOUR));
  }

  @Test
  void queuedCoarseCaptureCanBeReplacedWhenTheQueueIsFull(@TempDir Path dir) {
    var store = new AtlasLodStore(null, dir);
    var samples = AtlasLodStore.fromSnapshot(new SurfaceSnapshot());
    for (int x = -1; x < 255; x++) {
      assertTrue(store.offer(new ChunkPos(x, 0), samples));
    }
    assertFalse(store.hasQueueSpace());
    assertFalse(store.offer(new ChunkPos(255, 0), samples));
    var existing = new ChunkPos(-1, 0);
    assertTrue(store.canOffer(existing.pack()));
    assertTrue(store.offer(existing, samples));
  }
}

