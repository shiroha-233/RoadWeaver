package net.shiroha233.roadweaver.network.platform.fabric;

import net.minecraft.resources.Identifier;
import net.shiroha233.roadweaver.network.fabric.MapNetwork;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;

/**
 * Fabric 平台网络桥接实现
 */
public final class ClientNetBridgeImpl {
    private ClientNetBridgeImpl() {}

    public static void requestAtlas(AtlasPackets.Request request) {
        MapNetwork.requestAtlas(request);
    }

    public static void requestAtlasCoverage(AtlasPackets.CoverageRequest request) {
        MapNetwork.requestAtlasCoverage(request);
    }

    public static void requestRawPathDebug(int requestSeq, Identifier dimensionId) {
        MapNetwork.requestRawPathDebug(requestSeq, dimensionId);
    }
}
