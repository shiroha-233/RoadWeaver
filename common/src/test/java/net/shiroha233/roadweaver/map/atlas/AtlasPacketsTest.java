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
import net.shiroha233.roadweaver.network.payload.AtlasPackets.Cancel;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.Coverage;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.Part;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.Request;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.TeleportRequest;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.TeleportResult;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.TeleportStatus;
import org.junit.jupiter.api.Test;

class AtlasPacketsTest {
  @Test
  void teleportCodecsKeepTheRequestAndServerResult() {
    final var request = new TeleportRequest(31, -2000, 143);
    final var buffer = new FriendlyByteBuf(Unpooled.buffer());
    try {
      TeleportRequest.CODEC.encode(buffer, request);
      assertEquals(request, TeleportRequest.CODEC.decode(buffer));
      for (TeleportStatus status : TeleportStatus.values()) {
        final var result = status == TeleportStatus.SUCCESS
            ? new TeleportResult(request.seq(), status, request.x(), -16, request.z())
            : new TeleportResult(request.seq(), status);
        TeleportResult.CODEC.encode(buffer, result);
        assertEquals(result, TeleportResult.CODEC.decode(buffer));
      }
      assertFalse(buffer.isReadable());
    } finally {
      buffer.release();
    }
  }

  @Test void tileVersionsSurviveTheRequestAndFragmentCodecs() {
    var key = new AtlasTile.Key(-2, 3, AtlasLod.EIGHT, true);
    var request = new Request(12, key, 4_000_000_000L);
    var buffer = new FriendlyByteBuf(Unpooled.buffer());
    try {
      Request.CODEC.encode(buffer, request);
      Cancel.CODEC.encode(buffer, new Cancel(request.seq()));
      Part.CODEC.encode(buffer, new Part(12, request.knownRevision(), 1, 2, new byte[] {4}));
      assertEquals(request, Request.CODEC.decode(buffer));
      assertEquals(new Cancel(request.seq()), Cancel.CODEC.decode(buffer));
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
    var key = new AtlasTile.Key(-2, 3, AtlasLod.SIXTEEN, false);
    var preview = new AtlasTile(key);
    int column = AtlasTile.index(1, 4);
    preview.set(column, 59, 63, 0xff7d9d59, AtlasTile.SEED, 16);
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
      assertEquals(16, decoded.precision[column]);
      assertEquals(0, decoded.details.length);
      assertEquals(-1, in.read());
    }
  }

  @Test
  void overlayPayloadKeepsWorldCoordinatesWithoutTerrainColumns() throws Exception {
    var key = AtlasTile.Key.at(-2000, 5, AtlasLod.EIGHT, true);
    var tile = new AtlasTile(key);
    var marker = new AtlasTile.Marker(-2000, 67, 5, "village", "predicted");
    tile.markers.add(marker);
    var bytes = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(bytes)) {
      tile.write(out);
    }
    try (var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      var decoded = AtlasTile.read(key, in);
      assertEquals(marker, decoded.markers.getFirst());
      assertEquals(0, decoded.source.length);
      assertEquals(-1, in.read());
    }
  }
}

