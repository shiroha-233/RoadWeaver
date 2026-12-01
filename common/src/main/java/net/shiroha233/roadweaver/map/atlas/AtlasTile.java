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
  public final short[] ground;
  public final short[] surface;
  public final int[] color;
  public final byte[] source;
  public final short[] precision;
  private static final SurfaceSnapshot[] NO_DETAILS = new SurfaceSnapshot[0];
  public final SurfaceSnapshot[] details;
  public final List<Marker> markers = new ArrayList<>();
  public final List<Line> roads = new ArrayList<>();
  public boolean awaitingSurface;

  /** 创建指定档位的空瓦片。 */
  public AtlasTile(Key key) {
    this(key, true);
  }

  private AtlasTile(Key key, boolean columns) {
    this.key = key;
    int size = columns ? EDGE * EDGE : 0;
    ground = new short[size];
    surface = new short[size];
    color = new int[size];
    source = new byte[size];
    precision = new short[size];
    details = key.lod() == AtlasLod.FULL && !key.overlay()
        ? new SurfaceSnapshot[CHUNKS * CHUNKS] : NO_DETAILS;
  }

  /** 带采样档位与图层的世界对齐瓦片坐标。 */
  public record Key(int x, int z, AtlasLod lod, boolean overlay) {
    /** 创建原有全精度瓦片的键。 */
    public Key(int x, int z) {
      this(x, z, AtlasLod.FULL, false);
    }

    /** 校验瓦片在世界坐标范围内。 */
    public Key {
      int span = lod.span();
      if (Math.abs((long) x * span) > 30_000_000 + span
          || Math.abs((long) z * span) > 30_000_000 + span
          || overlay && lod == AtlasLod.FULL) {
        throw new IllegalArgumentException("无效地图瓦片");
      }
    }

    /** 返回瓦片的世界边长。 */
    public int span() {
      return lod.span();
    }

    /** 返回瓦片西侧边界。 */
    public int minX() {
      return x * span();
    }

    /** 返回瓦片北侧边界。 */
    public int minZ() {
      return z * span();
    }

    /** 查找坐标对应的全精度瓦片。 */
    public static Key at(int blockX, int blockZ) {
      return at(blockX, blockZ, AtlasLod.FULL, false);
    }

    /** 查找坐标指定档位的地形或叠加层。 */
    public static Key at(int blockX, int blockZ, AtlasLod lod, boolean overlay) {
      return new Key(Math.floorDiv(blockX, lod.span()), Math.floorDiv(blockZ, lod.span()),
          lod, overlay);
    }

    /** 返回覆盖当前瓦片的粗地形瓦片。 */
    public Key atLod(AtlasLod target) {
      return at(minX(), minZ(), target, false);
    }
  }

  /** 地图上结构的位置与显示信息。 */
  public record Marker(int x, int y, int z, String name, String status) {
    public static boolean showsIcon(String name) {
      return !"roadweaver:spawn_cabin".equals(name);
    }
  }
  public record Line(int x, int y, int z, int bx, int by, int bz, int width, String kind,
                     float distance, float endDistance) {}

  public static int index(int x, int z) {
    return x + 1 + (z + 1) * EDGE;
  }

  public int columnAt(int x, int z) {
    int step = key.lod().step();
    return index(Math.floorDiv(x - key.minX(), step), Math.floorDiv(z - key.minZ(), step));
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
    if (key.overlay()) {
      writeOverlays(out);
      return;
    }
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
    if (details.length != 0) {
      out.writeShort(explored);
      for (var detail : details) {
        if (detail != null) {
          detail.write(out);
        }
      }
    }
    writeOverlays(out);
  }

  private void writeOverlays(DataOutputStream out) throws IOException {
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

  /** 解码瓦片内容。 */
  public static AtlasTile read(Key key, DataInputStream in) throws IOException {
    return read(key, in, Integer.MAX_VALUE);
  }

  /** 解码瓦片时限制方块、路段和字符串的分配量。 */
  public static AtlasTile read(Key key, DataInputStream in, int extraBytes) throws IOException {
    AtlasTile tile = readColumns(key, in);
    ReadBudget budget = new ReadBudget(extraBytes);
    if (tile.details.length != 0) {
      int explored = in.readUnsignedShort();
      for (int i = 0; i < tile.details.length; i++) {
        if ((explored & 1 << i) != 0) {
          tile.details[i] = SurfaceSnapshot.read(in, budget);
        }
      }
    }
    for (int n = budget.count(in, 4096, 128); n > 0; n--) {
      tile.markers.add(new Marker(in.readInt(), in.readInt(), in.readInt(),
          budget.string(in), budget.string(in)));
    }
    for (int n = budget.count(in, 16384, 72); n > 0; n--) {
      tile.roads.add(new Line(in.readInt(), in.readInt(), in.readInt(), in.readInt(),
          in.readInt(), in.readInt(), in.readInt(), budget.string(in),
          in.readFloat(), in.readFloat()));
    }
    return tile;
  }

  private static AtlasTile readColumns(Key key, DataInputStream in) throws IOException {
    AtlasTile tile = new AtlasTile(key, !key.overlay());
    tile.awaitingSurface = in.readBoolean();
    if (key.overlay()) {
      return tile;
    }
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

  static final class ReadBudget {
    private long remaining;

    ReadBudget(long remaining) {
      this.remaining = remaining;
    }

    void take(long bytes) throws IOException {
      remaining -= bytes;
      if (remaining < 0) {
        throw new IOException("地图数据超出解码预算");
      }
    }

    int count(DataInputStream in, int max, int bytesPerItem) throws IOException {
      int count = AtlasTile.count(in, max);
      take((long) count * bytesPerItem);
      return count;
    }

    String string(DataInputStream in) throws IOException {
      String value = in.readUTF();
      take(32L + value.length() * 2L);
      return value;
    }
  }
}

