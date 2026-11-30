package net.shiroha233.roadweaver.terrain.opencl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.shiroha233.roadweaver.core.metrics.AccurateSamplingStats;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightChunk;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightGrid;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightGridRequest;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightSample;
import net.shiroha233.roadweaver.terrain.accurate.AccurateSamplingProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OpenCLAccurateProgram implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private static final int MAX_BATCH_COLUMNS = 64;
  private static final Heightmap.Types[] HEIGHTMAPS = {
    Heightmap.Types.WORLD_SURFACE_WG,
    Heightmap.Types.OCEAN_FLOOR_WG,
    Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
  };
  private final NoiseGeneratorSettings settings;
  private final NoiseSettings noise;
  private final RandomState state;
  private final OpenCLDensitySampler sampler;
  private final OpenCLInterpolatedDensitySampler interpolatedSampler;
  private final AtomicBoolean loggedBatch = new AtomicBoolean();
  private final int emptyHeight;

  private OpenCLAccurateProgram(
      LevelHeightAccessor level, NoiseGeneratorSettings settings, RandomState state) {
    this.settings = settings;
    this.state = state;
    this.noise = settings.noiseSettings().clampToHeightAccessor(level);
    this.emptyHeight = level.getMinY();
    this.interpolatedSampler =
        OpenCLInterpolatedDensitySampler.tryCompile(state, settings.noiseRouter().finalDensity());
    this.sampler =
        interpolatedSampler == null
            ? new OpenCLDensitySampler(
                new DensityGraphCompiler(state).compile(settings.noiseRouter().finalDensity()))
            : null;
  }

  static CompileResult compile(
      ServerLevel level, NoiseBasedChunkGenerator generator, RandomState state) {
    return compile(level, generator.generatorSettings().value(), state);
  }

  static CompileResult compile(
      LevelHeightAccessor level, NoiseGeneratorSettings settings, RandomState state) {
    try {
      return new CompileResult(new OpenCLAccurateProgram(level, settings, state), null);
    } catch (RuntimeException e) {
      return new CompileResult(null, e.toString());
    }
  }

  Map<Long, AccurateHeightChunk> sample(OpenCLRuntime runtime, Collection<Long> keys) {
    LinkedHashMap<Long, AccurateHeightChunk> result = new LinkedHashMap<>();
    for (long key : keys) {
      int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
      var grid =
          sampleGrid(runtime, new AccurateHeightGridRequest(cx << 4, cz << 4, 16, 16, 1), null);
      result.put(
          key,
          new AccurateHeightChunk(
              cx, cz, grid.worldSurface(), grid.oceanFloor(), grid.motionBlocking()));
    }
    return result;
  }

  Map<Long, AccurateHeightSample> samplePositions(
      OpenCLRuntime runtime, Collection<BlockPos> positions) {
    return samplePositions(runtime, positions, AccurateSamplingProgress.NONE);
  }

  Map<Long, AccurateHeightSample> samplePositions(
      OpenCLRuntime runtime, Collection<BlockPos> positions, AccurateSamplingProgress progress) {
    checkInterrupted();
    LinkedHashMap<Long, BlockPos> unique = new LinkedHashMap<>();
    for (BlockPos p : positions) {
      if (p != null) {
        unique.putIfAbsent(AccurateHeightSample.key(p.getX(), p.getZ()), p);
      }
    }
    List<BlockPos> columns = new ArrayList<>(unique.values());
    // Finish a chunk before moving on, including when one chunk spans several GPU batches.
    columns.sort(
        Comparator.comparingInt((BlockPos p) -> p.getZ() >> 4)
            .thenComparingInt(p -> p.getX() >> 4));
    LinkedHashMap<Long, AccurateHeightSample> result = new LinkedHashMap<>();
    try (var sampling =
        new SamplingSession(
            runtime,
            columns.size(),
            progress,
            (p, index, ws, of, mb) ->
                result.put(
                    AccurateHeightSample.key(p.getX(), p.getZ()),
                    new AccurateHeightSample(ws, of, mb)))) {
      for (int from = 0; from < columns.size(); from += MAX_BATCH_COLUMNS) {
        int to = Math.min(from + MAX_BATCH_COLUMNS, columns.size());
        sampling.sampleBatch(columns.subList(from, to), null);
      }
    }
    return result;
  }

  private static void checkInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException("accurate sampling interrupted");
    }
  }

  private interface HeightSink {
    void accept(BlockPos position, int index, int worldSurface, int oceanFloor, int motionBlocking);
  }

  private final class SamplingSession implements AutoCloseable {
    private final OpenCLRuntime runtime;
    private final int totalColumns;
    private final AccurateSamplingProgress progress;
    private final HeightSink sink;
    private final long started = System.nanoTime();
    private int completedColumns;
    private long chunkKey;
    private NoiseChunk chunk;

    private SamplingSession(
        OpenCLRuntime runtime,
        int totalColumns,
        AccurateSamplingProgress progress,
        HeightSink sink) {
      this.runtime = runtime;
      this.totalColumns = totalColumns;
      this.progress = progress;
      this.sink = sink;
    }

    private void sampleBatch(List<BlockPos> columns, int[] indices) {
      checkInterrupted();
      long start = System.nanoTime();
      int count = columns.size();
      int height = noise.height();
      var densityBatch = sampleDensity(runtime, columns);
      float[] density = densityBatch.values();
      long densityNanos = System.nanoTime() - start;
      for (int c = 0; c < count; c++) {
        BlockPos p = columns.get(c);
        int worldSurface = emptyHeight, oceanFloor = emptyHeight, motionBlocking = emptyHeight;
        int found = 0;
        long key = ChunkPos.pack(p.getX() >> 4, p.getZ() >> 4);
        if (chunk == null || chunkKey != key) {
          close();
          chunk = createAquiferChunk(key);
          chunkKey = key;
        }
        for (int y = height - 1; y >= 0; y--) {
          int blockY = noise.minY() + y;
          var material =
              chunk.aquifer().computeSubstance(p.getX(), blockY, p.getZ(), density[c * height + y]);
          if (material == null) {
            material = settings.defaultBlock();
          }
          if ((found & 1) == 0 && HEIGHTMAPS[0].isOpaque().test(material)) {
            worldSurface = blockY + 1;
            found |= 1;
          }
          if ((found & 2) == 0 && HEIGHTMAPS[1].isOpaque().test(material)) {
            oceanFloor = blockY + 1;
            found |= 2;
          }
          if ((found & 4) == 0 && HEIGHTMAPS[2].isOpaque().test(material)) {
            motionBlocking = blockY + 1;
            found |= 4;
          }
          if (found == 7) {
            break;
          }
        }
        sink.accept(p, indices == null ? c : indices[c], worldSurface, oceanFloor, motionBlocking);
      }
      completedColumns += count;
      long batchNanos = System.nanoTime() - start;
      AccurateSamplingStats.recordGpuColumnBatch(count, batchNanos, densityBatch.kernelNanos());
      if (interpolatedSampler != null) {
        AccurateSamplingStats.recordGpuKernelStages(densityBatch.kernelNanos(), 0, 0, 0);
      }
      if (loggedBatch.compareAndSet(false, true)) {
        LOGGER.info(
            "OpenCL 精采样首批 columns={} sharedLattice={} totalMs={} densityMs={} kernelMs={}",
            count,
            interpolatedSampler != null,
            batchNanos / 1_000_000,
            densityNanos / 1_000_000,
            densityBatch.kernelNanos() / 1_000_000);
      }
      if (progress != null) {
        progress.onBatch(
            new AccurateSamplingProgress.Batch(
                completedColumns,
                totalColumns,
                count,
                System.nanoTime() - started,
                batchNanos,
                densityBatch.kernelNanos()));
      }
    }

    @Override
    public void close() {
      if (chunk != null) {
        chunk.close();
        chunk = null;
      }
    }
  }

  private NoiseChunk createAquiferChunk(long key) {
    DensityVolume volume =
        new DensityVolume(
            16,
            Math.max(1, noise.height()),
            16,
            ChunkPos.getX(key) << 4,
            noise.minY(),
            ChunkPos.getZ(key) << 4);
    int lavaLevel = Math.min(-54, settings.seaLevel());
    Aquifer.FluidStatus lava = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
    Aquifer.FluidStatus fluid =
        new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
    return new NoiseChunk(
        state, null, settings, (x, y, z) -> y < lavaLevel ? lava : fluid, Blender.empty(), volume);
  }

  private OpenCLDensitySampler.Batch sampleDensity(OpenCLRuntime runtime, List<BlockPos> columns) {
    if (interpolatedSampler != null) {
      return interpolatedSampler.sample(runtime, columns, noise);
    }
    int height = noise.height();
    int[] xyz = new int[Math.multiplyExact(Math.multiplyExact(columns.size(), height), 3)];
    for (int c = 0; c < columns.size(); c++) {
      BlockPos p = columns.get(c);
      for (int y = 0; y < height; y++) {
        int i = (c * height + y) * 3;
        xyz[i] = p.getX();
        xyz[i + 1] = noise.minY() + y;
        xyz[i + 2] = p.getZ();
      }
    }
    return sampler.sampleTimed(runtime, xyz, OpenCLSubmissionPriority.ACCURATE, 0);
  }

  AccurateHeightGrid sampleGrid(
      OpenCLRuntime runtime, AccurateHeightGridRequest request, AccurateSamplingProgress progress) {
    checkInterrupted();
    int[] ws = new int[request.sampleCount()], of = new int[ws.length], mb = new int[ws.length];
    var cursor = new OpenCLGridColumns(request);
    List<BlockPos> columns = new ArrayList<>(MAX_BATCH_COLUMNS);
    int[] indices = new int[MAX_BATCH_COLUMNS];
    try (var sampling =
        new SamplingSession(
            runtime,
            request.sampleCount(),
            progress,
            (p, index, surface, floor, motion) -> {
              ws[index] = surface;
              of[index] = floor;
              mb[index] = motion;
            })) {
      while (cursor.hasNext()) {
        int index = cursor.nextInt();
        indices[columns.size()] = index;
        columns.add(new BlockPos(request.blockX(index), 0, request.blockZ(index)));
        if (columns.size() == MAX_BATCH_COLUMNS || !cursor.hasNext()) {
          sampling.sampleBatch(columns, indices);
          columns.clear();
        }
      }
    }
    return new AccurateHeightGrid(request, ws, of, mb);
  }

  @Override
  public void close() {
    if (sampler != null) {
      sampler.close();
    }
    if (interpolatedSampler != null) {
      interpolatedSampler.close();
    }
  }

  record CompileResult(OpenCLAccurateProgram program, String unsupportedReason) {
    boolean supported() {
      return program != null;
    }
  }
}
