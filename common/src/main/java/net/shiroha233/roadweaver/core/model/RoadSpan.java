/* 文件职责：道路跨度区间与保护缺口原因。 */
package net.shiroha233.roadweaver.core.model;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;

/**
 * 道路跨度区间（起点、终点、类型、可选缺口原因）
 */
public record RoadSpan(BlockPos start, BlockPos end, SpanType type, String reason) {
    public RoadSpan(BlockPos start, BlockPos end, SpanType type) {
        this(start, end, type, "");
    }

    /** 跨度与站点须共享发布后不变的坐标语义，不能让构建时复用的游标挪走桥头。 */
    public RoadSpan {
        start = start == null ? null : start.immutable();
        end = end == null ? null : end.immutable();
        reason = reason == null ? "" : reason;
    }

    /** 裁余一站仍保留过水路面或接点。借道至少需要一条共用边，单站只能作锚点。 */
    public RoadSpan retainedBetween(BlockPos first, BlockPos last) {
        if (!first.equals(last)) return new RoadSpan(first, last, type, reason);
        SpanType remaining = switch (type) {
            case BRIDGE, CULVERT -> SpanType.ROAD_CROSSING;
            case NETWORK_REUSE, TUNNEL_JUNCTION -> SpanType.JUNCTION_ANCHOR;
            default -> type;
        };
        return new RoadSpan(first, last, remaining, remaining == SpanType.PROTECTED_GAP ? reason : "");
    }

    public static final Codec<RoadSpan> CODEC = RecordCodecBuilder.create(instance ->
            instance.group(
                    BlockPos.CODEC.fieldOf("start").forGetter(RoadSpan::start),
                    BlockPos.CODEC.fieldOf("end").forGetter(RoadSpan::end),
                    Codec.STRING.fieldOf("type")
                            .xmap(SpanType::valueOf, Enum::name)
                            .forGetter(RoadSpan::type),
                    Codec.STRING.optionalFieldOf("reason", "").forGetter(RoadSpan::reason)
            ).apply(instance, RoadSpan::new)
    );
}
