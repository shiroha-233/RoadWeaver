package net.shiroha233.roadweaver.terrain.opencl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightGridRequest;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightSample;
import net.shiroha233.roadweaver.terrain.accurate.AccurateSamplingProgress;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** Opt-in real device checks against the 26.3 generator, including aquifers. */
@EnabledIfEnvironmentVariable(named = "ROADWEAVER_TEST_OPENCL_ACCURATE", matches = "true")
class OpenCLAccurateGpuIntegrationTest {
  @TempDir static Path cacheDirectory;
  private static String previousCacheDirectory;

  @BeforeAll
  static void bootstrap() {
    previousCacheDirectory = System.getProperty("roadweaver.opencl.cacheDirectory");
    System.setProperty("roadweaver.opencl.cacheDirectory", cacheDirectory.toString());
    WorldgenTestSupport.bootstrap();
  }

  @AfterAll
  static void close() {
    try {
      OpenCLRuntime.closeAll();
    } finally {
      if (previousCacheDirectory == null) {
        System.clearProperty("roadweaver.opencl.cacheDirectory");
      } else {
        System.setProperty("roadweaver.opencl.cacheDirectory", previousCacheDirectory);
      }
    }
  }

  @Test
  void reloadsDeviceBinaryAndRecompilesRejectedBinary(@TempDir Path directory) throws Exception {
    String previous = System.getProperty("roadweaver.opencl.cacheDirectory");
    System.setProperty("roadweaver.opencl.cacheDirectory", directory.toString());
    String source =
        "//"
            + "cache integration test ".repeat(64)
            + "\n__kernel void sample(__global const int *p,__global int *out) {"
            + "int i=get_global_id(0);out[i]=p[i]*3+7;}";
    var request =
        new OpenCLBridge.OpenRequest(
            OpenCLDevicePreference.GPU, true, true, source, List.of("sample"));
    try {
      for (int pass = 0; pass < 3; pass++) {
        try (var session = OpenCLBridge.open(request)) {
          assertNotNull(session);
          try (var input = session.upload(new int[] {-7, 0, 5});
              var output = session.allocate(OpenCLBridge.BufferAccess.WRITE_ONLY, 12)) {
            session.execute("sample", List.of(input, output), 3);
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                new int[] {-14, 7, 22}, session.readInts(output, 3));
          }
        }
        List<Path> files;
        try (var stream = Files.list(directory)) {
          files = stream.toList();
        }
        assertEquals(1, files.size());
        assertNotNull(OpenCLProgramBinaryCache.read(files.getFirst()));
        if (pass == 1) {
          // Valid cache checksum, but deliberately invalid device binary: the driver must reject
          // it.
          OpenCLProgramBinaryCache.write(files.getFirst(), new byte[] {1, 2, 3, 4});
        }
      }
    } finally {
      if (previous == null) {
        System.clearProperty("roadweaver.opencl.cacheDirectory");
      } else {
        System.setProperty("roadweaver.opencl.cacheDirectory", previous);
      }
    }
  }

  @Test
  void invalidationReleasesEveryDensitySessionWithoutTakingSamplerMonitor() throws Exception {
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    assertNotNull(runtime);
    String source =
        "__kernel void "
            + DensityGraphCompiler.kernelName(0)
            + "(__global const int *p,__global int *out) {"
            + "int i=get_global_id(0);out[i]=as_int((float)p[i*3]);}";
    CountDownLatch monitorHeld = new CountDownLatch(1);
    CountDownLatch releaseMonitor = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try (var first = new OpenCLDensitySampler(source);
        var second = new OpenCLDensitySampler(source)) {
      assertEquals(
          7.0f, first.sample(runtime, new int[] {7, 0, 0}, OpenCLSubmissionPriority.ACCURATE)[0]);
      second.sample(runtime, new int[] {9, 0, 0}, OpenCLSubmissionPriority.COARSE);
      Map<?, ?> firstSessions = (Map<?, ?>) DensityGraphReflection.read(first, "sessions");
      Map<?, ?> secondSessions = (Map<?, ?>) DensityGraphReflection.read(second, "sessions");
      var firstSession = (OpenCLBridge.Session) firstSessions.get(runtime);
      var secondSession = (OpenCLBridge.Session) secondSessions.get(runtime);
      var holder =
          executor.submit(
              () -> {
                synchronized (first) {
                  monitorHeld.countDown();
                  try {
                    assertTrue(releaseMonitor.await(15, TimeUnit.SECONDS));
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                  }
                }
              });
      try {
        assertTrue(monitorHeld.await(5, TimeUnit.SECONDS));
        executor
            .submit(() -> runtime.invalidate(new IllegalStateException("test device failure")))
            .get(5, TimeUnit.SECONDS);
        assertFalse(runtime.isUsable());
        assertTrue(firstSessions.isEmpty());
        assertTrue(secondSessions.isEmpty());
        assertThrows(
            IllegalStateException.class,
            () -> firstSession.allocate(OpenCLBridge.BufferAccess.WRITE_ONLY, 4));
        assertThrows(
            IllegalStateException.class,
            () -> secondSession.allocate(OpenCLBridge.BufferAccess.WRITE_ONLY, 4));
      } finally {
        releaseMonitor.countDown();
      }
      holder.get(5, TimeUnit.SECONDS);
      var replacement = OpenCLRuntime.tryCreateAccurateGpu();
      assertNotNull(replacement);
      assertEquals(
          11.0f,
          first.sample(replacement, new int[] {11, 0, 0}, OpenCLSubmissionPriority.ACCURATE)[0]);
      first.close();
      assertTrue(
          ((java.util.Set<?>) DensityGraphReflection.read(replacement, "densitySamplers"))
              .isEmpty());
    } finally {
      releaseMonitor.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void coarseAndAllThreeAccurateHeightmapsMatchVanilla() throws Exception {
    var registries = VanillaRegistries.createWorldLookup();
    var runtime = OpenCLRuntime.tryCreateAccurateGpu();
    assertNotNull(runtime, "FP64 GPU required");
    for (var preset :
        List.of(
            NoiseGeneratorSettings.OVERWORLD,
            NoiseGeneratorSettings.NETHER,
            NoiseGeneratorSettings.END)) {
      var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(preset).value();
      var level =
          LevelHeightAccessor.create(
              settings.noiseSettings().minY(), settings.noiseSettings().height());
      var generator =
          new NoiseBasedChunkGenerator(
              new FixedBiomeSource(
                  registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS)),
              Holder.direct(settings));
      for (long seed : new long[] {0, 12345}) {
        var state = RandomState.create(registries.lookupOrThrow(Registries.NOISE), seed, settings);
        var fn = settings.noiseRouter().chunkSurfaceLevel();
        try (var coarse = new OpenCLDensitySampler(new DensityGraphCompiler(state).compile(fn))) {
          int[] xyz = {0, 0, 0, -4, 0, -4, 1024, 0, -2048, -30000000, 0, 30000000};
          float[] values = coarse.sample(runtime, xyz, OpenCLSubmissionPriority.COARSE);
          for (int i = 0; i < values.length; i++) {
            assertEquals(
                state.sampleBlockValueUncached(fn, xyz[i * 3], 0, xyz[i * 3 + 2]),
                values[i],
                "coarse seed=" + seed);
          }
        }
        var compiled = OpenCLAccurateProgram.compile(level, settings, state);
        assertTrue(compiled.supported(), compiled.unsupportedReason());
        try (var program = compiled.program()) {
          List<BlockPos> positions =
              new ArrayList<>(
                  List.of(
                      new BlockPos(0, 0, 0),
                      new BlockPos(-1, 0, -1),
                      new BlockPos(-17, 0, 31),
                      new BlockPos(1000, 0, -1000)));
          // Cross cell/chunk boundaries and exercise sparse batches without a dense bounding box.
          for (int i = 0; i < 32; i++) {
            positions.add(new BlockPos(i * 127 - 2049, 0, 2047 - i * 131));
          }
          if (seed == 0 && preset == NoiseGeneratorSettings.OVERWORLD) {
            verifyGradientTiling(runtime, state);
            var request = new AccurateHeightGridRequest(-16, 0, 16, 16, 1);
            List<AccurateSamplingProgress.Batch> progress = new ArrayList<>();
            var grid = program.sampleGrid(runtime, request, progress::add);
            assertEquals(4, progress.size());
            assertEquals(256, progress.getLast().completedColumns());
            assertEquals(256, progress.getLast().totalColumns());
            assertEquals(64, progress.getLast().batchColumns());
            long key = net.minecraft.world.level.ChunkPos.pack(-1, 0);
            var chunk = program.sample(runtime, List.of(key)).get(key);
            for (int i = 0; i < request.sampleCount(); i++) {
              assertEquals(
                  generator.getBaseHeight(
                      request.blockX(i),
                      request.blockZ(i),
                      Heightmap.Types.WORLD_SURFACE_WG,
                      level,
                      state),
                  grid.worldSurface()[i]);
              assertEquals(
                  generator.getBaseHeight(
                      request.blockX(i),
                      request.blockZ(i),
                      Heightmap.Types.OCEAN_FLOOR_WG,
                      level,
                      state),
                  grid.oceanFloor()[i]);
              assertEquals(
                  generator.getBaseHeight(
                      request.blockX(i),
                      request.blockZ(i),
                      Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                      level,
                      state),
                  grid.motionBlocking()[i]);
              assertEquals(grid.worldSurface()[i], chunk.worldSurfaceWgAt(i));
              assertEquals(grid.oceanFloor()[i], chunk.oceanFloorWgAt(i));
              assertEquals(grid.motionBlocking()[i], chunk.motionBlockingNoLeavesAt(i));
            }
            // Cover partial chunks, non-divisor steps, and rows wider than 64 chunks.
            for (var irregular :
                List.of(
                    new AccurateHeightGridRequest(-17, -19, 35, 11, 3),
                    new AccurateHeightGridRequest(-17, -19, 65, 2, 17),
                    new AccurateHeightGridRequest(0, 0, 260, 5, 4))) {
              var actual = program.sampleGrid(runtime, irregular, null);
              for (int i = 0; i < irregular.sampleCount(); i++) {
                int x = irregular.blockX(i), z = irregular.blockZ(i);
                assertEquals(
                    generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, state),
                    actual.worldSurface()[i],
                    "surface at " + x + "," + z);
                assertEquals(
                    generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, state),
                    actual.oceanFloor()[i],
                    "floor at " + x + "," + z);
                assertEquals(
                    generator.getBaseHeight(
                        x, z, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, level, state),
                    actual.motionBlocking()[i],
                    "motion at " + x + "," + z);
              }
            }
          }
          var samples = program.samplePositions(runtime, positions);
          if (seed == 0 && preset == NoiseGeneratorSettings.OVERWORLD) {
            try (var executor = Executors.newFixedThreadPool(2)) {
              var first = executor.submit(() -> program.samplePositions(runtime, positions));
              var second = executor.submit(() -> program.samplePositions(runtime, positions));
              assertEquals(samples, first.get(30, TimeUnit.SECONDS));
              assertEquals(samples, second.get(30, TimeUnit.SECONDS));
            }
          }
          for (BlockPos p : positions) {
            var sample = samples.get(AccurateHeightSample.key(p.getX(), p.getZ()));
            assertEquals(
                generator.getBaseHeight(
                    p.getX(), p.getZ(), Heightmap.Types.WORLD_SURFACE_WG, level, state),
                sample.worldSurfaceWg(),
                "surface " + p + " seed=" + seed);
            assertEquals(
                generator.getBaseHeight(
                    p.getX(), p.getZ(), Heightmap.Types.OCEAN_FLOOR_WG, level, state),
                sample.oceanFloorWg(),
                "floor " + p + " seed=" + seed);
            assertEquals(
                generator.getBaseHeight(
                    p.getX(), p.getZ(), Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, level, state),
                sample.motionBlockingNoLeaves(),
                "motion " + p + " seed=" + seed);
          }
        }
      }
    }
  }

  private static void verifyGradientTiling(OpenCLRuntime runtime, RandomState state) {
    for (var tiling : net.minecraft.world.level.levelgen.densityfunction.TilingMode.values()) {
      for (int direction : new int[] {1, -1}) {
        var gradient =
            new net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction(
                Direction.Axis.X, tiling, -4 * direction, 4 * direction, -2.0f, 3.0f);
        int[] xyz = new int[65 * 3];
        for (int i = 0; i < 65; i++) {
          xyz[i * 3] = i - 32;
        }
        try (var sampler =
            new OpenCLDensitySampler(new DensityGraphCompiler(state).compile(gradient))) {
          float[] values = sampler.sample(runtime, xyz, OpenCLSubmissionPriority.COARSE);
          for (int i = 0; i < values.length; i++) {
            assertEquals(
                state.sampleBlockValueUncached(gradient, xyz[i * 3], 0, 0),
                values[i],
                tiling + " direction=" + direction + " x=" + xyz[i * 3]);
          }
        }
      }
    }
  }
}
