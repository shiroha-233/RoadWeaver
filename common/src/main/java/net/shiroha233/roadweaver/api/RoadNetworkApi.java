package net.shiroha233.roadweaver.api;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.RoadTaskSettings;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.persistence.ConnectionListUpdater;
import net.shiroha233.roadweaver.generation.RoadGenerationService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.StructureFileStorage;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;

import java.util.List;
import java.util.Optional;

public final class RoadNetworkApi {
    private RoadNetworkApi() {
    }

    public static void registerStructureEndpoint(ServerLevel level, BlockPos pos) {
        registerStructureEndpoint(level, pos, null, false);
    }

    public static void registerStructureEndpoint(ServerLevel level, BlockPos pos, boolean autoConnect) {
        registerStructureEndpoint(level, pos, null, autoConnect);
    }

    public static void registerStructureEndpoint(ServerLevel level, BlockPos pos, String structureId,
            boolean autoConnect) {
        if (level == null || pos == null || !Level.OVERWORLD.equals(level.dimension()))
            return;
        WorldDataProvider.getInstance().getStructureLocations(level);
        String id = (structureId != null && !structureId.isEmpty()) ? structureId : "unknown";
        StructureFileStorage.addStructures(
                level,
                List.of(new StructureInfo(pos.immutable(), id, true)),
                StructureFileStorage.SOURCE_MANUAL
        );
    }

    public static void ensureConnection(ServerLevel level, BlockPos from, BlockPos to) {
        ensureConnection(level, from, to, false);
    }

    public static void ensureConnection(ServerLevel level, BlockPos from, BlockPos to, boolean generateImmediately) {
        if (level == null || from == null || to == null || !Level.OVERWORLD.equals(level.dimension()))
            return;
        if (from.equals(to))
            return;

        WorldDataProvider.getInstance().getStructureLocations(level);
        StructureFileStorage.addStructures(
                level,
                List.of(
                        new StructureInfo(from.immutable(), "unknown", true),
                        new StructureInfo(to.immutable(), "unknown", true)
                ),
                StructureFileStorage.SOURCE_MANUAL
        );

        RoadTaskSettings settings = RoadTaskSettings.capture(ConfigService.get());
        ConnectionListUpdater.update(level, all -> {
            for (StructureConnection c : all) {
                if (sameEdge(c, from, to)) return Optional.empty();
            }
            StructureConnection connection = new StructureConnection(from, to, ConnectionStatus.PLANNED, settings);
            all.add(connection);
            return Optional.of(connection);
        });

        if (generateImmediately) {
            StructureConnection connection = new StructureConnection(from, to);
            StructureConnection claimed = ConnectionListUpdater.transition(level, connection,
                    ConnectionStatus.GENERATING, ConnectionStatus.PLANNED, ConnectionStatus.FAILED);
            if (claimed == null) return;
            long epoch = ThreadPoolManager.currentEpoch();
            boolean success = RoadGenerationService.generateTask(level, claimed);
            if (!ThreadPoolManager.isEpoch(epoch)) return;
            ConnectionStatus finalStatus = success ? ConnectionStatus.COMPLETED
                    : ConnectionStatus.FAILED;
            ConnectionListUpdater.transition(level, claimed, finalStatus, ConnectionStatus.GENERATING);
        }
    }

    public static void planRegion(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension()))
            return;
        RoadPlanningService.planRectAsync(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    private static boolean sameEdge(StructureConnection c, BlockPos a, BlockPos b) {
        BlockPos af = c.from();
        BlockPos at = c.to();
        return (af.equals(a) && at.equals(b)) || (af.equals(b) && at.equals(a));
    }
}
