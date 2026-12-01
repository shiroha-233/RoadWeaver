package net.shiroha233.roadweaver.map.atlas;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.map.permission.MapAccessService;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.TeleportRequest;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.TeleportResult;
import net.shiroha233.roadweaver.network.payload.AtlasPackets.TeleportStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 在服务端确认结构可见性、加载目标区块并执行地图传送。 */
public final class AtlasTeleports {
  private static final Logger LOG = LoggerFactory.getLogger("roadweaver");
  private static final int LOAD_TIMEOUT_SECONDS = 20;

  private AtlasTeleports() {}

  /** 在服务端主线程受理玩家的结构传送请求。 */
  public static void accept(ServerPlayer player, TeleportRequest request,
      Consumer<TeleportResult> send) {
    if (player.isRemoved() || player.hasDisconnected()) {
      return;
    }
    final ServerLevel level = player.level();
    final AtlasWorld world = AtlasWorld.find(level);
    final BlockPos target = new BlockPos(request.x(), 0, request.z());
    final TeleportStatus rejection = validate(player, world, target);
    if (rejection != null) {
      send.accept(new TeleportResult(request.seq(), rejection));
      return;
    }
    final Integer pending = world.pendingTeleports.get(player);
    if (pending != null) {
      if (pending != request.seq()) {
        send.accept(new TeleportResult(request.seq(), TeleportStatus.BUSY));
      }
      return;
    }

    final var chunkPos = new ChunkPos(request.x() >> 4, request.z() >> 4);
    final var chunks = level.getChunkSource();
    final LevelChunk loaded = chunks.getChunkNow(chunkPos.x(), chunkPos.z());
    if (loaded != null) {
      send.accept(teleport(player, request, loaded));
      return;
    }

    final var ticket = new TicketType(
        LOAD_TIMEOUT_SECONDS * SharedConstants.TICKS_PER_SECOND, TicketType.FLAG_LOADING);
    world.pendingTeleports.put(player, request.seq());
    final CompletableFuture<?> loading;
    try {
      loading = chunks.addTicketAndLoadWithRadius(ticket, chunkPos, 0);
    } catch (RuntimeException failure) {
      world.pendingTeleports.remove(player);
      chunks.removeTicketWithRadius(ticket, chunkPos, 0);
      LOG.warn("加载传送目标区块失败 {}", chunkPos, failure);
      send.accept(new TeleportResult(request.seq(), TeleportStatus.LOAD_FAILED));
      return;
    }
    loading.copy().orTimeout(LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .whenComplete((result, failure) -> level.getServer().execute(() -> {
          world.pendingTeleports.remove(player);
          try {
            if (player.isRemoved() || player.hasDisconnected()) {
              return;
            }
            final TeleportStatus denied = validate(player, world, target);
            if (denied != null) {
              send.accept(new TeleportResult(request.seq(), denied));
              return;
            }
            final LevelChunk ready = failure == null
                ? chunks.getChunkNow(chunkPos.x(), chunkPos.z()) : null;
            send.accept(ready == null ? new TeleportResult(request.seq(), TeleportStatus.LOAD_FAILED)
                : teleport(player, request, ready));
          } finally {
            chunks.removeTicketWithRadius(ticket, chunkPos, 0);
          }
        }));
  }

  private static TeleportStatus validate(ServerPlayer player, AtlasWorld world, BlockPos target) {
    final ServerLevel level = player.level();
    if (!player.isAlive() || level.dimension() != Level.OVERWORLD || world == null
        || AtlasWorld.find(level) != world) {
      return TeleportStatus.UNAVAILABLE;
    }
    final boolean canTeleport = player.isCreative()
        || player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    if (!canTeleport || !MapAccessService.canOpenMap(player)) {
      return TeleportStatus.DENIED;
    }
    if (!Level.isInSpawnableBounds(target)
        || !level.getWorldBorder().isWithinBounds(target.getX() + 0.5, target.getZ() + 0.5)
        || !AtlasLayers.hasVisibleMarker(world, player.getUUID(), target)) {
      return TeleportStatus.INVALID_TARGET;
    }
    return null;
  }

  private static TeleportResult teleport(ServerPlayer player, TeleportRequest request,
      LevelChunk chunk) {
    final ServerLevel level = player.level();
    final int x = request.x();
    final int z = request.z();
    final int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) + 1;
    final double centerX = x + 0.5;
    final double centerZ = z + 0.5;
    final BlockPos feet = new BlockPos(x, y, z);
    if (y <= level.getMinY() || level.isOutsideBuildHeight(y + 1)
        || isUnsafeLandingBlock(chunk.getBlockState(feet.below()))
        || isUnsafeLandingBlock(chunk.getBlockState(feet))
        || isUnsafeLandingBlock(chunk.getBlockState(feet.above()))
        || !level.noCollision(player,
            player.getDimensions(Pose.STANDING).makeBoundingBox(centerX, y, centerZ))) {
      return new TeleportResult(request.seq(), TeleportStatus.UNSAFE_LANDING);
    }
    if (!player.teleportTo(level, centerX, y, centerZ, Set.of(), player.getYRot(),
        player.getXRot(), true)) {
      return new TeleportResult(request.seq(), TeleportStatus.UNAVAILABLE);
    }
    player.resetFallDistance();
    return new TeleportResult(request.seq(), TeleportStatus.SUCCESS, x, y, z);
  }

  static boolean isUnsafeLandingBlock(BlockState state) {
    return EntityTypes.PLAYER.isBlockDangerous(state) || state.getFluidState().is(FluidTags.LAVA);
  }
}

