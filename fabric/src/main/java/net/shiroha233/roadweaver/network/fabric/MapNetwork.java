package net.shiroha233.roadweaver.network.fabric;

import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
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

  private static boolean registered;

  private static synchronized void registerTypes() {
    if (registered) { return; }
    PayloadTypeRegistry.serverboundPlay().register(AtlasPackets.Request.TYPE, AtlasPackets.Request.CODEC);
    PayloadTypeRegistry.serverboundPlay()
        .register(AtlasPackets.Cancel.TYPE, AtlasPackets.Cancel.CODEC);
    PayloadTypeRegistry.clientboundPlay().register(AtlasPackets.Part.TYPE, AtlasPackets.Part.CODEC);
    PayloadTypeRegistry.serverboundPlay().register(AtlasPackets.CoverageRequest.TYPE, AtlasPackets.CoverageRequest.CODEC);
    PayloadTypeRegistry.clientboundPlay().register(AtlasPackets.Coverage.TYPE, AtlasPackets.Coverage.CODEC);
    PayloadTypeRegistry.clientboundPlay().register(AtlasPackets.Access.TYPE, AtlasPackets.Access.CODEC);
    PayloadTypeRegistry.serverboundPlay().register(
        AtlasPackets.TeleportRequest.TYPE, AtlasPackets.TeleportRequest.CODEC);
    PayloadTypeRegistry.clientboundPlay().register(
        AtlasPackets.TeleportResult.TYPE, AtlasPackets.TeleportResult.CODEC);
    PayloadTypeRegistry.serverboundPlay().register(RawPathDebugPayloads.REQUEST, RawPathDebugPayloads.Request.CODEC);
    PayloadTypeRegistry.clientboundPlay().register(RawPathDebugPayloads.RESPONSE, RawPathDebugPayloads.Response.CODEC);
    registered = true;
  }

  public static void registerServerReceivers() {
    registerTypes();
    registerRawPathRequest();
    ServerPlayNetworking.registerGlobalReceiver(AtlasPackets.Request.TYPE, (p, ctx) ->
        ctx.server().execute(() -> AtlasRequests.accept(ctx.player(), p,
            reply -> ServerPlayNetworking.send(ctx.player(), reply))));
    ServerPlayNetworking.registerGlobalReceiver(AtlasPackets.Cancel.TYPE, (p, ctx) ->
        ctx.server().execute(() -> AtlasRequests.cancel(ctx.player(), p)));
    ServerPlayNetworking.registerGlobalReceiver(AtlasPackets.CoverageRequest.TYPE, (p, ctx) ->
        ctx.server().execute(() -> AtlasRequests.acceptCoverage(ctx.player(), p,
            reply -> ServerPlayNetworking.send(ctx.player(), reply))));
    ServerPlayNetworking.registerGlobalReceiver(AtlasPackets.TeleportRequest.TYPE, (p, ctx) ->
        ctx.server().execute(() -> {
          final ServerPlayer player = ctx.player();
          if (ServerPlayNetworking.canSend(player, AtlasPackets.TeleportResult.TYPE)) {
            AtlasTeleports.accept(player, p, reply -> ServerPlayNetworking.send(player, reply));
          }
        }));
  }

  public static void registerClientReceivers() {
    registerTypes();
    ClientPlayNetworking.registerGlobalReceiver(AtlasPackets.Part.TYPE, (p, ctx) ->
        ctx.client().execute(() -> AtlasScreen.receive(p)));
    ClientPlayNetworking.registerGlobalReceiver(AtlasPackets.Coverage.TYPE, (p, ctx) ->
        ctx.client().execute(() -> AtlasScreen.receive(p)));
    ClientPlayNetworking.registerGlobalReceiver(AtlasPackets.Access.TYPE, (p, ctx) ->
        ctx.client().execute(() -> ClientMapAccessGuard.applyServerState(p.allowed())));
    ClientPlayNetworking.registerGlobalReceiver(AtlasPackets.TeleportResult.TYPE, (p, ctx) ->
        ctx.client().execute(() -> AtlasScreen.receive(p)));
    ClientPlayNetworking.registerGlobalReceiver(RawPathDebugPayloads.RESPONSE, (p, ctx) ->
        ctx.client().execute(() -> RawPathDebugOverlay.accept(p)));
  }

  public static void requestAtlas(AtlasPackets.Request request) { ClientPlayNetworking.send(request); }

  /** 将取消通知发给当前服务端。 */
  public static void cancelAtlas(AtlasPackets.Cancel request) {
    if (ClientPlayNetworking.canSend(AtlasPackets.Cancel.TYPE)) {
      ClientPlayNetworking.send(request);
    }
  }

  /** 发送结构传送请求并报告当前服务端是否支持。 */
  public static boolean requestAtlasTeleport(AtlasPackets.TeleportRequest request) {
    if (!ClientPlayNetworking.canSend(AtlasPackets.TeleportRequest.TYPE)) {
      return false;
    }
    ClientPlayNetworking.send(request);
    return true;
  }

  public static void requestAtlasCoverage(AtlasPackets.CoverageRequest request) { ClientPlayNetworking.send(request); }

    private static void registerRawPathRequest() {
        ServerPlayNetworking.registerGlobalReceiver(RawPathDebugPayloads.REQUEST, (payload, context) -> {
            ServerPlayer player = context.player();
            var level = player.level();
            if (!player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                context.server().execute(() -> player.sendOverlayMessage(Component.translatable("debug.roadweaver.raw_paths.denied")));
                return;
            }
            if (!level.dimension().identifier().equals(payload.dimension())) return;
            int x = player.getBlockX(), z = player.getBlockZ();
            CompletableFuture.supplyAsync(() -> new RawPathDebugPayloads.Response(
                            payload.sequence(), level.dimension().identifier(), RawPathDebugService.enabled(),
                            RawPathDebugService.nearby(level, x, z)),
                    ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.MAP))
                    .thenAccept(reply -> context.server().execute(() -> {
                        if (!player.isRemoved() && player.level() == level) ServerPlayNetworking.send(player, reply);
                    }));
        });
    }

    public static void requestRawPathDebug(int requestSeq, Identifier dimensionId) {
        ClientPlayNetworking.send(new RawPathDebugPayloads.Request(requestSeq, dimensionId));
    }

    public static void syncMapAccess(ServerPlayer player) {
        if (player != null) {
            ServerPlayNetworking.send(player, new AtlasPackets.Access(MapAccessService.canOpenMap(player)));
        }
    }
}

