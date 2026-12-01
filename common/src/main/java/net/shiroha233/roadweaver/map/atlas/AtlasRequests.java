package net.shiroha233.roadweaver.map.atlas;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 在服务端校验可见性和请求预算，离线组装瓦片，发回前再次校验权限。 */
public final class AtlasRequests {
  private static final Logger LOG = LoggerFactory.getLogger("roadweaver");
  private static final int TILE_REQUESTS_PER_TICK = AtlasPackets.MAX_TILE_REQUESTS * 2;
  private static final int MAX_DETAIL_REQUESTS =
      AtlasPackets.MAX_TILE_REQUESTS - AtlasPackets.RESERVED_PREVIEWS;
  private static final int DETAIL_PARTS_PER_TICK = 8;
  private static final int DETAIL_REPLY_BYTES = 12 << 20;
  private static final Map<ServerPlayer, Budget> ACTIVE = new WeakHashMap<>();
  private static final ThreadPoolExecutor PREVIEWS = new ThreadPoolExecutor(
      1, 1, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(96),
      Thread.ofPlatform().daemon().name("RW-Atlas-Preview").factory());

  static {
    PREVIEWS.allowCoreThreadTimeOut(true);
  }

  private static final class Budget {
    final ArrayDeque<Reply> replies = new ArrayDeque<>();
    final Map<Integer, Flight> active = new HashMap<>();
    int details;
    int queuedBytes;
    int coverage;
    int tick;
    int issued;
  }

  private static final class Flight {
    final ServerLevel level;
    final int seq;
    final boolean preview;
    Runnable removeQueued;
    volatile boolean cancelled;

    Flight(ServerLevel level, int seq, boolean preview) {
      this.level = level;
      this.seq = seq;
      this.preview = preview;
    }
  }

  private static final class Reply {
    final Flight flight;
    final Encoded data;
    final Consumer<CustomPacketPayload> send;
    int index;

    Reply(Flight flight, Encoded data, Consumer<CustomPacketPayload> send) {
      this.flight = flight;
      this.data = data;
      this.send = send;
    }
  }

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

