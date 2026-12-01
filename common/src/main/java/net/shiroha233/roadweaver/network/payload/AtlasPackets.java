package net.shiroha233.roadweaver.network.payload;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.shiroha233.roadweaver.map.atlas.AtlasCoverage;
import net.shiroha233.roadweaver.map.atlas.AtlasLod;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 地图请求、压缩回包分片、权限同步与传送。 */
public final class AtlasPackets {
  public static final int PART = 48 * 1024;
  public static final int MAX_PARTS = 128;
  public static final int MAX_TILE_REQUESTS = 24;
  public static final int RESERVED_PREVIEWS = 4;
  public static final int MAX_COVERAGE_REQUESTS = 4;
  public static final long NO_REVISION = 0;

  private static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> id(String name) {
    return new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("roadweaver", name));
  }

  public record Request(int seq, AtlasTile.Key key, long knownRevision)
      implements CustomPacketPayload {
    public static final Type<Request> TYPE = id("atlas_request_v7");
    public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of((b, p) -> {
      b.writeInt(p.seq);
      b.writeInt(p.key.x());
      b.writeInt(p.key.z());
      b.writeByte(p.key.lod().step());
      b.writeBoolean(p.key.overlay());
      b.writeLong(p.knownRevision);
    }, b -> new Request(b.readInt(), new AtlasTile.Key(b.readInt(), b.readInt(),
        AtlasLod.ofStep(b.readUnsignedByte()), b.readBoolean()), b.readLong()));
    @Override public Type<Request> type() { return TYPE; }
  }

  /** 客户端通知服务端终止过期瓦片请求。 */
  public record Cancel(int seq) implements CustomPacketPayload {
    public static final Type<Cancel> TYPE = id("atlas_cancel");
    public static final StreamCodec<FriendlyByteBuf, Cancel> CODEC =
        StreamCodec.of((b, p) -> b.writeInt(p.seq), b -> new Cancel(b.readInt()));

    @Override
    public Type<Cancel> type() {
      return TYPE;
    }
  }

  public record Part(int seq, long revision, int index, int count, byte[] bytes)
      implements CustomPacketPayload {
    public Part {
      boolean valid = bytes.length == 0
          ? revision == NO_REVISION && index == 0 && (count == 0 || count == 1)
          : revision != NO_REVISION && index >= 0 && index < count && count <= MAX_PARTS
              && bytes.length <= PART;
      if (!valid) {
        throw new IllegalArgumentException("Invalid map fragment");
      }
    }
    public boolean retry() { return count == 0; }
    public boolean unchanged() { return count == 1 && bytes.length == 0; }
    public static Part retry(int seq) { return new Part(seq, NO_REVISION, 0, 0, new byte[0]); }
    public static Part unchanged(int seq) { return new Part(seq, NO_REVISION, 0, 1, new byte[0]); }
    public static final Type<Part> TYPE = id("atlas_tile_v7");
    public static final StreamCodec<FriendlyByteBuf, Part> CODEC = StreamCodec.of((b, p) -> {
      b.writeInt(p.seq); b.writeLong(p.revision);
      b.writeByte(p.index); b.writeByte(p.count); b.writeByteArray(p.bytes);
    }, b -> new Part(b.readInt(), b.readLong(), b.readUnsignedByte(), b.readUnsignedByte(),
        b.readByteArray(PART)));
    @Override public Type<Part> type() { return TYPE; }
  }

  public record CoverageRequest(int seq, AtlasCoverage.Key key) implements CustomPacketPayload {
    public static final Type<CoverageRequest> TYPE = id("atlas_coverage_request_v2");
    public static final StreamCodec<FriendlyByteBuf, CoverageRequest> CODEC =
        StreamCodec.of((b, p) -> {
          b.writeInt(p.seq);
          b.writeInt(p.key.x());
          b.writeInt(p.key.z());
        }, b -> new CoverageRequest(b.readInt(), new AtlasCoverage.Key(b.readInt(), b.readInt())));
    @Override public Type<CoverageRequest> type() { return TYPE; }
  }

  public record Coverage(int seq, long[] mask) implements CustomPacketPayload {
    public Coverage {
      if (mask.length != 0 && mask.length != AtlasCoverage.WORDS) {
        throw new IllegalArgumentException("Invalid atlas coverage mask");
      }
    }
    public boolean retry() { return mask.length == 0; }
    public static Coverage retry(int seq) { return new Coverage(seq, new long[0]); }
    public static final Type<Coverage> TYPE = id("atlas_coverage_v2");
    public static final StreamCodec<FriendlyByteBuf, Coverage> CODEC = StreamCodec.of((b, p) -> {
      b.writeInt(p.seq);
      b.writeBoolean(p.retry());
      for (long word : p.mask) { b.writeLong(word); }
    }, b -> {
      int seq = b.readInt();
      if (b.readBoolean()) { return retry(seq); }
      long[] mask = new long[AtlasCoverage.WORDS];
      for (int i = 0; i < mask.length; i++) { mask[i] = b.readLong(); }
      return new Coverage(seq, mask);
    });
    @Override public Type<Coverage> type() { return TYPE; }
  }

  public record Access(boolean allowed) implements CustomPacketPayload {
    public static final Type<Access> TYPE = id("map_access_sync");
    public static final StreamCodec<FriendlyByteBuf, Access> CODEC =
        StreamCodec.of((b, p) -> b.writeBoolean(p.allowed), b -> new Access(b.readBoolean()));
    @Override public Type<Access> type() { return TYPE; }
  }

  /** 请求传送到结构图标的水平坐标。 */
  public record TeleportRequest(int seq, int x, int z) implements CustomPacketPayload {
    public static final Type<TeleportRequest> TYPE = id("atlas_teleport_request");
    public static final StreamCodec<FriendlyByteBuf, TeleportRequest> CODEC =
        StreamCodec.of((buf, request) -> {
          buf.writeInt(request.seq);
          buf.writeInt(request.x);
          buf.writeInt(request.z);
        }, buf -> new TeleportRequest(buf.readInt(), buf.readInt(), buf.readInt()));

    @Override
    public Type<TeleportRequest> type() {
      return TYPE;
    }
  }

  /** 服务端处理结构传送的结果。 */
  public enum TeleportStatus {
    SUCCESS, DENIED, INVALID_TARGET, LOAD_FAILED, UNSAFE_LANDING, BUSY, UNAVAILABLE
  }

  /** 返回传送状态，成功时附带实际到达的方块坐标。 */
  public record TeleportResult(int seq, TeleportStatus status, int x, int y, int z)
      implements CustomPacketPayload {
    public static final Type<TeleportResult> TYPE = id("atlas_teleport_result");
    public static final StreamCodec<FriendlyByteBuf, TeleportResult> CODEC =
        StreamCodec.of((buf, result) -> {
          buf.writeInt(result.seq);
          buf.writeEnum(result.status);
          buf.writeInt(result.x);
          buf.writeInt(result.y);
          buf.writeInt(result.z);
        }, buf -> new TeleportResult(buf.readInt(), buf.readEnum(TeleportStatus.class),
            buf.readInt(), buf.readInt(), buf.readInt()));

    public TeleportResult(int seq, TeleportStatus status) {
      this(seq, status, 0, 0, 0);
    }

    @Override
    public Type<TeleportResult> type() {
      return TYPE;
    }
  }

  private AtlasPackets() {}
}

