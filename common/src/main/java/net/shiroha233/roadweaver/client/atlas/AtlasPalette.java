package net.shiroha233.roadweaver.client.atlas;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

/** Solid pigments and a fixed northwest light for the atlas. */
final class AtlasPalette {
  private static final int GRASS = 0x82a75a;
  private static final int EARTH = 0x916e52;
  private static final int STONE = 0x8b8989;
  private static final int SAND = 0xd8bc86;

  record Pigment(int top, int side) {
    Pigment(int color) { this(color, color); }
    int face(Direction face) { return face == Direction.UP ? top : side; }
  }

  static Pigment block(BlockState state) {
    String path = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    if (state.is(BlockTags.LEAVES)) {
      return new Pigment(switch (path) {
        case "spruce_leaves" -> 0x436e54;
        case "birch_leaves" -> 0x90ad62;
        case "dark_oak_leaves" -> 0x526f3e;
        case "jungle_leaves" -> 0x5f984b;
        case "mangrove_leaves" -> 0x568457;
        case "cherry_leaves" -> 0xcf899d;
        case "pale_oak_leaves" -> 0x839288;
        case "azalea_leaves", "flowering_azalea_leaves" -> 0x77a056;
        default -> 0x6b943e;
      });
    }
    if (state.is(Blocks.GRASS_BLOCK)) { return new Pigment(GRASS, mix(EARTH, GRASS, .16)); }
    if (state.is(Blocks.DIRT_PATH)) { return new Pigment(0xb69764, EARTH); }
    if (state.is(BlockTags.DIRT)) {
      return new Pigment(state.is(Blocks.PODZOL) ? 0x826148 : EARTH);
    }
    if (state.is(BlockTags.SAND)) {
      return new Pigment(state.is(Blocks.RED_SAND) ? 0xc48550 : SAND);
    }
    if (state.is(Blocks.GRAVEL)) { return new Pigment(0xa29a8d); }
    if (state.is(Blocks.SNOW) || state.is(Blocks.SNOW_BLOCK)) { return new Pigment(0xe5edec); }
    if (path.startsWith("cobblestone") || path.equals("stone") || path.startsWith("stone_")) {
      return new Pigment(STONE);
    }
    if (path.startsWith("brick")) { return new Pigment(0xb76651); }
    if (state.is(Blocks.GLASS) || state.is(Blocks.GLASS_PANE)) {
      return new Pigment(0xb2d6d7, 0x87b4bd);
    }
    boolean stripped = path.startsWith("stripped_");
    int wood = wood(stripped ? path.substring("stripped_".length()) : path);
    if (wood != 0) {
      return state.is(BlockTags.LOGS) && !stripped
          ? new Pigment(wood, mix(wood, 0x524136, .62)) : new Pigment(wood);
    }
    MapColor fallback = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    return new Pigment(fallback == MapColor.NONE ? STONE : mix(fallback.col, STONE, .22));
  }

  private static int wood(String id) {
    if (id.startsWith("oak_")) { return 0xc69c65; }
    if (id.startsWith("spruce_")) { return 0x9a6946; }
    if (id.startsWith("birch_")) { return 0xdbbf91; }
    if (id.startsWith("dark_oak_")) { return 0x825b44; }
    if (id.startsWith("jungle_")) { return 0xb78560; }
    if (id.startsWith("acacia_")) { return 0xc2825c; }
    if (id.startsWith("mangrove_")) { return 0xad6251; }
    if (id.startsWith("cherry_")) { return 0xd7a292; }
    if (id.startsWith("pale_oak_")) { return 0xc9beb0; }
    if (id.startsWith("bamboo_")) { return 0xc9b279; }
    if (id.startsWith("crimson_")) { return 0xa6657c; }
    if (id.startsWith("warped_")) { return 0x5a968c; }
    return 0;
  }

  static int terrainTop(int sample, boolean submerged) {
    return submerged ? mix(SAND, STONE, .26) : mix(sample, GRASS, .19);
  }

  static int terrainSide(int color) {
    return mix(color, EARTH, .40);
  }

  static int water(int depth) {
    double t = Math.clamp(depth / 15.0, 0, 1);
    return ((int) (170 + 60 * t) << 24) | mix(0x67becb, 0x31769d, t);
  }

  static int lit(int color, Direction face, double contact) {
    return switch (face) {
      case UP -> shade(color, contact * 1.045, 1.03, 1, .96);
      case NORTH -> shade(color, contact * .91, 1.035, 1, .95);
      case WEST -> shade(color, contact * .84, 1.02, 1, .98);
      case SOUTH -> shade(color, contact * .75, .97, 1, 1.08);
      case EAST -> shade(color, contact * .70, .94, 1, 1.11);
      case DOWN -> shade(color, contact * .60, .94, 1, 1.10);
    };
  }

  private static int shade(int color, double level, double r, double g, double b) {
    return 0xff000000 | channel((color >> 16 & 255) * level * r) << 16
        | channel((color >> 8 & 255) * level * g) << 8 | channel((color & 255) * level * b);
  }

  private static int mix(int a, int b, double t) {
    return blend(a >> 16 & 255, b >> 16 & 255, t) << 16
        | blend(a >> 8 & 255, b >> 8 & 255, t) << 8 | blend(a & 255, b & 255, t);
  }

  private static int blend(int a, int b, double t) {
    return channel(a + (b - a) * t);
  }

  private static int channel(double value) { return Math.clamp((int) Math.round(value), 0, 255); }

  private AtlasPalette() {}
}
