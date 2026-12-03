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
  private static final int EXPLICIT_MAGIC = 0x52575032;
  private static final int BUFFER_SIZE = 8192;
  private final short[] ground = new short[COLUMNS];
  private final char[] biomes = new char[COLUMNS];
  private final short[] surfaces;
  private final byte[] water;

  PredictedTile() {
    this(false);
  }

  PredictedTile(boolean explicit) {
    surfaces = explicit ? new short[COLUMNS] : null;
    water = explicit ? new byte[COLUMNS / Byte.SIZE] : null;
  }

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

  void set(int x, int z, int floor, int surface, boolean wet, int biome) {
    if (surface != (short) surface || surface < floor) {
      throw new IllegalArgumentException("Unrepresentable surface height");
    }
    set(x, z, floor, biome);
    int index = index(x, z);
    surfaces[index] = (short) surface;
    int mask = 1 << (index % Byte.SIZE);
    if (wet) {
      water[index / Byte.SIZE] |= (byte) mask;
    } else {
      water[index / Byte.SIZE] &= (byte) ~mask;
    }
  }

  int surface(int x, int z, int sea, boolean hasFluid) {
    int index = index(x, z);
    return surfaces != null ? surfaces[index]
        : hasFluid ? Math.max(sea, ground[index]) : ground[index];
  }

  boolean wet(int x, int z, int sea, boolean hasFluid) {
    int index = index(x, z);
    return water != null ? (water[index / Byte.SIZE] & (1 << (index % Byte.SIZE))) != 0
        : hasFluid && ground[index] < sea;
  }

  int biome(int x, int z) {
    return biomes[index(x, z)];
  }

  void save(Path path, String fingerprint, int tx, int tz) throws IOException {
    var bytes = new ByteArrayOutputStream();
    var payload = ByteBuffer.allocate(COLUMNS * Short.BYTES);
    try (var out = new DataOutputStream(new GZIPOutputStream(bytes, BUFFER_SIZE))) {
      out.writeInt(surfaces == null ? MAGIC : EXPLICIT_MAGIC);
      out.writeUTF(fingerprint);
      out.writeInt(tx);
      out.writeInt(tz);
      payload.asShortBuffer().put(ground);
      out.write(payload.array());
      payload.asCharBuffer().put(biomes);
      out.write(payload.array());
      if (surfaces != null) {
        payload.asShortBuffer().put(surfaces);
        out.write(payload.array());
        out.write(water);
      }
    }
    FileStorageIO.writeBytesAtomic(path, bytes.toByteArray());
  }

  static PredictedTile load(Path path, String fingerprint, int tx, int tz, int biomeCount)
      throws IOException {
    try (var file = Files.newInputStream(path);
         var in = new DataInputStream(new BufferedInputStream(
             new GZIPInputStream(file, BUFFER_SIZE), BUFFER_SIZE))) {
      int magic = in.readInt();
      if ((magic != MAGIC && magic != EXPLICIT_MAGIC) || !in.readUTF().equals(fingerprint)
          || in.readInt() != tx || in.readInt() != tz) {
        throw new IOException("Prediction tile belongs to a different region or generator");
      }
      PredictedTile tile = new PredictedTile(magic == EXPLICIT_MAGIC);
      var payload = ByteBuffer.allocate(COLUMNS * Short.BYTES);
      in.readFully(payload.array());
      payload.asShortBuffer().get(tile.ground);
      in.readFully(payload.array());
      payload.asCharBuffer().get(tile.biomes);
      if (tile.surfaces != null) {
        in.readFully(payload.array());
        payload.asShortBuffer().get(tile.surfaces);
        in.readFully(tile.water);
        for (int i = 0; i < COLUMNS; i++) {
          if (tile.surfaces[i] < tile.ground[i]) {
            throw new IOException("Prediction surface below ground");
          }
        }
      }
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

