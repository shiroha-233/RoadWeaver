package net.shiroha233.roadweaver.terrain.prediction;

import net.minecraft.core.Holder;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.terrain.api.PathTerrainField;

/** 单次搜索或绘图使用的地形视图，搜索有界，后处理可按需读取边界外地形。 */
public final class PredictedTerrainField implements PathTerrainField {
  private final SeedTerrainService service;
  private final int minX;
  private final int minZ;
  private final int maxX;
  private final int maxZ;
  private final boolean cachedOnly;
  private PredictedTile last;
  private int lastX = Integer.MIN_VALUE;
  private int lastZ;

  PredictedTerrainField(SeedTerrainService service, int minX, int minZ, int maxX, int maxZ,
                        boolean cachedOnly) {
    this.service = service;
    this.minX = minX;
    this.minZ = minZ;
    this.maxX = maxX;
    this.maxZ = maxZ;
    this.cachedOnly = cachedOnly;
  }

  private PredictedTile tile(int x, int z) {
    int tx = x >> 8;
    int tz = z >> 8;
    if (tx != lastX || tz != lastZ) {
      last = cachedOnly ? service.store.readExisting(tx, tz) : service.store.tile(tx, tz);
      lastX = tx;
      lastZ = tz;
    }
    return last;
  }

  @Override
  public boolean contains(int x, int z) {
    return x >= minX && x <= maxX && z >= minZ && z <= maxZ
        && (!cachedOnly || tile(x, z) != null);
  }

  @Override
  public boolean suppliesSurface(int x, int z) {
    return true;
  }

  @Override
  public int height(int x, int z) {
    return tile(x, z).surface(x, z, seaLevel(), service.predictor.hasFluid);
  }

  @Override
  public int oceanFloor(int x, int z) {
    return tile(x, z).ground(x, z);
  }

  @Override
  public boolean isColumnWater(int x, int z) {
    return tile(x, z).wet(x, z, seaLevel(), service.predictor.hasFluid);
  }

  @Override
  public int waterDepth(int x, int z) {
    return isColumnWater(x, z) ? height(x, z) - oceanFloor(x, z) : 0;
  }

  @Override
  public boolean isNearWater(int x, int z, int d) {
    return isColumnWater(x, z) || wetWithin(x - d, z) || wetWithin(x + d, z)
        || wetWithin(x, z - d) || wetWithin(x, z + d);
  }

  private boolean wetWithin(int x, int z) {
    return contains(x, z) && isColumnWater(x, z);
  }

  @Override
  public Holder<Biome> biome(int x, int z) {
    return service.predictor.palette.get(tile(x, z).biome(x, z));
  }

  @Override
  public SampleBundle sampleBundle(int x, int z) {
    var tile = tile(x, z);
    int floor = tile.ground(x, z);
    int sea = seaLevel();
    boolean wet = tile.wet(x, z, sea, service.predictor.hasFluid);
    int surface = tile.surface(x, z, sea, service.predictor.hasFluid);
    var biome = service.predictor.palette.get(tile.biome(x, z));
    boolean waterBiome = biome.is(BiomeTags.IS_RIVER) || biome.is(BiomeTags.IS_OCEAN)
        || biome.is(BiomeTags.IS_DEEP_OCEAN);
    return new SampleBundle(surface, floor, wet, waterBiome, wet ? surface - floor : 0);
  }

  @Override
  public int seaLevel() {
    return service.predictor.sea;
  }

  @Override
  public int step() {
    return 1;
  }
}
