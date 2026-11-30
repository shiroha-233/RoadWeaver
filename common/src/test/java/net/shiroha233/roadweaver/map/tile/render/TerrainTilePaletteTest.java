package net.shiroha233.roadweaver.map.tile.render;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TerrainTilePaletteTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    @AfterEach
    void resetCache() throws Exception {
        Field mutex = field("BIOME_CATEGORY_MUTEX");
        synchronized (mutex.get(null)) {
            field("BIOME_CATEGORY_CACHE").set(null, Map.of());
        }
    }

    @Test
    void independentWorldsShareOnlyResourceKeys() throws Exception {
        String[] paths = {"snow", "badlands", "desert", "plains"};
        int[] colors = {0xFFE9EEF2, 0xFFC6784A, 0xFFD5C089, 0xFF6B9B52};
        for (int world = 0; world < 3; world++) {
            HolderOwner<Biome> owner = new HolderOwner<>() {};
            for (int i = 0; i < paths.length; i++) {
                assertEquals(colors[i], color(holder(owner, paths[i]), 64));
            }
            Map<?, ?> snapshot = cache();
            assertEquals(paths.length, snapshot.size(), "cache must not grow with each world's holders");
            for (String path : paths) {
                assertTrue(snapshot.containsKey(key(path)), "cache must store identifiers, never registry holders");
            }
            assertTrue(snapshot.values().stream().allMatch(Integer.class::isInstance));
        }
    }

    @Test
    void preservesBiomeColorsAndClassificationPriority() {
        String[] paths = {"snow", "frozen", "ice", "badlands", "desert", "beach",
                "savanna", "swamp", "mangrove", "jungle", "taiga", "spruce", "snowy_beach"};
        int[] colors = {0xFFE9EEF2, 0xFFE9EEF2, 0xFFE9EEF2, 0xFFC6784A, 0xFFD5C089, 0xFFD5C089,
                0xFFB9AE64, 0xFF516D42, 0xFF516D42, 0xFF3A7643, 0xFF5B775F, 0xFF5B775F, 0xFFE9EEF2};
        for (int i = 0; i < paths.length; i++) {
            Holder<Biome> biome = holder(new HolderOwner<>() {}, paths[i]);
            assertEquals(colors[i], color(biome, 64));
            assertEquals(colors[i], color(biome, 160));
            assertEquals(HeightShader.multiplyRgb(colors[i], 0.75),
                    TerrainTilePalette.colorFor(biome, 64, 63, 30, false, false, 0.75));
        }
    }

    @Test
    void missingKeysKeepHeightFallbackAndAreNotCached() throws Exception {
        Holder<Biome> direct = Holder.direct(null);
        assertEquals(0xFF6B9B52, color(direct, 64));
        assertEquals(0xFF749060, color(direct, 123));
        assertEquals(0xFF7B7A76, color(direct, 153));
        assertEquals(0xFF6B9B52, color(null, 64));
        assertTrue(cache().isEmpty());
        Holder<Biome> unknown = holder(new HolderOwner<>() {}, "unknown");
        assertEquals(color(direct, 153), color(unknown, 153));
        assertEquals(TerrainTilePalette.colorFor(null, 64, 63, 31, true, true),
                TerrainTilePalette.colorFor(unknown, 64, 63, 31, true, true));
    }

    @Test
    void concurrentMissesPublishCompleteImmutableSnapshots() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            ArrayList<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                Holder<Biome> biome = holder(new HolderOwner<>() {}, "desert_" + i);
                results.add(executor.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return color(biome, 64);
                }));
            }
            start.countDown();
            for (Future<Integer> result : results) {
                assertEquals(0xFFD5C089, result.get(10, TimeUnit.SECONDS).intValue());
            }
            Map<?, ?> snapshot = cache();
            assertEquals(64, snapshot.size());
            color(holder(new HolderOwner<>() {}, "jungle"), 64);
            assertEquals(64, snapshot.size(), "published snapshots must remain unchanged");
            assertEquals(65, cache().size());
            assertThrows(UnsupportedOperationException.class, snapshot::clear);
        } finally {
            executor.shutdownNow();
        }
    }

    private static int color(Holder<Biome> biome, int height) {
        return TerrainTilePalette.colorFor(biome, height, 63, 30, false, false);
    }

    private static ResourceKey<Biome> key(String path) {
        return ResourceKey.create(Registries.BIOME, new ResourceLocation("palette_test", path));
    }

    private static Holder<Biome> holder(HolderOwner<Biome> owner, String path) {
        return Holder.Reference.createStandAlone(owner, key(path));
    }

    private static Field field(String name) throws Exception {
        Field field = TerrainTilePalette.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Map<?, ?> cache() throws Exception {
        return (Map<?, ?>) field("BIOME_CATEGORY_CACHE").get(null);
    }
}
