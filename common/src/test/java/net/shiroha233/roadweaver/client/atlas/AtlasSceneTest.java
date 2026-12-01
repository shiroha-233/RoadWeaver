package net.shiroha233.roadweaver.client.atlas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import net.shiroha233.roadweaver.map.atlas.AtlasLod;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.map.atlas.AtlasTile.Key;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

class AtlasSceneTest {
  private static final int W = 854, H = 480;

  @Test void tileUniformsKeepDistinctOriginsAndMatchOverlayPixels() {
    var camera = new AtlasCamera();
    var west = new AtlasScene.Slot(Key.at(-29_999_969, 29_999_951));
    var east = new AtlasScene.Slot(new Key(west.key.x() + 1, west.key.z()));
    camera.x = west.key.minX() + 12.75;
    camera.y = 93;
    camera.z = west.key.minZ() + 7.5;
    for (double angle : new double[] {0, .78, 2.3, -2.8}) {
      for (boolean flat : new boolean[] {false, true}) {
        camera.yaw = angle;
        camera.overhead = flat;
        var a = west.transform(camera, W, H);
        var b = east.transform(camera, W, H);
        // Serialize after submitting both tiles, just as the GPU uniform batch does.
        var bytes = ByteBuffer.allocateDirect(160).order(ByteOrder.nativeOrder());
        a.write(bytes);
        var left = new Matrix4f(bytes.rewind());
        b.write(bytes.rewind());
        var right = new Matrix4f(bytes.rewind());
        assertNotEquals(left, right);
        var seamA = left.transform(new Vector4f(AtlasTile.SIZE, 98, 5, 1));
        var seamB = right.transform(new Vector4f(0, 98, 5, 1));
        assertTrue(seamA.equals(seamB, 1e-5f));
        assertEquals(camera.screenX(east.key.minX(), east.key.minZ() + 5, W), (1 + seamB.x) * W / 2, .001);
        assertEquals(camera.screenY(east.key.minX(), 98, east.key.minZ() + 5, H), (1 - seamB.y) * H / 2, .001);
      }
    }
  }

  @Test void orbitKeepsTheCenterTileAndPanAddsOnlyNewEdges() {
    var camera = new AtlasCamera();
    camera.x = -546.3; camera.y = 131; camera.z = 744.25;
    Key center = Key.at(-547, 744);
    assertEquals(-576, center.minX());
    var initial = AtlasViewport.of(camera, W, H, -64, 320);
    assertEquals(center, initial.requests().getFirst());
    for (int i = 0; i < 24; i++) {
      camera.yaw = Math.PI / 12 * i;
      var orbit = AtlasViewport.of(camera, W, H, -64, 320);
      assertTrue(orbit.requests().contains(center));
      assertTrue(orbit.includes(center));
    }
    camera.yaw = Math.PI / 4;
    Set<Key> before = new HashSet<>(initial.requests());
    assertEquals(before.size(), initial.requests().size());
    camera.x += AtlasTile.SIZE;
    var panned = AtlasViewport.of(camera, W, H, -64, 320);
    var shifted = before.stream().map(k -> new Key(k.x() + 1, k.z())).collect(Collectors.toSet());
    assertEquals(shifted, Set.copyOf(panned.requests()));
    assertTrue(panned.requests().stream().filter(before::contains).count() > before.size() / 2);
  }

  @Test void zoomExpandsCoverageUsingTheSameTileKeys() {
    var camera = new AtlasCamera();
    camera.x = -73.5; camera.y = 67; camera.z = -.25;
    Set<Key> near = Set.copyOf(AtlasViewport.of(camera, W, H, -64, 320).requests());
    camera.zoom(-7, W * .5, H * .5, camera.y, W, H);
    var far = AtlasViewport.of(camera, W, H, -64, 320);
    assertTrue(far.requests().size() > near.size() * 2);
    assertTrue(far.requests().containsAll(near));
    assertTrue(near.stream().allMatch(far::includes));
    camera.overhead = true;
    assertTrue(AtlasViewport.of(camera, W, H, -64, 320).requests().contains(Key.at(-74, -1)));
    camera.overhead = false;
    camera.zoom(7, W * .5, H * .5, camera.y, W, H);
    assertEquals(near, Set.copyOf(AtlasViewport.of(camera, W, H, -64, 320).requests()));
  }

