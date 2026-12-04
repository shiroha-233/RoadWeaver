package net.shiroha233.roadweaver.mixin.neoforge.atlas;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.map.atlas.AtlasWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 正常卸载前尝试在共享预算内捕获地表。 */
@Mixin(ServerLevel.class)
abstract class ServerLevelUnloadMixin {
  @Inject(method = "unload", at = @At("HEAD"))
  private void roadweaver$unload(LevelChunk chunk, CallbackInfo ci) {
    AtlasWorld.unload((ServerLevel) (Object) this, chunk);
  }
}

