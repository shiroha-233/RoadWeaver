package net.shiroha233.roadweaver.map.atlas;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 一张带边缘采样的正交地图瓦片，坐标和分辨率在两种投影中一致。 */
public final class AtlasTile {
  public static final int CHUNKS = 4;
  public static final int SIZE = CHUNKS * 16;
  public static final int EDGE = SIZE + 2;
  public static final int MISSING = 0;
  public static final int GRID = 1;
  public static final int SEED = 2;
  public static final int EXPLORED = 3;
  public final Key key;
  public final short[] ground = new short[EDGE * EDGE];
  public final short[] surface = new short[EDGE * EDGE];
  public final int[] color = new int[EDGE * EDGE];
  public final byte[] source = new byte[EDGE * EDGE];
  public final short[] precision = new short[EDGE * EDGE];
  public final SurfaceSnapshot[] details = new SurfaceSnapshot[CHUNKS * CHUNKS];
  public final List<Marker> markers = new ArrayList<>();
  public final List<Line> roads = new ArrayList<>();
  public boolean awaitingSurface;

  public AtlasTile(Key key) {
    this.key = key;
  }

  public record Key(int x, int z) {
    public Key {
      if (Math.abs((long) x * SIZE) > 30_000_000 + SIZE
          || Math.abs((long) z * SIZE) > 30_000_000 + SIZE) {
        throw new IllegalArgumentException("Invalid atlas tile");
      }
    }

    public int minX() { return x * SIZE; }
    public int minZ() { return z * SIZE; }

    public static Key at(int blockX, int blockZ) {
      return new Key(Math.floorDiv(blockX, SIZE), Math.floorDiv(blockZ, SIZE));
    }
  }

  public record Marker(int x, int y, int z, String name, String status) {}
  public record Line(int x, int y, int z, int bx, int by, int bz, int width, String kind,
                     float distance, float endDistance) {}

  public static int index(int x, int z) {
    return x + 1 + (z + 1) * EDGE;
  }

  public int columnAt(int x, int z) {
    return index(x - key.minX(), z - key.minZ());
  }

  public void set(int i, int floor, int top, int argb, int type, int step) {
    ground[i] = (short) floor;
    surface[i] = (short) top;
    color[i] = argb;
    source[i] = (byte) type;
    precision[i] = (short) step;
  }

  public void write(DataOutputStream out) throws IOException {
    out.writeBoolean(awaitingSurface);
    for (int i = 0; i < ground.length; i++) {
      out.writeByte(source[i]);
      if (source[i] != MISSING) {
        out.writeShort(ground[i]);
        out.writeShort(surface[i]);
        out.writeInt(color[i]);
        out.writeShort(precision[i]);
      }
    }
    int explored = 0;
    for (int i = 0; i < details.length; i++) {
      if (details[i] != null) { explored |= 1 << i; }
    }
    out.writeShort(explored);
    for (var detail : details) {
      if (detail != null) { detail.write(out); }
    }
    out.writeInt(markers.size());
    for (Marker m : markers) {
      out.writeInt(m.x); out.writeInt(m.y); out.writeInt(m.z);
      out.writeUTF(m.name); out.writeUTF(m.status);
    }
    out.writeInt(roads.size());
    for (Line line : roads) {
      out.writeInt(line.x); out.writeInt(line.y); out.writeInt(line.z);
      out.writeInt(line.bx); out.writeInt(line.by); out.writeInt(line.bz);
      out.writeInt(line.width); out.writeUTF(line.kind);
      out.writeFloat(line.distance); out.writeFloat(line.endDistance);
    }
  }

  public static AtlasTile read(Key key, DataInputStream in) throws IOException {
    AtlasTile tile = readColumns(key, in);
    int explored = in.readUnsignedShort();
    for (int i = 0; i < tile.details.length; i++) {
      if ((explored & 1 << i) != 0) { tile.details[i] = SurfaceSnapshot.read(in, true); }
    }
    for (int n = count(in, 4096); n > 0; n--) {
      tile.markers.add(new Marker(in.readInt(), in.readInt(), in.readInt(),
          in.readUTF(), in.readUTF()));
    }
    for (int n = count(in, 16384); n > 0; n--) {
      tile.roads.add(new Line(in.readInt(), in.readInt(), in.readInt(), in.readInt(),
          in.readInt(), in.readInt(), in.readInt(), in.readUTF(), in.readFloat(), in.readFloat()));
    }
    return tile;
  }

  /** 只解码地表列，用于已释放网格的瓦片拾取。 */
  public static AtlasTile readColumns(Key key, DataInputStream in) throws IOException {
    AtlasTile tile = new AtlasTile(key);
    tile.awaitingSurface = in.readBoolean();
    for (int i = 0; i < tile.source.length; i++) {
      int type = in.readUnsignedByte();
      if (type > EXPLORED) {
        throw new IOException("Invalid terrain source");
      }
      if (type != MISSING) {
        tile.set(i, in.readShort(), in.readShort(), in.readInt(), type, in.readUnsignedShort());
      }
    }
    return tile;
  }

  static int count(DataInputStream in, int max) throws IOException {
    int n = in.readInt();
    if (n < 0 || n > max) {
      throw new IOException("Invalid atlas count");
    }
    return n;
  }
}