  @Test
  void widestViewAnchorsThePointerInBothViews() {
    for (boolean overhead : new boolean[] {false, true}) {
      var camera = new AtlasCamera();
      camera.resize(W, H);
      camera.overhead = overhead;
      camera.x = -2048.5;
      camera.y = 65;
      camera.z = -192.25;
      double sx = W * .4;
      double sy = H * .61;
      double pinnedX = camera.worldX(sx, sy, 67, W, H);
      double pinnedZ = camera.worldZ(sx, sy, 67, W, H);
      long now = 1_000_000_000L;
      camera.zoomSmooth(-100, sx, sy, 67, W, H, now);
      camera.advanceZoom(now + 2_000_000_000L);
      camera.advanceZoom(now + 2_016_000_000L);
      assertEquals(12_288, camera.viewSpan(W, H), 1e-8);
      assertEquals(sx, camera.screenX(pinnedX, pinnedZ, W), 1e-8);
      assertEquals(sy, camera.screenY(pinnedX, 67, pinnedZ, H), 1e-8);
    }
  }

  @Test void roadInstancesKeepTheirHeightsAndPhaseAtNegativeTileSeams() {
    var west = new AtlasTile(Key.at(-65, -1));
    var east = new AtlasTile(Key.at(-64, -1));
    west.roads.add(new AtlasTile.Line(-67, 67, -7, -64, 68, -6, 2, "tunnel", 5, 8));
    east.roads.add(new AtlasTile.Line(-64, 68, -6, -60, 70, -6, 2, "tunnel", 8, 12));
    east.roads.add(new AtlasTile.Line(-60, 70, -6, -44, 70, -6, 3, "bridge", 0, 16));
    int[] a = AtlasRoadMesh.build(west);
    int[] b = AtlasRoadMesh.build(east);
    assertEquals(1 * AtlasRoadMesh.WORDS_PER_LINE, a.length);
    assertEquals(2 * AtlasRoadMesh.WORDS_PER_LINE, b.length);
    assertEquals(AtlasTile.SIZE, Float.intBitsToFloat(a[3]));
    assertEquals(0, Float.intBitsToFloat(b[0]));
    assertEquals(a[4], b[1]);
    assertEquals(a[5], b[2]);
    assertEquals(a[9], b[9]);
    assertEquals(a[8], b[7]);
    assertEquals(-2, Float.intBitsToFloat(a[6]));
    assertEquals(3, Float.intBitsToFloat(b[AtlasRoadMesh.WORDS_PER_LINE + 6]));
  }

  @Test void meshMergesEqualPlatesAtTheirExactHeights() {
    var tile = new AtlasTile(Key.at(-1, -1));
    for (int z = -1; z <= AtlasTile.SIZE; z++) {
      for (int x = -1; x <= AtlasTile.SIZE; x++) {
        tile.set(AtlasTile.index(x, z), 59, 63, 0xff7d9d59, AtlasTile.SEED, 1);
      }
    }
    var mesh = AtlasMesh.build(tile, new AtlasMesh.Materials());
    assertEquals(1, mesh.opaqueFaces());
    assertEquals(2 * AtlasMesh.WORDS_PER_FACE, mesh.words().length);
    assertEquals(59, mesh.minY());
    assertEquals(63, mesh.maxY());
    assertEquals(AtlasTile.SIZE, Float.intBitsToFloat(mesh.words()[3]));
  }

