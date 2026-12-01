package net.shiroha233.roadweaver.network.platform;

import dev.architectury.injectables.annotations.ExpectPlatform;
import net.minecraft.resources.Identifier;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;

/**
 * 客户端网络桥接
 */
public final class ClientNetBridge {
    private ClientNetBridge() {}

    @ExpectPlatform
    public static void requestAtlas(AtlasPackets.Request request) {
        throw new AssertionError();
    }

  /** 取消旧视口中仍未完成的地图请求。 */
  @ExpectPlatform
  public static void cancelAtlas(AtlasPackets.Cancel request) {
    throw new AssertionError();
  }

  /** 向支持结构传送的当前服务端发送请求。 */
  @ExpectPlatform
  public static boolean requestAtlasTeleport(AtlasPackets.TeleportRequest request) {
    throw new AssertionError();
  }

    @ExpectPlatform
    public static void requestAtlasCoverage(AtlasPackets.CoverageRequest request) {
        throw new AssertionError();
    }

    @ExpectPlatform
    public static void requestRawPathDebug(int requestSeq, Identifier dimensionId) {
        throw new AssertionError();
    }
}

