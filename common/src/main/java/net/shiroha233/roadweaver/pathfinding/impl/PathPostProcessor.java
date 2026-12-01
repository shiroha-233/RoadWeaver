package net.shiroha233.roadweaver.pathfinding.impl;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.terrain.AccurateHeightSampler;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightSample;
import net.shiroha233.roadweaver.terrain.AccuratePathHeightResolver;
import net.shiroha233.roadweaver.terrain.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.impl.SplineHelper.CurveMode;
import net.shiroha233.roadweaver.pathfinding.impl.SplineHelper.Vec2d;
import net.shiroha233.roadweaver.terrain.api.PathTerrainField;
import net.shiroha233.roadweaver.terrain.prediction.PredictedTerrainField;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper.isWaterLike;
import static net.shiroha233.roadweaver.pathfinding.impl.SplineHelper.catmullRomBezierCasteljau;
import static net.shiroha233.roadweaver.pathfinding.impl.SplineHelper.catmullRomSpline;
import static net.shiroha233.roadweaver.pathfinding.impl.SplineHelper.distToSegmentSq;
import static net.shiroha233.roadweaver.pathfinding.impl.SplineHelper.lerp2d;

/**
 * 路径后处理器
 */
public final class PathPostProcessor {
    private PathPostProcessor() {}

    public static List<RoadSegmentPlacement> process(List<BlockPos> rawPath, int width,
                                                     ServerLevel level, TerrainSamplingCache cache,
                                                     int bridgeMinWaterDepth) {
        return process(rawPath, width, level, cache, bridgeMinWaterDepth, CurveMode.CATMULL_ROM, null);
    }

    public static List<RoadSegmentPlacement> process(List<BlockPos> rawPath, int width,
                                                     ServerLevel level, TerrainSamplingCache cache,
                                                     int bridgeMinWaterDepth,
                                                     AccurateHeightSampler accurate) {
        return process(rawPath, width, level, cache, null, bridgeMinWaterDepth, CurveMode.CATMULL_ROM, accurate);
    }

    public static List<RoadSegmentPlacement> process(List<BlockPos> rawPath, int width,
                                                     ServerLevel level, TerrainSamplingCache cache,
                                                     int bridgeMinWaterDepth,
                                                     CurveMode curveMode,
                                                     AccurateHeightSampler accurate) {
        return process(rawPath, width, level, cache, null, bridgeMinWaterDepth, curveMode, accurate);
    }

    public static List<RoadSegmentPlacement> process(List<BlockPos> rawPath, int width,
                                                     ServerLevel level, TerrainSamplingCache cache,
                                                     PathTerrainField terrain,
                                                     int bridgeMinWaterDepth,
                                                     CurveMode curveMode,
                                                     AccurateHeightSampler accurate) {
        if (rawPath == null || rawPath.size() < 2) return new ArrayList<>();

        int[] rawTargetY = new int[rawPath.size()];
        for (int i = 0; i < rawPath.size(); i++) {
            rawTargetY[i] = rawPath.get(i).getY();
        }

        AccurateHeightSampler sampler = accurate != null || terrain instanceof PredictedTerrainField
                ? accurate
                : (cache != null ? cache.getAccurateSampler(level) : AccurateHeightSampler.create(level));

        List<BlockPos> simplified = simplifyPath(rawPath);
        boolean[] bridgeMask = detectBridgeMask(simplified, level, cache, terrain, bridgeMinWaterDepth, sampler);
        List<BlockPos> straightened = straightenBridgeRuns(simplified, bridgeMask);
        List<BlockPos> controlPoints = straightened;
        for (int pass = 0; pass < RoadConstants.ROAD_RELAX_PASSES; pass++) {
            controlPoints = relaxPathSkippingBridge(controlPoints, bridgeMask);
        }
        if (controlPoints.size() < 2) return new ArrayList<>();

        List<Vec2d> splinePoints = generateSplinePoints(controlPoints, bridgeMask, curveMode);
        List<Double> centerDists = new ArrayList<>();
        List<BlockPos> centers = extractCenters(splinePoints, rawPath, rawTargetY, centerDists);
        centers = AccuratePathHeightResolver.resolve(centers,
                terrain instanceof PredictedTerrainField ? terrain : null, sampler);
        return rasterizeSegments(splinePoints, centers, centerDists, width);
    }