  @Test void pickIntersectsNarrowCliffFaceAndUsesNegativeBlockCoordinates() {
    var camera = new AtlasCamera();
    camera.x = -.25; camera.y = 80; camera.z = 0;
    camera.yaw = 0; camera.pitch = AtlasCamera.MIN_PITCH;
    var tile = new AtlasTile(new Key(-1, 0));
    int cliff = tile.columnAt(-1, 1);
    tile.set(cliff, 86, 86, 0, AtlasTile.SEED, 1);
    AtlasCamera.Tiles tiles = (x, z) -> Key.at(x, z).equals(tile.key) ? tile : null;
    var hit = camera.ground(W * .5, H * .5, W, H, -64, 320, tiles);
    assertNotNull(hit);
    assertEquals(-1, hit.x());
    assertEquals(1, hit.z());
    assertEquals(camera.y + 2 * Math.tan(camera.pitch), hit.height(), 1e-7);
    double wx = camera.worldX(W * .5, H * .5, hit.height(), W, H);
    double wz = camera.worldZ(W * .5, H * .5, hit.height(), W, H);
    camera.zoom(2, W * .5, H * .5, hit.height(), W, H);
    assertEquals(W * .5, camera.screenX(wx, wz, W), 1e-7);
    assertEquals(H * .5, camera.screenY(wx, hit.height(), wz, H), 1e-7);
    camera.overhead = true;
    camera.z = 1.3;
    hit = camera.ground(W * .5, H * .5, W, H, -64, 320, tiles);
    assertNotNull(hit);
    assertEquals(-1, hit.x());
    assertEquals(1, hit.z());
    assertEquals(86, hit.height());
  }

  @Test
  void residentAndPendingUploadsShareTheSameBudget() {
    var budget = new AtlasResidency(96);
    assertTrue(budget.reserve(70));
    assertTrue(budget.reserve(20));
    assertFalse(budget.reserve(7));
    budget.release(20);
    assertTrue(budget.reserve(26));
    assertFalse(budget.reserve(1));
  }

  @Test
  void fullDetailAppearsAtUsefulSpansInWideAndTallViewports() {
    AtlasLod[] levels = AtlasLod.values();
    int[] spans = {768, 3_072, 6_144};
    for (int i = 0; i < spans.length; i++) {
      AtlasLod finer = levels[i];
      AtlasLod coarser = levels[i + 1];
      assertEquals(finer, AtlasLod.select(spans[i], finer));
      assertEquals(coarser, AtlasLod.select(spans[i], coarser));
      assertEquals(coarser, AtlasLod.select(spans[i] * 1.11, finer));
      assertEquals(finer, AtlasLod.select(spans[i] * .89, coarser));
    }
    for (int[] dimensions : new int[][] {{W, H}, {H, W}}) {
      int width = dimensions[0];
      int height = dimensions[1];
      var camera = new AtlasCamera();
      camera.resize(width, height);
      assertEquals(384, camera.viewSpan(width, height), 1e-7);
      assertEquals(AtlasLod.FULL, camera.currentLod(AtlasLod.FOUR, width, height));
      double sx = width * .5;
      double sy = height * .5;
      camera.zoom(-4, sx, sy, 0, width, height);
      assertEquals(AtlasLod.FOUR, camera.currentLod(AtlasLod.FULL, width, height));
      camera.zoom(1.5, sx, sy, 0, width, height);
      assertTrue(camera.viewSpan(width, height) > 640);
      assertEquals(AtlasLod.FULL, camera.currentLod(AtlasLod.FOUR, width, height));
      camera.zoom(-100, sx, sy, 0, width, height);
      assertEquals(12_288, camera.viewSpan(width, height), 1e-7);
      assertEquals(AtlasLod.SIXTEEN, camera.currentLod(AtlasLod.FULL, width, height));
    }
  }

  @Test
  void zoomDelaysFullDetailAfterInputAndRequestsCoarserDetailBeforeTheAnimation() {
    var camera = new AtlasCamera();
    camera.resize(W, H);
    camera.zoom(100, W * .5, H * .5, 0, W, H);
    long now = 1_000_000_000L;
    camera.zoomSmooth(1, W * .5, H * .5, 0, W, H, now);
    assertEquals(AtlasLod.FOUR, camera.requestLod(AtlasLod.FULL, W, H, now + 119_000_000));
    assertEquals(AtlasLod.FULL, camera.requestLod(AtlasLod.FULL, W, H, now + 120_000_000));
    camera.zoomSmooth(-100, W * .5, H * .5, 0, W, H, now + 150_000_000);
    assertEquals(AtlasLod.FULL, camera.currentLod(AtlasLod.FULL, W, H));
    assertEquals(AtlasLod.SIXTEEN, camera.requestLod(AtlasLod.FULL, W, H, now + 150_000_000));

    camera.zoom(-100, W * .5, H * .5, 0, W, H);
    now += 2_000_000_000L;
    camera.zoomSmooth(100, W * .5, H * .5, 0, W, H, now);
    assertEquals(AtlasLod.SIXTEEN, camera.currentLod(AtlasLod.SIXTEEN, W, H));
    assertEquals(AtlasLod.SIXTEEN, camera.requestLod(AtlasLod.SIXTEEN, W, H, now));
    camera.advanceZoom(now + 300_000_000);
    assertEquals(AtlasLod.FULL, camera.currentLod(AtlasLod.SIXTEEN, W, H));
    assertEquals(AtlasLod.FULL, camera.requestLod(AtlasLod.FULL, W, H, now + 300_000_000));
  }