  /** 为玩家安排地形或叠加信息的有界后台请求。 */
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
    boolean preview = isPreview(request.key());
    int tick = level.getServer().getTickCount();
    if (tick != budget.tick) { budget.tick = tick; budget.issued = 0; }
    if (budget.active.containsKey(request.seq())) {
      return;
    }
    if (budget.active.size() >= AtlasPackets.MAX_TILE_REQUESTS
        || budget.issued >= TILE_REQUESTS_PER_TICK
        || !preview && budget.details >= MAX_DETAIL_REQUESTS) {
      send.accept(AtlasPackets.Part.retry(request.seq()));
      return;
    }
    var flight = new Flight(level, request.seq(), preview);
    budget.active.put(request.seq(), flight);
    budget.issued++;
    if (!preview) {
      budget.details++;
    }
    var uuid = player.getUUID();
    Runnable work = () -> {
      if (flight.cancelled) {
        return;
      }
      try {
        var data = encode(world, uuid, request, flight);
        if (!flight.cancelled) {
          level.getServer().execute(() ->
              finish(player, budget, new Reply(flight, data, send), null));
        }
      } catch (RuntimeException failure) {
        if (!flight.cancelled) {
          level.getServer().execute(() ->
              finish(player, budget, new Reply(flight, null, send), failure));
        }
      }
    };
    try {
      if (preview) {
        PREVIEWS.execute(work);
        flight.removeQueued = () -> PREVIEWS.remove(work);
      } else {
        flight.removeQueued = ThreadPoolManager.executeRemovable(ThreadPoolManager.TaskRole.MAP,
            work);
      }
    } catch (RejectedExecutionException busy) {
      complete(budget, flight);
      send.accept(AtlasPackets.Part.retry(request.seq()));
    }
  }

  /** 释放玩家已离开视口的瓦片请求和待发送分片。 */
  public static void cancel(ServerPlayer player, AtlasPackets.Cancel request) {
    Budget budget = ACTIVE.get(player);
    Flight flight = budget == null ? null : budget.active.get(request.seq());
    if (flight != null) {
      cancel(budget, flight);
    }
  }

  private static void cancel(Budget budget, Flight flight) {
    flight.cancelled = true;
    flight.removeQueued.run();
    budget.replies.removeIf(reply -> {
      if (reply.flight != flight) {
        return false;
      }
      budget.queuedBytes -= reply.data.bytes.length;
      return true;
    });
    complete(budget, flight);
  }

  private static boolean isPreview(AtlasTile.Key key) {
    return key.lod() != AtlasLod.FULL && !key.overlay();
  }

  private static void finish(ServerPlayer player, Budget budget, Reply reply, Throwable failure) {
    Flight flight = reply.flight;
    if (flight.cancelled) {
      return;
    }
    if (!mayReply(player, flight.level)) {
      complete(budget, flight);
      return;
    }
    Encoded data = reply.data;
    if (failure == null && data != null && !flight.preview
        && data.bytes.length <= AtlasPackets.PART * AtlasPackets.MAX_PARTS
        && budget.queuedBytes + data.bytes.length <= DETAIL_REPLY_BYTES) {
      budget.queuedBytes += data.bytes.length;
      budget.replies.addLast(reply);
      return;
    }
    complete(budget, flight);
    if (failure != null) {
      LOG.debug("生成地图视图失败", failure);
      reply.send.accept(AtlasPackets.Part.retry(flight.seq));
    } else if (data == null) {
      reply.send.accept(AtlasPackets.Part.unchanged(flight.seq));
    } else if (flight.preview && data.bytes.length <= AtlasPackets.PART) {
      sendPart(reply);
    } else {
      reply.send.accept(AtlasPackets.Part.retry(flight.seq));
    }
  }

  private static void complete(Budget budget, Flight flight) {
    if (budget.active.remove(flight.seq, flight) && !flight.preview) {
      budget.details--;
    }
  }

  static void tick(ServerLevel level) {
    for (var entry : ACTIVE.entrySet()) {
      ServerPlayer player = entry.getKey();
      Budget budget = entry.getValue();
      if (player == null || player.level().getServer() != level.getServer()) {
        continue;
      }
      int available = DETAIL_PARTS_PER_TICK;
      while (!budget.replies.isEmpty() && available > 0) {
        Reply next = budget.replies.peekFirst();
        if (mayReply(player, next.flight.level)) {
          available--;
          try {
            if (!sendPart(next)) {
              continue;
            }
          } catch (RuntimeException failure) {
            LOG.debug("发送地图瓦片分片失败", failure);
          }
        }
        budget.replies.removeFirst();
        budget.queuedBytes -= next.data.bytes.length;
        complete(budget, next.flight);
      }
    }
  }

  static void close(ServerLevel level) {
    var entries = ACTIVE.entrySet().iterator();
    while (entries.hasNext()) {
      var entry = entries.next();
      ServerPlayer player = entry.getKey();
      if (player == null || player.level().getServer() == level.getServer()) {
        Budget budget = entry.getValue();
        for (Flight flight : budget.active.values().toArray(Flight[]::new)) {
          cancel(budget, flight);
        }
        entries.remove();
      }
    }
  }

  private static boolean sendPart(Reply reply) {
    byte[] bytes = reply.data.bytes;
    int count = Math.ceilDiv(bytes.length, AtlasPackets.PART);
    int index = reply.index++;
    int start = index * AtlasPackets.PART;
    byte[] part = count == 1 ? bytes
        : Arrays.copyOfRange(bytes, start, Math.min(bytes.length, start + AtlasPackets.PART));
    reply.send.accept(new AtlasPackets.Part(reply.flight.seq, reply.data.revision, index, count,
        part));
    return reply.index == count;
  }

  private static Encoded encode(AtlasWorld world, UUID player, AtlasPackets.Request request,
                               Flight flight) {
    var key = request.key();
    int x = key.minX() >> 4;
    int z = key.minZ() >> 4;
    long exploration = world.exploration.revision(player);
    boolean full = key.lod() == AtlasLod.FULL;
    long explored = full ? world.explored(player, x, z) : 0;
    long surface = full ? world.surfaceRevision(explored, x, z) : world.lod.revision(key);
    long structures = key.overlay() ? StructureFileStorage.mapRevision(world.level()) : 0;
    long roads = key.overlay() ? world.roadRevisions.at(key.minX() >> 6, key.minZ() >> 6,
        (key.minX() + key.span() - 1) >> 6, (key.minZ() + key.span() - 1) >> 6) : 0;
    var samples = world.samples.revision(key);
    long revision = world.versions.token(
        new Dependencies(player, key, explored, exploration, surface, structures, roads, samples));
    byte[] bytes = ifChanged(request.knownRevision(), revision, () -> {
      try {
        var tile = AtlasLayers.read(world, player, key, explored, () -> flight.cancelled);
        return flight.cancelled ? null : compress(tile);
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
    try {
      CompletableFuture.supplyAsync(() -> AtlasLayers.coverage(world, uuid, request.key()),
          ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.MAP))
          .whenComplete((mask, fail) -> level.getServer().execute(() -> {
            budget.coverage--;
            if (!mayReply(player, level)) {
              return;
            }
            if (fail != null) {
              LOG.debug("读取地图覆盖范围失败", fail);
            }
            send.accept(fail == null ? new AtlasPackets.Coverage(request.seq(), mask)
                : AtlasPackets.Coverage.retry(request.seq()));
          }));
    } catch (RejectedExecutionException busy) {
      budget.coverage--;
      send.accept(AtlasPackets.Coverage.retry(request.seq()));
    }
  }

  private static final class TileCompression extends GZIPOutputStream {
    TileCompression(ByteArrayOutputStream bytes) throws IOException {
      super(bytes, 8192);
      def.setLevel(Deflater.BEST_SPEED);
    }
  }

  private static boolean mayRequest(ServerPlayer player, ServerLevel level,
                                    Consumer<CustomPacketPayload> send) {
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

