package net.shiroha233.roadweaver.client.atlas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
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

  @Test void widestViewAnchorsThePointerAndSpansMoreThanSixThousandBlocks() {
    var camera = new AtlasCamera();
    camera.x = -2048.5; camera.y = 65; camera.z = -192.25;
    double sx = W * .4, sy = H * .61;
    double pinnedX = camera.worldX(sx, sy, 67, W, H);
    double pinnedZ = camera.worldZ(sx, sy, 67, W, H);
    camera.zoom(-100, sx, sy, 67, W, H);
    assertEquals(6144, W / camera.scale, 1e-8);
    assertEquals(sx, camera.screenX(pinnedX, pinnedZ, W), 1e-8);
    assertEquals(sy, camera.screenY(pinnedX, 67, pinnedZ, H), 1e-8);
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
  void panAndOrbitKeepOverlappingMeshesEvenWhenTheyExceedTheHistoryBudget() {
    var camera = new AtlasCamera();
    camera.x = -104.75;
    camera.z = -77.25;
    camera.scale = W / 6144.0;
    var before = AtlasViewport.of(camera, W, H, -64, 320);
    camera.pan(155, -93);
    camera.yaw += .8;
    var after = AtlasViewport.of(camera, W, H, -64, 320);
    var overlap = before.requests().stream().filter(after::includes).limit(10).toList();
    assertEquals(10, overlap.size());
    var departed = before.requests().stream().filter(key -> !after.includes(key)).limit(4)
        .toList();
    assertEquals(4, departed.size());

    var released = new ArrayList<Key>();
    var cache = new AtlasResidency<Key>(12, 3, released::add);
    overlap.forEach(key -> cache.add(key, key, 8));
    departed.forEach(key -> cache.add(key, key, 6));
    cache.trim(before::includes);
    assertTrue(released.isEmpty());
    cache.trim(after::includes);
    assertTrue(overlap.stream().allMatch(cache::contains));
    assertEquals(departed.subList(0, 2), released);
    cache.trim(before::includes);
    assertTrue(overlap.stream().allMatch(cache::contains));
    assertTrue(departed.subList(2, 4).stream().allMatch(cache::contains));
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