  @Test
  void readyChildReplacesOnlyItsOwnPatchAndZoomOutRestoresParent() {
    var camera = new AtlasCamera();
    camera.x = -65;
    camera.z = -10;
    camera.y = 80;
    var viewport = AtlasViewport.of(camera, W, H, -64, 320);
    var coarse = filled(Key.at(-1, -1, AtlasLod.SIXTEEN, false), 70, false);
    var child = filled(Key.at(-1, -1), 93, false);
    var sparse = filled(Key.at(-1, -1), 90, true);
    var selection = new AtlasTerrainSelection();
    selection.update(viewport, AtlasLod.FULL, List.of(coarse, sparse));
    assertSame(coarse.tile, selection.at(-1, -1));
    assertTrue(sparse.drawn.isEmpty());
    selection.update(viewport, AtlasLod.FULL, List.of(coarse, child));
    assertSame(child.tile, selection.at(-1, -1));
    assertSame(coarse.tile, selection.at(-65, -1));
    assertFalse(coarse.drawn.get(255));
    assertTrue(child.drawn.get(0));
    assertTrue(selection.seams().faceCount() > 0);
    selection.update(viewport, AtlasLod.SIXTEEN, List.of(coarse, child));
    assertSame(coarse.tile, selection.at(-1, -1));
    assertTrue(child.drawn.isEmpty());
    assertEquals(0, selection.seams().faceCount());
  }

  @Test
  void coarseMeshAndPickingStayAlignedAtNegativeCoordinates() {
    var key = Key.at(-1, -1, AtlasLod.SIXTEEN, false);
    var coarse = filled(key, 67, false);
    var mesh = AtlasMesh.build(coarse.tile, new AtlasMesh.Materials());
    int last = mesh.opaqueFaces() * AtlasMesh.WORDS_PER_FACE - AtlasMesh.WORDS_PER_FACE;
    assertEquals(key.span(), Float.intBitsToFloat(mesh.words()[last + 3]));
    var camera = new AtlasCamera();
    camera.overhead = true;
    camera.x = -9.8;
    camera.z = -2.6;
    var hit = camera.ground(W * .5, H * .5, W, H, -64, 320, (x, z) -> coarse.tile);
    assertNotNull(hit);
    assertEquals(-10, hit.x());
    assertEquals(-3, hit.z());
    assertEquals(67, hit.height());
    assertEquals(coarse.tile.columnAt(-1, -1), hit.column());
  }

  @Test
  void slopingTilesShareTheSameEdgeHeightsAndKeepPickingAligned() {
    for (AtlasLod lod : new AtlasLod[] {AtlasLod.EIGHT, AtlasLod.SIXTEEN}) {
      var west = ramp(new Key(-1, 0, lod, false));
      var east = ramp(new Key(0, 0, lod, false));
      var materials = new AtlasMesh.Materials();
      var left = AtlasMesh.build(west, materials);
      var right = AtlasMesh.build(east, materials);
      int cells = AtlasTile.SIZE / lod.step();
      int lastWest = (left.sections()[lod.step() - 2] + cells - 1) * AtlasMesh.WORDS_PER_FACE;
      assertEquals(AtlasTile.SIZE * AtlasTile.SIZE, left.opaqueFaces());
      assertEquals(left.words()[lastWest + 3], right.words()[1]);
      assertEquals(left.words()[lastWest + 5], right.words()[4]);
      assertEquals(62, Float.intBitsToFloat(right.words()[1]));
      assertEquals(64, Float.intBitsToFloat(right.words()[4]));
      assertEquals(lod.step(), right.words()[7] >>> 24);

      var camera = new AtlasCamera();
      camera.x = 6;
      camera.y = 64;
      camera.z = 6;
      double wx = 2.25;
      double wz = 3.25;
      double wy = 62 + (wx + wz) * 2 / lod.step();
      for (boolean overhead : new boolean[] {false, true}) {
        camera.overhead = overhead;
        var hit = camera.ground(camera.screenX(wx, wz, W), camera.screenY(wx, wy, wz, H),
            W, H, -64, 320, (x, z) -> Key.at(x, z, lod, false).equals(east.key) ? east : null);
        assertNotNull(hit);
        assertEquals(wy, hit.height(), 1e-7);
        assertEquals(2, hit.x());
        assertEquals(3, hit.z());
      }
    }
  }

