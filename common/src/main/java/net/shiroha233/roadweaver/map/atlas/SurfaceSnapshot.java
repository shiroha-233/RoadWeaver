package net.shiroha233.roadweaver.map.atlas;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** 区块的地表外壳和远景列摘要，保留方块状态、流体以及可见面的方向。 */
public final class SurfaceSnapshot {
  public final short[] top = new short[256];
  public final short[] floor = new short[256];
  public final int[] colors = new int[256];
  public final List<String> palette = new ArrayList<>();
  public int[] voxels = new int[0];
  public int[] materials = new int[0];
  public int minY;
  private BitSet[] exterior;
  private int height;

  /** 在服务端线程复制调色板容器，后台只访问该副本。 */
  record Input(int minY, LevelChunkSection[] sections) {
    static Input copy(LevelChunk chunk) {
      LevelChunkSection[] source = chunk.getSections();
      LevelChunkSection[] copy = new LevelChunkSection[source.length];
      for (int i = 0; i < source.length; i++) {
        if (!source[i].hasOnlyAir()) {
          copy[i] = source[i].copy();
        }
      }
      return new Input(chunk.getMinY(), copy);
    }

    BlockState state(int p) {
      LevelChunkSection section = sections[p >>> 12];
      return section == null ? null : section.getBlockState(p & 15, p >> 8 & 15, p >> 4 & 15);
    }
  }

  static SurfaceSnapshot capture(Input input) {
    SurfaceSnapshot result = new SurfaceSnapshot();
    result.minY = input.minY;
    int height = input.sections.length * 16;
    result.height = height;
    result.exterior = new BitSet[4];
    for (int i = 0; i < result.exterior.length; i++) {
      result.exterior[i] = new BitSet(height * 16);
    }
    int end = height * 256;
    boolean[] passable = new boolean[end];
    byte[] faces = new byte[end];
    int[] queue = new int[end];
    int tail = 0;
    for (int col = 0; col < 256; col++) {
      int ceiling = height;
      int ground = -1;
      int first = -1;
      for (int y = height - 1; y >= 0; y--) {
        int p = y * 256 + col;
        BlockState state = input.state(p);
        boolean air = state == null || state.isAir();
        boolean open = air || !state.isSolidRender();
        passable[p] = open;
        if (open && ceiling == y + 1) {
          queue[tail++] = p;
          passable[p] = false;
          ceiling = y;
        }
        if (!air && first == -1) {
          first = y;
          result.colors[col] = 0xff000000 | state.getMapColor(
              EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
        }
        if (!air && state.getFluidState().isEmpty() && ground == -1) {
          ground = y;
        }
      }
      result.top[col] = (short) (input.minY + first + 1);
      result.floor[col] = (short) (input.minY + ground + 1);
    }
    var fullShapes = new IdentityHashMap<BlockState, Boolean>();
    for (int head = 0; head < tail; head++) {
      int p = queue[head];
      int x = p & 15;
      int z = p >> 4 & 15;
      int y = p >>> 8;
      BlockState state = input.state(p);
      for (Direction d : DIRECTIONS) {
        int nx = x + d.getStepX();
        int nz = z + d.getStepZ();
        int q = p + d.getStepY() * 256 + d.getStepZ() * 16 + d.getStepX();
        if ((nx | nz) < 0 || nx > 15 || nz > 15) {
          if (state == null || state.isAir() || !fullShapes.computeIfAbsent(state,
              s -> Block.isShapeFullBlock(s.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)))) {
            result.exterior[d.get2DDataValue()].set(y * 16 + along(d, x, z));
          }
          continue;
        }
        if (q < 0 || q >= end) {
          continue;
        }
        BlockState adjacent = input.state(q);
        if (adjacent != null && !adjacent.isAir() && state != adjacent) {
          faces[q] |= (byte) (1 << d.getOpposite().ordinal());
        }
        if (passable[q]) {
          passable[q] = false;
          queue[tail++] = q;
        }
      }
    }
    var positions = new IntArrayList();
    var indices = new IntArrayList();
    var ids = new IdentityHashMap<BlockState, Integer>();
    for (int p = 0; p < end; p++) {
      int col = p & 255;
      BlockState state = input.state(p);
      if (state == null || state.isAir()) {
        continue;
      }
      int y = (p >>> 8) + input.minY;
      int mask = faces[p];
      if (y + 1 == result.top[col]) {
        mask |= 1 << Direction.UP.ordinal();
      }
      if ((col & 15) == 0) { mask |= 1 << Direction.WEST.ordinal(); }
      if ((col & 15) == 15) { mask |= 1 << Direction.EAST.ordinal(); }
      if (col < 16) { mask |= 1 << Direction.NORTH.ordinal(); }
      if (col >= 240) { mask |= 1 << Direction.SOUTH.ordinal(); }
      if (mask != 0) {
        positions.add(p << 6 | mask);
        indices.add(ids.computeIfAbsent(state, s -> {
          result.palette.add(BlockStateParser.serialize(s));
          return result.palette.size() - 1;
        }).intValue());
      }
    }
    result.voxels = positions.toIntArray();
    result.materials = indices.toIntArray();
    return result;
  }

  private static final Direction[] DIRECTIONS = Direction.values();
  private static final Direction[] HORIZONTAL = {
      Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST
  };

  int cacheWeight() {
    return 3072 + voxels.length * 8 + palette.size() * 72 + height * 8;
  }

