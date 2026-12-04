package net.shiroha233.roadweaver.mixin.neoforge.atlas;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.map.atlas.AtlasWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 区块实际发送完成后登记该玩家的探索。 */
@Mixin(PlayerChunkSender.class)
abstract class PlayerChunkSenderMixin {
  @Inject(method = "sendChunk", at = @At("RETURN"))
  private static void roadweaver$sent(ServerGamePacketListenerImpl connection, ServerLevel level,
                                      LevelChunk chunk, CallbackInfo ci) {
    AtlasWorld.sent(connection.player, level, chunk);
  }
}