  @Test
  void coarseSlopeLeavesMissingCellsEmptyAndPreservesTheWaterPlane() {
    var tile = new AtlasTile(new Key(0, 0, AtlasLod.SIXTEEN, false));
    int wet = AtlasTile.index(0, 0);
    tile.set(wet, 50, 63, 0xff327b9c, AtlasTile.EXPLORED, 16);
    tile.set(wet + 1, 90, 90, 0xff7d9d59, AtlasTile.EXPLORED, 16);
    var mesh = AtlasMesh.build(tile, new AtlasMesh.Materials());
    assertEquals(50, AtlasHeightfield.corner(tile, wet));
    assertEquals(62, AtlasHeightfield.corner(tile, wet + 1));
    assertEquals(2, mesh.opaqueFaces());
    assertEquals(3 * AtlasMesh.WORDS_PER_FACE, mesh.words().length);
    int water = mesh.opaqueFaces() * AtlasMesh.WORDS_PER_FACE;
    assertEquals(63, Float.intBitsToFloat(mesh.words()[water + 1]));
    assertEquals(63, Float.intBitsToFloat(mesh.words()[water + 4]));
  }

  @Test
  void seamSplitsWhereSlopingEdgesCross() {
    var mesh = new AtlasMesh.Builder();
    mesh.connect(16, 32, 8, true, 12, 16, 15, 13, 0xff7d9d59);
    assertEquals(2, mesh.faceCount());
    assertEquals(1, mesh.data.getInt(7) >>> 29);
    assertEquals(2, mesh.data.getInt(AtlasMesh.WORDS_PER_FACE + 7) >>> 29);
  }

  private static AtlasTile ramp(Key key) {
    var tile = new AtlasTile(key);
    for (int z = -1; z <= AtlasTile.SIZE; z++) {
      for (int x = -1; x <= AtlasTile.SIZE; x++) {
        int y = 64 + (key.x() * AtlasTile.SIZE + x + z) * 2;
        tile.set(AtlasTile.index(x, z), y, y, 0xff7d9d59, AtlasTile.SEED, key.lod().step());
      }
    }
    return tile;
  }

  private static AtlasScene.Slot filled(Key key, int elevation, boolean sparse) {
    var tile = new AtlasTile(key);
    for (int z = -1; z <= AtlasTile.SIZE; z++) {
      for (int x = -1; x <= AtlasTile.SIZE; x++) {
        if (!sparse || x == 0 && z == 0) {
          tile.set(AtlasTile.index(x, z), elevation, elevation, 0xff7d9d59, AtlasTile.EXPLORED,
              key.lod().step());
        }
      }
    }
    var slot = new AtlasScene.Slot(key);
    slot.tile = tile;
    slot.coverage = AtlasMesh.build(tile, new AtlasMesh.Materials()).coverage();
    return slot;
  }

  @Test void roadAndBridgeUseTheSameDepthScaleAsTerrain() {
    var camera = new AtlasCamera();
    camera.y = 65;
    var matrix = camera.transform(new Matrix4f(), 0, 0, W, H);
    float road = matrix.transform(new Vector4f(4, 65, 4, 1)).z;
    float water = matrix.transform(new Vector4f(4, 63, 4, 1)).z;
    float roof = matrix.transform(new Vector4f(4, 70, 4, 1)).z;
    assertTrue(roof < road - .000008f);
    assertTrue(water > road - .000008f);
  }
}

