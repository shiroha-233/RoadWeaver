package net.shiroha233.roadweaver.mixin.neoforge.atlas;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.map.atlas.AtlasWorld;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 将正常世界更新合并到实景捕获队列。 */
@Mixin(ServerChunkCache.class)
abstract class ServerChunkCacheMixin {
  @Shadow @Final private ServerLevel level;

  @Inject(method = "blockChanged", at = @At("RETURN"))
  private void roadweaver$changed(BlockPos pos, CallbackInfo ci) {
    AtlasWorld.changed(level, pos);
  }
}

