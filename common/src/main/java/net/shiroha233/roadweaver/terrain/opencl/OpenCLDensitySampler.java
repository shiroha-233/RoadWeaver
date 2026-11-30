package net.shiroha233.roadweaver.terrain.opencl;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OpenCLDensitySampler implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private final String source;
  private final List<String> kernels;
  private final Map<OpenCLRuntime, OpenCLBridge.Session> sessions = new ConcurrentHashMap<>();
  private boolean closed;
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
  }

  float[] sample(OpenCLRuntime runtime, int[] xyz, OpenCLSubmissionPriority priority) {
    return sampleTimed(runtime, xyz, priority, 0).values();
  }

  synchronized Batch sampleTimed(
      OpenCLRuntime runtime, int[] xyz, OpenCLSubmissionPriority priority, int kernelIndex) {
    if (closed) {
      throw new IllegalStateException("Density program is closed");
    }
    if (xyz.length % 3 != 0) {
      throw new IllegalArgumentException("Expected XYZ triples");
    }
    if (xyz.length == 0) {
      return new Batch(new float[0], 0);
    }
    return runtime.submit(
        priority,
        () -> {
          OpenCLBridge.Session session = sessions.get(runtime);
          if (session == null) {
            long initializationStarted = System.nanoTime();
            session =
                OpenCLBridge.open(
                    new OpenCLBridge.OpenRequest(
                        runtime.devicePreference(),
                        runtime.deviceInfo().gpu(),
                        true,
                        source,
                        kernels));
            if (session == null) {
              throw new IllegalStateException("OpenCL device unavailable");
            }
            sessions.put(runtime, session);
            runtime.registerDensitySampler(this);
            LOGGER.info(
                "OpenCL 密度程序初始化完成 kernels={} device={} initMs={}",
                kernels.size(),
                runtime.deviceName(),
                (System.nanoTime() - initializationStarted) / 1_000_000);
          }
          int count = xyz.length / 3;
          try (var positions = session.upload(xyz);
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

  // Called after the runtime's gate has drained. Never acquire the sampler monitor here:
  // another caller can hold it while waiting for that same gate.
  void closeSession(OpenCLRuntime runtime) {
    OpenCLBridge.Session session = sessions.remove(runtime);
    if (session != null) {
      session.close();
    }
  }

  @Override
  public synchronized void close() {
    closed = true;
    sessions.forEach(
        (runtime, session) -> {
          runtime.unregisterDensitySampler(this);
          session.close();
        });
    sessions.clear();
  }
}
