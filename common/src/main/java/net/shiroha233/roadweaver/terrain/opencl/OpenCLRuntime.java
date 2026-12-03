package net.shiroha233.roadweaver.terrain.opencl;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** OpenCL 高层运行时。所有 native 操作由 bridge 执行。 */
public final class OpenCLRuntime implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private static final Object RUNTIME_LOCK = new Object();
  private static final Map<RuntimeKey, OpenCLRuntime> RUNTIMES = new LinkedHashMap<>();

  private final Object operationLock = new Object();
  private final OpenCLSubmissionGate submissionGate = new OpenCLSubmissionGate();
  private final Set<OpenCLDensitySampler> densitySamplers = ConcurrentHashMap.newKeySet();
  private final RuntimeKey key;
  private final OpenCLBridge.Session session;
  private final AtomicBoolean failed = new AtomicBoolean();

  private OpenCLRuntime(RuntimeKey key, OpenCLBridge.Session session) {
    this.key = key;
    this.session = session;
  }

  public static OpenCLRuntime tryCreate(OpenCLDevicePreference preference) {
    if (!OpenCLAvailability.isAvailable()) {
      return null;
    }
    OpenCLDevicePreference safePreference =
        preference == null ? OpenCLDevicePreference.AUTO : preference;
    RuntimeKey key = new RuntimeKey(safePreference, false, true);
    synchronized (RUNTIME_LOCK) {
      OpenCLRuntime current = findReusable(safePreference, false);
      if (current != null) {
        return current;
      }
      try {
        OpenCLRuntime runtime = open(key);
        if (runtime == null) {
          OpenCLAvailability.disable("未发现支持 FP64 的匹配 OpenCL 设备");
          OpenCLAvailability.logDisabledOnce(null);
          return null;
        }
        RUNTIMES.put(key, runtime);
        LOGGER.info(
            "OpenCL 地形采样运行时已初始化 preference={} device={} fp64={}",
            safePreference,
            runtime.deviceName(),
            runtime.deviceInfo().fp64());
        return runtime;
      } catch (Throwable failure) {
        OpenCLAvailability.disable(runtimeFailureReason(failure), failure);
        return null;
      }
    }
  }

  public static OpenCLRuntime tryCreateAccurateGpu() {
    RuntimeKey key = new RuntimeKey(OpenCLDevicePreference.GPU, true, true);
    synchronized (RUNTIME_LOCK) {
      OpenCLRuntime current = findReusable(OpenCLDevicePreference.GPU, true);
      if (current != null) {
        return current;
      }
      try {
        OpenCLRuntime runtime = open(key);
        if (runtime != null) {
          RUNTIMES.put(key, runtime);
        }
        return runtime;
      } catch (Throwable failure) {
        LOGGER.info("OpenCL 精采样 GPU 运行时不可用: {}", failure.getMessage());
        return null;
      }
    }
  }

  /** 在加载阶段识别支持精确采样的 GPU。 */
  public static void prewarmAccurateGpu() {
    Thread.ofPlatform().daemon().name("RoadWeaver OpenCL detection")
        .start(OpenCLRuntime::tryCreateAccurateGpu);
  }

  private static OpenCLRuntime open(RuntimeKey key) {
    var session = OpenCLBridge.openContext(key.preference(), key.gpuOnly(), key.requireFp64());
    return session == null ? null : new OpenCLRuntime(key, session);
  }

  private static OpenCLRuntime findReusable(OpenCLDevicePreference preference, boolean gpuOnly) {
    if (!gpuOnly && preference == OpenCLDevicePreference.AUTO) {
      OpenCLRuntime gpu = findReusable(OpenCLDevicePreference.GPU, false);
      if (gpu != null) {
        return gpu;
      }
      return findReusable(OpenCLDevicePreference.CPU, false);
    }
    for (OpenCLRuntime runtime : RUNTIMES.values()) {
      if (!runtime.isUsable()) {
        continue;
      }
      boolean gpu = runtime.deviceInfo().gpu();
      if (gpuOnly && !gpu) {
        continue;
      }
      if (preference == OpenCLDevicePreference.GPU && !gpu) {
        continue;
      }
      if (preference == OpenCLDevicePreference.CPU && gpu) {
        continue;
      }
      return runtime;
    }
    return null;
  }

  private static String runtimeFailureReason(Throwable failure) {
    String message = failure == null ? "" : String.valueOf(failure.getMessage());
    if (message.startsWith("clBuildProgram failed")) {
      return "OpenCL kernel 编译失败";
    }
    if (message.startsWith("clCreateKernel")) {
      return "OpenCL kernel 创建失败";
    }
    return "OpenCL 初始化失败";
  }

  public OpenCLDevicePreference devicePreference() {
    return key.preference();
  }

  public String deviceName() {
    return session.deviceInfo().name();
  }

  public OpenCLBridge.DeviceInfo deviceInfo() {
    return session.deviceInfo();
  }

  boolean hasCachedProgram(String source) {
    return session.hasCachedProgram(source);
  }

  public Object operationLock() {
    return operationLock;
  }

  public <T> T submit(OpenCLSubmissionPriority priority, Supplier<T> operation) {
    if (!isUsable()) {
      throw new IllegalStateException("OpenCL device session is unavailable");
    }
    return submissionGate.submit(
        priority,
        () -> {
          synchronized (operationLock) {
            if (!isUsable()) {
              throw new IllegalStateException(
                  "OpenCL device session became unavailable while waiting");
            }
            return operation.get();
          }
        });
  }

  public OpenCLBridge.DeviceBuffer upload(int[] values) {
    return session.upload(values);
  }

  public void writeInts(OpenCLBridge.DeviceBuffer buffer, int[] values) {
    session.writeInts(buffer, values);
  }

  public OpenCLBridge.DeviceBuffer upload(double[] values) {
    return session.upload(values);
  }

  public OpenCLBridge.DeviceBuffer allocate(OpenCLBridge.BufferAccess access, long bytes) {
    return session.allocate(access, bytes);
  }

  public long execute(
      String kernelName, List<OpenCLBridge.DeviceBuffer> arguments, long workItems) {
    if (!isUsable()) {
      throw new IllegalStateException("OpenCL device session is unavailable");
    }
    return session.execute(kernelName, arguments, workItems);
  }

  public OpenCLBridge.CommandEvent enqueue(
      String kernelName, List<OpenCLBridge.DeviceBuffer> arguments, long workItems) {
    if (!isUsable()) {
      throw new IllegalStateException("OpenCL device session is unavailable");
    }
    return session.enqueue(kernelName, arguments, workItems);
  }

  public int[] readInts(OpenCLBridge.DeviceBuffer buffer, int count) {
    return session.readInts(buffer, count);
  }

  public boolean isUsable() {
    return !failed.get();
  }

  void registerDensitySampler(OpenCLDensitySampler sampler) {
    densitySamplers.add(sampler);
  }

  void unregisterDensitySampler(OpenCLDensitySampler sampler) {
    densitySamplers.remove(sampler);
  }

  private void closeDeviceSessions() {
    for (OpenCLDensitySampler sampler : densitySamplers) {
      sampler.closeSession(this);
    }
    densitySamplers.clear();
    session.close();
  }

  public void invalidate(Throwable failure) {
    if (!failed.compareAndSet(false, true)) {
      return;
    }
    LOGGER.warn(
        "OpenCL 设备会话失效 device={} reason={}",
        deviceName(),
        failure == null ? "unknown" : failure.getMessage());
    submissionGate.submit(
        OpenCLSubmissionPriority.MAINTENANCE,
        () -> {
          closeDeviceSessions();
          return null;
        });
  }

  @Override
  public void close() {}

  public static void closeSharedRuntimeForTests() {
    closeAll();
  }

  public static void closeAll() {
    synchronized (RUNTIME_LOCK) {
      OpenCLCoarseHeightBatchSampler.clearProgramCache();
      OpenCLAccurateProgramCache.clear();
      Set<OpenCLRuntime> uniqueRuntimes = new LinkedHashSet<>(RUNTIMES.values());
      for (OpenCLRuntime runtime : uniqueRuntimes) {
        runtime.closeSession();
      }
      RUNTIMES.clear();
    }
  }

  private void closeSession() {
    if (failed.compareAndSet(false, true)) {
      submissionGate.submit(
          OpenCLSubmissionPriority.MAINTENANCE,
          () -> {
            closeDeviceSessions();
            return null;
          });
    }
    submissionGate.close();
  }

  private record RuntimeKey(
      OpenCLDevicePreference preference, boolean gpuOnly, boolean requireFp64) {}
}

