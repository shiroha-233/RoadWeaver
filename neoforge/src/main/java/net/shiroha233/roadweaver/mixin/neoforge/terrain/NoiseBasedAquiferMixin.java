package net.shiroha233.roadweaver.mixin.neoforge.terrain;

import net.minecraft.world.level.levelgen.Aquifer;
import net.shiroha233.roadweaver.terrain.prediction.SeedAquiferAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 暴露逐柱地面判定需要的原版含水层状态。 */
@Mixin(Aquifer.NoiseBasedAquifer.class)
abstract class NoiseBasedAquiferMixin implements SeedAquiferAccess {
  @Override
  @Accessor("skipSamplingAboveY")
  public abstract int roadweaver$getSkipSamplingAboveY();

  @Override
  @Invoker("getIndex")
  public abstract int roadweaver$getIndex(int gridX, int gridY, int gridZ);

  @Override
  @Accessor("aquiferLocationCache")
  public abstract long[] roadweaver$getAquiferLocationCache();

  @Override
  @Accessor("aquiferCache")
  public abstract Aquifer.FluidStatus[] roadweaver$getAquiferCache();

  @Override
  @Invoker("computeFluid")
  public abstract Aquifer.FluidStatus roadweaver$computeFluid(int x, int y, int z);
}

