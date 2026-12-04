package net.shiroha233.roadweaver.terrain.prediction;

import java.util.OptionalInt;
import net.minecraft.world.level.levelgen.Aquifer;

/** 识别遵循原版流体规则、但使用自定义熔岩分界线的选择器。 */
public interface SeedFluidPickerAccess {
  /** 当选择器可用于裁剪采样时，返回其熔岩液位。 */
  OptionalInt roadweaver$lavaLevel(Aquifer.FluidPicker picker);
}

