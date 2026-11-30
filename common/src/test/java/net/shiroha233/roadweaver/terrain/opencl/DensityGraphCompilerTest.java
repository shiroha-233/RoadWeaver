package net.shiroha233.roadweaver.terrain.opencl;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DensityGraphCompilerTest {
  @BeforeAll
  static void bootstrap() {
    WorldgenTestSupport.bootstrap();
  }

  @Test
  void compilesVanilla263GraphsForDifferentSeedsAndPresets() {
    var registries = VanillaRegistries.createWorldLookup();
    for (var preset :
        java.util.List.of(
            NoiseGeneratorSettings.OVERWORLD,
            NoiseGeneratorSettings.AMPLIFIED,
            NoiseGeneratorSettings.LARGE_BIOMES,
            NoiseGeneratorSettings.NETHER,
            NoiseGeneratorSettings.END)) {
      var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(preset).value();
      for (long seed : new long[] {0, -1729, Long.MAX_VALUE}) {
        var state = RandomState.create(registries.lookupOrThrow(Registries.NOISE), seed, settings);
        assertTrue(
            new DensityGraphCompiler(state)
                .compile(settings.noiseRouter().chunkSurfaceLevel())
                .contains("__kernel void sample"));
        assertTrue(
            new DensityGraphCompiler(state)
                .compile(settings.noiseRouter().finalDensity())
                .contains("__kernel void sample"));
        try (var lattice =
            OpenCLInterpolatedDensitySampler.tryCompile(
                state, settings.noiseRouter().finalDensity())) {
          assertNotNull(lattice, "Shared lattice required for " + preset);
        }
      }
    }
  }
}
