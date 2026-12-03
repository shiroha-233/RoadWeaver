package net.shiroha233.roadweaver.terrain.prediction;

import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongConsumer;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.ExperimentalRoadConfig.SeedSamplingBackend;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprint;
import net.shiroha233.roadweaver.terrain.opencl.OpenCLRuntime;
import net.shiroha233.roadweaver.util.FileStoragePathResolver;

/** 主世界的逐柱种子预测服务，按世界生命周期隔离缓存和工作线程。 */
public final class SeedTerrainService {
  private static final Map<ServerLevel, SeedTerrainService> LEVELS = new IdentityHashMap<>();
  private static final Map<ServerLevel, WorldgenFingerprint> FINGERPRINTS = new IdentityHashMap<>();
  final SeedTerrainPredictor predictor;
  final PredictionStore store;
  private final WorldgenFingerprint fingerprint;

  private SeedTerrainService(ServerLevel level) {
    if (!Level.OVERWORLD.equals(level.dimension())
        || !(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator noise)) {
      throw new IllegalArgumentException("Seed prediction requires a noise-based Overworld");
    }
    var performance = ConfigService.get().performance();
    predictor = new SeedTerrainPredictor(
        noise, level.getChunkSource().getGeneratorState().randomState(), level,
        () -> usesGpu(ConfigService.get()));
    fingerprint = fingerprintFor(level);
    Path directory = FileStoragePathResolver.categoryRoot(level, "seed_terrain")
        .resolve(fingerprint.namespace());
    int processors = Runtime.getRuntime().availableProcessors();
    int workers = predictor.usesBoundedSampling()
        ? Math.min(performance.initialGenerationThreads(), processors)
        : Math.clamp(processors / 2, 1, 8);
    store = new PredictionStore(directory, fingerprint.namespace(), predictor.palette.size(),
        predictor::predict, workers);
  }

  /** 在已启用种子预测的客户端或服务端提前识别 OpenCL 设备。 */
  public static void prewarmConfiguredGpu() {
    var config = ConfigService.get();
    if (config.experimental().enabled() && usesGpu(config)) {
      OpenCLRuntime.prewarmAccurateGpu();
    }
  }

  private static boolean usesGpu(ModConfig config) {
    return config.experimental().seedSamplingBackend(config.performance())
        == SeedSamplingBackend.OPENCL;
  }

  public static synchronized SeedTerrainService forLevel(ServerLevel level) {
    return LEVELS.computeIfAbsent(level, SeedTerrainService::new);
  }

  public static synchronized WorldgenFingerprint fingerprintFor(ServerLevel level) {
    return FINGERPRINTS.computeIfAbsent(level, PredictionFingerprint::create);
  }

  public static synchronized void clear(ServerLevel level) {
    var service = LEVELS.remove(level);
    if (service != null) {
      service.close();
    }
    FINGERPRINTS.remove(level);
  }

  public static synchronized void clearAll() {
    LEVELS.values().forEach(SeedTerrainService::close);
    LEVELS.clear();
    FINGERPRINTS.clear();
  }

  public WorldgenFingerprint fingerprint() {
    return fingerprint;
  }

  /** 返回当前种子采样使用的 OpenCL 设备，CPU 采样返回空字符串。 */
  public String deviceName() {
    return predictor.deviceName();
  }

  /** 返回世界当前配置是否选用 OpenCL 种子采样。 */
  public boolean requestsOpenCl() {
    return usesGpu(ConfigService.get());
  }

  private void close() {
    store.close();
    predictor.close();
  }

  public CompletableFuture<Void> prepare(int minX, int minZ, int maxX, int maxZ,
                                         LongConsumer completedColumns) {
    return store.prepare(minX, minZ, maxX, maxZ, completedColumns);
  }

  public PredictedTerrainField field(int minX, int minZ, int maxX, int maxZ) {
    return new PredictedTerrainField(this, minX, minZ, maxX, maxZ, false);
  }

  public PredictedTerrainField cachedField(int minX, int minZ, int maxX, int maxZ) {
    return new PredictedTerrainField(this, minX, minZ, maxX, maxZ, true);
  }

  public boolean hasCachedTerrain(int minX, int minZ, int maxX, int maxZ) {
    store.indexExistingTiles();
    return store.hasAnyTile(minX >> 8, minZ >> 8, maxX >> 8, maxZ >> 8);
  }

  /** 返回指定预测源瓦片的会话版本，地图刷新无需解码瓦片。 */
  public long cachedRevision(int minTileX, int minTileZ, int maxTileX, int maxTileZ) {
    return store.cachedRevision(minTileX, minTileZ, maxTileX, maxTileZ);
  }

  public long coverageVersion() {
    store.indexExistingTiles();
    return store.coverageVersion();
  }

  public boolean hasMissingTerrain(int minX, int minZ, int maxX, int maxZ) {
    store.indexExistingTiles();
    return store.hasMissingTile(minX >> 8, minZ >> 8, maxX >> 8, maxZ >> 8);
  }

  public CompletableFuture<Void> prepareMissing(int minX, int minZ, int maxX, int maxZ) {
    store.indexExistingTiles();
    return store.prepare(minX, minZ, maxX, maxZ, ignored -> {}, true);
  }

  public Column column(int x, int z) {
    PredictedTile tile = store.tile(x >> 8, z >> 8);
    return column(tile, x, z);
  }

  private Column column(PredictedTile tile, int x, int z) {
    int floor = tile.ground(x, z);
    boolean wet = predictor.hasFluid && floor < predictor.sea;
    return new Column(floor, wet ? predictor.sea : floor, wet,
        predictor.palette.get(tile.biome(x, z)));
  }

  /** 按局部 Z 行、X 列排列的区块快照。 */
  public List<Column> chunk(int chunkX, int chunkZ) {
    Column[] columns = new Column[256];
    int x = chunkX * 16;
    int z = chunkZ * 16;
    PredictedTile tile = store.tile(x >> 8, z >> 8);
    for (int i = 0; i < columns.length; i++) {
      columns[i] = column(tile, x + i % 16, z + i / 16);
    }
    return List.of(columns);
  }

  public record Column(int ground, int surface, boolean wet, Holder<Biome> biome) {}
}

