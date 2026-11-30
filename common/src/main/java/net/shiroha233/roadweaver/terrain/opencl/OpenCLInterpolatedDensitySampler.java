package net.shiroha233.roadweaver.terrain.opencl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import net.shiroha233.roadweaver.terrain.accurate.AccurateHeightSample;

final class OpenCLInterpolatedDensitySampler implements AutoCloseable {
  private final List<InterpolatedFunction> stages;
  private final Expression root;
  private final OpenCLDensitySampler sampler;

  private OpenCLInterpolatedDensitySampler(
      RandomState state, List<InterpolatedFunction> stages, Expression root) {
    this.stages = List.copyOf(stages);
    this.root = root;
    List<DensityFunction> inputs = stages.stream().map(InterpolatedFunction::input).toList();
    this.sampler =
        new OpenCLDensitySampler(new DensityGraphCompiler(state).compile(inputs), inputs.size());
  }

  static OpenCLInterpolatedDensitySampler tryCompile(RandomState state, DensityFunction function) {
    Builder builder = new Builder();
    Expression root;
    try {
      root = builder.expression(function);
    } catch (UnsupportedOperationException e) {
      // Custom graphs keep the general point kernel when their residual operations are unsupported.
      return null;
    }
    return builder.stages.isEmpty()
        ? null
        : new OpenCLInterpolatedDensitySampler(state, builder.stages, root);
  }

  OpenCLDensitySampler.Batch sample(
      OpenCLRuntime runtime, List<BlockPos> columns, NoiseSettings noise) {
    Map<CellSize, Geometry> geometries = new HashMap<>();
    float[][] values = new float[stages.size()][];
    long kernelNanos = 0;
    for (int i = 0; i < stages.size(); i++) {
      InterpolatedFunction stage = stages.get(i);
      CellSize size = new CellSize(stage.cellSizeXz(), stage.cellSizeY());
      Geometry geometry =
          geometries.computeIfAbsent(size, key -> Geometry.create(columns, noise, key));
      var batch =
          sampler.sampleTimed(runtime, geometry.xyz(), OpenCLSubmissionPriority.ACCURATE, i);
      kernelNanos += batch.kernelNanos();
      values[i] = geometry.interpolate(batch.values(), columns, noise, size);
    }
    float[] density = new float[Math.multiplyExact(columns.size(), noise.height())];
    for (int i = 0; i < density.length; i++) {
      density[i] = root.sample(values, i);
    }
    return new OpenCLDensitySampler.Batch(density, kernelNanos);
  }

  @Override
  public void close() {
    sampler.close();
  }

  private interface Expression {
    float sample(float[][] values, int index);
  }

  private static final class Builder {
    private final List<InterpolatedFunction> stages = new ArrayList<>();
    private final IdentityHashMap<DensityFunction, Expression> expressions =
        new IdentityHashMap<>();

    private Expression expression(DensityFunction function) {
      Expression cached = expressions.get(function);
      if (cached != null) {
        return cached;
      }
      Expression result = compile(function);
      expressions.put(function, result);
      return result;
    }

    private Expression compile(DensityFunction function) {
      if (function instanceof DensityFunctions.HolderHolder n) {
        return expression(n.function().value());
      }
      if (function instanceof CacheFunction n) {
        return expression(n.input());
      }
      if (function instanceof BlendDensityFunction n) {
        return expression(n.input());
      }
      if (function instanceof ConstantFunction n) {
        return (v, i) -> n.value();
      }
      if (function instanceof SimpleDensityFunction n) {
        float value = n == SimpleDensityFunction.BLEND_ALPHA ? 1.0f : 0.0f;
        return (v, i) -> value;
      }
      if (function instanceof InterpolatedFunction n) {
        int stage = stages.size();
        stages.add(n);
        return (v, i) -> v[stage][i];
      }
      if (function instanceof BinaryFunction n) {
        Expression left = expression(n.left()), right = expression(n.right());
        return switch (n.type()) {
          case ADD -> (v, i) -> left.sample(v, i) + right.sample(v, i);
          case SUB -> (v, i) -> left.sample(v, i) - right.sample(v, i);
          case MUL -> (v, i) -> left.sample(v, i) * right.sample(v, i);
          case DIV -> (v, i) -> left.sample(v, i) / right.sample(v, i);
          case MIN -> (v, i) -> Math.min(left.sample(v, i), right.sample(v, i));
          case MAX -> (v, i) -> Math.max(left.sample(v, i), right.sample(v, i));
          default -> throw new UnsupportedOperationException("Residual binary " + n.type());
        };
      }
      if (function instanceof UnaryFunction n) {
        Expression input = expression(n.input());
        return switch (n.type()) {
          case ABS -> (v, i) -> Math.abs(input.sample(v, i));
          case NEGATE -> (v, i) -> -input.sample(v, i);
          case SQUARE ->
              (v, i) -> {
                float a = input.sample(v, i);
                return a * a;
              };
          case CUBE ->
              (v, i) -> {
                float a = input.sample(v, i);
                return a * a * a;
              };
          case SQUEEZE ->
              (v, i) -> {
                float a = Mth.clamp(input.sample(v, i), -1.0f, 1.0f);
                return a / 2.0f - a * a * a / 24.0f;
              };
          default -> throw new UnsupportedOperationException("Residual unary " + n.type());
        };
      }
      if (function instanceof ClampFunction n) {
        Expression input = expression(n.input());
        return (v, i) -> Mth.clamp(input.sample(v, i), n.min(), n.max());
      }
      if (function instanceof RangeChoiceFunction n) {
        Expression input = expression(n.input());
        Expression in = expression(n.whenInRange()), out = expression(n.whenOutOfRange());
        return (v, i) -> {
          float a = input.sample(v, i);
          return (a >= n.minInclusive() && a < n.maxExclusive() ? in : out).sample(v, i);
        };
      }
      throw new UnsupportedOperationException("Residual density " + function.getClass().getName());
    }
  }

