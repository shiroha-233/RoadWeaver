package net.shiroha233.roadweaver.mixin.neoforge.atlas;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import net.shiroha233.roadweaver.client.atlas.AtlasPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在原版着色器资源加载前注册地图渲染管线。 */
@Mixin(RenderPipelines.class)
abstract class AtlasPipelineMixin {
  @Shadow private static RenderPipeline register(RenderPipeline pipeline) {
    throw new AssertionError();
  }

  @Inject(method = "<clinit>", at = @At("RETURN"))
  private static void roadweaver$register(CallbackInfo ci) {
    register(AtlasPipeline.TERRAIN);
    register(AtlasPipeline.ROADS);
    register(AtlasPipeline.COMPOSITE);
    register(AtlasPipeline.PLAYER_REGION);
  }
}

