package net.shiroha233.roadweaver.planning.pipeline;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig.PathfindingAlgorithm;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.Pathfinder;
import net.shiroha233.roadweaver.pathfinding.impl.PathfinderFactory;
import net.shiroha233.roadweaver.pathfinding.impl.PredictedAStarPathfinder;
import net.shiroha233.roadweaver.terrain.TerrainSamplingCache;
import net.shiroha233.roadweaver.terrain.api.PathTerrainField;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper.snapToGrid;

final class RawPathSearch {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private RawPathSearch() {}

    static List<BlockPos> find(ServerLevel level,
                               StructureConnection connection,
                               PathfindingCostConfig config,
                               TerrainSamplingCache cache,
                               PathTerrainField terrain) {
        return find(level, connection, config, cache, terrain, false, false);
    }

    static List<BlockPos> findPredicted(ServerLevel level, StructureConnection connection,
                                       PathfindingCostConfig config, TerrainSamplingCache cache,
                                       PathTerrainField terrain, boolean initial) {
        return find(level, connection, config, cache, terrain, true, initial);
    }

    private static List<BlockPos> find(ServerLevel level, StructureConnection connection,
                                       PathfindingCostConfig config, TerrainSamplingCache cache,
                                       PathTerrainField terrain, boolean predicted, boolean initial) {
        int step = config.effectiveAStarStep();
        int startX = snapToGrid(connection.from().getX(), step);
        int startZ = snapToGrid(connection.from().getZ(), step);
        int endX = snapToGrid(connection.to().getX(), step);
        int endZ = snapToGrid(connection.to().getZ(), step);
        long started = System.nanoTime();
        if (!terrain.contains(startX, startZ) || !terrain.contains(endX, endZ)) {
            if (predicted) logPrediction(connection, config, started, 0, "outside_bounds");
            return null;
        }
        BlockPos start = new BlockPos(startX, terrain.height(startX, startZ), startZ);
        BlockPos end = new BlockPos(endX, terrain.height(endX, endZ), endZ);
        if (predicted && config.pathfindingAlgorithm() == PathfindingAlgorithm.ASTAR_BASIC) {
            int duty = initial ? 100 : ConfigService.get().performance().threadDutyCycle();
            var result = PredictedAStarPathfinder.find(start, end, terrain, config, duty);
            logPrediction(connection, config, started, result.expanded(), result.outcome());
            return result.path();
        }
        Pathfinder pathfinder = PathfinderFactory.create(config.pathfindingAlgorithm());
        PathResult result = pathfinder.findRawPath(start, end, level, config.aStarMaxSteps(), cache, terrain, config);
        boolean found = result.success() && result.hasRawPath();
        if (predicted) logPrediction(connection, config, started, "untracked", found ? "found" : "not_found");
        return found ? result.rawPath() : null;
    }

    private static void logPrediction(StructureConnection connection, PathfindingCostConfig config,
                                      long started, Object expanded, String outcome) {
        LOGGER.info("种子地形寻路 {} → {} algorithm={} step={} budget={} expanded={} timeMs={} outcome={}",
                connection.from(), connection.to(), config.pathfindingAlgorithm(), config.effectiveAStarStep(),
                config.aStarMaxSteps(), expanded, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), outcome);
    }
}
