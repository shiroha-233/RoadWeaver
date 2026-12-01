package net.shiroha233.roadweaver.map.atlas;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

import io.netty.buffer.Unpooled;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.Coverage;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.Part;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.Request;
import org.junit.jupiter.api.Test;

class AtlasPacketsTest {
  @Test void tileVersionsSurviveTheRequestAndFragmentCodecs() {
    var key = new AtlasTile.Key(-2, 3);
    var request = new Request(12, key, 4_000_000_000L);
    var buffer = new FriendlyByteBuf(Unpooled.buffer());
    try {
      Request.CODEC.encode(buffer, request);
      Part.CODEC.encode(buffer, new Part(12, request.knownRevision(), 1, 2, new byte[] {4}));
      assertEquals(request, Request.CODEC.decode(buffer));
      Part decoded = Part.CODEC.decode(buffer);
      assertEquals(request.knownRevision(), decoded.revision());
      assertEquals(1, decoded.index());
      assertArrayEquals(new byte[] {4}, decoded.bytes());
    } finally {
      buffer.release();
    }
  }

  @Test void aMatchingVersionSkipsEncodingAndEachSourceCanInvalidateIt() {
    var versions = new AtlasRequests.Versions();
    var player = UUID.randomUUID();
    var key = new AtlasTile.Key(-2, 3);
    var grid = new SampleCatalog.Revision(0, 0);
    var original = new AtlasRequests.Dependencies(player, key, 0, 4, 0, 0, 0, grid);
    long token = versions.token(original);
    assertEquals(token, versions.token(original));
    assertNull(AtlasRequests.ifChanged(token, token, () -> fail("已知瓦片不应读取或压缩")));
    for (var changed : java.util.List.of(
        new AtlasRequests.Dependencies(player, key, 1, 4, 0, 0, 0, grid),
        new AtlasRequests.Dependencies(player, key, 0, 5, 0, 0, 0, grid),
        new AtlasRequests.Dependencies(player, key, 0, 4, 1, 0, 0, grid),
        new AtlasRequests.Dependencies(player, key, 0, 4, 0, 1, 0, grid),
        new AtlasRequests.Dependencies(player, key, 0, 4, 0, 0, 1, grid),
        new AtlasRequests.Dependencies(player, key, 0, 4, 0, 0, 0,
            new SampleCatalog.Revision(1, 0)),
        new AtlasRequests.Dependencies(player, key, 0, 4, 0, 0, 0,
            new SampleCatalog.Revision(0, 1)),
        new AtlasRequests.Dependencies(UUID.randomUUID(), key, 0, 4, 0, 0, 0, grid))) {
      long replacement = versions.token(changed);
      assertNotEquals(token, replacement);
      assertArrayEquals(new byte[] {1},
          AtlasRequests.ifChanged(token, replacement, () -> new byte[] {1}));
    }
  }

  @Test void aBusyTileIsDifferentFromAnUnchangedTile() {
    var buffer = new FriendlyByteBuf(Unpooled.buffer());
    try {
      Part.CODEC.encode(buffer, Part.retry(8));
      Part.CODEC.encode(buffer, Part.unchanged(12));
      Part retry = Part.CODEC.decode(buffer);
      Part unchanged = Part.CODEC.decode(buffer);
      assertEquals(8, retry.seq());
      assertTrue(retry.retry());
      assertFalse(retry.unchanged());
      assertEquals(12, unchanged.seq());
      assertTrue(unchanged.unchanged());
      assertFalse(unchanged.retry());
    } finally {
      buffer.release();
    }
  }

  @Test void aBusyCoverageResponseIsDifferentFromAnUnsurveyedRegion() {
    var buffer = new FriendlyByteBuf(Unpooled.buffer());
    try {
      long[] empty = new long[AtlasCoverage.WORDS];
      Coverage.CODEC.encode(buffer, new Coverage(1, empty));
      Coverage.CODEC.encode(buffer, Coverage.retry(2));
      Coverage coverage = Coverage.CODEC.decode(buffer);
      assertFalse(coverage.retry());
      assertArrayEquals(empty, coverage.mask());
      assertTrue(Coverage.CODEC.decode(buffer).retry());
    } finally {
      buffer.release();
    }
  }

  @Test void aPreviewCanBeDisplayedWhileAnExploredSurfaceIsPending() throws Exception {
    var key = new AtlasTile.Key(-2, 3);
    var preview = new AtlasTile(key);
    int column = AtlasTile.index(1, 4);
    preview.set(column, 59, 63, 0xff7d9d59, AtlasTile.SEED, 1);
    preview.awaitingSurface = true;
    var bytes = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(bytes)) {
      preview.write(out);
    }
    try (var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      AtlasTile decoded = AtlasTile.read(key, in);
      assertTrue(decoded.awaitingSurface);
      assertEquals(AtlasTile.SEED, decoded.source[column]);
      assertEquals(59, decoded.ground[column]);
      assertEquals(63, decoded.surface[column]);
      assertEquals(-1, in.read());
    }
  }
}
