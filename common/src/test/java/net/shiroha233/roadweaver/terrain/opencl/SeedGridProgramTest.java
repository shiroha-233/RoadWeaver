package net.shiroha233.roadweaver.terrain.opencl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DistanceMetric;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.TilingMode;
import net.minecraft.world.level.levelgen.densityfunction.generator.DistanceToPointFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** 验证种子参数可独立更换，并逐点比对 GPU 插值角点与原版密度。 */
class SeedGridProgramTest {
  private static final String CACHE_PROPERTY = "roadweaver.opencl.cacheDirectory";
  private static HolderLookup.Provider registries;
  private String previousCache;
  @TempDir Path binaryCache;

  @BeforeAll
  static void bootstrap() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    try (var packs = new MultiPackResourceManager(PackType.SERVER_DATA,
        List.of(ServerPacksSource.createVanillaPackSource().fullResources()))) {
      TagLoader.loadTagsForExistingRegistries(
          packs, RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY))
          .forEach(tags -> tags.apply());
    }
    registries = VanillaRegistries.createWorldLookup();
  }

  @BeforeEach
  void isolateShaderCache() {
    previousCache = System.setProperty(CACHE_PROPERTY, binaryCache.toString());
  }

  @AfterEach
  void restoreShaderCache() {
    if (previousCache == null) {
      System.clearProperty(CACHE_PROPERTY);
    } else {
      System.setProperty(CACHE_PROPERTY, previousCache);
    }
  }

  @Test
  void shaderSourceCanBeReusedAcrossSeeds() {
    var density = density();
    var first = new DensityGraphCompiler(state(42)).compileSeedGrid(density, true);
    var second = new DensityGraphCompiler(state(-8437241234L)).compileSeedGrid(density, true);

    assertEquals(first.source(), second.source());
    assertTrue(first.columns() > 0);
    assertFalse(Arrays.equals(first.permutations(), second.permutations()));
    assertFalse(Arrays.equals(first.offsets(), second.offsets()));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void nativeDensityMatchesThePartitionedAndUnpartitionedKernels() {
    checkGpuDensity();
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void unboundedDensityKeepsExactPartitionedCorners() {
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    assertNotNull(runtime);
    var state = state(42);
    var density = DensityFunctions.add(density(), DensityFunctions.blendOffset());
    var compiled = new DensityGraphCompiler(state).compileSeedGrid(density, true);
    assertTrue(compiled.partitioned());
    assertTrue(Float.isNaN(compiled.negativeTolerance()));
    var grid = new DensityVolume(5, 6, 7, -16, -12, -8, 4, 4, 4);
    var reference = state.getSampler(density).bind(SamplerContext.builder().build());

    try (var program = new OpenCLDensitySampler(compiled)) {
      program.prepareGrid(runtime);
      float[] corners = program.sampleGrid(runtime, grid);
      int index = 0;
      for (int y = 0; y < grid.sizeY(); y++) {
        for (int z = 0; z < grid.sizeZ(); z++) {
          for (int x = 0; x < grid.sizeX(); x++) {
            float expected = reference.sampleValue(grid.blockX(x), grid.blockY(y), grid.blockZ(z));
            assertEquals(Float.floatToRawIntBits(expected),
                Float.floatToRawIntBits(corners[index++]));
          }
        }
      }
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void surfaceScanUsesAnExactCpuColumnForUnsupportedNoise() {
    var state = state(42);
    var distance = new DistanceToPointFunction(Vec3i.ZERO, DistanceMetric.MANHATTAN);
    var column = new SliceFunction(Direction.Axis.Y, 0, distance);
    var slope = DensityFunctions.yClampedGradient(-16, 16, 16, -16);
    var surface = new FindTopSurfaceFunction(slope.add(column), DensityFunctions.constant(16),
        -16, 1);
    var grid = new DensityVolume(5, 1, 7, -2, 0, -3);
    var reference = state.getSampler(surface).bind(SamplerContext.builder().build());

    try (var gpu = SeedGridGpu.openSurfaceLevels(state, surface)) {
      assertNotNull(gpu);
      float[] results = gpu.sampleReady(grid);
      assertNotNull(results);
      assertFalse(gpu.deviceName().isEmpty());
      for (int z = 0; z < grid.sizeZ(); z++) {
        for (int x = 0; x < grid.sizeX(); x++) {
          assertEquals(reference.sampleValue(grid.blockX(x), 0, grid.blockZ(z)),
              results[z * grid.sizeX() + x]);
        }
      }
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void rejectedCachedProgramWaitsForPreparation() throws IOException {
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    assertNotNull(runtime);
    var compiled = new DensityGraphCompiler(state(42)).compileSeedGrid(density(), false);
    var grid = new DensityVolume(2, 2, 2, 0, 0, 0);
    try (var program = new OpenCLDensitySampler(compiled)) {
      program.prepareGrid(runtime);
    }
    Path binary;
    try (var files = Files.list(binaryCache)) {
      binary = files.findFirst().orElseThrow();
    }
    byte[] rejected = new byte[64];
    OpenCLProgramBinaryCache.write(binary, rejected);
    try (var program = new OpenCLDensitySampler(compiled)) {
      assertNull(program.sampleGrid(runtime, grid));
      assertTrue(Arrays.equals(rejected, OpenCLProgramBinaryCache.read(binary)));
      program.prepareGrid(runtime);
      assertNotNull(program.sampleGrid(runtime, grid));
      assertFalse(Arrays.equals(rejected, OpenCLProgramBinaryCache.read(binary)));
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void sparseFloorsMatchNativeInterpolationAndDeferAmbiguousZeroes() {
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    assertNotNull(runtime);
    var state = state(42);
    var slope = DensityFunctions.yClampedGradient(-24, 24, 1.6875F, -1.375F);
    var ridge = DensityFunctions.gradient(Direction.Axis.Z, TilingMode.CLAMP_TO_EDGE,
        -16, 16, -0.09375F, 0.09375F);
    var wall = DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE,
        -12, -4, -0.4375F, 0.4375F);
    var cave = DensityFunctions.yClampedGradient(-8, 8, 1F, -1F).add(wall);
    var noise = DensityFunctions.mul(new BlendedNoise(0.25, 0.125, 80, 160, 8),
        DensityFunctions.constant(0.0625F));
    var main = new InterpolatedFunction(slope.add(ridge).add(noise), 4, 4);
    var density = DensityFunctions.min(main, DensityFunctions.interpolated(cave, 4, 8));
    var compiled = new DensityGraphCompiler(state).compileSeedFloors(main.input(), density, main);
    var grid = new DensityVolume(9, 9, 10, -16, -12, -16, 4, 4, 4);
    var tile = new DensityVolume(29, 30, 31, -15, -10, -14);
    var reference = state.getSampler(density).bind(SamplerContext.builder().build());

    try (var program = new OpenCLDensitySampler(compiled)) {
      program.prepareGrid(runtime);
      var floors = program.sampleGrid(runtime, grid, tile);
      int compared = 0;
      try (var values = reference.sampleVolume(tile)) {
        for (int z = 0; z < tile.sizeZ(); z++) {
          for (int x = 0; x < tile.sizeX(); x++) {
            int index = grid.size() + z * tile.sizeX() + x;
            if (tile.blockX(x) == -8) {
              assertEquals((float) Integer.MIN_VALUE, floors[index]);
            } else if (floors[index] != Integer.MIN_VALUE) {
              int y = tile.sizeY() - 1;
              while (y >= 0 && values.get(tile.indexUnchecked(x, y, z)) <= 0) {
                y--;
              }
              assertEquals((float) (tile.blockY(y) + 1), floors[index]);
              compared++;
            }
          }
        }
      }
      assertTrue(compared > tile.sizeX() * tile.sizeZ() / 2,
          "Expected a majority of floors on the GPU, found " + compared);
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void sparseFloorsPreserveFloatAccumulationAcrossDifferentGridHeights() {
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    assertNotNull(runtime);
    var state = state(42);
    var terrain = DensityFunctions.yClampedGradient(0, 16, 2, 1);
    var primary = new InterpolatedFunction(terrain, 4, 4);
    var slope = DensityFunctions.yClampedGradient(0, 8, 0.1F, -0.1F);
    var cave = DensityFunctions.mul(new InterpolatedFunction(slope, 4, 8),
        DensityFunctions.constant(1024));
    var density = DensityFunctions.min(primary, cave);
    var compiled = new DensityGraphCompiler(state).compileSeedFloors(terrain, density, primary);
    var grid = new DensityVolume(3, 8, 3, -8, -16, -8, 4, 4, 4);
    var tile = new DensityVolume(8, 24, 8, -8, -16, -8);
    var reference = state.getSampler(density).bind(SamplerContext.builder().build());

    try (var values = reference.sampleVolume(tile);
        var program = new OpenCLDensitySampler(compiled)) {
      assertTrue(values.get(tile.indexUnchecked(0, 20, 0)) > 0);
      assertTrue(values.get(tile.indexUnchecked(0, 21, 0)) < 0);
      program.prepareGrid(runtime);
      var floors = program.sampleGrid(runtime, grid, tile);
      for (int i = grid.size(); i < floors.length; i++) {
        assertEquals(5F, floors[i]);
      }
    }
  }

  private static void checkGpuDensity() {
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    assertNotNull(runtime);
    var state = state(42);
    var density = density();
    var context = SamplerContext.builder().build();
    var reference = state.getSampler(density).bind(context);
    var grid = new DensityVolume(17, 9, 11, -72, -32, -60, 4, 8, 4);
    var compiled = new DensityGraphCompiler(state).compileSeedGrid(density, true);

    try (var partitioned = new OpenCLDensitySampler(compiled);
        var exact = new OpenCLDensitySampler(
            new DensityGraphCompiler(state).compileSeedGrid(density, false))) {
      assertNull(partitioned.sampleGrid(runtime, grid));
      partitioned.prepareGrid(runtime);
      exact.prepareGrid(runtime);
      float[] masked = partitioned.sampleGrid(runtime, grid);
      float[] values = exact.sampleGrid(runtime, grid);
      int plane = grid.sizeX() * grid.sizeZ();
      int proven = 0;
      for (int z = 0; z < grid.sizeZ(); z++) {
        for (int x = 0; x < grid.sizeX(); x++) {
          for (int y = 0; y < grid.sizeY(); y++) {
            float expected = reference.sampleValue(grid.blockX(x), grid.blockY(y), grid.blockZ(z));
            assertEquals(Float.floatToRawIntBits(expected),
                Float.floatToRawIntBits(values[grid.indexUnchecked(x, y, z)]));
            float sampled = masked[y * plane + z * grid.sizeX() + x];
            if (sampled == Float.NEGATIVE_INFINITY) {
              assertTrue(expected < compiled.negativeTolerance());
              proven++;
            } else {
              assertEquals(Float.floatToRawIntBits(expected), Float.floatToRawIntBits(sampled));
            }
          }
        }
      }
      assertTrue(proven > 0 && proven < masked.length);
    }
  }

  private static DensityFunction density() {
    var horizontal = DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE,
        -80, 0, -0.5F, 0.5F);
    var vertical = DensityFunctions.yClampedGradient(-32, 32, 3, -3);
    return DensityFunctions.add(new BlendedNoise(0.25, 0.125, 80, 160, 8),
        DensityFunctions.add(horizontal, vertical));
  }

  private static RandomState state(long seed) {
    var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
        .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
    return RandomState.create(registries.lookupOrThrow(Registries.NOISE), seed, settings);
  }
}

