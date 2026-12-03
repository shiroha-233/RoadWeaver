package net.shiroha233.roadweaver.terrain.prediction;

import java.util.Arrays;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.tags.FluidTags;

/**
 * 用原版噪声和含水层采样地面。批次沿含水层的偏移网格对齐，使计算范围与逐柱查询一致。
 */
final class BatchedSeedHeightSampler {
  static final int GRID_SIZE = 16;
  static final int AQUIFER_GRID_OFFSET = 5;
  static final int LAVA_LEVEL = -54;
  static final Predicate<BlockState> OCEAN_FLOOR =
      Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
  private static final Predicate<BlockState> SURFACE = Heightmap.Types.WORLD_SURFACE_WG.isOpaque();

  private final RandomState random;
  private final NoiseGeneratorSettings settings;
  private final NoiseSettings bounds;
  private final int worldBottom;
  private final int gridOffset;
  private final DensityFunction density;
  private final Aquifer.FluidPicker fluids;

  BatchedSeedHeightSampler(RandomState random, NoiseGeneratorSettings settings,
      NoiseSettings bounds, int worldBottom) {
    this(random, settings, bounds, worldBottom, fluidPicker(settings));
  }

  BatchedSeedHeightSampler(RandomState random, NoiseGeneratorSettings settings,
      NoiseSettings bounds, int worldBottom, Aquifer.FluidPicker fluids) {
    this.random = random;
    this.settings = settings;
    this.bounds = bounds;
    this.worldBottom = worldBottom;
    gridOffset = settings.aquifers().isPresent() ? AQUIFER_GRID_OFFSET : 0;
    density = settings.noiseRouter().finalDensity();
    this.fluids = fluids;
  }

  void fill(int originX, int originZ, int[] heights, int[] surfaces, boolean[] water,
      IntConsumer completedRows) {
    if (bounds.height() <= 0) {
      Arrays.fill(heights, worldBottom);
      Arrays.fill(surfaces, worldBottom);
      completedRows.accept(PredictedTile.SIZE);
      return;
    }
    int size = PredictedTile.SIZE;
    for (int row = 0; row < size; ) {
      int z = originZ + row;
      int depth = Math.min(size - row, remainingInCell(z));
      sampleBand(originX, z, depth, heights, surfaces, water, row * size);
      row += depth;
      completedRows.accept(row);
    }
  }

  private void sampleBand(int originX, int z, int depth, int[] heights, int[] surfaces,
      boolean[] water, int offset) {
    for (int col = 0; col < PredictedTile.SIZE; ) {
      SeedTerrainPredictor.checkInterrupted();
      int x = originX + col;
      int width = Math.min(PredictedTile.SIZE - col, remainingInCell(x));
      var volume = new DensityVolume(width, bounds.height(), depth, x, bounds.minY(), z);
      sample(volume, heights, surfaces, water, offset + col);
      col += width;
    }
  }

  private int remainingInCell(int coordinate) {
    return remainingInCell(coordinate, gridOffset);
  }

  static int remainingInCell(int coordinate, int offset) {
    return GRID_SIZE - Math.floorMod(coordinate - offset, GRID_SIZE);
  }

  private void sample(DensityVolume volume, int[] heights, int[] surfaces, boolean[] water,
      int offset) {
    try (var chunk = new NoiseChunk(random, null, settings, fluids, Blender.empty(), volume);
        var values = chunk.cachingSamplers().get(density).sampleVolume(volume)) {
      var aquifer = chunk.aquifer();
      var defaultBlock = settings.defaultBlock();
      for (int z = 0; z < volume.sizeZ(); z++) {
        int blockZ = volume.blockZ(z);
        int index = offset + z * PredictedTile.SIZE;
        for (int x = 0; x < volume.sizeX(); x++) {
          int blockX = volume.blockX(x);
          int floor = worldBottom;
          int top = worldBottom;
          for (int y = volume.sizeY() - 1; y >= 0; y--) {
            int blockY = volume.blockY(y);
            float value = values.get(volume.indexUnchecked(x, y, z));
            BlockState substance = aquifer.computeSubstance(blockX, blockY, blockZ, value);
            BlockState state = substance == null ? defaultBlock : substance;
            if (top == worldBottom && SURFACE.test(state)) {
              top = blockY + 1;
              water[index + x] = state.getFluidState().is(FluidTags.WATER);
            }
            if (OCEAN_FLOOR.test(state)) {
              floor = blockY + 1;
              break;
            }
          }
          heights[index + x] = floor;
          surfaces[index + x] = top;
        }
      }
    }
  }

  static Aquifer.FluidPicker fluidPicker(NoiseGeneratorSettings settings) {
    var lava = new Aquifer.FluidStatus(LAVA_LEVEL, Blocks.LAVA.defaultBlockState());
    var sea = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
    var air = new Aquifer.FluidStatus(DimensionType.MIN_Y * 2, Blocks.AIR.defaultBlockState());
    int lavaCutoff = Math.min(LAVA_LEVEL, settings.seaLevel());
    return (x, y, z) -> {
      if (SharedConstants.DEBUG_DISABLE_FLUID_GENERATION) {
        return air;
      }
      return y < lavaCutoff ? lava : sea;
    };
  }
}