  private record CellSize(int width, int height) {}

  private record Geometry(int[] xyz, int[] corners, int minY, int rows) {
    private static Geometry create(List<BlockPos> columns, NoiseSettings noise, CellSize size) {
      Map<Long, Integer> points = new LinkedHashMap<>();
      int[] corners = new int[columns.size() * 4];
      for (int c = 0; c < columns.size(); c++) {
        BlockPos p = columns.get(c);
        int x = Math.floorDiv(p.getX(), size.width()) * size.width();
        int z = Math.floorDiv(p.getZ(), size.width()) * size.width();
        for (int corner = 0; corner < 4; corner++) {
          long key =
              AccurateHeightSample.key(
                  x + (corner % 2) * size.width(), z + (corner / 2) * size.width());
          Integer index = points.get(key);
          if (index == null) {
            index = points.size();
            points.put(key, index);
          }
          corners[c * 4 + corner] = index;
        }
      }
      int minCellY = Math.floorDiv(noise.minY(), size.height());
      int maxCellY = Math.floorDiv(noise.minY() + noise.height() - 1, size.height()) + 1;
      int rows = maxCellY - minCellY + 1;
      int minY = minCellY * size.height();
      int[] xyz = new int[Math.multiplyExact(Math.multiplyExact(points.size(), rows), 3)];
      for (var point : points.entrySet()) {
        int x = (int) (point.getKey() >> 32);
        int z = (int) (long) point.getKey();
        for (int row = 0; row < rows; row++) {
          int i = (point.getValue() * rows + row) * 3;
          xyz[i] = x;
          xyz[i + 1] = minY + row * size.height();
          xyz[i + 2] = z;
        }
      }
      return new Geometry(xyz, corners, minY, rows);
    }

    private float[] interpolate(
        float[] lattice, List<BlockPos> columns, NoiseSettings noise, CellSize size) {
      float[] result = new float[columns.size() * noise.height()];
      float widthInv = 1.0f / size.width(), heightInv = 1.0f / size.height();
      for (int c = 0; c < columns.size(); c++) {
        BlockPos p = columns.get(c);
        float x = Math.floorMod(p.getX(), size.width()) * widthInv;
        float z = Math.floorMod(p.getZ(), size.width()) * widthInv;
        int a = corners[c * 4] * rows, b = corners[c * 4 + 1] * rows;
        int d = corners[c * 4 + 2] * rows, e = corners[c * 4 + 3] * rows;
        for (int row = 0; row < rows - 1; row++) {
          float low =
              Mth.lerp(
                  x,
                  Mth.lerp(z, lattice[a + row], lattice[d + row]),
                  Mth.lerp(z, lattice[b + row], lattice[e + row]));
          float high =
              Mth.lerp(
                  x,
                  Mth.lerp(z, lattice[a + row + 1], lattice[d + row + 1]),
                  Mth.lerp(z, lattice[b + row + 1], lattice[e + row + 1]));
          int cellY = minY + row * size.height();
          int fromY = Math.max(noise.minY(), cellY);
          int toY = Math.min(noise.minY() + noise.height(), cellY + size.height());
          // Match 26.3 sampleVolume's Z/X interpolation and repeated Y additions exactly.
          float step = (high - low) * heightInv;
          float value = low + step * (fromY - cellY);
          int index = c * noise.height() + fromY - noise.minY();
          for (int y = fromY; y < toY; y++) {
            result[index++] = value;
            value += step;
          }
        }
      }
      return result;
    }
  }
}