  SurfaceSnapshot visible(AtlasTile tile, int offsetX, int offsetZ,
                          SurfaceSnapshot[] neighbors) {
    var positions = new IntArrayList();
    var indices = new IntArrayList();
    for (int i = 0; i < voxels.length; i++) {
      int packed = voxels[i];
      int x = (packed >>> 6) & 15;
      int z = (packed >>> 10) & 15;
      int y = (packed >>> 14) + minY;
      for (Direction face : HORIZONTAL) {
        int bit = 1 << face.ordinal();
        int nx = x + face.getStepX(), nz = z + face.getStepZ();
        if ((packed & bit) != 0 && ((nx | nz) < 0 || nx > 15 || nz > 15)
            && !opensTo(tile, offsetX, offsetZ, nx, y, nz, face, neighbors)) {
          packed &= ~bit;
        }
      }
      if ((packed & 63) != 0) {
        positions.add(packed);
        indices.add(materials[i]);
      }
    }
    var view = new SurfaceSnapshot();
    view.minY = minY;
    System.arraycopy(top, 0, view.top, 0, 256);
    System.arraycopy(floor, 0, view.floor, 0, 256);
    System.arraycopy(colors, 0, view.colors, 0, 256);
    view.voxels = positions.toIntArray();
    view.materials = indices.toIntArray();
    var visibleIds = new int[palette.size()];
    Arrays.fill(visibleIds, -1);
    for (int i = 0; i < view.materials.length; i++) {
      int id = view.materials[i];
      if (visibleIds[id] == -1) {
        visibleIds[id] = view.palette.size();
        view.palette.add(palette.get(id));
      }
      view.materials[i] = visibleIds[id];
    }
    return view;
  }

  private boolean opensTo(AtlasTile tile, int offsetX, int offsetZ, int nx, int y, int nz,
                          Direction face, SurfaceSnapshot[] neighbors) {
    var neighbor = neighbors[face.get2DDataValue()];
    if (neighbor != null && neighbor.exterior != null) {
      int dy = y - neighbor.minY;
      return dy >= neighbor.height || (dy >= 0 && neighbor.exterior[
          face.getOpposite().get2DDataValue()].get(dy * 16 + along(face, nx, nz)));
    }
    int column = AtlasTile.index(offsetX + nx, offsetZ + nz);
    if (tile.source[column] != AtlasTile.MISSING && tile.source[column] != AtlasTile.EXPLORED) {
      return y >= tile.ground[column];
    }
    if (exterior == null) {
      return true;
    }
    int x = nx - face.getStepX();
    int z = nz - face.getStepZ();
    int inward = (x - face.getStepX()) + (z - face.getStepZ()) * 16;
    return y >= Math.min(floor[x + z * 16], floor[inward]) - 2;
  }

  private static int along(Direction direction, int x, int z) {
    return direction.getAxis() == Direction.Axis.X ? z : x;
  }

  private void writeColumns(DataOutputStream out) throws IOException {
    out.writeInt(minY);
    for (int i = 0; i < 256; i++) {
      out.writeShort(top[i]); out.writeShort(floor[i]); out.writeInt(colors[i]);
    }
  }

  void writeStored(DataOutputStream out) throws IOException {
    writeColumns(out);
    out.writeInt(height);
    for (BitSet side : exterior) {
      byte[] data = side.toByteArray();
      out.writeInt(data.length);
      out.write(data);
    }
    writeGeometry(out);
  }

  void write(DataOutputStream out) throws IOException {
    writeColumns(out);
    writeGeometry(out);
  }

  private void writeGeometry(DataOutputStream out) throws IOException {
    out.writeInt(palette.size());
    for (String name : palette) {
      out.writeUTF(name);
    }
    out.writeInt(voxels.length);
    for (int i = 0; i < voxels.length; i++) {
      out.writeInt(voxels[i]); out.writeInt(materials[i]);
    }
  }

  static SurfaceSnapshot read(DataInputStream in, AtlasTile.ReadBudget budget) throws IOException {
    return readStored(in, true, false, budget);
  }

  static SurfaceSnapshot readStored(DataInputStream in, boolean detail, boolean boundary)
      throws IOException {
    return readStored(in, detail, boundary, new AtlasTile.ReadBudget(Long.MAX_VALUE));
  }

  private static SurfaceSnapshot readStored(DataInputStream in, boolean detail, boolean boundary,
                                           AtlasTile.ReadBudget budget) throws IOException {
    budget.take(3072);
    SurfaceSnapshot s = new SurfaceSnapshot();
    s.minY = in.readInt();
    for (int i = 0; i < 256; i++) {
      s.top[i] = in.readShort(); s.floor[i] = in.readShort(); s.colors[i] = in.readInt();
    }
    if (boundary) {
      s.height = AtlasTile.count(in, 4096);
      s.exterior = new BitSet[4];
      for (int i = 0; i < s.exterior.length; i++) {
        int length = AtlasTile.count(in, s.height * 2);
        byte[] data = new byte[length];
        in.readFully(data);
        s.exterior[i] = BitSet.valueOf(data);
      }
    }
    if (detail) {
      int size = budget.count(in, 65536, 16);
      for (int i = 0; i < size; i++) {
        s.palette.add(budget.string(in));
      }
      int n = budget.count(in, 1 << 20, 8);
      s.voxels = new int[n];
      s.materials = new int[n];
      for (int i = 0; i < n; i++) {
        s.voxels[i] = in.readInt();
        s.materials[i] = in.readInt();
        if (s.materials[i] < 0 || s.materials[i] >= size || s.voxels[i] < 0) {
          throw new IOException("Invalid surface palette index");
        }
      }
    }
    return s;
  }
}

