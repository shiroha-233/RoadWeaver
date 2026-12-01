/* 文件职责：注册 Fabric 服务端生命周期与 Tick 钩子。 */
package net.shiroha233.roadweaver.planning.fabric;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.structure.StructureDiscoveryService;
import net.shiroha233.roadweaver.generation.IdleRoadGenerationService;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.map.atlas.AtlasWorld;
import net.shiroha233.roadweaver.generation.RoadGenerationService;
import net.shiroha233.roadweaver.lifecycle.CacheManager;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.worldgen.road.decoration.text.SignTextService;

/** Fabric 服务端规划钩子 */
public final class ServerPlanningHooks {
  private ServerPlanningHooks() {}

  private static int tick;

  public static void register() {
    // 出生点规划发生在 SERVER_STARTED 之前，必须提前初始化共享缓存与工作池。
    ServerLifecycleEvents.SERVER_STARTING.register(
        server -> {
          CacheManager.onServerStarting();
          ThreadPoolManager.onServerStarted(server);
        });
    ServerLifecycleEvents.SERVER_STARTED.register(
        server -> {
          IdleRoadGenerationService.onServerStarted();

          ServerLevel level = server.getLevel(net.minecraft.world.level.Level.OVERWORLD);
          if (level == null) return;

          AtlasWorld.start(level);
          StructureDiscoveryService.discoverFromLevel(level);
          RoadPlanningService.resumePending(level);

          boolean dedicated = server.isDedicatedServer();
          if (dedicated) {
            RoadGenerationService.onServerStarted();
            if (InitialGenManager.shouldRunInitialGeneration(level)) {
              RoadPlanningService.initialPlanAsync(level);
            }
            return;
          }

          if (InitialGenManager.shouldRunInitialGeneration(level)) {
            RoadGenerationService.onServerStarted();
            InitialGenManager.begin(level);
            InitialGenManager.blockUntilDone(level);
          } else {
            RoadGenerationService.onServerStarted();
          }
        });

    ServerChunkEvents.CHUNK_LOAD.register(
        (level, chunk, newChunk) -> SignTextService.onChunkReady(level, chunk.getPos()));

    ServerTickEvents.END_SERVER_TICK.register(
        server -> {
          if ((tick++ % 20) == 0) {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
              if (Level.OVERWORLD.equals(p.level().dimension())) {
                SignTextService.onChunkReady(p.level(), p.chunkPosition());
                RoadPlanningService.planAroundPlayer(p);
                IdleRoadGenerationService.tickPlayer(p);
              }
            }
          }

          ServerLevel level = server.getLevel(Level.OVERWORLD);
          if (level != null) {
            IdleRoadGenerationService.tick(level);
            RoadGenerationService.tick(level);
            AtlasWorld.tick(level);
            SignTextService.tick(level);
          }
        });

    ServerLifecycleEvents.SERVER_STOPPING.register(
        server -> {
          AtlasWorld.close(server.overworld());
          ThreadPoolManager.onServerStopping();
          RoadGenerationService.onServerStopping();
          RoadPlanningService.resetAll();
          CacheManager.onServerStopping(server.getAllLevels());
          SignTextService.clearPending();
        });

    ServerLevelEvents.UNLOAD.register((server, level) -> CacheManager.onDimensionUnload(level));
  }
}
