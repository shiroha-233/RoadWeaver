package net.shiroha233.roadweaver.pathfinding.impl;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.terrain.api.PathTerrainField;

/** Basic A* for predicted terrain with lazily allocated grid pages and a primitive open queue. */
public final class PredictedAStarPathfinder {
    private static final int PAGE_BITS = 4;
    private static final int PAGE_SIZE = 1 << PAGE_BITS;
    private static final int PAGE_MASK = PAGE_SIZE - 1;
    private static final int CLOSED = -1;
    private static final int BIOME_BASE_COST = 12;
    private static final double HEURISTIC_EPSILON = 0.2;
    private static final int[][] NEIGHBORS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    public record Result(List<BlockPos> path, int expanded, String outcome) {}

    private PredictedAStarPathfinder() {}

    public static Result find(BlockPos start, BlockPos end, PathTerrainField terrain,
                              PathfindingCostConfig costs, int duty) {
        int step = costs.effectiveAStarStep();
        int startX = start.getX() / step;
        int startZ = start.getZ() / step;
        long startKey = key(startX, startZ);
        var pages = new Long2ObjectOpenHashMap<Page>();
        var queuedCells = new LongArrayList();
        var priorities = new DoubleArrayList();
        var open = new IntHeapPriorityQueue((a, b) ->
                Double.compare(priorities.getDouble(a), priorities.getDouble(b)));
        Page first = page(pages, startX, startZ);
        int firstIndex = index(startX, startZ);
        first.height[firstIndex] = start.getY();
        first.queueEntry[firstIndex] = 1;
        queuedCells.add(startKey);
        priorities.add(heuristic(start.getX(), start.getZ(), end, costs));
        open.enqueue(0);

        double dx = (double) end.getX() - start.getX();
        double dz = (double) end.getZ() - start.getZ();
        double length = Math.hypot(dx, dz);
        double lineConstant = (double) end.getX() * start.getZ() - (double) end.getZ() * start.getX();
        double deviationScale = length == 0 ? 0 : costs.deviationWeight() / (length * step);
        int expanded = 0;
        int maxSteps = Math.max(1, costs.aStarMaxSteps());
        ThrottleHelper.resetThrottle();
        try {
            while (!open.isEmpty() && expanded < maxSteps) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("Predicted road search interrupted");
                }
                int entry = open.dequeueInt();
                long cell = queuedCells.getLong(entry);
                int gx = (int) (cell >> 32);
                int gz = (int) cell;
                Page current = page(pages, gx, gz);
                int index = index(gx, gz);
                if (current.queueEntry[index] != entry + 1) continue;

                expanded++;
                if ((expanded & 255) == 0) ThrottleHelper.throttle(duty);
                if (Math.abs(gx * step - end.getX()) + Math.abs(gz * step - end.getZ()) < 2 * step) {
                    return new Result(reconstruct(pages, startKey, cell, step), expanded, "found");
                }
                current.queueEntry[index] = CLOSED;
                int currentHeight = current.height[index];
                double currentCost = current.cost[index];
                for (int[] neighbor : NEIGHBORS) {
                    int nx = gx + neighbor[0];
                    int nz = gz + neighbor[1];
                    int x = nx * step;
                    int z = nz * step;
                    if (!terrain.contains(x, z)) continue;
                    Page next = page(pages, nx, nz);
                    int nextIndex = index(nx, nz);
                    int previousEntry = next.queueEntry[nextIndex];
                    if (previousEntry == CLOSED) continue;

                    if (previousEntry == 0) {
                        var sample = terrain.sampleBundle(x, z);
                        next.height[nextIndex] = sample.height();
                        int stability = PathfindingHelper.calculateTerrainStability(terrain, x, z, sample.height(), step);
                        next.penalty[nextIndex] = (sample.waterBiome() ? BIOME_BASE_COST * costs.biomeWeight() : 0.0)
                                + stability * costs.stabilityWeight()
                                + (sample.columnWater() ? sample.waterDepth() * costs.waterDepthWeight() : 0)
                                + (terrain.isNearWater(x, z, step) ? costs.nearWaterCost() : 0)
                                + Math.abs(dz * x - dx * z + lineConstant) * deviationScale;
                    }
                    double stepCost = neighbor[0] != 0 && neighbor[1] != 0
                            ? costs.diagStepCost() : costs.orthoStepCost();
                    double total = currentCost + stepCost + Math.abs(next.height[nextIndex] - currentHeight)
                            * costs.elevationWeight() + next.penalty[nextIndex];
                    if (previousEntry != 0 && total >= next.cost[nextIndex]) continue;
                    next.cost[nextIndex] = total;
                    next.parent[nextIndex] = cell;
                    int newEntry = priorities.size();
                    next.queueEntry[nextIndex] = newEntry + 1;
                    queuedCells.add(key(nx, nz));
                    priorities.add(total + (1 + HEURISTIC_EPSILON) * heuristic(x, z, end, costs));
                    open.enqueue(newEntry);
                }
            }
            return new Result(List.of(), expanded, expanded >= maxSteps ? "budget" : "unreachable");
        } finally {
            ThrottleHelper.clearThrottle();
        }
    }

    private static double heuristic(int x, int z, BlockPos end, PathfindingCostConfig costs) {
        int dx = Math.abs(x - end.getX());
        int dz = Math.abs(z - end.getZ());
        return (dx + dz - 0.6 * Math.min(dx, dz)) * costs.heuristicWeight();
    }

    private static List<BlockPos> reconstruct(Long2ObjectOpenHashMap<Page> pages, long start,
                                              long cell, int step) {
        List<BlockPos> path = new ArrayList<>();
        while (true) {
            int gx = (int) (cell >> 32);
            int gz = (int) cell;
            Page page = page(pages, gx, gz);
            int index = index(gx, gz);
            path.add(new BlockPos(gx * step, page.height[index], gz * step));
            if (cell == start) break;
            cell = page.parent[index];
        }
        Collections.reverse(path);
        return path;
    }

    private static Page page(Long2ObjectOpenHashMap<Page> pages, int x, int z) {
        return pages.computeIfAbsent(key(x >> PAGE_BITS, z >> PAGE_BITS), ignored -> new Page());
    }

    private static int index(int x, int z) {
        return ((z & PAGE_MASK) << PAGE_BITS) | (x & PAGE_MASK);
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | Integer.toUnsignedLong(z);
    }

    private static final class Page {
        final int[] queueEntry = new int[PAGE_SIZE * PAGE_SIZE];
        final int[] height = new int[queueEntry.length];
        final double[] cost = new double[queueEntry.length];
        final double[] penalty = new double[queueEntry.length];
        final long[] parent = new long[queueEntry.length];
    }
}
