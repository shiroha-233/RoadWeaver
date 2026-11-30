package net.shiroha233.roadweaver.terrain.opencl;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.terrain.api.CoarseHeightBatchRequest;
import net.shiroha233.roadweaver.terrain.api.CoarseHeightBatchSampler;
import org.slf4j.LoggerFactory;

public final class OpenCLCoarseHeightBatchSampler implements CoarseHeightBatchSampler {
  private static final IdentityHashMap<RandomState, Program> PROGRAMS = new IdentityHashMap<>();
  private final OpenCLRuntime runtime;
  private final Program program;
  private final CoarseHeightBatchSampler cpu;

  private OpenCLCoarseHeightBatchSampler(
      OpenCLRuntime runtime, Program program, CoarseHeightBatchSampler cpu) {
    this.runtime = runtime;
    this.program = program;
    this.cpu = cpu;
  }

  public static CoarseHeightBatchSampler tryCreate(
      ServerLevel level, OpenCLDevicePreference preference, CoarseHeightBatchSampler cpu) {
    if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator)) {
      return null;
    }
    var state = level.getChunkSource().getGeneratorState().randomState();
    try {
      OpenCLRuntime runtime = OpenCLRuntime.tryCreate(preference);
      if (runtime == null) {
        return null;
      }
      Program program;
      synchronized (PROGRAMS) {
        program = PROGRAMS.get(state);
        if (program == null) {
          program =
              new Program(
                  new OpenCLDensitySampler(
                      new DensityGraphCompiler(state)
                          .compile(
                              generator
                                  .generatorSettings()
                                  .value()
                                  .noiseRouter()
                                  .chunkSurfaceLevel())));
          PROGRAMS.put(state, program);
        }
      }
      if (program.failed) {
        return null;
      }
      return new OpenCLCoarseHeightBatchSampler(runtime, program, cpu);
    } catch (RuntimeException failure) {
      LoggerFactory.getLogger("roadweaver").info("OpenCL 26.3 粗采样编译失败，回退 CPU", failure);
      return null;
    }
  }

  @Override
  public int[] sampleHeights(CoarseHeightBatchRequest request) {
    if (request == null) {
      return null;
    }
    if (program.failed || !runtime.isUsable()) {
      return cpu.sampleHeights(request);
    }
    long start = System.currentTimeMillis();
    try {
      int[] xyz = new int[Math.multiplyExact(request.sampleCount(), 3)];
      for (int z = 0; z < request.sampleHeight(); z++) {
        for (int x = 0; x < request.sampleWidth(); x++) {
          int i = (z * request.sampleWidth() + x) * 3;
          xyz[i] = (request.blockXAt(x) >> 2) << 2;
          xyz[i + 2] = (request.blockZAt(z) >> 2) << 2;
        }
      }
      float[] sampled = program.sampler.sample(runtime, xyz, OpenCLSubmissionPriority.COARSE);
      int[] heights = new int[sampled.length];
      for (int i = 0; i < heights.length; i++) {
        heights[i] = (int) Math.floor(sampled[i]);
      }
      synchronized (program) {
        if (!program.validated.contains(runtime)
            || ConfigService.get().performance().openclValidateSamples()) {
          int[] expected = cpu.sampleHeights(request);
          if (expected == null) {
            return null;
          }
          if (!Arrays.equals(expected, heights)) {
            program.failed = true;
            LoggerFactory.getLogger("roadweaver")
                .warn("OpenCL 26.3 粗采样校验不一致，当前程序回退 CPU device={}", runtime.deviceName());
            return expected;
          }
          program.validated.add(runtime);
        }
      }
      InitialGenerationProgressTracker.recordSampleBatch(
          "OPENCL",
          request.sampleCount(),
          System.currentTimeMillis() - start,
          runtime.deviceName(),
          null);
      return heights;
    } catch (RuntimeException failure) {
      program.failed = true;
      LoggerFactory.getLogger("roadweaver").warn("OpenCL 26.3 粗采样失败，回退 CPU", failure);
      return cpu.sampleHeights(request);
    }
  }

  public static void clearProgramCache() {
    synchronized (PROGRAMS) {
      PROGRAMS.values().forEach(p -> p.sampler.close());
      PROGRAMS.clear();
    }
  }

  public static void clearProgramCache(RandomState state) {
    synchronized (PROGRAMS) {
      Program program = PROGRAMS.remove(state);
      if (program != null) {
        program.sampler.close();
      }
    }
  }

  @Override
  public void close() {
    cpu.close();
  }

  private static final class Program {
    final OpenCLDensitySampler sampler;
    volatile boolean failed;
    final Set<OpenCLRuntime> validated = Collections.newSetFromMap(new IdentityHashMap<>());

    Program(OpenCLDensitySampler sampler) {
      this.sampler = sampler;
    }
  }
}
