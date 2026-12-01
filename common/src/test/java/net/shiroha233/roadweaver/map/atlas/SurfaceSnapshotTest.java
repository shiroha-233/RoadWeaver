package net.shiroha233.roadweaver.map.atlas;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Arrays;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SurfaceSnapshotTest {
  private static Holder<Biome> plains;
  private static Strategy<Holder<Biome>> biomes;

  @BeforeAll
  static void bootstrap() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    plains = VanillaRegistries.createWorldLookup()
        .lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
    var registry = new IdMapper<Holder<Biome>>();
    registry.add(plains);
    biomes = Strategy.createForBiomes(registry);
  }

  @Test void tallWallAtTheTileSeamUsesOnlyTheAuthorizedNeighborsBoundary() throws Exception {
    var wall = section();
    for (int y = 0; y < 8; y++) {
      wall.setBlockState(15, y, 6, Blocks.STONE.defaultBlockState());
    }
    var west = snapshot(wall);
    var east = snapshot(section());
    var eastWall = snapshot(wallToWest());
    var tile = new AtlasTile(new AtlasTile.Key(-1, 0));
    var sides = new SurfaceSnapshot[4];
    int i = Direction.EAST.get2DDataValue();
    sides[i] = east;
    assertEquals(8, eastFaces(west.visible(tile, 48, 0, sides)));
    sides[i] = eastWall;
    assertEquals(0, eastFaces(west.visible(tile, 48, 0, sides)));
    sides[i] = null;
    assertEquals(8, eastFaces(west.visible(tile, 48, 0, sides)));
    tile.set(AtlasTile.index(64, 6), 5, 5, 0, AtlasTile.SEED, 1);
    assertEquals(3, eastFaces(west.visible(tile, 48, 0, sides)));
  }

  private static LevelChunkSection section() {
    return new LevelChunkSection(
        new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)),
        new PalettedContainer<>(plains, biomes));
  }

  private static LevelChunkSection wallToWest() {
    var chunk = section();
    for (int y = 0; y < 8; y++) {
      chunk.setBlockState(0, y, 6, Blocks.STONE.defaultBlockState());
    }
    return chunk;
  }

  private static SurfaceSnapshot snapshot(LevelChunkSection section) throws Exception {
    var surface = SurfaceSnapshot.capture(new SurfaceSnapshot.Input(0,
        new LevelChunkSection[] {section}));
    var bytes = new ByteArrayOutputStream();
    try (var output = new DataOutputStream(bytes)) {
      surface.writeStored(output);
    }
    try (var input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      return SurfaceSnapshot.readStored(input, true, true);
    }
  }

  private static long eastFaces(SurfaceSnapshot snapshot) {
    return Arrays.stream(snapshot.voxels)
        .filter(packed -> (packed & (1 << Direction.EAST.ordinal())) != 0).count();
  }
}

