package net.shiroha233.roadweaver.terrain.opencl;

import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.tags.TagLoader;

/** Heightmap predicates in 26.3 require data pack tags, in addition to registry bootstrap. */
final class WorldgenTestSupport {
  private static boolean ready;

  static synchronized void bootstrap() {
    if (ready) {
      return;
    }
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    try (var resources =
        new net.minecraft.server.packs.resources.MultiPackResourceManager(
            net.minecraft.server.packs.PackType.SERVER_DATA,
            java.util.List.of(ServerPacksSource.createVanillaPackSource().fullResources()))) {
      TagLoader.loadTagsForExistingRegistries(
              resources, RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY))
          .forEach(tags -> tags.apply());
    }
    ready = true;
  }
}
