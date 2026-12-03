package net.shiroha233.roadweaver.terrain.prediction;

import java.util.Arrays;
import java.util.function.IntConsumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.shiroha233.roadweaver.api.SeedTerrainExtensions.Column;
import net.shiroha233.roadweaver.api.SeedTerrainExtensions.ColumnProvider;

/** 通过当前生成器的基准高度和列接口取得未知地形的精确样本。 */
final class NativeSeedColumns {
  private static final int ROWS = 16;
  private final ChunkGenerator generator;
  private final RandomState random;
  private final LevelHeightAccessor height;
  private final ColumnProvider provider;

  NativeSeedColumns(ChunkGenerator generator, RandomState random, LevelHeightAccessor height,
      ColumnProvider provider) {
    this.generator = generator;
    this.random = random;
    this.height = height;
    this.provider = provider;
  }

  void fill(int x, int z, int[] floors, int[] surfaces, boolean[] water, IntConsumer completed) {
    int size = PredictedTile.SIZE;
    Column[] columns = provider == null ? null : new Column[size * ROWS];
    for (int row = 0; row < size; row += ROWS) {
      SeedTerrainPredictor.checkInterrupted();
      if (provider != null) {
        Arrays.fill(columns, null);
        provider.sample((ServerLevel) height, x, z + row, size, ROWS, columns);
      }
      for (int dz = 0; dz < ROWS; dz++) {
        SeedTerrainPredictor.checkInterrupted();
        for (int dx = 0; dx < size; dx++) {
          int index = (row + dz) * size + dx;
          if (columns != null) {
            Column column = columns[dz * size + dx];
            if (column == null) {
              throw new IllegalStateException("Incomplete seed column batch");
            }
            floors[index] = column.ground();
            surfaces[index] = column.surface();
            water[index] = column.water();
          } else {
            int bx = x + dx;
            int bz = z + row + dz;
            floors[index] = generator.getBaseHeight(
                bx, bz, Heightmap.Types.OCEAN_FLOOR_WG, height, random);
            int surface = generator.getBaseHeight(
                bx, bz, Heightmap.Types.WORLD_SURFACE_WG, height, random);
            surfaces[index] = surface;
            water[index] = surface > height.getMinY()
                && generator.getBaseColumn(bx, bz, height, random).getBlock(surface - 1)
                    .getFluidState().is(FluidTags.WATER);
          }
        }
      }
      completed.accept(row + ROWS);
    }
  }
}

