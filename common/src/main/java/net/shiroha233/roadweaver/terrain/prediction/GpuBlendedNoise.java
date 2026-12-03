package net.shiroha233.roadweaver.terrain.prediction;

import com.mojang.serialization.MapCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Interval;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;

/** 从瓦片的插值格读取混合噪声，网格外坐标交给原版采样器。 */
record GpuBlendedNoise(BlendedNoise input) implements DensityFunction {
  static final ContextKey<DensitySampler> SAMPLES =
      new ContextKey<>(Identifier.fromNamespaceAndPath("roadweaver", "seed_blended_noise"));

  @Override
  public DensitySampler compileSampler(CompileContext context) {
    return new ContextBoundSampler(SAMPLES, input.compileSampler(context));
  }

  @Override
  public DensityFunction rewriteChildren(DfRewriteRule rule) {
    return this;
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
    throw new UnsupportedOperationException("Seed blended noise");
  }

  record Lookup(DensityVolume geometry, float[] values, DensitySampler cpu)
      implements DensitySampler {
    @Override
    public float sampleValue(SamplerContext context, int x, int y, int z) {
      int dx = x - geometry.minBlockX();
      int dy = y - geometry.minBlockY();
      int dz = z - geometry.minBlockZ();
      int width = geometry.stepBlockX();
      int height = geometry.stepBlockY();
      if (dx >= 0 && x <= geometry.maxBlockX() && dy >= 0 && y <= geometry.maxBlockY()
          && dz >= 0 && z <= geometry.maxBlockZ()
          && dx % width == 0 && dz % width == 0 && dy % height == 0) {
        return values[geometry.indexUnchecked(dx / width, dy / height, dz / width)];
      }
      return cpu.sampleValue(context, x, y, z);
    }

    @Override
    public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
      for (int z = 0; z < volume.sizeZ(); z++) {
        for (int x = 0; x < volume.sizeX(); x++) {
          for (int y = 0; y < volume.sizeY(); y++) {
            output.set(volume.indexUnchecked(x, y, z),
                sampleValue(context, volume.blockX(x), volume.blockY(y), volume.blockZ(z)));
          }
        }
      }
    }
  }
}

