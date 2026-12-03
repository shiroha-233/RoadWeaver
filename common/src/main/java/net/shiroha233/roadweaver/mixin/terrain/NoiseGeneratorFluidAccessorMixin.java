package net.shiroha233.roadweaver.mixin.terrain;

import java.util.function.Supplier;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 取得实际生成器安装的流体选择器和原版流体选择器。 */
@Mixin(NoiseBasedChunkGenerator.class)
public interface NoiseGeneratorFluidAccessorMixin {
  @Accessor("globalFluidPicker")
  Supplier<Aquifer.FluidPicker> roadweaver$fluidPicker();

  @Invoker("createFluidPicker")
  static Aquifer.FluidPicker roadweaver$vanillaPicker(NoiseGeneratorSettings settings) {
    throw new AssertionError();
  }
}

