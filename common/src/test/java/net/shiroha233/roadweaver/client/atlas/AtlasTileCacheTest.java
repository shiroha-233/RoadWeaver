package net.shiroha233.roadweaver.client.atlas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.zip.GZIPOutputStream;
import net.shiroha233.roadweaver.client.atlas.AtlasTileCache.Version;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import org.junit.jupiter.api.Test;

class AtlasTileCacheTest {
  @Test
  void compressedTilesRetainDataAndRefreshDeadlineAfterGeometryIsReleased() throws Exception {
    var key = new AtlasTile.Key(-12, 3);
    var tile = new AtlasTile(key);
    var version = new Version(1, 42, false);
    version.refreshAt = 400;
    tile.set(AtlasTile.index(1, 1), 59, 63, 0xff7d9d59, AtlasTile.SEED, 1);
    var bytes = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
      tile.write(out);
    }
    var cache = new AtlasTileCache(32 * 1024);
    cache.remember(key, version, new byte[][] {bytes.toByteArray()});

    var payload = cache.payload(key);
    assertSame(version, payload.version());
    assertEquals(400, payload.version().refreshAt);
    try (var input = AtlasTileCache.open(payload.parts())) {
      AtlasTile restored = AtlasTile.read(key, input);
      int column = AtlasTile.index(1, 1);
      assertEquals(59, restored.ground[column]);
      assertEquals(63, restored.surface[column]);
      assertEquals(-1, input.read());
    }
  }

  @Test
  void cacheEvictsTheOldestPayloadAtItsWeightLimit() {
    var edge = new AtlasTile.Key(-12, 3);
    var center = new AtlasTile.Key(0, 0);
    var version = new Version(1, 42, false);
    var cache = new AtlasTileCache(512);
    cache.remember(edge, version, new byte[][] {{1}});
    cache.remember(center, version, new byte[][] {{2}});
    assertNull(cache.payload(edge));
    assertSame(version, cache.payload(center).version());
  }
}

