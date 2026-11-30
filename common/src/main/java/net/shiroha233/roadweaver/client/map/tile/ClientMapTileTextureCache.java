package net.shiroha233.roadweaver.client.map.tile;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 地图瓦片纹理缓存，后台检查与解码瓦片，客户端线程更新纹理。 */
public final class ClientMapTileTextureCache {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private static final int MAX_ENTRIES = 768;
  private static final int MAX_PENDING = 8;
  private static final long CHECK_INTERVAL = TimeUnit.SECONDS.toNanos(1);
  private static final LinkedHashMap<Path, Tile> CACHE = new LinkedHashMap<>(256, 0.75f, true);
  private static final ExecutorService LOAD_EXECUTOR = Executors.newFixedThreadPool(2, work -> {
    Thread worker = new Thread(work, "RW-TileLoader");
    worker.setDaemon(true);
    return worker;
  });
  private static int pending;
  private static long nextTextureId;

  private ClientMapTileTextureCache() {}

  /** 返回已加载的纹理，并在需要时安排后台检查。 */
  static synchronized Identifier getOrLoad(Minecraft client, Path path, long now) {
    Tile tile = CACHE.get(path);
    if (tile == null) {
      tile = new Tile(now);
      CACHE.put(path, tile);
      if (CACHE.size() > MAX_ENTRIES) {
        release(client, CACHE.pollFirstEntry().getValue());
      }
    }
    if (!tile.checking && pending < MAX_PENDING && now - tile.nextCheck >= 0) {
      scheduleCheck(client, path, tile);
    }
    return tile.location;
  }

  /** 清除当前世界的瓦片纹理和后台任务的登记。 */
  public static synchronized void clear(Minecraft client) {
    for (Tile tile : CACHE.values()) {
      release(client, tile);
    }
    CACHE.clear();
  }

  private static void scheduleCheck(Minecraft client, Path path, Tile tile) {
    tile.checking = true;
    pending++;
    FileTime previous = tile.modified;
    LOAD_EXECUTOR.execute(() -> checkFile(client, path, tile, previous));
  }

  private static void checkFile(Minecraft client, Path path, Tile tile, FileTime previous) {
    FileTime modified = previous;
    NativeImage image = null;
    try {
      modified = Files.getLastModifiedTime(path);
      if (!modified.equals(previous)) {
        try (InputStream input = Files.newInputStream(path)) {
          image = NativeImage.read(input);
        }
      }
    } catch (NoSuchFileException ignored) {
      modified = null;
    } catch (IOException | RuntimeException failure) {
      LOGGER.debug("读取地图瓦片失败，将重试：{}", path, failure);
      modified = previous;
    } finally {
      FileTime resultTime = modified;
      NativeImage resultImage = image;
      client.execute(() -> finishCheck(client, path, tile, resultTime, resultImage));
    }
  }

  private static synchronized void finishCheck(
      Minecraft client, Path path, Tile tile, FileTime modified, NativeImage image) {
    pending--;
    if (CACHE.get(path) != tile) {
      if (image != null) {
        image.close();
      }
      return;
    }
    tile.checking = false;
    tile.nextCheck = System.nanoTime() + CHECK_INTERVAL;
    if (image != null) {
      upload(client, path, tile, modified, image);
    } else if (modified == null) {
      release(client, tile);
      tile.modified = null;
    }
  }

  private static void upload(
      Minecraft client, Path path, Tile tile, FileTime modified, NativeImage image) {
    Identifier location = tile.location;
    if (location == null) {
      location = Identifier.fromNamespaceAndPath("roadweaver", "map_tile/" + nextTextureId++);
    }
    DynamicTexture texture = null;
    try {
      texture = new DynamicTexture(() -> "roadweaver_map_tile", image);
      client.getTextureManager().register(location, texture);
      tile.location = location;
      tile.modified = modified;
    } catch (RuntimeException failure) {
      if (texture == null) {
        image.close();
      } else {
        texture.close();
      }
      LOGGER.warn("上传地图瓦片纹理失败：{}", path, failure);
    }
  }

  private static void release(Minecraft client, Tile tile) {
    if (tile.location != null) {
      client.getTextureManager().release(tile.location);
      tile.location = null;
    }
  }

  private static final class Tile {
    private Identifier location;
    private FileTime modified;
    private long nextCheck;
    private boolean checking;

    private Tile(long now) {
      nextCheck = now;
    }
  }
}

