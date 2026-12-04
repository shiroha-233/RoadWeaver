package net.shiroha233.roadweaver.mixin.neoforge.terrain;

import java.util.function.Supplier;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.shiroha233.roadweaver.terrain.prediction.SeedFluidPickerAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** 取得实际生成器安装的流体选择器和原版流体选择器。 */
@Mixin(NoiseBasedChunkGenerator.class)
abstract class NoiseGeneratorFluidAccessorMixin implements SeedFluidPickerAccess {
  @Shadow @Final private Supplier<Aquifer.FluidPicker> globalFluidPicker;

  @Shadow
  private static Aquifer.FluidPicker createFluidPicker(NoiseGeneratorSettings settings) {
    throw new AssertionError();
  }

  @Override
  public Aquifer.FluidPicker roadweaver$fluidPicker() {
    return globalFluidPicker.get();
  }

  @Override
  public Aquifer.FluidPicker roadweaver$vanillaPicker(NoiseGeneratorSettings settings) {
    return createFluidPicker(settings);
  }
}

