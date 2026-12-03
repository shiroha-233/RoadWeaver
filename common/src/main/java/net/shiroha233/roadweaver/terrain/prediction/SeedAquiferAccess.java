package net.shiroha233.roadweaver.terrain.prediction;

import net.minecraft.world.level.levelgen.Aquifer;

/** 供种子地形采样访问原版含水层的高度边界和网格缓存。 */
public interface SeedAquiferAccess {
  int roadweaver$getSkipSamplingAboveY();

  int roadweaver$getIndex(int gridX, int gridY, int gridZ);

  long[] roadweaver$getAquiferLocationCache();

  Aquifer.FluidStatus[] roadweaver$getAquiferCache();

  Aquifer.FluidStatus roadweaver$computeFluid(int x, int y, int z);
}

