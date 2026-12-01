package net.shiroha233.roadweaver.client.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.map.atlas.SurfaceSnapshot;

/** 将地表压缩成按世界坐标分片的面，全精度保留原有方块网格。 */
record AtlasMesh(int[] words, int opaqueFaces, float minY, float maxY,
                 int[] sections, int[] coverage) {
  static final int WORDS_PER_FACE = 8;
  private static final int SIZE = AtlasTile.SIZE;
  private static final int CHUNKS = AtlasTile.CHUNKS;
  private static final int FACE_MASK = 63;
  private static final Direction[] DIRECTIONS = Direction.values();
  private static final AABB[] UNIT_CUBE = {new AABB(0, 0, 0, 1, 1, 1)};
  private static final AABB[] NO_BOXES = {};

  boolean drawable() {
    return minY <= maxY;
  }

  static AtlasMesh build(AtlasTile tile, Materials materials) {
    return build(tile, materials, Integer.MAX_VALUE);
  }

  static AtlasMesh build(AtlasTile tile, Materials materials, int maxWords) {
    WordBudget budget = new WordBudget(maxWords);
    Builder solid = new Builder(budget);
    Builder water = new Builder(budget);
    int step = tile.key.lod().step();
    int parts = tile.key.overlay() ? 0 : step * step;
    int[] sections = new int[2 * parts];
    int[] coverage = new int[parts];
    if (parts != 0) {
      int[] tops = new int[SIZE * SIZE];
      int[] fluids = new int[SIZE * SIZE];
      int[] chunkCounts = new int[CHUNKS * CHUNKS];
      int cells = SIZE / step;
      for (int p = 0; p < parts; p++) {
        int x = (p % step) * cells;
        int z = (p / step) * cells;
        coverage[p] = terrain(tile, solid, water, x, z, cells, tops, fluids, chunkCounts);
        if (tile.details.length != 0) {
          detailedTerrain(tile, materials, solid, water);
        }
        sections[p] = solid.faceCount();
        sections[p + parts] = water.faceCount();
      }
    }
    for (var marker : tile.markers) {
      solid.height(marker.y());
    }
    for (var road : tile.roads) {
      solid.height(road.y());
      solid.height(road.by());
    }
    int opaque = solid.faceCount();
    for (int i = parts; i < sections.length; i++) {
      sections[i] += opaque;
    }
    int[] words = new int[solid.data.size() + water.data.size()];
    solid.data.getElements(0, words, 0, solid.data.size());
    water.data.getElements(0, words, solid.data.size(), water.data.size());
    return new AtlasMesh(words, opaque, Math.min(solid.minY, water.minY),
        Math.max(solid.maxY, water.maxY), sections, coverage);
  }

  private static void detailedTerrain(AtlasTile tile, Materials materials, Builder solid,
                                      Builder water) {
    BlockSurface[] chunks = new BlockSurface[tile.details.length];
    for (int i = 0; i < chunks.length; i++) {
      var snapshot = tile.details[i];
      if (snapshot != null) {
        Material[] palette = snapshot.palette.stream().map(materials::get).toArray(Material[]::new);
        chunks[i] = new BlockSurface(snapshot, palette);
      }
    }
    for (int i = 0; i < chunks.length; i++) {
      if (chunks[i] != null) {
        blocks(tile, chunks, i, solid, water);
      }
    }
  }

  private static int terrain(AtlasTile tile, Builder solid, Builder water, int x0, int z0,
                             int cells, int[] tops, int[] fluids, int[] chunkCounts) {
    int step = tile.key.lod().step();
    boolean smooth = AtlasHeightfield.smooth(tile);
    Arrays.fill(chunkCounts, 0);
    for (int z = z0; z < z0 + cells; z++) {
      for (int x = x0; x < x0 + cells; x++) {
        int i = AtlasTile.index(x, z);
        if (tile.source[i] == AtlasTile.MISSING) {
          continue;
        }
        int localChunk = ((x - x0) * step >> 4) + ((z - z0) * step >> 4) * CHUNKS;
        chunkCounts[localChunk]++;
        int chunk = (x >> 4) + (z >> 4) * CHUNKS;
        if (tile.details.length != 0 && tile.details[chunk] != null) {
          continue;
        }
        int depth = tile.surface[i] - tile.ground[i];
        int base = AtlasPalette.terrainTop(tile.color[i], depth > 0);
        tops[x + z * SIZE] = smooth ? slope(tile, solid, i, x * step, z * step, step, base)
            : terrace(tile, solid, i, x * step, z * step, step, base);
        if (depth > 0) {
          fluids[x + z * SIZE] = AtlasPalette.water(depth);
        }
      }
    }
    plates(solid, tops, tile.ground, x0, z0, cells, step);
    plates(water, fluids, tile.surface, x0, z0, cells, step);
    int coverage = 0;
    int samplesPerChunk = 256 / (step * step);
    for (int i = 0; i < chunkCounts.length; i++) {
      if (chunkCounts[i] > 0) {
        coverage |= 1 << i;
      }
      if (chunkCounts[i] == samplesPerChunk) {
        coverage |= 1 << (i + chunkCounts.length);
      }
    }
    return coverage;
  }

  private static int slope(AtlasTile tile, Builder out, int column, int x, int z, int step,
                           int base) {
    float nw = AtlasHeightfield.corner(tile, column);
    float ne = AtlasHeightfield.corner(tile, column + 1);
    float sw = AtlasHeightfield.corner(tile, column + AtlasTile.EDGE);
    float se = AtlasHeightfield.corner(tile, column + AtlasTile.EDGE + 1);
    if (nw == ne && nw == sw && nw == se && nw == tile.ground[column]) {
      return AtlasPalette.lit(base, Direction.UP, 1);
    }
    double dx = (ne - nw + se - sw) / (2.0 * step);
    double dz = (sw - nw + se - ne) / (2.0 * step);
    double light = (1 + .5 * (dx + dz)) / Math.sqrt(1 + dx * dx + dz * dz);
    int color = AtlasPalette.lit(base, Direction.UP, Math.clamp(light, .72, 1.15));
    out.slope(x, z, step, nw, ne, sw, se, color);
    return 0;
  }

  private static int terrace(AtlasTile tile, Builder solid, int i, int x, int z, int step,
                             int base) {
    int y = tile.ground[i];
    int west = neighbor(tile, i - 1, y);
    int north = neighbor(tile, i - AtlasTile.EDGE, y);
    int east = neighbor(tile, i + 1, y);
    int south = neighbor(tile, i + AtlasTile.EDGE, y);
    int side = AtlasPalette.terrainSide(base);
    if (west < y) {
      solid.wall(x, z, x, z + step, west, y, AtlasPalette.lit(side, Direction.WEST, 1));
    }
    if (east < y) {
      solid.wall(x + step, z, x + step, z + step, east, y,
          AtlasPalette.lit(side, Direction.EAST, 1));
    }
    if (north < y) {
      solid.wall(x, z, x + step, z, north, y, AtlasPalette.lit(side, Direction.NORTH, 1));
    }
    if (south < y) {
      solid.wall(x, z + step, x + step, z + step, south, y,
          AtlasPalette.lit(side, Direction.SOUTH, 1));
    }
    int contact = Math.min(5, Math.max(0, west - y) + Math.max(0, north - y));
    return AtlasPalette.lit(base, Direction.UP, 1 - contact * .025);
  }

  private static int neighbor(AtlasTile tile, int i, int y) {
    return tile.source[i] == AtlasTile.MISSING ? y - 1 : tile.ground[i];
  }

  private static void plates(Builder out, int[] colors, short[] heights, int x0, int z0,
                             int cells, int step) {
    for (int z = z0; z < z0 + cells; z++) {
      for (int x = x0; x < x0 + cells; x++) {
        int color = colors[x + z * SIZE];
        if (color == 0) {
          continue;
        }
        int y = heights[AtlasTile.index(x, z)];
        int right = x + 1;
        while (right < x0 + cells && matches(colors, heights, right, z, color, y)) {
          right++;
        }
        int bottom = z + 1;
        nextRow:
        while (bottom < z0 + cells) {
          for (int col = x; col < right; col++) {
            if (!matches(colors, heights, col, bottom, color, y)) {
              break nextRow;
            }
          }
          bottom++;
        }
        out.horizontal(x * step, y, z * step, right * step, bottom * step, color);
        for (int row = z; row < bottom; row++) {
          Arrays.fill(colors, x + row * SIZE, right + row * SIZE, 0);
        }
      }
    }
  }

  private static boolean matches(int[] colors, short[] heights, int x, int z, int color, int y) {
    return colors[x + z * SIZE] == color && heights[AtlasTile.index(x, z)] == y;
  }

  private record BlockSurface(SurfaceSnapshot snapshot, Material[] palette) {}

  private record Material(AABB[] boxes, AtlasPalette.Pigment pigment, boolean leaves,
                          float fluidHeight, boolean lava) {
    boolean cube() { return boxes == UNIT_CUBE; }
  }

  static final class Materials {
    private final Cache<String, Material> cache =
        CacheBuilder.newBuilder().maximumSize(4096).build();

    private Material get(String storedState) {
      return cache.asMap().computeIfAbsent(storedState, Materials::resolve);
    }

    private static Material resolve(String storedState) {
      BlockState state;
      try {
        state = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, storedState, false)
            .blockState();
      } catch (CommandSyntaxException invalid) {
        state = Blocks.STONE.defaultBlockState();
      }
      var fluid = state.getFluidState();
      boolean leaves = state.is(BlockTags.LEAVES);
      AABB[] boxes;
      if (state.is(Blocks.WATER) || state.is(Blocks.LAVA) || state.is(Blocks.SHORT_GRASS)
          || state.is(Blocks.TALL_GRASS) || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN)) {
        boxes = NO_BOXES;
      } else if (leaves) {
        boxes = UNIT_CUBE;
      } else {
        var shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        boxes = Block.isShapeFullBlock(shape) ? UNIT_CUBE : shape.toAabbs().toArray(AABB[]::new);
      }
      return new Material(boxes, AtlasPalette.block(state), leaves, fluid.getOwnHeight(),
          fluid.is(FluidTags.LAVA));
    }
  }

  private static void blocks(AtlasTile tile, BlockSurface[] chunks, int index, Builder solid,
                             Builder water) {
    BlockSurface chunk = chunks[index];
    SurfaceSnapshot s = chunk.snapshot;
    int offsetX = (index % CHUNKS) * 16;
    int offsetZ = (index / CHUNKS) * 16;
    for (int i = 0; i < s.voxels.length; i++) {
      int packed = s.voxels[i];
      int p = packed >>> 6;
      int x = offsetX + (p & 15);
      int z = offsetZ + (p >> 4 & 15);
      int y = (p >>> 8) + s.minY;
      Material material = chunk.palette[s.materials[i]];
      double contact = s.top[p & 255] - y > 2 ? .87 : 1.0;
      if (material.cube()) {
        for (Direction face : DIRECTIONS) {
          if ((packed & 1 << face.ordinal()) == 0) { continue; }
          int nx = x + face.getStepX(), nz = z + face.getStepZ();
          if ((material.leaves || (nx >> 4) != (x >> 4) || (nz >> 4) != (z >> 4))
              && cubeAt(chunks, nx, y + face.getStepY(), nz)) { continue; }
          solid.face(UNIT_CUBE[0], x, y, z, face,
              AtlasPalette.lit(material.pigment.face(face), face, contact));
        }
      } else {
        for (AABB box : material.boxes) {
          for (Direction face : DIRECTIONS) {
            if ((packed & 1 << face.ordinal()) != 0 || inset(box, face)) {
              solid.face(box, x, y, z, face,
                  AtlasPalette.lit(material.pigment.face(face), face, contact));
            }
          }
        }
      }
      if (material.fluidHeight > 0 && (packed & 1 << Direction.UP.ordinal()) != 0) {
        int depth = y + 1 - tile.ground[AtlasTile.index(x, z)];
        int color = material.lava ? 0xffea782e : AtlasPalette.water(depth);
        water.horizontal(x, y + material.fluidHeight, z, x + 1, z + 1, color);
      }
    }
  }

  private static boolean cubeAt(BlockSurface[] chunks, int x, int y, int z) {
    if (x < 0 || z < 0 || x >= SIZE || z >= SIZE) { return false; }
    BlockSurface chunk = chunks[(x >> 4) + (z >> 4) * CHUNKS];
    if (chunk == null || y < chunk.snapshot.minY) { return false; }
    int pos = (y - chunk.snapshot.minY) * 256 + (z & 15) * 16 + (x & 15);
    int index = Arrays.binarySearch(chunk.snapshot.voxels, (pos << 6) | FACE_MASK);
    if (index < 0) { index = -index - 2; }
    return index >= 0 && (chunk.snapshot.voxels[index] >>> 6) == pos
        && chunk.palette[chunk.snapshot.materials[index]].cube();
  }

  private static boolean inset(AABB box, Direction face) {
    return switch (face) {
      case UP -> box.maxY < 1;
      case DOWN -> box.minY > 0;
      case WEST -> box.minX > 0;
      case EAST -> box.maxX < 1;
      case NORTH -> box.minZ > 0;
      case SOUTH -> box.maxZ < 1;
    };
  }

  private static final class WordBudget {
    private int remaining;

    WordBudget(int remaining) {
      this.remaining = remaining;
    }

    void face() {
      remaining -= WORDS_PER_FACE;
      if (remaining < 0) {
        throw new IllegalStateException("瓦片网格超出构建预算");
      }
    }
  }

  /** 高度场实例在最后一字记录形状、边长和接缝分段。 */
  static final class Builder {
    private static final int HEIGHTFIELD_TOP = 1;
    private static final int HEIGHTFIELD_WALL_X = 2;
    private static final int HEIGHTFIELD_WALL_Z = 3;
    private static final int WALL_FIRST_SEGMENT = 1 << 29;
    private static final int WALL_SECOND_SEGMENT = 2 << 29;
    final IntArrayList data = new IntArrayList();
    private final WordBudget budget;

    Builder() {
      this(null);
    }

    private Builder(WordBudget budget) {
      this.budget = budget;
    }

    int faceCount() {
      return data.size() / WORDS_PER_FACE;
    }
    float minY = Float.POSITIVE_INFINITY;
    float maxY = Float.NEGATIVE_INFINITY;

    void horizontal(float x, float y, float z, float bx, float bz, int color) {
      rectangle(x, y, z, bx, y, bz, color);
    }

    void wall(float x, float z, float bx, float bz, float low, float high, int color) {
      rectangle(x, low, z, bx, high, bz, color);
    }

    void slope(float x, float z, int step, float nw, float ne, float sw, float se, int color) {
      height(ne);
      height(se);
      instance(x, nw, z, ne, sw, se, color, HEIGHTFIELD_TOP | step << 24);
    }

    void connect(float x, float z, int step, boolean alongX,
                 float a0, float a1, float b0, float b1, int color) {
      if (a0 == b0 && a1 == b1) {
        return;
      }
      int shape = (alongX ? HEIGHTFIELD_WALL_X : HEIGHTFIELD_WALL_Z) | step << 24;
      if (a0 < b0 && a1 > b1 || a0 > b0 && a1 < b1) {
        instance(x, a0, z, b0, a1, b1, color, shape | WALL_FIRST_SEGMENT);
        shape |= WALL_SECOND_SEGMENT;
      }
      height(b0);
      height(b1);
      instance(x, a0, z, b0, a1, b1, color, shape);
    }

    void face(AABB box, int x, int y, int z, Direction face, int color) {
      float x0 = (float) (x + box.minX), x1 = (float) (x + box.maxX);
      float y0 = (float) (y + box.minY), y1 = (float) (y + box.maxY);
      float z0 = (float) (z + box.minZ), z1 = (float) (z + box.maxZ);
      switch (face) {
        case UP -> horizontal(x0, y1, z0, x1, z1, color);
        case DOWN -> horizontal(x0, y0, z0, x1, z1, color);
        case WEST -> wall(x0, z0, x0, z1, y0, y1, color);
        case EAST -> wall(x1, z0, x1, z1, y0, y1, color);
        case NORTH -> wall(x0, z0, x1, z0, y0, y1, color);
        case SOUTH -> wall(x0, z1, x1, z1, y0, y1, color);
      }
    }

    void height(float y) {
      minY = Math.min(minY, y);
      maxY = Math.max(maxY, y);
    }

    private void rectangle(float x, float y, float z, float bx, float by, float bz, int argb) {
      if (Float.compare(x, bx) == 0 && Float.compare(z, bz) == 0
          || Float.compare(y, by) == 0 && (Float.compare(x, bx) == 0
              || Float.compare(z, bz) == 0)) {
        return;
      }
      instance(x, y, z, bx, by, bz, argb, 0);
    }

    private void instance(float x, float y, float z, float bx, float by, float bz, int argb,
                          int faceData) {
      if (budget != null) {
        budget.face();
      }
      height(y);
      height(by);
      data.add(Float.floatToRawIntBits(x));
      data.add(Float.floatToRawIntBits(y));
      data.add(Float.floatToRawIntBits(z));
      data.add(Float.floatToRawIntBits(bx));
      data.add(Float.floatToRawIntBits(by));
      data.add(Float.floatToRawIntBits(bz));
      data.add(argb & 0xff00ff00 | (argb & 255) << 16 | argb >> 16 & 255);
      data.add(faceData);
    }
  }
}

