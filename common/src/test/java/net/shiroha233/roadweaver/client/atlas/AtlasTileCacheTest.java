package net.shiroha233.roadweaver.client.atlas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Prepared;
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Version;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import org.junit.jupiter.api.Test;

class AtlasTileCacheTest {
  @Test void aTileThatLeavesTheZoomedViewKeepsItsPreparedMesh() {
    int width = 854, height = 480;
    var camera = new AtlasCamera();
    camera.overhead = true;
    camera.y = 64;
    var edge = new AtlasTile.Key(-12, 3);
    Prepared prepared = terrain(edge);
    var cache = new AtlasTileCache(32 * 1024, prepared.cacheWeight());
    camera.zoom(-12, width * .5, height * .5, camera.y, width, height);
    assertTrue(AtlasViewport.of(camera, width, height, -64, 320).includes(edge));
    cache.remember(edge, prepared, new byte[][] {{1}});

    camera.zoom(12, width * .5, height * .5, camera.y, width, height);
    assertFalse(AtlasViewport.of(camera, width, height, -64, 320).includes(edge));
    camera.zoom(-12, width * .5, height * .5, camera.y, width, height);
    assertTrue(AtlasViewport.of(camera, width, height, -64, 320).includes(edge));
    assertSame(prepared, cache.mesh(edge));
  }

  @Test void evictingTheMeshLeavesTheSameTileDataAndRefreshDeadline() throws Exception {
    var edge = new AtlasTile.Key(-12, 3);
    var center = new AtlasTile.Key(0, 0);
    Prepared prepared = terrain(edge);
    var cache = new AtlasTileCache(32 * 1024, prepared.cacheWeight());
    var encoded = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(new GZIPOutputStream(encoded))) {
      prepared.tile().write(out);
    }
    cache.remember(edge, prepared, new byte[][] {encoded.toByteArray()});
    cache.remember(center, terrain(center), new byte[][] {{1}});

    assertNull(cache.mesh(edge));
    var payload = cache.payload(edge);
    assertSame(prepared.version(), payload.version());
    assertEquals(400, payload.version().refreshAt);
    try (var in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(payload.parts()[0])))) {
      AtlasTile restored = AtlasTile.read(edge, in);
      int column = AtlasTile.index(1, 1);
      assertEquals(59, restored.ground[column]);
      assertEquals(63, restored.surface[column]);
      assertEquals(-1, in.read());
    }
  }

  private static Prepared terrain(AtlasTile.Key key) {
    var tile = new AtlasTile(key);
    tile.set(AtlasTile.index(1, 1), 59, 63, 0xff7d9d59, AtlasTile.SEED, 1);
    var mesh = AtlasMesh.build(tile, new AtlasMesh.Materials());
    var version = new Version(1, 42, false);
    version.refreshAt = 400;
    return new Prepared(version, tile, mesh, new int[0]);
  }
}
