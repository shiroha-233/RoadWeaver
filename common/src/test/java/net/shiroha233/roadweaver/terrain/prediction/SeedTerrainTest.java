package net.shiroha233.roadweaver.terrain.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.TilingMode;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.RoadTaskSettings;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.tile.core.MapTileLayer;
import net.shiroha233.roadweaver.map.tile.core.MapTileScheme;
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
  void aRareSignChangeOrAnotherGridRequiresTheVanillaGenerator() {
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
      assertEquals(world.generator().getBaseHeight(
          bx, 127, Heightmap.Types.OCEAN_FLOOR_WG, world.height(), world.random()),
          tile.ground(bx, 127));
    }
    var twoGrids = grid.add(DensityFunctions.interpolated(slope, 6, 10));
    Assertions.assertNull(SurfaceDensity.compile(twoGrids, world.random()));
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

    var terrainFirst = predictTerrain(DensityFunctions.min(cells, mask), -1, -1);
    var maskFirst = predictTerrain(DensityFunctions.min(mask, cells), -1, -1);
    for (var tile : List.of(terrainFirst, maskFirst)) {
      assertEquals(-16, tile.ground(-256, -256));
      assertEquals(-12, tile.ground(-1, -256));
      assertEquals(-2, tile.ground(-256, -1));
      assertEquals(13, tile.ground(-1, -50));
      assertEquals(16, tile.ground(-1, -1));
    }
  }

  @Test
  void unknownDensityUsesGeneratorAquifersForTheOceanFloor() {
    var positive = DensityFunctions.interpolated(DensityFunctions.constant(1), 4, 8);
    var world = testWorld(DensityFunctions.min(positive, DensityFunctions.constant(-1)), true);
    var tile = world.predictor().predict(0, 0);
    for (int z : List.of(0, 16, 255)) {
      for (int x : List.of(0, 16, 255)) {
        int floor = world.generator().getBaseHeight(
            x, z, Heightmap.Types.OCEAN_FLOOR_WG, world.height(), world.random());
        assertEquals(floor, tile.ground(x, z));
      }
    }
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
        1, (x, z) -> new PredictedTile(), 1)) {
      cache.indexExistingTiles();
      assertFalse(cache.hasAnyTile(0, 0, 0, 0));
      cache.tile(0, 0);
      assertTrue(cache.hasAnyTile(0, 0, 0, 0));
    }
  }

  @Test
  void overlappingRectanglesSurviveRestartAndCorruption(@TempDir Path dir) throws Exception {
    AtomicInteger calls = new AtomicInteger();
    PredictionStore.Generator gen = (x, z) -> {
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
    try (var store = new PredictionStore(dir, "b", 1, (x, z) -> {
      throw new IllegalStateException("Unsupported terrain");
    }, 1)) {
      assertThrows(CompletionException.class, () -> store.prepare(0, 0, 1, 1, n -> {}).join());
    }
  }

  @Test
  void modeAndSettingsSurviveQueueAndRestart() {
    ModConfig cfg = new ModConfig();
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
  void predictionLayerAddsTwoZoomsAndKeepsLegacyCoordinates() {
    int fine = MapTileLayer.TERRAIN_PREDICTED.minZoom();
    assertEquals(1, MapTileScheme.blocksPerPixel(fine));
    assertEquals(2, MapTileScheme.blocksPerPixel(fine + 1));
    assertEquals(4, MapTileScheme.blocksPerPixel(MapTileLayer.TERRAIN_ACCURATE.minZoom()));
    var tile = MapTileScheme.tileAtBlock(fine, -1, -256);
    assertEquals(-1, tile.tileX());
    assertEquals(-1, tile.tileZ());
    assertEquals(-1, MapTileScheme.sampleBlockX(tile, 255));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ROADWEAVER_SEED_BENCHMARK", matches = "true")
  void fixedSeedFullArea(@TempDir Path dir) throws Exception {
    var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS)
        .getOrThrow(NoiseGeneratorSettings.OVERWORLD);
    var source = MultiNoiseBiomeSource.createFromPreset(registries.lookupOrThrow(
        Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
        .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
    var generator = new NoiseBasedChunkGenerator(source, settings);
    var noise = settings.value().noiseSettings();
    var random =
        RandomState.create(registries.lookupOrThrow(Registries.NOISE), 42, settings.value());
    var height = LevelHeightAccessor.create(noise.minY(), noise.height());
    var predictor = new SeedTerrainPredictor(generator, random, height);
    Assertions.assertNotNull(
        SurfaceDensity.compile(settings.value().noiseRouter().finalDensity(), random));
    int workers = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 8);
    AtomicInteger generated = new AtomicInteger();
    PredictionStore.Generator gen = (x, z) -> {
      generated.incrementAndGet();
      return predictor.predict(x, z);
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
