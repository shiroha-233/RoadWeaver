package net.shiroha233.roadweaver.terrain.opencl;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OpenCLDensitySampler implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private static final int AXIS_PARAMETER_BYTES = 4 * Float.BYTES;
  private final String source;
  private final List<String> kernels;
  private final DensityGraphCompiler.SeedGrid seedGrid;
  private final Map<OpenCLRuntime, Program> sessions = new ConcurrentHashMap<>();
  private boolean closed;
  private boolean gridNeedsCompilation;
  private long kernelNanos;

  synchronized long kernelNanos() {
    return kernelNanos;
  }

  OpenCLDensitySampler(String source) {
    this(source, 1);
  }

  OpenCLDensitySampler(String source, int kernelCount) {
    this.source = source;
    this.kernels =
        IntStream.range(0, kernelCount).mapToObj(DensityGraphCompiler::kernelName).toList();
    seedGrid = null;
  }

  OpenCLDensitySampler(DensityGraphCompiler.SeedGrid seedGrid) {
    this.seedGrid = seedGrid;
    source = seedGrid.source();
    if (!seedGrid.partitioned()) {
      kernels = List.of("sample");
    } else {
      var names = new ArrayList<>(List.of("sample", "columns"));
      if (seedGrid.axisLayers() > 0) {
        names.add("axes");
      }
      if (seedGrid.hasFloors()) {
        names.addAll(List.of("heads", "cave", "floors"));
      }
      kernels = List.copyOf(names);
    }
  }

  float[] sample(OpenCLRuntime runtime, int[] xyz, OpenCLSubmissionPriority priority) {
    return sampleTimed(runtime, xyz, priority, 0).values();
  }

  synchronized Batch sampleTimed(
      OpenCLRuntime runtime, int[] xyz, OpenCLSubmissionPriority priority, int kernelIndex) {
    if (xyz.length % 3 != 0) {
      throw new IllegalArgumentException("Expected XYZ triples");
    }
    return sample(runtime, xyz, xyz.length / 3, priority, kernelIndex);
  }

  float[] sampleGrid(OpenCLRuntime runtime, DensityVolume grid) {
    return sampleGrid(runtime, grid, null);
  }

  synchronized float[] sampleGrid(OpenCLRuntime runtime, DensityVolume grid, DensityVolume tile) {
    return sampleGrid(runtime, grid, tile, null);
  }

  synchronized float[] sampleGrid(
      OpenCLRuntime runtime, DensityVolume grid, DensityVolume tile, int[] cpuColumns) {
    if (closed) {
      throw new IllegalStateException("Density program is closed");
    }
    int[] geometry = {
        grid.minBlockX(), grid.minBlockY(), grid.minBlockZ(),
        grid.sizeX(), grid.sizeY(), grid.stepBlockX(), grid.stepBlockY(), grid.stepBlockZ(),
        grid.sizeZ(), tile == null ? 0 : tile.minBlockX(), tile == null ? 0 : tile.minBlockZ(),
        tile == null ? 0 : tile.sizeX(), tile == null ? 0 : tile.minBlockY(),
        tile == null ? 0 : tile.maxBlockY() + 1
    };
    return runtime.submit(OpenCLSubmissionPriority.ACCURATE, () -> {
      var program = sessions.get(runtime);
      if (program == null) {
        if (gridNeedsCompilation) {
          return null;
        }
        program = program(runtime, false);
        if (program == null) {
          gridNeedsCompilation = true;
          return null;
        }
      }
      var session = program.session;
      int count = grid.size();
      int floors = tile == null ? 0 : tile.sizeX() * tile.sizeZ();
      var output = program.output(count + floors);
      session.writeInts(program.geometry, geometry);
      if (seedGrid.partitioned()) {
        int columns = grid.sizeX() * grid.sizeZ() * seedGrid.columns();
        var horizontal = program.columns(columns);
        if (cpuColumns != null) {
          session.writeInts(horizontal, cpuColumns);
        }
        if (columns > 0) {
          session.enqueue("columns", List.of(program.geometry, horizontal,
              program.permutations, program.offsets), columns).close();
        }
        int pitch = Math.max(grid.sizeY(), Math.max(grid.sizeX(), grid.sizeZ()));
        int axisEntries = Math.multiplyExact(pitch, seedGrid.axisLayers() * 3);
        var axes = program.axes(axisEntries);
        if (axisEntries > 0) {
          session.enqueue("axes", List.of(program.geometry, axes,
              program.permutations, program.offsets), axisEntries).close();
        }
        session.enqueue("sample", List.of(program.geometry, output, horizontal,
            program.permutations, program.offsets, axes), count).close();
      } else {
        session.enqueue("sample", List.of(program.geometry, output,
            program.permutations, program.offsets), count).close();
      }
      if (floors > 0) {
        int plane = grid.sizeX() * grid.sizeZ();
        program.enqueueFloors(output, plane, floors);
      }
      return session.readFloats(output, count + floors);
    });
  }

  void prepareGrid(OpenCLRuntime runtime) {
    long started = System.nanoTime();
    var compiled = OpenCLBridge.open(request(runtime));
    if (compiled == null) {
      throw new IllegalStateException("OpenCL device unavailable");
    }
    boolean installed = false;
    try {
      synchronized (this) {
        if (!closed && !sessions.containsKey(runtime)) {
          runtime.submit(OpenCLSubmissionPriority.ACCURATE,
              () -> installProgram(runtime, compiled, started));
          installed = true;
        }
      }
    } finally {
      if (!installed) {
        compiled.close();
      }
    }
  }

  private Batch sample(OpenCLRuntime runtime, int[] input, int count,
      OpenCLSubmissionPriority priority, int kernelIndex) {
    if (closed) {
      throw new IllegalStateException("Density program is closed");
    }
    if (count == 0) {
      return new Batch(new float[0], 0);
    }
    return runtime.submit(
        priority,
        () -> {
          var session = program(runtime, true).session;
          try (var positions = session.upload(input);
              var output =
                  session.allocate(
                      OpenCLBridge.BufferAccess.WRITE_ONLY, (long) count * Integer.BYTES)) {
            kernelNanos =
                session.execute(kernels.get(kernelIndex), List.of(positions, output), count);
            int[] bits = session.readInts(output, count);
            float[] values = new float[count];
            for (int i = 0; i < count; i++) {
              values[i] = Float.intBitsToFloat(bits[i]);
            }
            return new Batch(values, kernelNanos);
          }
        });
  }

  record Batch(float[] values, long kernelNanos) {}

  private Program program(OpenCLRuntime runtime, boolean compileSource) {
    var existing = sessions.get(runtime);
    if (existing != null) {
      return existing;
    }
    long started = System.nanoTime();
    var request = request(runtime);
    var session = compileSource ? OpenCLBridge.open(request) : OpenCLBridge.openCached(request);
    if (session == null) {
      if (!compileSource) {
        return null;
      }
      throw new IllegalStateException("OpenCL device unavailable");
    }
    try {
      return installProgram(runtime, session, started);
    } catch (RuntimeException | Error failure) {
      session.close();
      throw failure;
    }
  }

  private OpenCLBridge.OpenRequest request(OpenCLRuntime runtime) {
    return new OpenCLBridge.OpenRequest(runtime.devicePreference(), runtime.deviceInfo().gpu(),
        true, source, kernels);
  }

  private Program installProgram(OpenCLRuntime runtime, OpenCLBridge.Session session, long started) {
    var program = new Program(session, seedGrid);
    sessions.put(runtime, program);
    runtime.registerDensitySampler(this);
    LOGGER.info("OpenCL 密度程序初始化完成 kernels={} device={} initMs={}", kernels.size(),
        runtime.deviceName(), (System.nanoTime() - started) / 1_000_000);
    return program;
  }

  private static final class Program {
    private final OpenCLBridge.Session session;
    private final OpenCLBridge.DeviceBuffer geometry;
    private final OpenCLBridge.DeviceBuffer permutations;
    private final OpenCLBridge.DeviceBuffer offsets;
    private OpenCLBridge.DeviceBuffer output;
    private OpenCLBridge.DeviceBuffer columns;
    private OpenCLBridge.DeviceBuffer axes;
    private OpenCLBridge.DeviceBuffer heads;
    private OpenCLBridge.DeviceBuffer cave;
    private int outputCapacity;
    private int columnCapacity;
    private int axisCapacity;

    Program(OpenCLBridge.Session session, DensityGraphCompiler.SeedGrid seedGrid) {
      this.session = session;
      geometry = seedGrid == null ? null : session.allocate(OpenCLBridge.BufferAccess.READ_ONLY,
          14L * Integer.BYTES);
      permutations = seedGrid == null ? null : session.upload(seedGrid.permutations());
      offsets = seedGrid == null ? null : session.upload(seedGrid.offsets());
    }

    OpenCLBridge.DeviceBuffer output(int count) {
      if (output == null || outputCapacity < count) {
        var buffer = session.allocate(OpenCLBridge.BufferAccess.READ_WRITE,
            (long) count * Float.BYTES);
        if (output != null) {
          output.close();
        }
        output = buffer;
        outputCapacity = count;
      }
      return output;
    }

    OpenCLBridge.DeviceBuffer columns(int count) {
      if (columns == null || columnCapacity < count) {
        var buffer = session.allocate(OpenCLBridge.BufferAccess.READ_WRITE,
            (long) Math.max(1, count) * Float.BYTES);
        if (columns != null) {
          columns.close();
        }
        columns = buffer;
        columnCapacity = count;
      }
      return columns;
    }

    OpenCLBridge.DeviceBuffer axes(int count) {
      if (axes == null || axisCapacity < count) {
        var buffer = session.allocate(OpenCLBridge.BufferAccess.READ_WRITE,
            (long) Math.max(1, count) * AXIS_PARAMETER_BYTES);
        if (axes != null) {
          axes.close();
        }
        axes = buffer;
        axisCapacity = count;
      }
      return axes;
    }

    void enqueueFloors(OpenCLBridge.DeviceBuffer values, int plane, int count) {
      int corners = plane * SeedFloorKernels.RETAINED_LEVELS;
      heads = reserve(heads, 2L * plane * Integer.BYTES);
      cave = reserve(cave, (long) corners * AXIS_PARAMETER_BYTES);
      session.enqueue("heads", List.of(geometry, values, heads), plane).close();
      session.enqueue("cave", List.of(geometry, heads, cave, permutations, offsets), corners)
          .close();
      session.enqueue("floors", List.of(geometry, heads, cave, values), count).close();
    }

    private OpenCLBridge.DeviceBuffer reserve(OpenCLBridge.DeviceBuffer current, long bytes) {
      if (current != null && current.bytes() >= bytes) {
        return current;
      }
      var replacement = session.allocate(OpenCLBridge.BufferAccess.READ_WRITE, bytes);
      if (current != null) {
        current.close();
      }
      return replacement;
    }
  }

  // Called after the runtime's gate has drained. Never acquire the sampler monitor here:
  // another caller can hold it while waiting for that same gate.
  void closeSession(OpenCLRuntime runtime) {
    var program = sessions.remove(runtime);
    if (program != null) {
      program.session.close();
    }
  }

  @Override
  public synchronized void close() {
    closed = true;
    sessions.forEach(
        (runtime, program) -> {
          runtime.unregisterDensitySampler(this);
          program.session.close();
        });
    sessions.clear();
  }
}

