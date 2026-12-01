package net.shiroha233.roadweaver.core.model;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.RoadTaskSettings;

/**
 * 结构连接（起点 → 终点 + 状态）
 */
public record StructureConnection(BlockPos from, BlockPos to, ConnectionStatus status,
                                  RoadTaskSettings settings) {

    public static final Codec<StructureConnection> CODEC = RecordCodecBuilder.create(instance ->
            instance.group(
                    BlockPos.CODEC.fieldOf("from").forGetter(StructureConnection::from),
                    BlockPos.CODEC.fieldOf("to").forGetter(StructureConnection::to),
                    Codec.STRING.optionalFieldOf("status", "PLANNED")
                            .xmap(ConnectionStatus::valueOf, Enum::name)
                            .forGetter(StructureConnection::status),
                    RoadTaskSettings.CODEC.optionalFieldOf("road_task")
                            .forGetter(c -> Optional.ofNullable(c.settings()))
            ).apply(instance, (from, to, status, task) ->
                    new StructureConnection(from, to, status, task.orElse(null)))
    );

    public StructureConnection withStatus(ConnectionStatus value) {
        return new StructureConnection(from, to, value, settings);
    }

    public StructureConnection withSettings(RoadTaskSettings value) {
        return new StructureConnection(from, to, status, value);
    }

    public StructureConnection(BlockPos from, BlockPos to, ConnectionStatus status) {
        this(from, to, status, null);
    }

    public StructureConnection(BlockPos from, BlockPos to) {
        this(from, to, ConnectionStatus.PLANNED);
    }
}
