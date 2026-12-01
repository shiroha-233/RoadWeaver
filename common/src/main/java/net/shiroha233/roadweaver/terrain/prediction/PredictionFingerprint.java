package net.shiroha233.roadweaver.terrain.prediction;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.gson.JsonElement;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprint;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;

/** 将生成器和数据包引用的实际噪声、密度函数与群系参数纳入缓存身份。 */
final class PredictionFingerprint {
  static final int VERSION = 3;

  static WorldgenFingerprint create(ServerLevel level) {
    return create(WorldgenFingerprintService.forLevel(level), level.registryAccess(),
        level.getChunkSource().getGenerator(), VERSION);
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
