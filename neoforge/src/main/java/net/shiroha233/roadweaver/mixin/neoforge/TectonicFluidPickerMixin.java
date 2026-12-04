package net.shiroha233.roadweaver.mixin.neoforge;

import java.util.OptionalInt;
import java.util.function.Supplier;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.shiroha233.roadweaver.terrain.prediction.SeedFluidPickerAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** 记录 Tectonic 安装的流体选择器及其实际熔岩液位。 */
@Mixin(NoiseBasedChunkGenerator.class)
abstract class TectonicFluidPickerMixin implements SeedFluidPickerAccess {
  @Shadow private Supplier<Aquifer.FluidPicker> globalFluidPicker;

  @Unique private Supplier<Aquifer.FluidPicker> roadweaver$tectonicPicker;

  @Unique
  private void roadweaver$captureTectonicPicker() {
    roadweaver$tectonicPicker = globalFluidPicker;
  }

  @Override
  public OptionalInt roadweaver$lavaLevel(Aquifer.FluidPicker picker) {
    if (roadweaver$tectonicPicker != globalFluidPicker || globalFluidPicker.get() != picker) {
      return OptionalInt.empty();
    }
    var lava = picker.computeFluid(0, Integer.MIN_VALUE, 0);
    return lava.fluidType().is(Blocks.LAVA)
        ? OptionalInt.of(lava.fluidLevel()) : OptionalInt.empty();
  }
}

