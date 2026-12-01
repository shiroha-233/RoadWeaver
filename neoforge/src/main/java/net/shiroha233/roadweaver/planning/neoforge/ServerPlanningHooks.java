/* 文件职责：注册 NeoForge 服务端生命周期、维度卸载与 Tick 钩子。 */
package net.shiroha233.roadweaver.planning.neoforge;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.shiroha233.roadweaver.config.structure.StructureDiscoveryService;
import net.shiroha233.roadweaver.generation.IdleRoadGenerationService;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.map.atlas.AtlasWorld;
import net.shiroha233.roadweaver.generation.RoadGenerationService;
import net.shiroha233.roadweaver.lifecycle.CacheManager;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.worldgen.road.decoration.text.SignTextService;

public final class ServerPlanningHooks {
  private static int tick;

  private ServerPlanningHooks() {}

  public static void register(IEventBus modEventBus) {
    NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onServerAboutToStart);
    NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onServerStarted);
    NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onServerTick);
    NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onServerStopping);
    NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onLevelUnload);
    NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onChunkLoad);
  }

  /**
   * Marks every chunk that becomes a full chunk, so queued sign text is written even when no player
   * stands in it, including chunks whose queue entries were saved to disk before a restart.
   */
  private static void onChunkLoad(ChunkEvent.Load event) {
    if (event.getLevel() instanceof ServerLevel level) {
      SignTextService.onChunkReady(level, event.getChunk().getPos());
    }
  }

  private static void onServerAboutToStart(ServerAboutToStartEvent event) {
    // 出生点规划早于 ServerStartedEvent，不能在规划完成后销毁共享采样器。
    tick = 0;
    CacheManager.onServerStarting();
    ThreadPoolManager.onServerStarted(event.getServer());
  }

  private static void onServerStarted(ServerStartedEvent event) {
    IdleRoadGenerationService.onServerStarted();

    ServerLevel overworld = event.getServer().getLevel(Level.OVERWORLD);
    if (overworld == null) {
      return;
    }

    AtlasWorld.start(overworld);
    StructureDiscoveryService.discoverFromLevel(overworld);
    RoadPlanningService.resumePending(overworld);
    RoadGenerationService.onServerStarted();

    if (event.getServer().isDedicatedServer()) {
      if (InitialGenManager.shouldRunInitialGeneration(overworld)) {
        RoadPlanningService.initialPlanAsync(overworld);
      }
      return;
    }

    if (InitialGenManager.shouldRunInitialGeneration(overworld)) {
      InitialGenManager.begin(overworld);
      InitialGenManager.blockUntilDone(overworld);
    }
  }

  private static void onServerTick(ServerTickEvent.Post event) {
    var server = event.getServer();
    if ((tick++ % 20) == 0) {
      for (ServerPlayer player : server.getPlayerList().getPlayers()) {
        if (!Level.OVERWORLD.equals(player.level().dimension())) {
          continue;
        }
        SignTextService.onChunkReady(player.level(), player.chunkPosition());
        RoadPlanningService.planAroundPlayer(player);
        IdleRoadGenerationService.tickPlayer(player);
      }
    }

    ServerLevel overworld = server.getLevel(Level.OVERWORLD);
    if (overworld != null) {
      IdleRoadGenerationService.tick(overworld);
      RoadGenerationService.tick(overworld);
      AtlasWorld.tick(overworld);
      SignTextService.tick(overworld);
    }
  }

  private static void onServerStopping(ServerStoppingEvent event) {
    AtlasWorld.close(event.getServer().overworld());
    ThreadPoolManager.onServerStopping();
    RoadGenerationService.onServerStopping();
    RoadPlanningService.resetAll();
    CacheManager.onServerStopping(event.getServer().getAllLevels());
    SignTextService.clearPending();
    tick = 0;
  }

  private static void onLevelUnload(LevelEvent.Unload event) {
    if (event.getLevel() instanceof ServerLevel level) {
      CacheManager.onDimensionUnload(level);
    }
  }
}
