package net.shiroha233.roadweaver.terrain.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import com.mojang.serialization.MapCodec;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;
import net.minecraft.util.Interval;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.TilingMode;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.RoadTaskSettings;
import net.shiroha233.roadweaver.config.sub.ExperimentalRoadConfig.SeedSamplingBackend;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprint;
import net.shiroha233.roadweaver.planning.RegionPlan;
import net.shiroha233.roadweaver.planning.path.FilePlannedPathStore;
import net.shiroha233.roadweaver.planning.path.PlannedPathFingerprintService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** 验证预测缓存、任务快照及固定种子的整区成本和误差。 */
class SeedTerrainTest {
  private static HolderLookup.Provider registries;

  @Test
  void positiveDensityCapPreservesRareCrossingsAcrossMultipleGrids() {
    var slope = DensityFunctions.yClampedGradient(-16, 16, 1.25F, -1.25F);
    var land = DensityFunctions.interpolated(slope, 4, 8).squeeze();
    var x = DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE,
        -258, -253, 0, 1);
    var branches = DensityFunctions.interpolated(x, 2, 4);
    var delta = DensityFunctions.min(DensityFunctions.constant(0.0002F), branches);
    var world = testWorld(land.add(delta), false);
    try (var predictor = world.predictor()) {
      assertTrue(predictor.usesBoundedSampling());
      for (int tileX : new int[] {-2, -1}) {
        var tile = predictor.predict(tileX, -1);
        for (int z = -256; z < -240; z++) {
          for (int bx = Math.max(tileX * 256, -260); bx < Math.min((tileX + 1) * 256, -250); bx++) {
            assertEquals(world.floorAt(bx, z), tile.ground(bx, z));
          }
        }
      }
    }
  }

  @Test
  void customGeneratorPreservesElevatedWaterAndDryColumnsAfterRestart(@TempDir Path dir)
      throws Exception {
    var settings = FlatLevelGeneratorSettings.getDefault(
        registries.lookupOrThrow(Registries.BIOME),
        registries.lookupOrThrow(Registries.STRUCTURE_SET),
        registries.lookupOrThrow(Registries.PLACED_FEATURE));
    var biome = Holder.direct(registries.lookupOrThrow(Registries.BIOME)
        .getOrThrow(Biomes.PLAINS).value());
    var source = new FixedBiomeSource(biome);
    var generator = new FlatLevelSource(settings) {
      @Override
      public BiomeSource getBiomeSource() {
        return source;
      }

      @Override
      public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor height,
          RandomState random) {
        return type == Heightmap.Types.WORLD_SURFACE_WG && x % 2 == 0 ? 87 : 80;
      }

      @Override
      public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor height,
          RandomState random) {
        return new NoiseColumn(x % 2 == 0 ? 86 : 79, new BlockState[] {
            x % 2 == 0 ? Blocks.WATER.defaultBlockState() : Blocks.STONE.defaultBlockState()
        });
      }
    };
    var world = vanillaWorld();
    try (var predictor = new SeedTerrainPredictor(
        generator, world.random(), world.height(), () -> false, null)) {
      assertEquals(List.of(biome), predictor.palette);
      var tile = predictor.predict(-1, 0);
      Path path = dir.resolve("explicit.rwt");
      tile.save(path, "native", -1, 0);
      var loaded = PredictedTile.load(path, "native", -1, 0, predictor.palette.size());
      for (int x = -256; x < 0; x++) {
        assertEquals(80, loaded.ground(x, 0));
        assertEquals(x % 2 == 0 ? 87 : 80, loaded.surface(x, 0, predictor.sea, false));
        assertEquals(x % 2 == 0, loaded.wet(x, 0, predictor.sea, false));
        assertEquals(0, loaded.biome(x, 0));
      }
    }
  }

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

  @Test
  void unknownMinimumKeepsBothDensityOperands() {
    var positive = DensityFunctions.interpolated(DensityFunctions.constant(1), 4, 8);
    var density = DensityFunctions.min(positive, DensityFunctions.constant(-1));

    assertEquals(-16, predictTerrain(density, 0, 0).ground(16, 16));
  }

  @Test
  void opaqueDensityStaysOnTheNativeSamplerInsideABoundedGraph() {
    var slope = DensityFunctions.yClampedGradient(-16, 16, 2, -1);
    var land = DensityFunctions.interpolated(slope, 4, 4);
    var x = DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE, -5, 5, -5, 5);
    var mask = DensityFunctions.rangeChoice(x, -2, 0,
        DensityFunctions.constant(-1), DensityFunctions.constant(1));
    var world = testWorld(DensityFunctions.min(land, new OpaqueDensity(mask)), true);
    try (var predictor = world.predictor()) {
      assertTrue(predictor.usesBoundedSampling());
      var tile = predictor.predict(-1, -1);
      for (int bz = -8; bz < 0; bz++) {
        for (int bx = -8; bx < 0; bx++) {
          assertEquals(world.floorAt(bx, bz), tile.ground(bx, bz));
        }
      }
    }
  }

  private record OpaqueDensity(DensityFunction delegate) implements DensityFunction {
    @Override
    public DensitySampler compileSampler(CompileContext context) {
      return delegate.compileSampler(context);
    }

    @Override
    public DensityFunction rewriteChildren(DfRewriteRule rule) {
      return new OpaqueDensity(rule.rewrite(delegate));
    }

    @Override
    public Interval range() {
      return Interval.of(-1, 1);
    }

    @Override
    public int domainAxes() {
      return delegate.domainAxes();
    }

    @Override
    public MapCodec<? extends DensityFunction> codec() {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void aSingleGridBehindASignPreservingClampUsesTheLattice() {
    var slope = DensityFunctions.yClampedGradient(-16, 16, 20.25f, -11.75f);
    var density = DensityFunctions.interpolated(slope, 6, 10).clamp(-1, 1);
    var world = testWorld(density, false);
    var grid = SurfaceDensity.compile(density, world.random());
    Assertions.assertNotNull(grid);
    assertEquals(6, grid.width());
    assertEquals(10, grid.height());
    assertEquals(5, world.predictor().predict(-1, 0).ground(-1, 127));
  }

  @Test
  void singleGridChecksForDisconnectedSolidLayers() {
    var ground = DensityFunctions.yClampedGradient(-16, -8, 2, -2);
    var rise = DensityFunctions.yClampedGradient(0, 8, -2, 2);
    var fall = DensityFunctions.yClampedGradient(8, 16, 2, -2);
    var grid = DensityFunctions.interpolated(
        DensityFunctions.max(ground, DensityFunctions.min(rise, fall)), 4, 4);
    var world = testWorld(grid, false);
    assertNull(SurfaceDensity.compileExact(grid, world.random()));
    try (var predictor = world.predictor()) {
      assertTrue(predictor.usesBoundedSampling());
      var tile = predictor.predict(-1, 0);
      assertEquals(world.floorAt(-1, 127), tile.ground(-1, 127));
      assertTrue(tile.ground(-1, 127) > 8);
    }
  }

  @Test
  void aRareSignChangeUsesTheFullDensityGraph() {
    var slope = DensityFunctions.yClampedGradient(-16, 16, 20.25f, -11.75f);
    var grid = DensityFunctions.interpolated(slope, 4, 8);
    var x = DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE,
        -4096, 4096, -4096, 4096);
    var rareMask = DensityFunctions.rangeChoice(x, 37, 38,
        DensityFunctions.constant(-1), DensityFunctions.constant(1));
    var density = DensityFunctions.min(grid, rareMask);
    var world = testWorld(density, false);
    Assertions.assertNull(SurfaceDensity.compile(density, world.random()));
    var tile = world.predictor().predict(0, 0);
    for (int bx : List.of(36, 37, 38)) {
      assertEquals(world.floorAt(bx, 127), tile.ground(bx, 127));
    }
  }

  @Test
  void differentGridsPreserveTheHighestGroundAcrossNegativeTileSeams() {
    var ground = DensityFunctions.interpolated(
        DensityFunctions.yClampedGradient(-16, -8, 1, -1), 4, 8);
    var sky = DensityFunctions.interpolated(DensityFunctions.min(
        DensityFunctions.yClampedGradient(-8, 8, -1, 1),
        DensityFunctions.yClampedGradient(8, 16, 1, -1)), 6, 10);
    var x = DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE,
        -270, -240, -270, -240);
    var skyIsland = DensityFunctions.rangeChoice(x, -258, -253, sky, DensityFunctions.constant(-1));
    var density = DensityFunctions.max(ground, skyIsland);
    var world = testWorld(density, false);
    assertNull(SurfaceDensity.compile(density, world.random()));
    var predictor = world.predictor();
    for (int tz = -2; tz <= -1; tz++) {
      for (int tx = -2; tx <= -1; tx++) {
        var tile = predictor.predict(tx, tz);
        for (int z = Math.max(-260, tz * 256); z < Math.min(-250, (tz + 1) * 256); z++) {
          for (int bx = Math.max(-260, tx * 256); bx < Math.min(-250, (tx + 1) * 256); bx++) {
            assertEquals(world.floorAt(bx, z), tile.ground(bx, z), bx + ", " + z);
          }
        }
      }
    }
    assertEquals(-12, world.floorAt(-260, -256));
    assertTrue(world.floorAt(-256, -256) > 8);
  }

  @Test
  void boundedCpuSamplingPreservesAnIslandBehindADifferentGrid() {
    var noise = new BlendedNoise(0.25, 0.125, 80, 160, 8);
    var slope = DensityFunctions.yClampedGradient(-16, -8, 2, -2);
    var sky = DensityFunctions.min(
        DensityFunctions.yClampedGradient(0, 8, -2, 2),
        DensityFunctions.yClampedGradient(8, 16, 2, -2));
    var land = DensityFunctions.interpolated(DensityFunctions.max(slope, sky).add(noise), 4, 8);
    var x = DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE,
        -270, -240, -270, -240);
    var cap = DensityFunctions.interpolated(
        DensityFunctions.rangeChoice(x, -258, -253, sky, slope).add(0.25F), 6, 10);
    var world = testWorld(DensityFunctions.min(land, cap), true);
    try (var predictor = world.predictor()) {
      assertTrue(predictor.usesBoundedSampling());
      assertEquals("", predictor.deviceName());
      for (int tx : List.of(-2, -1)) {
        var tile = predictor.predict(tx, -1);
        for (int z : List.of(-256, -252, -251, -235, -1)) {
          for (int bx = Math.max(-260, tx * 256); bx < Math.min(-250, (tx + 1) * 256); bx++) {
            assertEquals(world.floorAt(bx, z), tile.ground(bx, z), bx + ", " + z);
          }
        }
      }
    }
  }

  @Test
  void boundsMaximumAcrossIndependentLattices() {
    var ground = DensityFunctions.interpolated(
        DensityFunctions.yClampedGradient(-16, 0, 2, -2), 4, 8);
    var rise = DensityFunctions.yClampedGradient(-8, -4, -2, 2);
    var fall = DensityFunctions.yClampedGradient(-4, 4, 2, -2);
    var island = DensityFunctions.interpolated(DensityFunctions.min(rise, fall), 6, 10);
    var world = testWorld(DensityFunctions.max(ground, island), true);
    try (var predictor = world.predictor()) {
      assertTrue(predictor.usesBoundedSampling());
      var west = predictor.predict(-2, -1);
      var east = predictor.predict(-1, -1);
      for (int z : List.of(-256, -252, -1)) {
        for (int x = -260; x <= -250; x++) {
          assertEquals(world.floorAt(x, z), (x < -256 ? west : east).ground(x, z));
        }
      }
    }
  }

  @Test
  void boundedSamplingPreservesFloatAccumulationAcrossDifferentGridHeights() {
    var terrain = DensityFunctions.interpolated(
        DensityFunctions.yClampedGradient(0, 16, 2, 1), 4, 4);
    var cave = DensityFunctions.interpolated(
        DensityFunctions.yClampedGradient(0, 8, 0.1F, -0.1F), 4, 8);
    var world = testWorld(DensityFunctions.min(terrain, cave), false);
    try (var predictor = world.predictor()) {
      assertTrue(predictor.usesBoundedSampling());
      int expected = world.floorAt(-1, -3);
      assertEquals(5, expected);
      assertEquals(expected, predictor.predict(-1, -1).ground(-1, -3));
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void seedPredictorAppliesBackendChangesBetweenTiles(@TempDir Path binaryCache) {
    var slope = DensityFunctions.yClampedGradient(-16, 16, 1.25F, -0.75F);
    var grid = DensityFunctions.interpolated(slope, 4, 8);
    var cap = DensityFunctions.interpolated(slope.add(0.25F), 6, 10);
    var world = testWorld(DensityFunctions.min(grid, cap), false);
    var config = new ModConfig();
    var experimental = config.experimental();
    experimental.setSeedSamplingBackend(SeedSamplingBackend.CPU);
    String cacheProperty = "roadweaver.opencl.cacheDirectory";
    String previousCache = System.setProperty(cacheProperty, binaryCache.toString());
    try (var predictor = new SeedTerrainPredictor(world.generator(), world.random(), world.height(),
        () -> experimental.seedSamplingBackend(config.performance())
            == SeedSamplingBackend.OPENCL)) {
      assertTrue(predictor.usesBoundedSampling());
      assertEquals(world.floorAt(0, 0), predictor.predict(0, 0).ground(0, 0));
      assertEquals("", predictor.deviceName());

      experimental.setSeedSamplingBackend(SeedSamplingBackend.OPENCL);
      assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
        assertEquals(world.floorAt(256, 0), predictor.predict(1, 0).ground(256, 0));
        assertFalse(predictor.deviceName().isEmpty());
      });
      assertEquals(world.floorAt(512, 0), predictor.predict(2, 0).ground(512, 0));
      String device = predictor.deviceName();
      assertFalse(device.isEmpty());

      experimental.setSeedSamplingBackend(SeedSamplingBackend.CPU);
      assertEquals(world.floorAt(-256, 0), predictor.predict(-1, 0).ground(-256, 0));
      assertEquals("", predictor.deviceName());

      experimental.setSeedSamplingBackend(SeedSamplingBackend.OPENCL);
      assertEquals(world.floorAt(-512, 0), predictor.predict(-2, 0).ground(-512, 0));
      assertEquals(device, predictor.deviceName());
    } finally {
      if (previousCache == null) {
        System.clearProperty(cacheProperty);
      } else {
        System.setProperty(cacheProperty, previousCache);
      }
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_OPENCL_TEST", matches = "true")
  void vanillaOverworldUsesOpenClOnFirstTile(@TempDir Path binaryCache) {
    var world = vanillaWorld();
    var settings = world.generator().generatorSettings().value();
    Assertions.assertNotNull(
        SurfaceDensity.compile(settings.noiseRouter().finalDensity(), world.random()));
    String cacheProperty = "roadweaver.opencl.cacheDirectory";
    String previousCache = System.setProperty(cacheProperty, binaryCache.toString());
    try (var cpu = world.predictor();
        var gpu = new SeedTerrainPredictor(
            world.generator(), world.random(), world.height(), () -> true)) {
      assertEquals("", gpu.deviceName());
      assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
        for (int tx : List.of(-2, -1, 27)) {
          var predicted = gpu.predict(tx, -1);
          assertFalse(gpu.deviceName().isEmpty(), "No GPU sampling for tile " + tx);
          var expected = cpu.predict(tx, -1);
          int x0 = tx * PredictedTile.SIZE;
          for (int z = -PredictedTile.SIZE; z < 0; z++) {
            for (int x = x0; x < x0 + PredictedTile.SIZE; x++) {
              assertEquals(expected.ground(x, z), predicted.ground(x, z));
              assertEquals(expected.biome(x, z), predicted.biome(x, z));
            }
          }
        }
      });
    } finally {
      if (previousCache == null) {
        System.clearProperty(cacheProperty);
      } else {
        System.setProperty(cacheProperty, previousCache);
      }
    }
  }

  @Test
  void squeezeCanRoundTheSmallestPositiveGridDensityToAir() {
    for (float value : new float[] {Float.MIN_VALUE, Math.nextUp(Float.MIN_VALUE)}) {
      var density = DensityFunctions.interpolated(DensityFunctions.constant(value), 4, 8).squeeze();
      var world = testWorld(density, false);
      var grid = SurfaceDensity.compile(density, world.random());
      Assertions.assertNotNull(grid);
      assertEquals(Float.MIN_VALUE, grid.solidAbove());
      int expected = world.generator().getBaseHeight(
          0, 0, Heightmap.Types.OCEAN_FLOOR_WG, world.height(), world.random());
      assertEquals(value == Float.MIN_VALUE ? -16 : 16, expected);
      assertEquals(expected, world.predictor().predict(0, 0).ground(0, 0));
    }
    var y = DensityFunctions.yClampedGradient(0, 8, 0, 8);
    var slope = DensityFunctions.rangeChoice(y, 0, 8,
        DensityFunctions.constant(Math.nextUp(Float.MIN_VALUE)),
        DensityFunctions.constant(Float.MIN_VALUE));
    var density = DensityFunctions.interpolated(slope, 4, 8).squeeze();
    var world = testWorld(density, false);
    int firstAir = world.generator().getBaseHeight(
        0, 0, Heightmap.Types.OCEAN_FLOOR_WG, world.height(), world.random());
    assertEquals(8, firstAir);
    assertEquals(firstAir, world.predictor().predict(0, 0).ground(0, 0));
  }

  @Test
  void namedNoodleMaskCanBeOnEitherSideOfMinimum() {
    var functions = new MappedRegistry<DensityFunction>(
        Registries.DENSITY_FUNCTION, Lifecycle.stable());
    var noodleKey = ResourceKey.create(Registries.DENSITY_FUNCTION,
        Identifier.withDefaultNamespace("overworld/caves/noodle"));
    var noodle = functions.register(
        noodleKey, DensityFunctions.constant(-100), RegistrationInfo.BUILT_IN);
    functions.freeze();

    var y = DensityFunctions.yClampedGradient(-20, 20, 20.25f, -19.75f);
    var x = DensityFunctions.gradient(
        Direction.Axis.X, TilingMode.CLAMP_TO_EDGE, -300, 0, -24, 0);
    var z = DensityFunctions.gradient(
        Direction.Axis.Z, TilingMode.CLAMP_TO_EDGE, -300, 0, -18, 18);
    var cells = DensityFunctions.interpolated(
        DensityFunctions.add(y, DensityFunctions.add(x, z)), 6, 10);
    var mask = new DensityFunctions.HolderHolder(noodle);

    for (var graph : List.of(DensityFunctions.min(cells, mask), DensityFunctions.min(mask, cells))) {
      var world = testWorld(graph, false);
      try (var predictor = world.predictor()) {
        var tile = predictor.predict(-1, -1);
        for (int x0 : List.of(-256, -1)) {
          for (int z0 : List.of(-256, -50, -1)) {
            assertEquals(world.floorAt(x0, z0), tile.ground(x0, z0));
          }
        }
      }
    }
  }

  @Test
  void unknownDensityUsesGeneratorAquifersForTheOceanFloor() {
    var positive = DensityFunctions.interpolated(DensityFunctions.constant(1), 4, 8);
    var world = testWorld(DensityFunctions.min(positive, DensityFunctions.constant(-1)), true);
    var rows = new ArrayList<Integer>();
    var tile = world.predictor().predict(-1, -1, rows::add);
    var expectedRows = new ArrayList<Integer>();
    for (int row = 5; row < 256; row += 16) {
      expectedRows.add(row);
    }
    expectedRows.add(256);
    assertEquals(expectedRows, rows);
    for (int z : List.of(-256, -252, -251, -236, -235, -1)) {
      for (int x : List.of(-256, -252, -251, -236, -235, -1)) {
        assertEquals(world.floorAt(x, z), tile.ground(x, z), x + ", " + z);
      }
    }
  }

  @Test
  void aquiferGroupsReadTheSameQuartSurfaceVolumeAcrossATile() {
    var world = testWorld(DensityFunctions.zero(), true);
    var settings = world.generator().generatorSettings().value();
    var context = SamplerContext.builder().build();
    var calls = new AtomicInteger();
    var levels = new DensitySampler() {
      @Override
      public void sampleVolume(SamplerContext ctx, DensityBuffer output, DensityVolume volume) {
        calls.incrementAndGet();
        output.setRange(0, volume.size(), -4);
      }

      @Override
      public float sampleValue(SamplerContext ctx, int x, int y, int z) {
        return -4;
      }
    }.bind(context);
    var aquifers = new BaseColumnAquifers(settings, world.random(), false);
    var tile = aquifers.bind(context, function -> levels,
        new DensityVolume(256, 32, 256, -256, -16, -256));

    tile.group(new DensityVolume(5, 32, 5, -256, -16, -256));
    tile.group(new DensityVolume(16, 32, 16, -251, -16, -251));
    tile.group(new DensityVolume(11, 32, 11, -11, -16, -11));

    assertEquals(1, calls.get());
  }

  @Test
  void caveInsideTheInterpolationGridCanLowerTheEstimatedSurface() {
    var functions = new MappedRegistry<DensityFunction>(
        Registries.DENSITY_FUNCTION, Lifecycle.stable());
    var key = ResourceKey.create(Registries.DENSITY_FUNCTION,
        Identifier.withDefaultNamespace("overworld/caves/entrances"));
    var cave = functions.register(key, DensityFunctions.yClampedGradient(-16, 16, 9.5f, -22.5f),
        RegistrationInfo.BUILT_IN);
    functions.freeze();
    var land = DensityFunctions.yClampedGradient(-16, 16, 26.5f, -5.5f);
    var carved = DensityFunctions.min(land, new DensityFunctions.HolderHolder(cave));
    var tile = predictTerrain(DensityFunctions.interpolated(carved, 4, 8), -1, 0);
    assertEquals(-6, tile.ground(-1, 127));
  }

  @Test
  void nonstandardGridIsContinuousAcrossFourNegativeTiles() {
    var y = DensityFunctions.yClampedGradient(-30, 30, 30.375f, -29.625f);
    var x = DensityFunctions.gradient(
        Direction.Axis.X, TilingMode.CLAMP_TO_EDGE, -276, -240, -10, 8);
    var z = DensityFunctions.gradient(
        Direction.Axis.Z, TilingMode.CLAMP_TO_EDGE, -276, -240, -5, 4);
    var cells = DensityFunctions.interpolated(y.add(x).add(z), 6, 10);
    for (int tz = -2; tz <= -1; tz++) {
      for (int tx = -2; tx <= -1; tx++) {
        var tile = predictTerrain(cells, tx, tz);
        for (int bz = -260; bz < -252; bz++) {
          for (int bx = -260; bx < -252; bx++) {
            if (Math.floorDiv(bx, 256) == tx && Math.floorDiv(bz, 256) == tz) {
              int expected = (int) Math.ceil(0.375 + (bx + 256) * 0.5 + (bz + 256) * 0.25);
              assertEquals(expected, tile.ground(bx, bz));
            }
          }
        }
      }
    }
  }

  @Test
  void crossingUsesFloatInterpolationWhenAnalyticRootRoundsUp() {
    var height = DensityFunctions.yClampedGradient(0, 8, 0, 8);
    var values = DensityFunctions.rangeChoice(height, 0, 8,
        DensityFunctions.constant(1), DensityFunctions.constant(-Math.nextDown(1.0f)));
    var cells = DensityFunctions.interpolated(values, 4, 8);

    assertEquals(4, predictTerrain(cells, 0, 0).ground(127, 172));
  }

  private static PredictedTile predictTerrain(DensityFunction density, int tx, int tz) {
    return testWorld(density, false).predictor().predict(tx, tz);
  }

  private record TestWorld(
      NoiseBasedChunkGenerator generator, RandomState random, LevelHeightAccessor height) {
    SeedTerrainPredictor predictor() {
      return new SeedTerrainPredictor(generator, random, height);
    }

    int floorAt(int x, int z) {
      return generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, height, random);
    }
  }

  private static TestWorld vanillaWorld() {
    var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
        .getOrThrow(NoiseGeneratorSettings.OVERWORLD);
    var source = MultiNoiseBiomeSource.createFromPreset(registries.lookupOrThrow(
        Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
        .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
    var random =
        RandomState.create(registries.lookupOrThrow(Registries.NOISE), 42, settings.value());
    var bounds = settings.value().noiseSettings();
    var height = LevelHeightAccessor.create(bounds.minY(), bounds.height());
    return new TestWorld(new NoiseBasedChunkGenerator(source, settings), random, height);
  }

  private static TestWorld testWorld(DensityFunction density, boolean aquifers) {
    var vanilla = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
        .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
    var bounds = NoiseSettings.create(-16, 32);
    var zero = DensityFunctions.zero();
    var router = new NoiseRouter(zero, zero, zero, zero, zero, zero, zero, density);
    var settings = new NoiseGeneratorSettings(
        bounds, vanilla.defaultBlock(), vanilla.defaultFluid(), router, vanilla.materialRule(),
        vanilla.spawnTarget(), vanilla.seaLevel(), false,
        aquifers ? vanilla.aquifers() : Optional.empty(),
        vanilla.useLegacyRandomSource(), vanilla.debugFunctions());
    var random = RandomState.create(registries.lookupOrThrow(Registries.NOISE), 42, settings);
    var source = new FixedBiomeSource(registries.lookupOrThrow(Registries.BIOME)
        .getOrThrow(Biomes.PLAINS));
    var generator = new NoiseBasedChunkGenerator(source, Holder.direct(settings));
    var height = LevelHeightAccessor.create(bounds.minY(), bounds.height());
    return new TestWorld(generator, random, height);
  }

  @Test
  void earlierSamplerVersionsCannotSupplyTilesOrPaths(@TempDir Path dir) throws Exception {
    var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
        .getOrThrow(NoiseGeneratorSettings.OVERWORLD);
    var source = new FixedBiomeSource(
        registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS));
    var generator = new NoiseBasedChunkGenerator(source, settings);
    var world = new WorldgenFingerprint("same-world", 1, 1234);
    var current = PredictionFingerprint.create(world, registries, generator,
        PredictionFingerprint.VERSION);
    var config = new ModConfig().experimental().pathfinding();
    var mode = TerrainSamplingMode.SEED_PREDICTION;
    var currentPath = PlannedPathFingerprintService.create(current, mode, config);
    var paths = new FilePlannedPathStore(dir.resolve("paths"));
    var key = PlannedPathKey.of(BlockPos.ZERO, new BlockPos(8, 0, 8));
    var points = List.of(BlockPos.ZERO, new BlockPos(8, 0, 8));
    for (int version : List.of(1, 2)) {
      var old = PredictionFingerprint.create(world, registries, generator, version);
      assertNotEquals(old.namespace(), current.namespace());
      var oldTile = dir.resolve(old.namespace()).resolve("0/0.rwt");
      new PredictedTile().save(oldTile, old.namespace(), 0, 0);
      String oldPath = PlannedPathFingerprintService.create(old, mode, config);
      paths.save(key, oldPath, points);
      assertEquals(Optional.of(points), paths.load(key, oldPath));
      assertTrue(paths.load(key, currentPath).isEmpty());
    }
    try (var cache = new PredictionStore(dir.resolve(current.namespace()), current.namespace(),
        1, (x, z, rows) -> new PredictedTile(), 1)) {
      cache.indexExistingTiles();
      assertFalse(cache.hasAnyTile(0, 0, 0, 0));
      cache.tile(0, 0);
      assertTrue(cache.hasAnyTile(0, 0, 0, 0));
    }
  }

  @Test
  void overlappingRectanglesSurviveRestartAndCorruption(@TempDir Path dir) throws Exception {
    AtomicInteger calls = new AtomicInteger();
    PredictionStore.Generator gen = (x, z, rows) -> {
      calls.incrementAndGet();
      var tile = new PredictedTile();
      tile.set(-1, -1, 75, 0);
      return tile;
    };
    try (var store = new PredictionStore(dir, "a", 1, gen, 2)) {
      AtomicLong columns = new AtomicLong();
      var a = store.prepare(-256, -256, 255, 255, columns::addAndGet);
      var b = store.prepare(-1, -1, 1, 1, columns::addAndGet);
      CompletableFuture.allOf(a, b).join();
      assertEquals(512L * 512 + 9, columns.get());
      assertEquals(4, calls.get());
    }
    Path damaged = dir.resolve("-1/-1.rwt");
    Files.write(damaged, new byte[]{1, 2, 3});
    Files.write(damaged.resolveSibling("incomplete.tmp"), new byte[]{5});
    try (var store = new PredictionStore(dir, "a", 1, gen, 2)) {
      assertEquals(75, store.tile(0, 0).ground(255, 255));
      assertEquals(4, calls.get());
      assertEquals(75, store.tile(-1, -1).ground(-1, -1));
      assertEquals(5, calls.get());
    }
    try (var store = new PredictionStore(dir, "b", 1, (x, z, rows) -> {
      throw new IllegalStateException("Unsupported terrain");
    }, 1)) {
      assertThrows(CompletionException.class, () -> store.prepare(0, 0, 1, 1, n -> {}).join());
    }
  }

  @Test
  void bandProgressCountsOnlyRequestedColumnsAndWaitersReuseTheTile(@TempDir Path dir)
      throws Exception {
    AtomicInteger calls = new AtomicInteger();
    var firstBand = new CompletableFuture<Void>();
    var finish = new CompletableFuture<Void>();
    PredictionStore.Generator generator = (x, z, rows) -> {
      calls.incrementAndGet();
      rows.accept(1);
      rows.accept(5);
      firstBand.complete(null);
      finish.orTimeout(10, TimeUnit.SECONDS).join();
      rows.accept(21);
      rows.accept(256);
      return new PredictedTile();
    };
    try (var store = new PredictionStore(dir, "bands", 1, generator, 2)) {
      AtomicLong firstCount = new AtomicLong();
      AtomicLong secondCount = new AtomicLong();
      var first = store.prepare(-252, -254, -249, -249, firstCount::addAndGet);
      CompletableFuture<Void> second;
      try {
        firstBand.get(5, TimeUnit.SECONDS);
        second = store.prepare(-251, -253, -248, -247, secondCount::addAndGet);
        assertEquals(12, firstCount.get());
        assertEquals(0, secondCount.get());
        assertNull(store.readExisting(-1, -1));
      } finally {
        finish.complete(null);
      }
      CompletableFuture.allOf(first, second).get(5, TimeUnit.SECONDS);
      assertEquals(24, firstCount.get());
      assertEquals(28, secondCount.get());
      assertEquals(1, calls.get());
      store.prepare(-251, -253, -248, -247, secondCount::addAndGet).get(5, TimeUnit.SECONDS);
      assertEquals(56, secondCount.get());
    }
    try (var store = new PredictionStore(dir, "bands", 1, generator, 1)) {
      AtomicLong cachedCount = new AtomicLong();
      store.prepare(-252, -254, -249, -249, cachedCount::addAndGet).get(5, TimeUnit.SECONDS);
      assertEquals(24, cachedCount.get());
      assertEquals(1, calls.get());
    }
  }

  @Test
  void cancellingDuringSamplingDoesNotPublishAPartialTile(@TempDir Path dir) throws Exception {
    var firstBand = new CompletableFuture<Void>();
    var finish = new CountDownLatch(1);
    AtomicLong columns = new AtomicLong();
    PredictionStore.Generator generator = (x, z, rows) -> {
      rows.accept(16);
      firstBand.complete(null);
      try {
        finish.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      rows.accept(32);
      return new PredictedTile();
    };
    CompletableFuture<Void> prepared;
    try (var store = new PredictionStore(dir, "cancelled", 1, generator, 1)) {
      prepared = store.prepare(0, 0, 255, 255, columns::addAndGet);
      firstBand.get(5, TimeUnit.SECONDS);
      assertEquals(4096, columns.get());
    } finally {
      finish.countDown();
    }
    var failed = assertThrows(ExecutionException.class, () -> prepared.get(5, TimeUnit.SECONDS));
    Assertions.assertInstanceOf(CancellationException.class, failed.getCause());
    assertEquals(4096, columns.get());
    assertFalse(Files.exists(dir.resolve("0/0.rwt")));
  }

  @Test
  void cancellingARequestLetsAnOverlappingRequestFinish(@TempDir Path dir) throws Exception {
    var firstBand = new CompletableFuture<Void>();
    var finish = new CountDownLatch(1);
    var calls = new AtomicInteger();
    var cancelledProgress = new AtomicLong();
    var completeProgress = new AtomicLong();
    PredictionStore.Generator generator = (x, z, rows) -> {
      if (calls.incrementAndGet() == 1) {
        rows.accept(16);
        firstBand.complete(null);
        try {
          finish.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        rows.accept(32);
      }
      var tile = new PredictedTile();
      tile.set(0, 0, 81, 0);
      return tile;
    };
    try (var store = new PredictionStore(dir, "overlapping-cancellation", 1, generator, 2)) {
      var cancelled = store.prepare(0, 0, 255, 255, cancelledProgress::addAndGet);
      firstBand.get(5, TimeUnit.SECONDS);
      var remaining = store.prepare(0, 0, 255, 255, completeProgress::addAndGet);
      assertTrue(cancelled.cancel(true));
      remaining.get(5, TimeUnit.SECONDS);
      assertEquals(4096, cancelledProgress.get());
      assertEquals(65536, completeProgress.get());
      assertEquals(2, calls.get());
      assertEquals(81, store.readExisting(0, 0).ground(0, 0));
    } finally {
      finish.countDown();
    }
  }

  @Test
  void seedSamplingBackendPreservesLegacySettingsAndPersistsItsOwnChoice() {
    var gson = new Gson();
    var legacy = gson.fromJson("""
        {"performance":{"openclDevicePreference":"CPU"}}
        """, ModConfig.class);
    legacy.sanitize();
    var experimental = legacy.experimental();
    var performance = legacy.performance();
    assertEquals(SeedSamplingBackend.CPU, experimental.seedSamplingBackend(performance));

    performance.setOpenclDevicePreference("AUTO");
    assertEquals(SeedSamplingBackend.OPENCL, experimental.seedSamplingBackend(performance));
    performance.setOpenclAccurateSamplingEnabled(false);
    assertEquals(SeedSamplingBackend.CPU, experimental.seedSamplingBackend(performance));

    experimental.setSeedSamplingBackend(SeedSamplingBackend.OPENCL);
    var loaded = gson.fromJson(gson.toJson(legacy), ModConfig.class);
    loaded.sanitize();
    assertFalse(loaded.performance().openclAccurateSamplingEnabled());
    assertEquals(SeedSamplingBackend.OPENCL,
        loaded.experimental().seedSamplingBackend(loaded.performance()));
  }

  @Test
  void seedSamplingDefaultsToEnabledAndPreservesExplicitOptOut() {
    var gson = new Gson();
    assertTrue(new ModConfig().experimental().enabled());
    assertTrue(gson.fromJson("{}", ModConfig.class).experimental().enabled());
    assertTrue(gson.fromJson("{\"experimental\":{}}", ModConfig.class).experimental().enabled());
    var disabled = gson.fromJson("{\"experimental\":{\"enabled\":false}}", ModConfig.class);
    disabled.sanitize();
    assertFalse(disabled.experimental().enabled());
  }

  @Test
  void modeAndSettingsSurviveQueueAndRestart() {
    ModConfig cfg = new ModConfig();
    cfg.experimental().setEnabled(false);
    var old = RoadTaskSettings.capture(cfg);
    cfg.experimental().setEnabled(true);
    assertEquals(4, cfg.experimental().pathfinding().effectiveAStarStep());
    cfg.experimental().pathfinding().setAStarStep(1);
    var conn = new StructureConnection(BlockPos.ZERO, new BlockPos(23, 0, 1))
        .withSettings(RoadTaskSettings.capture(cfg)).withStatus(ConnectionStatus.GENERATING);
    cfg.experimental().setEnabled(false);
    cfg.experimental().pathfinding().setAStarStep(64);
    Gson gson = new Gson();
    var loaded = gson.fromJson(gson.toJson(conn), StructureConnection.class);
    assertFalse(old.predicted());
    assertTrue(loaded.settings().predicted());
    assertEquals(1, loaded.settings().generation().pathfinding().effectiveAStarStep());
    var nbt = StructureConnection.CODEC.encodeStart(JsonOps.INSTANCE, loaded).getOrThrow();
    assertEquals(1, StructureConnection.CODEC.parse(JsonOps.INSTANCE, nbt).getOrThrow()
        .settings().generation().pathfinding().effectiveAStarStep());
    assertFalse(RoadTaskSettings.capture(cfg).predicted());
  }

  @Test
  void atlasReadNeverPredictsMissingOrDamagedTiles(@TempDir Path dir) throws Exception {
    Path broken = dir.resolve("-1/-1.rwt");
    Files.createDirectories(broken.getParent());
    Files.write(broken, new byte[] {1, 2, 3});
    try (var store = new PredictionStore(dir, "atlas", 1, (x, z, rows) -> {
      throw new AssertionError("Map reads cannot run the predictor");
    }, 1)) {
      store.indexExistingTiles();
      assertTrue(store.hasTile(-1, -1));
      long indexedVersion = store.coverageVersion();
      assertNull(store.readExisting(-1, -1));
      assertTrue(store.hasMissingTile(-1, -1, -1, -1));
      assertTrue(store.coverageVersion() > indexedVersion);
      assertNull(store.readExisting(0, 0));
      assertEquals(3, Files.size(broken));
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_BENCHMARK", matches = "true")
  void fixedSeedFullArea(@TempDir Path dir) throws Exception {
    var world = vanillaWorld();
    var generator = world.generator();
    var random = world.random();
    var height = world.height();
    var predictor = world.predictor();
    Assertions.assertNotNull(
        SurfaceDensity.compile(generator.generatorSettings().value().noiseRouter().finalDensity(),
            random));
    int workers = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 8);
    AtomicInteger generated = new AtomicInteger();
    PredictionStore.Generator gen = (x, z, rows) -> {
      generated.incrementAndGet();
      return predictor.predict(x, z, rows);
    };
    long before = System.nanoTime();
    AtomicLong columns = new AtomicLong();
    for (var pool : ManagementFactory.getMemoryPoolMXBeans()) {
      pool.resetPeakUsage();
    }
    try (var store = new PredictionStore(dir, "seed42", predictor.palette.size(), gen, workers)) {
      store.prepare(-2048, -2048, 2047, 2047, columns::addAndGet).join();
    }
    double cold = (System.nanoTime() - before) / 1e9;
    long peak = ManagementFactory.getMemoryPoolMXBeans().stream()
        .filter(p -> p.getType() == MemoryType.HEAP)
        .mapToLong(p -> p.getPeakUsage().getUsed()).sum();
    assertEquals(16_777_216, columns.get());
    assertEquals(256, generated.get());
    long bytes;
    try (var files = Files.walk(dir)) {
      bytes = files.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
    }
    ModConfig config = new ModConfig();
    config.experimental().setEnabled(true);
    var saved = RegionPlan.capture(-2048, -2048, 2047, 2047, config, true);
    assertEquals(4, saved.settings().generation().pathfinding().effectiveAStarStep());
    config.experimental().pathfinding().setAStarStep(1);
    var denser = RegionPlan.capture(-2048, -2048, 2047, 2047, config, true);
    assertEquals(1, denser.settings().generation().pathfinding().effectiveAStarStep());
    try (var store = new PredictionStore(dir, "seed42", predictor.palette.size(), gen, workers)) {
      before = System.nanoTime();
      store.prepare(denser.minX(), denser.minZ(), denser.maxX(), denser.maxZ(), n -> {}).join();
      double warm = (System.nanoTime() - before) / 1e9;
      var rng = new Random(42);
      int count = 1024;
      int[] errors = new int[count];
      int[] floorErrors = new int[count];
      int exact = 0;
      int floorExact = 0;
      int wetMismatch = 0;
      var terrain = new TreeMap<String, Integer>();
      for (int i = 0; i < count; i++) {
        int x = -2048 + rng.nextInt(4096);
        int z = -2048 + rng.nextInt(4096);
        var tile = store.tile(x >> 8, z >> 8);
        int floor = tile.ground(x, z);
        int predicted = Math.max(predictor.sea, floor);
        int actual =
            generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, height, random);
        int bottom = generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, height, random);
        errors[i] = Math.abs(actual - predicted);
        floorErrors[i] = Math.abs(bottom - floor);
        if (actual == predicted) {
          exact++;
        }
        if (bottom == floor) {
          floorExact++;
        }
        if ((actual > bottom) != (floor < predictor.sea)) {
          wetMismatch++;
        }
        terrain.merge(predictor.palette.get(tile.biome(x, z)).unwrapKey().orElseThrow()
            .identifier().getPath(), 1, Integer::sum);
      }
      Arrays.sort(errors);
      Arrays.sort(floorErrors);
      int p95 = (int) Math.ceil(count * .95) - 1;
      System.out.printf(java.util.Locale.ROOT,
          "columns=%d workers=%d cold_s=%.3f columns_s=%.0f warm_s=%.3f bytes=%d "
              + "heap_pool_peaks=%d exact=%d/%d p95=%d floor_exact=%d floor_p95=%d "
              + "wet_disagree=%d biomes=%s%n",
          columns.get(), workers, cold, columns.get() / cold, warm, bytes, peak, exact, count,
          errors[p95], floorExact, floorErrors[p95], wetMismatch, terrain);
      assertEquals(0, errors[p95]);
      assertEquals(0, floorErrors[p95]);
      assertEquals(256, generated.get());
    }
  }
}

