package net.shiroha233.roadweaver.map.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.map.permission.MapAccessService;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;
import net.shiroha233.roadweaver.persistence.StructureFileStorage;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.LoggerFactory;

/** 在服务端校验可见性和请求预算，离线组装瓦片，发回前再次校验权限。 */
public final class AtlasRequests {
  private static final int TILE_REQUESTS_PER_TICK = AtlasPackets.MAX_TILE_REQUESTS * 2;
  private static final Map<ServerPlayer, Budget> ACTIVE = new WeakHashMap<>();
  private static final class Budget { int pending; int coverage; int tick; int issued; }

  record Dependencies(UUID player, AtlasTile.Key key, long explored, long exploration,
                      long surface, long structures, long roads, SampleCatalog.Revision samples) {}

  static final class Versions {
    private final AtomicLong sequence = new AtomicLong();
    private final Cache<Dependencies, Long> tokens =
        CacheBuilder.newBuilder().maximumSize(32768).build();

    long token(Dependencies dependencies) {
      return tokens.asMap().computeIfAbsent(dependencies, ignored -> sequence.incrementAndGet());
    }
  }

  private record Encoded(long revision, byte[] bytes) {}

  public static void accept(ServerPlayer player, AtlasPackets.Request request,
                            Consumer<CustomPacketPayload> send) {
    ServerLevel level = player.level();
    if (!mayRequest(player, level, send)) { return; }
    AtlasWorld world = AtlasWorld.find(level);
    if (world == null) {
      send.accept(AtlasPackets.Part.retry(request.seq()));
      return;
    }
    Budget budget = ACTIVE.computeIfAbsent(player, ignored -> new Budget());
    int tick = level.getServer().getTickCount();
    if (tick != budget.tick) { budget.tick = tick; budget.issued = 0; }
    if (budget.pending >= AtlasPackets.MAX_TILE_REQUESTS || budget.issued >= TILE_REQUESTS_PER_TICK) {
      send.accept(AtlasPackets.Part.retry(request.seq()));
      return;
    }
    budget.pending++;
    budget.issued++;
    var uuid = player.getUUID();
    CompletableFuture.supplyAsync(() -> encode(world, uuid, request),
        ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.MAP)).whenComplete((data, fail) ->
        level.getServer().execute(() -> {
          budget.pending--;
          if (!mayReply(player, level)) { return; }
          if (fail != null) {
            LoggerFactory.getLogger("roadweaver").debug("生成地图视图失败", fail);
            send.accept(AtlasPackets.Part.retry(request.seq()));
            return;
          }
          if (data == null) {
            send.accept(AtlasPackets.Part.unchanged(request.seq()));
            return;
          }
          byte[] bytes = data.bytes();
          int count = Math.ceilDiv(bytes.length, AtlasPackets.PART);
          if (count > AtlasPackets.MAX_PARTS) {
            send.accept(AtlasPackets.Part.retry(request.seq()));
            return;
          }
          for (int i = 0; i < count; i++) {
            int start = i * AtlasPackets.PART;
            send.accept(new AtlasPackets.Part(request.seq(), data.revision(), i, count,
                Arrays.copyOfRange(bytes, start, Math.min(bytes.length, start + AtlasPackets.PART))));
          }
        }));
  }

  private static Encoded encode(AtlasWorld world, UUID player, AtlasPackets.Request request) {
    var key = request.key();
    int x = key.minX() >> 4;
    int z = key.minZ() >> 4;
    long exploration = world.exploration.revision(player);
    long explored = world.explored(player, x, z);
    long surface = world.surfaceRevision(explored, x, z);
    long structures = StructureFileStorage.mapRevision(world.level());
    long roads = world.roadRevisions.at(key.x(), key.z(), key.x(), key.z());
    var samples = world.samples.revision(key);
    long revision = world.versions.token(
        new Dependencies(player, key, explored, exploration, surface, structures, roads, samples));
    byte[] bytes = ifChanged(request.knownRevision(), revision, () -> {
      try {
        return compress(AtlasLayers.read(world, player, key, explored));
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    });
    return bytes == null ? null : new Encoded(revision, bytes);
  }

  static byte[] ifChanged(long known, long current, Supplier<byte[]> encode) {
    return known == current ? null : encode.get();
  }

  private static byte[] compress(AtlasTile tile) throws IOException {
    var buffer = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(new BufferedOutputStream(new TileCompression(buffer)))) {
      tile.write(out);
    }
    return buffer.toByteArray();
  }

  public static void acceptCoverage(ServerPlayer player, AtlasPackets.CoverageRequest request,
                                    Consumer<CustomPacketPayload> send) {
    ServerLevel level = player.level();
    if (!mayRequest(player, level, send)) { return; }
    AtlasWorld world = AtlasWorld.find(level);
    if (world == null) {
      send.accept(AtlasPackets.Coverage.retry(request.seq()));
      return;
    }
    Budget budget = ACTIVE.computeIfAbsent(player, ignored -> new Budget());
    if (budget.coverage >= AtlasPackets.MAX_COVERAGE_REQUESTS) {
      send.accept(AtlasPackets.Coverage.retry(request.seq()));
      return;
    }
    budget.coverage++;
    var uuid = player.getUUID();
    CompletableFuture.supplyAsync(() -> AtlasLayers.coverage(world, uuid, request.key()),
        ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.MAP)).whenComplete((mask, fail) ->
        level.getServer().execute(() -> {
          budget.coverage--;
          if (!mayReply(player, level)) { return; }
          if (fail != null) {
            LoggerFactory.getLogger("roadweaver").debug("读取地图覆盖范围失败", fail);
          }
          send.accept(fail == null ? new AtlasPackets.Coverage(request.seq(), mask)
              : AtlasPackets.Coverage.retry(request.seq()));
        }));
  }

  private static final class TileCompression extends GZIPOutputStream {
    TileCompression(ByteArrayOutputStream bytes) throws IOException {
      super(bytes, 8192);
      def.setLevel(Deflater.BEST_SPEED);
    }
  }

  private static boolean mayRequest(ServerPlayer player, ServerLevel level, Consumer<CustomPacketPayload> send) {
    if (!MapAccessService.canOpenMap(player)) {
      send.accept(new AtlasPackets.Access(false));
      return false;
    }
    return level.dimension() == Level.OVERWORLD;
  }

  private static boolean mayReply(ServerPlayer player, ServerLevel level) {
    return !player.isRemoved() && player.level() == level && MapAccessService.canOpenMap(player);
  }

  private AtlasRequests() {}
}
