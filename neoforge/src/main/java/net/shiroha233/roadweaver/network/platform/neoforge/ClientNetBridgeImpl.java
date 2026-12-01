package net.shiroha233.roadweaver.network.platform.neoforge;

import net.minecraft.resources.Identifier;
import net.shiroha233.roadweaver.network.neoforge.MapNetwork;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;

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