    private static List<Vec2d> generateSplinePoints(List<BlockPos> controlPoints,
                                                      boolean[] bridgeMask, CurveMode curveMode) {
        List<BlockPos> ext = new ArrayList<>();
        ext.add(controlPoints.get(0));
        ext.addAll(controlPoints);
        ext.add(controlPoints.get(controlPoints.size() - 1));

        List<Vec2d> splinePoints = new ArrayList<>();
        for (int i = 0; i < controlPoints.size() - 1; i++) {
            BlockPos p0 = ext.get(i), p1 = ext.get(i + 1), p2 = ext.get(i + 2), p3 = ext.get(i + 3);
            double dist = Math.sqrt(p1.distSqr(p2));
            int steps = Math.max(1, (int) Math.ceil(dist * 4.0));
            boolean bridgeSeg = (i < bridgeMask.length - 1) && (bridgeMask[i] || bridgeMask[i + 1]);

            for (int s = 0; s < steps; s++) {
                double t = (double) s / steps;
                Vec2d pt;
                if (bridgeSeg) {
                    pt = lerp2d(p1.getX(), p1.getZ(), p2.getX(), p2.getZ(), t);
                } else if (curveMode == CurveMode.BEZIER_CASTELJAU) {
                    pt = catmullRomBezierCasteljau(p0.getX(), p0.getZ(), p1.getX(), p1.getZ(),
                            p2.getX(), p2.getZ(), p3.getX(), p3.getZ(), t);
                } else {
                    pt = catmullRomSpline(p0.getX(), p0.getZ(), p1.getX(), p1.getZ(),
                            p2.getX(), p2.getZ(), p3.getX(), p3.getZ(), t);
                }
                splinePoints.add(pt);
            }
        }
        BlockPos last = controlPoints.get(controlPoints.size() - 1);
        splinePoints.add(new Vec2d(last.getX(), last.getZ()));
        return splinePoints;
    }

    private static BlockPos boundedRelaxation(BlockPos prev, BlockPos curr, BlockPos next) {
        double x = ((double) prev.getX() + curr.getX() * 2.0 + next.getX()) / 4;
        double z = ((double) prev.getZ() + curr.getZ() * 2.0 + next.getZ()) / 4;
        double distance = Math.hypot(x - curr.getX(), z - curr.getZ());
        double scale = distance > 1.0 ? 1.0 / distance : 1.0;
        return new BlockPos((int) Math.round(curr.getX() + (x - curr.getX()) * scale), curr.getY(),
                (int) Math.round(curr.getZ() + (z - curr.getZ()) * scale));
    }

    private static List<BlockPos> extractCenters(List<Vec2d> splinePoints,
                                                  List<BlockPos> rawPath, int[] rawTargetY,
                                                  List<Double> outCenterDists) {
        List<BlockPos> centers = new ArrayList<>();
        double currentDist = 0;
        double nextCenterDist = 0;

        for (int i = 0; i < splinePoints.size(); i++) {
            Vec2d p = splinePoints.get(i);
            if (i > 0) currentDist += p.dist(splinePoints.get(i - 1));

            if (currentDist >= nextCenterDist || i == splinePoints.size() - 1) {
                int cx = (int) Math.round(p.x());
                int cz = (int) Math.round(p.z());
                int y = interpolateY(cx, cz, rawPath, rawTargetY);
                BlockPos centerPos = new BlockPos(cx, y, cz);
                if (centers.isEmpty() || !centers.get(centers.size() - 1).equals(centerPos)) {
                    centers.add(centerPos);
                    outCenterDists.add(currentDist);
                    nextCenterDist = currentDist + 1.0;
                }
            }
        }
        return centers;
    }

