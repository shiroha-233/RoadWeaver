package net.shiroha233.roadweaver.terrain.prediction;

import java.util.OptionalInt;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;

/** 供种子地形读取生成器的流体选择器。 */
public interface SeedFluidPickerAccess {
  /** 返回实际安装在生成器上的流体选择器。 */
  Aquifer.FluidPicker roadweaver$fluidPicker();

  /** 使用原版工厂创建流体选择器，供类型比较。 */
  Aquifer.FluidPicker roadweaver$vanillaPicker(NoiseGeneratorSettings settings);

  /** 当选择器可用于裁剪采样时，返回其熔岩液位。 */
  default OptionalInt roadweaver$lavaLevel(Aquifer.FluidPicker picker) {
    return OptionalInt.empty();
  }
}

