package net.shiroha233.roadweaver.client.atlas;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.resources.Identifier;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 将原版结构标识映射到地图图集的缩略图。 */
final class AtlasStructureIcons {
  private static final Identifier PLACE = sprite("place");
  private static final Map<String, Identifier> SPRITES = sprites();

  private static Identifier sprite(String name) {
    return Identifier.fromNamespaceAndPath("roadweaver", "atlas/structures/" + name);
  }

  private static Map<String, Identifier> sprites() {
    Map<String, Identifier> sprites = new HashMap<>();
    for (String name : new String[] {
        "ancient_city", "bastion_remnant", "buried_treasure", "desert_pyramid", "end_city",
        "fortress", "igloo", "jungle_pyramid", "mansion", "monument", "nether_fossil",
        "ocean_ruin_cold", "ocean_ruin_warm", "pillager_outpost", "stronghold", "swamp_hut",
        "trail_ruins", "trial_chambers", "village_desert", "village_savanna", "village_snowy",
        "village_taiga"
    }) {
      add(sprites, name);
    }
    add(sprites, "village_plains", "village");
    add(sprites, "mineshaft", "mineshaft_mesa");
    add(sprites, "shipwreck", "shipwreck_beached");
    add(sprites, "ruined_portal", "ruined_portal_desert", "ruined_portal_jungle",
        "ruined_portal_mountain", "ruined_portal_nether", "ruined_portal_ocean",
        "ruined_portal_swamp");
    Identifier camp = sprite("abandoned_camp");
    for (String biome : new String[] {
        "bamboo_jungle", "birch_forest", "cherry_grove", "dappled_forest", "flower_forest",
        "forest", "meadow", "old_growth_birch_forest", "old_growth_pine_taiga",
        "old_growth_spruce_taiga", "pale_garden", "savanna", "snowy_taiga", "sparse_jungle",
        "swamp", "taiga", "windswept_forest", "wooded_badlands"
    }) {
      bind(sprites, "abandoned_camp_" + biome, camp);
    }
    return Map.copyOf(sprites);
  }

  private static void add(Map<String, Identifier> sprites, String name, String... aliases) {
    Identifier sprite = sprite(name);
    bind(sprites, name, sprite);
    for (String alias : aliases) {
      bind(sprites, alias, sprite);
    }
  }

  private static void bind(Map<String, Identifier> sprites, String name, Identifier sprite) {
    sprites.put("minecraft:" + name, sprite);
    sprites.put(name, sprite);
  }

  static Identifier get(AtlasTile.Marker marker) {
    if (marker.name() == null || "manual".equals(marker.status())) {
      return PLACE;
    }
    return SPRITES.getOrDefault(marker.name(), PLACE);
  }

  private AtlasStructureIcons() {}
}

