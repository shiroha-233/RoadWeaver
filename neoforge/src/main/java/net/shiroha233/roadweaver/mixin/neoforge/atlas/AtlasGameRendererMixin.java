package net.shiroha233.roadweaver.mixin.neoforge.atlas;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.client.atlas.AtlasScreen;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** 全屏地图可直接合成到 GUI，无需提取或绘制背后的游戏场景。 */
@Mixin(GameRenderer.class)
abstract class AtlasGameRendererMixin {
  @Shadow @Final private Minecraft minecraft;

  @ModifyVariable(method = "extract(Lnet/minecraft/client/DeltaTracker;Z)V",
      at = @At("HEAD"), argsOnly = true)
  private boolean roadweaver$renderLevelBehindScreen(boolean renderLevel) {
    return renderLevel && !(minecraft.gui.screen() instanceof AtlasScreen
        && minecraft.gui.overlay() == null && minecraft.level != null
        && minecraft.level.dimension() == Level.OVERWORLD);
  }
}

