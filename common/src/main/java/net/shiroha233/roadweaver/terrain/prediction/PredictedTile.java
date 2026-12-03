package net.shiroha233.roadweaver.terrain.prediction;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.shiroha233.roadweaver.util.FileStorageIO;

/** 每个方块柱保存首个可用地面高度和地表群系索引。 */
final class PredictedTile {
  static final int SIZE = 256;
  static final int COLUMNS = SIZE * SIZE;
  private static final int MAGIC = 0x52575031;
  private static final int BUFFER_SIZE = 8192;
  private final short[] ground = new short[COLUMNS];
  private final char[] biomes = new char[COLUMNS];

  static int index(int x, int z) {
    return (z & 255) * SIZE + (x & 255);
  }

  void set(int x, int z, int height, int biome) {
    if (height != (short) height || biome != (char) biome) {
      throw new IllegalArgumentException("Unrepresentable prediction");
    }
    int index = index(x, z);
    ground[index] = (short) height;
    biomes[index] = (char) biome;
  }

  int ground(int x, int z) {
    return ground[index(x, z)];
  }

  int biome(int x, int z) {
    return biomes[index(x, z)];
  }

  void save(Path path, String fingerprint, int tx, int tz) throws IOException {
    var bytes = new ByteArrayOutputStream();
    var payload = ByteBuffer.allocate(COLUMNS * Short.BYTES);
    try (var out = new DataOutputStream(new GZIPOutputStream(bytes, BUFFER_SIZE))) {
      out.writeInt(MAGIC);
      out.writeUTF(fingerprint);
      out.writeInt(tx);
      out.writeInt(tz);
      payload.asShortBuffer().put(ground);
      out.write(payload.array());
      payload.asCharBuffer().put(biomes);
      out.write(payload.array());
    }
    FileStorageIO.writeBytesAtomic(path, bytes.toByteArray());
  }

  static PredictedTile load(Path path, String fingerprint, int tx, int tz, int biomeCount)
      throws IOException {
    try (var file = Files.newInputStream(path);
         var in = new DataInputStream(new BufferedInputStream(
             new GZIPInputStream(file, BUFFER_SIZE), BUFFER_SIZE))) {
      if (in.readInt() != MAGIC || !in.readUTF().equals(fingerprint)
          || in.readInt() != tx || in.readInt() != tz) {
        throw new IOException("Prediction tile belongs to a different region or generator");
      }
      PredictedTile tile = new PredictedTile();
      var payload = ByteBuffer.allocate(COLUMNS * Short.BYTES);
      in.readFully(payload.array());
      payload.asShortBuffer().get(tile.ground);
      in.readFully(payload.array());
      payload.asCharBuffer().get(tile.biomes);
      for (char biome : tile.biomes) {
        if (biome >= biomeCount) {
          throw new IOException("Unknown biome index");
        }
      }
      if (in.read() != -1) {
        throw new IOException("Trailing prediction data");
      }
      return tile;
    }
  }
}

