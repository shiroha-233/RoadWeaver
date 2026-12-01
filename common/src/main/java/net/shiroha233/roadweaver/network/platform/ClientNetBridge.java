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

    @ExpectPlatform
    public static void requestAtlasCoverage(AtlasPackets.CoverageRequest request) {
        throw new AssertionError();
    }

    @ExpectPlatform
    public static void requestRawPathDebug(int requestSeq, Identifier dimensionId) {
        throw new AssertionError();
    }
}
