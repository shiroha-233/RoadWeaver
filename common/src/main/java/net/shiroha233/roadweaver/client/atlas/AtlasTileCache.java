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
import java.util.zip.GZIPInputStream;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 保存压缩回包，重新进入视口时可在后台恢复瓦片。 */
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

  record Payload(Version version, byte[][] parts) {
    int cacheWeight() {
      return Math.max(512, bytes(parts));
    }
  }

  record Prepared(Version version, AtlasTile tile, AtlasMesh mesh, int[] roads) {
    long uploadBytes() {
      return ((long) mesh.words().length + roads.length) * Integer.BYTES;
    }

    long decodedBytes() {
      if (!mesh.drawable()) {
        return 0;
      }
      long size = 512 + tile.source.length * 11L + mesh.sections().length * 4L
          + (long) mesh.coverage().length * Integer.BYTES + tile.roads.size() * 96L;
      for (var marker : tile.markers) {
        size += 128L + (marker.name().length() + marker.status().length()) * 2L;
      }
      return size;
    }
  }

  private final Cache<AtlasTile.Key, Payload> payloads;

  AtlasTileCache(long payloadBytes) {
    payloads = CacheBuilder.newBuilder().concurrencyLevel(1).maximumWeight(payloadBytes)
        .weigher((AtlasTile.Key key, Payload payload) -> payload.cacheWeight()).build();
  }

  Payload payload(AtlasTile.Key key) {
    return payloads.getIfPresent(key);
  }

  static int bytes(byte[][] parts) {
    int bytes = 64 + parts.length * Long.BYTES;
    for (byte[] part : parts) {
      bytes += part.length + 24;
    }
    return bytes;
  }

  static DataInputStream open(byte[][] parts) throws IOException {
    var streams = new ArrayList<ByteArrayInputStream>(parts.length);
    for (byte[] bytes : parts) {
      streams.add(new ByteArrayInputStream(bytes));
    }
    var combined = new SequenceInputStream(Collections.enumeration(streams));
    return new DataInputStream(new BufferedInputStream(new GZIPInputStream(combined)));
  }

  void remember(AtlasTile.Key key, Version version, byte[][] parts) {
    payloads.put(key, new Payload(version, parts));
  }

  void forget(AtlasTile.Key key) {
    payloads.invalidate(key);
  }

  void clear() {
    payloads.invalidateAll();
  }
}

