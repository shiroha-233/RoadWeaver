package net.shiroha233.roadweaver.terrain.prediction;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.gson.JsonElement;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.shiroha233.roadweaver.api.SeedTerrainExtensions;
import net.shiroha233.roadweaver.api.SeedTerrainExtensions.DensityAdapter;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprint;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;

/** 将生成器和数据包引用的实际噪声、密度函数与群系参数纳入缓存身份。 */
final class PredictionFingerprint {
  static final int VERSION = 4;

  static WorldgenFingerprint create(ServerLevel level) {
    return create(WorldgenFingerprintService.forLevel(level), level.registryAccess(),
        level.getChunkSource().getGenerator(), VERSION);
  }

  static SeedTerrainService.CacheIdentity identity(ServerLevel level) {
    var generator = level.getChunkSource().getGenerator();
    var provider = SeedTerrainExtensions.generator(level).orElse(null);
    var adapters = new LinkedHashSet<DensityAdapter>();
    boolean opaque = false;
    boolean vanillaPicker = true;
    if (generator instanceof NoiseBasedChunkGenerator noise && provider == null) {
      var picker = SeedTerrainPredictor.fluidPicker(noise);
      vanillaPicker = SeedTerrainPredictor.isVanillaPicker(noise, picker);
      if (!vanillaPicker && SeedTerrainPredictor.lavaLevel(noise, picker).isEmpty()) {
        return sessionOnly(false);
      }
      class VisitDensity implements DfRewriteRule {
        private final IdentityHashMap<DensityFunction, Boolean> seen = new IdentityHashMap<>();
        private boolean opaque;

        @Override
        public DensityFunction rewrite(DensityFunction node) {
          if (seen.put(node, Boolean.TRUE) == null) {
            var adapter = SeedTerrainExtensions.density(node);
            adapter.ifPresent(adapters::add);
            opaque |= adapter.isEmpty() && !SeedDensitySupport.isNative(node);
            node.rewriteChildren(this);
          }
          return node;
        }
      }
      var visitor = new VisitDensity();
      var settings = noise.generatorSettings().value();
      visitor.rewrite(settings.noiseRouter().finalDensity());
      settings.aquifers().ifPresent(aquifer -> {
        visitor.rewrite(aquifer.surfaceLevel());
        visitor.rewrite(aquifer.barrierNoise());
        visitor.rewrite(aquifer.exclusion());
        visitor.rewrite(aquifer.fluidLevelFloodednessNoise());
        visitor.rewrite(aquifer.fluidLevelSpreadNoise());
        visitor.rewrite(aquifer.lavaNoise());
      });
      opaque = visitor.opaque;
    } else if (provider == null && generator.getClass() != FlatLevelSource.class) {
      return sessionOnly(false);
    }
    boolean parallel = (provider == null || provider.supportsParallelQueries())
        && adapters.stream().allMatch(DensityAdapter::supportsParallelQueries);
    if (opaque || !vanillaPicker) {
      return sessionOnly(parallel);
    }
    var fingerprint = create(level);
    if (provider == null && adapters.isEmpty()) {
      return new SeedTerrainService.CacheIdentity(fingerprint, true, true);
    }
    var hash = Hashing.sha256().newHasher();
    put(hash, fingerprint.namespace());
    if (provider != null) {
      put(hash, provider.getClass().getName());
      put(hash, provider.version());
      var stamp = provider.configurationFingerprint(level);
      if (stamp.isEmpty()) {
        return sessionOnly(parallel);
      }
      put(hash, stamp.get());
    }
    for (var adapter : adapters) {
      put(hash, adapter.getClass().getName());
      put(hash, adapter.version());
      var stamp = adapter.configurationFingerprint(level);
      if (stamp.isEmpty()) {
        return sessionOnly(parallel);
      }
      put(hash, stamp.get());
    }
    var extended = new WorldgenFingerprint(
        hash.hash().toString(), VERSION, fingerprint.dataVersion());
    return new SeedTerrainService.CacheIdentity(extended, true, parallel);
  }

  static SeedTerrainService.CacheIdentity sessionOnly(boolean parallel) {
    return new SeedTerrainService.CacheIdentity(
        new WorldgenFingerprint(UUID.randomUUID().toString(), VERSION, 0), false, parallel);
  }

  static WorldgenFingerprint create(WorldgenFingerprint base, HolderLookup.Provider access,
      ChunkGenerator generator, int version) {
    Hasher hash = Hashing.sha256().newHasher();
    put(hash, "roadweaver:seed_prediction:" + version);
    if (version >= 3) {
      put(hash, "dhturbo:fa3d3c74:surface_grid");
    }
    put(hash, base.namespace());
    var ops = access.createSerializationContext(JsonOps.INSTANCE);
    put(hash, ChunkGenerator.CODEC.encodeStart(ops, generator).getOrThrow().toString());
    registry(hash, access.lookupOrThrow(Registries.DENSITY_FUNCTION), DensityFunction.CODEC, ops);
    registry(hash, access.lookupOrThrow(Registries.NOISE), NormalNoise.DIRECT_CODEC, ops);
    registry(hash, access.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
        MultiNoiseBiomeSourceParameterList.DIRECT_CODEC, ops);
    generator.getBiomeSource().possibleBiomes().stream()
        .map(holder -> holder.unwrapKey().orElseThrow().identifier().toString())
        .sorted().forEach(key -> put(hash, key));
    return new WorldgenFingerprint(hash.hash().toString(), version, base.dataVersion());
  }

  private static <T> void registry(Hasher hash, HolderLookup.RegistryLookup<T> registry,
      Codec<T> codec, DynamicOps<JsonElement> ops) {
    registry.listElements().sorted(Comparator.comparing(holder -> holder.key().identifier()))
        .forEach(holder -> {
          put(hash, holder.key().identifier().toString());
          put(hash, codec.encodeStart(ops, holder.value()).getOrThrow().toString());
        });
  }

  private static void put(Hasher hash, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    hash.putInt(bytes.length).putBytes(bytes);
  }

  private PredictionFingerprint() {}
}