    private static int interpolateY(int cx, int cz, List<BlockPos> rawPath, int[] rawTargetY) {
        double bestDistSq = Double.MAX_VALUE;
        double bestT = 0;
        int bestSeg = 0;

        for (int i = 0; i < rawPath.size() - 1; i++) {
            BlockPos a = rawPath.get(i);
            BlockPos b = rawPath.get(i + 1);
            double ax = a.getX(), az = a.getZ();
            double dx = b.getX() - ax, dz = b.getZ() - az;
            double lenSq = dx * dx + dz * dz;
            double t = (lenSq < 1e-9) ? 0.0
                    : Math.max(0.0, Math.min(1.0, ((cx - ax) * dx + (cz - az) * dz) / lenSq));
            double projX = ax + t * dx, projZ = az + t * dz;
            double dSq = (cx - projX) * (cx - projX) + (cz - projZ) * (cz - projZ);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestT = t;
                bestSeg = i;
            }
        }
        int y0 = rawTargetY[bestSeg];
        int y1 = rawTargetY[Math.min(bestSeg + 1, rawTargetY.length - 1)];
        return (int) Math.round(y0 + (y1 - y0) * bestT);
    }

    private static List<RoadSegmentPlacement> rasterizeSegments(List<Vec2d> splinePoints,
                                                                 List<BlockPos> centers,
                                                                 List<Double> centerDists,
                                                                 int width) {
        Map<Integer, Set<BlockPos>> segmentedBlocks = new HashMap<>();
        for (int i = 0; i < centers.size(); i++) segmentedBlocks.put(i, new HashSet<>());

        double halfWidth = width / 2.0;
        double halfWidthSq = halfWidth * halfWidth;
        double pathDist = 0;
        int currentCenterIdx = 0;

        for (int i = 0; i < splinePoints.size() - 1; i++) {
            Vec2d pStart = splinePoints.get(i), pEnd = splinePoints.get(i + 1);
            pathDist += pStart.dist(pEnd);
            while (currentCenterIdx < centerDists.size() - 1 && centerDists.get(currentCenterIdx + 1) < pathDist) {
                currentCenterIdx++;
            }

            int minX = (int) Math.floor(Math.min(pStart.x(), pEnd.x()) - halfWidth - 1);
            int maxX = (int) Math.ceil(Math.max(pStart.x(), pEnd.x()) + halfWidth + 1);
            int minZ = (int) Math.floor(Math.min(pStart.z(), pEnd.z()) - halfWidth - 1);
            int maxZ = (int) Math.ceil(Math.max(pStart.z(), pEnd.z()) + halfWidth + 1);

            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (distToSegmentSq(x, z, pStart, pEnd) <= halfWidthSq) {
                        assignToNearestCenter(x, z, centers, currentCenterIdx, segmentedBlocks);
                    }
                }
            }
        }

        List<RoadSegmentPlacement> out = new ArrayList<>();
        for (int i = 0; i < centers.size(); i++) {
            BlockPos center = centers.get(i);
            Set<BlockPos> blocks = segmentedBlocks.get(i);
            if (blocks.isEmpty()) blocks.add(new BlockPos(center.getX(), 0, center.getZ()));
            out.add(new RoadSegmentPlacement(center, new ArrayList<>(blocks)));
        }
        return out;
    }

    private static void assignToNearestCenter(int x, int z, List<BlockPos> centers,
                                               int hint, Map<Integer, Set<BlockPos>> segmentedBlocks) {
        int bestIdx = hint;
        double bestDistSq = Double.MAX_VALUE;
        int searchStart = Math.max(0, hint - 20);
        int searchEnd = Math.min(centers.size() - 2, hint + 20);

        for (int seg = searchStart; seg <= searchEnd; seg++) {
            BlockPos a = centers.get(seg), b = centers.get(seg + 1);
            double ax = a.getX(), az = a.getZ(), dx = b.getX() - ax, dz = b.getZ() - az;
            double lenSq = dx * dx + dz * dz;
            double t = (lenSq < 1e-9) ? 0.0
                    : Math.max(0.0, Math.min(1.0, ((x - ax) * dx + (z - az) * dz) / lenSq));
            double projX = ax + t * dx, projZ = az + t * dz;
            double dSq = (x - projX) * (x - projX) + (z - projZ) * (z - projZ);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestIdx = (t < 0.5) ? seg : Math.min(seg + 1, centers.size() - 1);
            }
        }
        segmentedBlocks.get(bestIdx).add(new BlockPos(x, 0, z));
    }

    static List<BlockPos> simplifyPath(List<BlockPos> nodes) {
        if (nodes.size() < 3) return new ArrayList<>(nodes);
        List<BlockPos> simplified = new ArrayList<>();
        simplified.add(nodes.get(0));
        for (int i = 1; i < nodes.size() - 1; i++) {
            BlockPos prev = simplified.get(simplified.size() - 1);
            BlockPos curr = nodes.get(i);
            BlockPos next = nodes.get(i + 1);
            long dx1 = (long) curr.getX() - prev.getX(), dz1 = (long) curr.getZ() - prev.getZ();
            long dx2 = (long) next.getX() - curr.getX(), dz2 = (long) next.getZ() - curr.getZ();
            if (Math.abs(dx1 * dz2 - dz1 * dx2) > 16) simplified.add(curr);
        }
        simplified.add(nodes.get(nodes.size() - 1));
        return simplified;
    }

    static boolean[] detectBridgeMask(List<BlockPos> nodes, ServerLevel level,
                                      TerrainSamplingCache cache, PathTerrainField terrain,
                                      int bridgeMinWaterDepth,
                                      AccurateHeightSampler sampler) {
        int n = nodes.size();
        boolean[] mask = new boolean[n];
        List<BlockPos> missing = new ArrayList<>();
        for (BlockPos node : nodes) {
            if (terrain == null || !terrain.suppliesSurface(node.getX(), node.getZ())) {
                missing.add(node);
            }
        }
        Map<Long, AccurateHeightSample> samples = missing.isEmpty() ? Map.of() : sampler.samplePositions(missing);
        for (int i = 0; i < n; i++) {
            BlockPos p = nodes.get(i);
            if (terrain != null && terrain.suppliesSurface(p.getX(), p.getZ())) {
                mask[i] = terrain.isBridgeWater(p.getX(), p.getZ(), bridgeMinWaterDepth);
                continue;
            }
            int sea = level.getSeaLevel();
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(p.getX(), p.getZ()));
            int oceanFloor = sample != null ? sample.oceanFloorWg() : sampler.oceanFloorWg(p.getX(), p.getZ());
            int surfaceY = sample != null ? sample.worldSurfaceWg() : sampler.worldSurfaceWg(p.getX(), p.getZ());
            boolean biomeWater = isWaterLike(cache, p.getX(), p.getZ(), level) && oceanFloor < sea;
            boolean heightWater = (surfaceY <= sea + 1) && (oceanFloor < surfaceY - 1);
            int waterDepth = (biomeWater || heightWater) ? Math.max(0, sea - oceanFloor) : 0;
            mask[i] = waterDepth >= Math.max(1, bridgeMinWaterDepth);
        }
        return mask;
    }

    static List<BlockPos> straightenBridgeRuns(List<BlockPos> nodes, boolean[] bridgeMask) {
        if (nodes == null || nodes.size() < 3 || bridgeMask == null || bridgeMask.length != nodes.size()) {
            return nodes;
        }
        int n = nodes.size();
        List<BlockPos> out = new ArrayList<>(nodes);
        int i = 0;
        while (i < n) {
            if (!bridgeMask[i]) { i++; continue; }
            int runStart = i;
            while (i < n && bridgeMask[i]) i++;
            int runEnd = i - 1;
            int entryIdx = Math.max(0, runStart - 1);
            int exitIdx = Math.min(n - 1, runEnd + 1);
            if (exitIdx <= entryIdx) continue;
            BlockPos a = nodes.get(entryIdx), b = nodes.get(exitIdx);
            int ax = a.getX(), az = a.getZ(), dx = b.getX() - ax, dz = b.getZ() - az;
            for (int k = runStart; k <= runEnd; k++) {
                double t = Math.max(0.0, Math.min(1.0, (k - entryIdx) / (double) (exitIdx - entryIdx)));
                out.set(k, new BlockPos((int) Math.round(ax + dx * t), out.get(k).getY(),
                        (int) Math.round(az + dz * t)));
            }
        }
        return out;
    }

    static List<BlockPos> relaxPath(List<BlockPos> nodes) {
        if (nodes.size() < 3) return new ArrayList<>(nodes);
        List<BlockPos> relaxed = new ArrayList<>();
        relaxed.add(nodes.get(0));
        for (int i = 1; i < nodes.size() - 1; i++) {
            BlockPos prev = nodes.get(i - 1), curr = nodes.get(i), next = nodes.get(i + 1);
            relaxed.add(boundedRelaxation(prev, curr, next));
        }
        relaxed.add(nodes.get(nodes.size() - 1));
        return relaxed;
    }

    static List<BlockPos> relaxPathSkippingBridge(List<BlockPos> nodes, boolean[] bridgeMask) {
        if (nodes.size() < 3) return new ArrayList<>(nodes);
        boolean hasBridge = false;
        if (bridgeMask != null) {
            for (boolean b : bridgeMask) { if (b) { hasBridge = true; break; } }
        }
        if (!hasBridge) return relaxPath(nodes);

        List<BlockPos> relaxed = new ArrayList<>();
        relaxed.add(nodes.get(0));
        for (int i = 1; i < nodes.size() - 1; i++) {
            boolean isBridge = i < bridgeMask.length && bridgeMask[i];
            boolean nearBridge = (i - 1 >= 0 && i - 1 < bridgeMask.length && bridgeMask[i - 1])
                    || (i + 1 < bridgeMask.length && bridgeMask[i + 1]);
            if (isBridge || nearBridge) {
                relaxed.add(nodes.get(i));
                continue;
            }
            BlockPos prev = nodes.get(i - 1), curr = nodes.get(i), next = nodes.get(i + 1);
            relaxed.add(boundedRelaxation(prev, curr, next));
        }
        relaxed.add(nodes.get(nodes.size() - 1));
        return relaxed;
    }
}
