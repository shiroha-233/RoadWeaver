package net.shiroha233.roadweaver.network.neoforge;

import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.shiroha233.roadweaver.RoadWeaver;
import net.shiroha233.roadweaver.client.atlas.AtlasScreen;
import net.shiroha233.roadweaver.client.debug.RawPathDebugOverlay;
import net.shiroha233.roadweaver.client.map.ClientMapAccessGuard;
import net.shiroha233.roadweaver.map.atlas.AtlasRequests;
import net.shiroha233.roadweaver.map.atlas.AtlasTeleports;
import net.shiroha233.roadweaver.map.permission.MapAccessService;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;
import net.shiroha233.roadweaver.network.payload.RawPathDebugPayloads;
import net.shiroha233.roadweaver.planning.path.RawPathDebugService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;

/** 地图与寻路调试的加载器网络适配。 */
public final class MapNetwork {
  private MapNetwork() {}

  public static void register(IEventBus bus) { bus.addListener(MapNetwork::registerPayloads); }

  private static void registerPayloads(RegisterPayloadHandlersEvent event) {
    PayloadRegistrar registrar = event.registrar(RoadWeaver.MOD_ID);
    registrar.playToServer(AtlasPackets.Request.TYPE, AtlasPackets.Request.CODEC, (p, ctx) ->
        ctx.enqueueWork(() -> {
          if (ctx.player() instanceof ServerPlayer player) {
            AtlasRequests.accept(player, p, reply -> PacketDistributor.sendToPlayer(player, reply));
          }
        }));
    registrar.playToServer(AtlasPackets.Cancel.TYPE, AtlasPackets.Cancel.CODEC, (p, ctx) ->
        ctx.enqueueWork(() -> {
          if (ctx.player() instanceof ServerPlayer player) {
            AtlasRequests.cancel(player, p);
          }
        }));
    registrar.playToClient(AtlasPackets.Part.TYPE, AtlasPackets.Part.CODEC, (p, ctx) ->
        ctx.enqueueWork(() -> AtlasScreen.receive(p)));
    registrar.playToServer(AtlasPackets.CoverageRequest.TYPE, AtlasPackets.CoverageRequest.CODEC, (p, ctx) ->
        ctx.enqueueWork(() -> {
          if (ctx.player() instanceof ServerPlayer player) {
            AtlasRequests.acceptCoverage(player, p, reply -> PacketDistributor.sendToPlayer(player, reply));
          }
        }));
    registrar.playToClient(AtlasPackets.Coverage.TYPE, AtlasPackets.Coverage.CODEC, (p, ctx) ->
        ctx.enqueueWork(() -> AtlasScreen.receive(p)));
    registrar.playToClient(AtlasPackets.Access.TYPE, AtlasPackets.Access.CODEC, (p, ctx) ->
        ctx.enqueueWork(() -> ClientMapAccessGuard.applyServerState(p.allowed())));
    final PayloadRegistrar teleport = registrar.optional();
    teleport.playToServer(AtlasPackets.TeleportRequest.TYPE, AtlasPackets.TeleportRequest.CODEC,
        (p, ctx) -> ctx.enqueueWork(() -> {
          if (ctx.player() instanceof ServerPlayer player
              && ctx.listener().hasChannel(AtlasPackets.TeleportResult.TYPE)) {
            AtlasTeleports.accept(player, p, reply -> PacketDistributor.sendToPlayer(player, reply));
          }
        }));
    teleport.playToClient(AtlasPackets.TeleportResult.TYPE, AtlasPackets.TeleportResult.CODEC,
        (p, ctx) -> ctx.enqueueWork(() -> AtlasScreen.receive(p)));
    registrar.playToServer(RawPathDebugPayloads.REQUEST, RawPathDebugPayloads.Request.CODEC, MapNetwork::handleRawPathRequest);
    registrar.playToClient(RawPathDebugPayloads.RESPONSE, RawPathDebugPayloads.Response.CODEC, MapNetwork::handleRawPathResponse);
  }

  public static void requestAtlas(AtlasPackets.Request request) { ClientPacketDistributor.sendToServer(request); }

  /** 将取消通知发给当前服务端。 */
  public static void cancelAtlas(AtlasPackets.Cancel request) {
    ClientPacketDistributor.sendToServer(request);
  }

  /** 发送结构传送请求并报告当前服务端是否支持。 */
  public static boolean requestAtlasTeleport(AtlasPackets.TeleportRequest request) {
    final var listener = Minecraft.getInstance().getConnection();
    if (listener == null || !NetworkRegistry.hasChannel(listener.getConnection(),
        ConnectionProtocol.PLAY, AtlasPackets.TeleportRequest.TYPE.id())) {
      return false;
    }
    ClientPacketDistributor.sendToServer(request);
    return true;
  }

  public static void requestAtlasCoverage(AtlasPackets.CoverageRequest request) { ClientPacketDistributor.sendToServer(request); }

    private static void handleRawPathRequest(RawPathDebugPayloads.Request payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) return;
            ServerLevel level = player.level();
            if (!player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                player.sendOverlayMessage(Component.translatable("debug.roadweaver.raw_paths.denied"));
                return;
            }
            if (!level.dimension().identifier().equals(payload.dimension())) return;
            int x = player.getBlockX(), z = player.getBlockZ();
            CompletableFuture.supplyAsync(() -> new RawPathDebugPayloads.Response(
                            payload.sequence(), level.dimension().identifier(), RawPathDebugService.enabled(),
                            RawPathDebugService.nearby(level, x, z)),
                    ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.MAP))
                    .thenAccept(reply -> level.getServer().execute(() -> {
                        if (!player.isRemoved() && player.level() == level) PacketDistributor.sendToPlayer(player, reply);
                    }));
        });
    }

    private static void handleRawPathResponse(RawPathDebugPayloads.Response payload, IPayloadContext context) {
        context.enqueueWork(() -> RawPathDebugOverlay.accept(payload));
    }

    public static void requestRawPathDebug(int requestSeq, Identifier dimensionId) {
        ClientPacketDistributor.sendToServer(new RawPathDebugPayloads.Request(requestSeq, dimensionId));
    }

    public static void syncMapAccess(ServerPlayer player) {
        if (player != null) {
            PacketDistributor.sendToPlayer(player, new AtlasPackets.Access(MapAccessService.canOpenMap(player)));
        }
    }
}

