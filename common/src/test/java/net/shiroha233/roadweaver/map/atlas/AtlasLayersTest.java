package net.shiroha233.roadweaver.map.atlas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.persistence.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkKey;
import net.shiroha233.roadweaver.util.PlanningUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AtlasLayersTest {
  @BeforeAll
  static void bootstrap() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
  }

  @Test void publicPredictionsAndPrivateEndpointsUseTheSameExplorationRule() {
    long manual = PlanningUtils.pos2dKey(new BlockPos(-17, 94, 35));
    long predicted = PlanningUtils.pos2dKey(new BlockPos(500, 0, 35));
    long unknown = PlanningUtils.pos2dKey(new BlockPos(501, 0, 35));
    var sources = Map.of(manual, StructureFileStorage.SOURCE_MANUAL,
        predicted, StructureFileStorage.SOURCE_PREDICTED);
    var explorer = new AtlasLayers.Visibility(sources, (x, z) -> x == -2 && z == 2);
    var other = new AtlasLayers.Visibility(sources, (x, z) -> x == 31 && z == 2);
    assertTrue(explorer.endpoint(manual));
    assertFalse(other.endpoint(manual));
    assertTrue(explorer.endpoint(predicted));
    assertTrue(other.endpoint(predicted));
    assertFalse(explorer.endpoint(unknown));
  }

  @Test void legacyRoadsRequireExplorationAlongTheirWholeFootprint() {
    long explored = RoadChunkKey.pack(-2, 2);
    long privateChunk = RoadChunkKey.pack(-1, 2);
    var road = new RoadData(3, 0, List.of(), List.of(), List.of(), List.of(), List.of(),
        RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    var onlyFirst = new AtlasLayers.Visibility(Map.of(), (x, z) -> x == -2 && z == 2);
    var both = new AtlasLayers.Visibility(Map.of(), (x, z) -> x >= -2 && x <= -1 && z == 2);
    assertFalse(onlyFirst.legacy(road, List.of(explored, privateChunk)));
    assertTrue(both.legacy(road, List.of(explored, privateChunk)));
  }

  @Test void storedManualHeightAndRealZeroSurviveTheLegacyFallback() {
    var pos = new BlockPos(-30, 0, -8);
    var tile = new AtlasTile(AtlasTile.Key.at(pos.getX(), pos.getZ()));
    tile.set(tile.columnAt(pos.getX(), pos.getZ()), 63, 66, 0, AtlasTile.GRID, 4);
    var zero = new StructureInfo(pos, "test", true);
    var high = new StructureInfo(pos.above(108), "test", true);
    var gson = new Gson();
    assertEquals(zero, gson.fromJson(gson.toJson(zero), StructureInfo.class));
    var json = StructureInfo.CODEC.encodeStart(JsonOps.INSTANCE, high).getOrThrow();
    assertEquals(high, StructureInfo.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
    var legacy = StructureInfo.CODEC.parse(JsonOps.INSTANCE,
        JsonParser.parseString("{\"pos\":[-30,0,-8],\"structure_id\":\"test\"}")).getOrThrow();
    assertEquals(0, AtlasLayers.markerHeight(tile, zero, true));
    assertEquals(108, AtlasLayers.markerHeight(tile, high, true));
    assertEquals(66, AtlasLayers.markerHeight(tile, legacy, true));
    assertEquals(66, AtlasLayers.markerHeight(tile, legacy, false));
  }
}

