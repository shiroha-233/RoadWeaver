package net.shiroha233.roadweaver.terrain.coarse;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.terrain.api.CoarseHeightBatchRequest;
import net.shiroha233.roadweaver.terrain.api.CoarseHeightBatchSampler;
import net.shiroha233.roadweaver.terrain.opencl.OpenCLCoarseHeightBatchSampler;
import net.shiroha233.roadweaver.terrain.opencl.OpenCLDevicePreference;

/** Selects the configured coarse height sampling backend. */
public final class CoarseHeightBatchSamplers {
  private CoarseHeightBatchSamplers() {}

  /** Creates the backend appropriate for the request size and device preference. */
  public static CoarseHeightBatchSampler create(
      ServerLevel level, CoarseHeightBatchRequest request) {
    var cpu = CpuCoarseHeightBatchSampler.create(level);
    var config = ConfigService.get().performance();
    if (config.openclCoarseSamplingEnabled()
        && request != null
        && request.sampleCount() >= config.openclMinSamples()) {
      var gpu =
          OpenCLCoarseHeightBatchSampler.tryCreate(
              level, OpenCLDevicePreference.valueOf(config.openclDevicePreference()), cpu);
      if (gpu != null) {
        return gpu;
      }
    }
    InitialGenerationProgressTracker.setBackend("CPU", "CPU", null);
    return cpu;
  }
}
