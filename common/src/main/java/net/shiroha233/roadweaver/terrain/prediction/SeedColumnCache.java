package net.shiroha233.roadweaver.terrain.prediction;

import com.mojang.serialization.MapCodec;
import java.util.Arrays;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Interval;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/** 跨高度复用插值格中只依赖水平坐标的密度计算。 */
record SeedColumnCache(DensityFunction input, int slot) implements DensityFunction {
  static final ContextKey<Table> TABLE =
      new ContextKey<>(Identifier.fromNamespaceAndPath("roadweaver", "seed_columns"));

  @Override
  public DensitySampler compileSampler(CompileContext context) {
    return new Sampler(input.compileSampler(context), slot);
  }

  @Override
  public DensityFunction rewriteChildren(DfRewriteRule rule) {
    var replacement = rule.rewrite(input);
    return replacement == input ? this : new SeedColumnCache(replacement, slot);
  }

  @Override
  public Interval range() {
    return input.range();
  }

  @Override
  public int domainAxes() {
    return input.domainAxes();
  }

  @Override
  public MapCodec<? extends DensityFunction> codec() {
    throw new UnsupportedOperationException("Seed column cache");
  }

  private record Sampler(DensitySampler source, int slot) implements DensitySampler {
    @Override
    public float sampleValue(SamplerContext context, int x, int y, int z) {
      var table = context.getField(TABLE);
      int offset = table == null ? -1 : table.index(x, z);
      if (offset < 0) {
        return source.sampleValue(context, x, y, z);
      }
      float[] values = table.values(slot);
      float value = values[offset];
      if (Float.isNaN(value)) {
        value = source.sampleValue(context, x, y, z);
        values[offset] = value;
      }
      return value;
    }

    @Override
    public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
      for (int z = 0; z < volume.sizeZ(); z++) {
        for (int x = 0; x < volume.sizeX(); x++) {
          float value =
              sampleValue(context, volume.blockX(x), volume.minBlockY(), volume.blockZ(z));
          output.setRange(volume.indexUnchecked(x, 0, z), volume.sizeY(), value);
        }
      }
    }
  }

  static final class Table {
    private final DensityVolume grid;
    private final float[][] columns;

    Table(DensityVolume grid, int slots) {
      this.grid = grid;
      columns = new float[slots][];
    }

    int index(int x, int z) {
      int dx = x - grid.minBlockX();
      int dz = z - grid.minBlockZ();
      int step = grid.stepBlockX();
      if (dx < 0 || dz < 0 || x > grid.maxBlockX() || z > grid.maxBlockZ()
          || dx % step != 0 || dz % step != 0) {
        return -1;
      }
      return dz / step * grid.sizeX() + dx / step;
    }

    float[] values(int slot) {
      var values = columns[slot];
      if (values == null) {
        values = new float[grid.sizeX() * grid.sizeZ()];
        Arrays.fill(values, Float.NaN);
        columns[slot] = values;
      }
      return values;
    }
  }
}

