package net.shiroha233.roadweaver.client.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 保留原分辨率的瓦片历史，并为远景拾取单独缓存地表列和标注。 */
final class AtlasTileCache {
  static final class Version {
    long revision;
    final long checksum;
    final boolean awaitingSurface;
    long refreshAt;

    Version(long revision, long checksum, boolean awaitingSurface) {
      this.revision = revision;
      this.checksum = checksum;
      this.awaitingSurface = awaitingSurface;
    }
  }

  record Overlays(List<AtlasTile.Marker> markers, List<AtlasTile.Line> roads) {
    int cacheWeight() {
      return 64 + markers.size() * 128 + roads.size() * 64;
    }
  }

  record Payload(Version version, byte[][] parts) {
    int cacheWeight() {
      int bytes = 64;
      for (byte[] part : parts) { bytes += part.length + 24; }
      return Math.max(8192, bytes);
    }
  }

  record Prepared(Version version, AtlasTile tile, AtlasMesh mesh, int[] roads) {
    long uploadBytes() {
      return ((long) mesh.words().length + roads.length) * Integer.BYTES;
    }

    int cacheWeight() {
      long data = tile == null ? 0 : tile.source.length * 11L
          + tile.markers.size() * 128L + tile.roads.size() * 64L;
      return (int) Math.min(Integer.MAX_VALUE, Math.max(512, uploadBytes() + data));
    }
  }

  private final Cache<AtlasTile.Key, Payload> payloads;
  private final Cache<AtlasTile.Key, Prepared> meshes;
  private final Cache<AtlasTile.Key, AtlasTile> picks = CacheBuilder.newBuilder()
      .maximumSize(128).build();
  private final Cache<AtlasTile.Key, Overlays> overlays = CacheBuilder.newBuilder()
      .maximumWeight(16L << 20)
      .weigher((AtlasTile.Key key, Overlays value) -> value.cacheWeight()).build();

  AtlasTileCache(long payloadBytes, long meshBytes) {
    payloads = CacheBuilder.newBuilder().concurrencyLevel(1).maximumWeight(payloadBytes)
        .weigher((AtlasTile.Key key, Payload payload) -> payload.cacheWeight()).build();
    meshes = CacheBuilder.newBuilder().concurrencyLevel(1).maximumWeight(meshBytes)
        .weigher((AtlasTile.Key key, Prepared mesh) -> mesh.cacheWeight()).build();
  }

  Prepared mesh(AtlasTile.Key key) { return meshes.getIfPresent(key); }

  Payload payload(AtlasTile.Key key) { return payloads.getIfPresent(key); }

  AtlasTile columns(AtlasTile.Key key) {
    var prepared = mesh(key);
    if (prepared != null) {
      return prepared.tile();
    }
    var pick = picks.getIfPresent(key);
    if (pick != null) {
      return pick;
    }
    var payload = payload(key);
    if (payload == null) {
      return null;
    }
    try (var input = open(payload.parts())) {
      pick = AtlasTile.readColumns(key, input);
      picks.put(key, pick);
      return pick;
    } catch (IOException failure) {
      return null;
    }
  }

  Overlays overlays(AtlasTile.Key key) {
    return overlays.getIfPresent(key);
  }

  static DataInputStream open(byte[][] parts) throws IOException {
    var streams = new ArrayList<ByteArrayInputStream>(parts.length);
    for (byte[] bytes : parts) {
      streams.add(new ByteArrayInputStream(bytes));
    }
    var combined = new SequenceInputStream(Collections.enumeration(streams));
    return new DataInputStream(new BufferedInputStream(new GZIPInputStream(combined)));
  }

  void remember(AtlasTile.Key key, Prepared mesh, byte[][] parts) {
    picks.invalidate(key);
    rememberPayload(key, mesh.version(), parts);
    rememberMesh(key, mesh);
  }

  void rememberPayload(AtlasTile.Key key, Version version, byte[][] parts) {
    payloads.put(key, new Payload(version, parts));
  }

  void rememberMesh(AtlasTile.Key key, Prepared mesh) {
    meshes.put(key, mesh);
    AtlasTile tile = mesh.tile();
    if (tile != null && (!tile.markers.isEmpty() || !tile.roads.isEmpty())) {
      overlays.put(key, new Overlays(tile.markers, tile.roads));
    } else {
      overlays.invalidate(key);
    }
  }

  void forget(AtlasTile.Key key) {
    meshes.invalidate(key);
    payloads.invalidate(key);
    picks.invalidate(key);
    overlays.invalidate(key);
  }

  void clear() {
    meshes.invalidateAll();
    payloads.invalidateAll();
    picks.invalidateAll();
    overlays.invalidateAll();
  }
}
