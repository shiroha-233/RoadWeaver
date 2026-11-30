package net.shiroha233.roadweaver.terrain;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightBackend;
import net.shiroha233.roadweaver.terrain.accurate.CpuAccurateHeightBackend;
import net.shiroha233.roadweaver.terrain.opencl.OpenCLAccurateHeightBackend;

/** Selects the configured accurate height sampling backend. */
public final class AccurateHeightBackends {
  private AccurateHeightBackends() {}

  /** Creates an accelerated backend when available, otherwise returns the CPU backend. */
  public static AccurateHeightBackend create(ServerLevel level, CpuAccurateHeightBackend cpu) {
    if (ConfigService.get().performance().openclAccurateSamplingEnabled()) {
      var gpu = OpenCLAccurateHeightBackend.tryCreate(level, cpu);
      if (gpu != null) {
        return gpu;
      }
    }
    return cpu;
  }
}
