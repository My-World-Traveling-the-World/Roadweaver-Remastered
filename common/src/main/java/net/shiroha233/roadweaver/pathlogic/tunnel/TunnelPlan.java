/* 文件职责：冻结隧道断面、角色和施工配置，交接预检与落块结果。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;

import static net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.unique;

/** 冻结本次隧道挖空、衬墙、灯具及其尺寸，拒建结果保留实际原因。 */
public record TunnelPlan(List<BlockPos> interior, List<BlockPos> walls, BlockPos lantern, boolean placeLantern,
                         RoadData road, boolean portal, boolean junction, boolean scenic, boolean blocked,
                         boolean protectedGap, boolean halfOpen, String refusalReason, TunnelBuildSettings settings) {
    public TunnelPlan(List<BlockPos> interior, List<BlockPos> walls, BlockPos lantern, boolean placeLantern,
                      RoadData road, boolean portal, boolean junction, boolean scenic, boolean blocked,
                      boolean protectedGap, boolean halfOpen, String refusalReason) {
        this(interior, walls, lantern, placeLantern, road, portal, junction, scenic, blocked,
                protectedGap, halfOpen, refusalReason, TunnelBuildSettings.from(ConfigService.get()));
    }

    public TunnelPlan(List<BlockPos> interior, List<BlockPos> walls, BlockPos lantern, boolean placeLantern,
                      RoadData road, boolean portal, boolean junction, boolean scenic, boolean blocked,
                      boolean protectedGap, boolean halfOpen) {
        this(interior, walls, lantern, placeLantern, road, portal, junction, scenic, blocked, protectedGap, halfOpen, null);
    }

    public TunnelPlan(List<BlockPos> interior, List<BlockPos> walls, BlockPos lantern, boolean placeLantern,
                      RoadData road, boolean portal, boolean junction, boolean scenic, boolean blocked,
                      boolean protectedGap) {
        this(interior, walls, lantern, placeLantern, road, portal, junction, scenic, blocked, protectedGap, false);
    }

    /** 空计划：本段既不是隧道也不需要特殊处理。 */
    static final TunnelPlan NONE =
            new TunnelPlan(List.of(), List.of(), null, false, null, false, false, false, false, false);

    /** 被阻挡：地形或结构不允许开挖，本段不产生隧道。 */
    static final TunnelPlan BLOCKED =
            new TunnelPlan(List.of(), List.of(), null, false, null, false, false, false, true, false);

    /** 受保护缺口：为受保护区域/既有建筑刻意留空。 */
    static final TunnelPlan PROTECTED_GAP =
            new TunnelPlan(List.of(), List.of(), null, false, null, false, false, false, true, true);

    /** 紧凑构造器：两个列表做不可变拷贝，避免调用方后续修改影响已产出的计划。 */
    public TunnelPlan {
        interior = List.copyOf(interior);
        walls = List.copyOf(walls);
    }

    public static TunnelPlan none() {
        return NONE;
    }

    public static TunnelPlan blockedPlan() {
        return BLOCKED;
    }

    /** 必需封护与定稿通行体积冲突时，将原因交回施工结算，不能悄悄记成已建。 */
    public static TunnelPlan blockedPlan(String reason) {
        return new TunnelPlan(List.of(), List.of(), null, false, null, false, false, false,
                true, false, false, java.util.Objects.requireNonNull(reason));
    }

    public static TunnelPlan protectedGapPlan() {
        return PROTECTED_GAP;
    }

    /** 是否真的挖出了洞身。 */
    public boolean active() {
        return !interior.isEmpty();
    }

    /**
     * 洞身 + 洞壁的去重合集 —— 即「这一段要处理到的全部方块列」。
     *
     * <p>用 {@link PlannedSectionBuilder#unique} 按 XZ 列去重：
     * 同一个 XZ 列在洞身和洞壁里都出现时只保留一个，
     * 否则后续清空/放置会重复处理同一列。</p>
     */
    public List<BlockPos> shell() {
        Map<Long, BlockPos> all = unique(interior);
        all.putAll(unique(walls));
        return List.copyOf(all.values());
    }
}

// ── 以下三个是隧道内部辅助类型，与 TunnelPlan 同属「建造流程的纯数据」，
//    一起放在本文件（Java 允许一个文件内一个 public 顶层类型 + 任意多个包内类型）。

/**
 * 安全判定结果。
 *
 * <p>把「是否安全 + 原因 + 出问题的位置」打包返回，比只返回 boolean 好排查：
 * 日志里能直接说清「为什么这一段不挖」，而不是只看到一个 false。</p>
 */
record SafetyCheck(boolean safe, String reason, BlockPos position) {

    /** 安全：可以正常开挖。 */
    static SafetyCheck success() {
        return new SafetyCheck(true, "ready", null);
    }

    /** 不安全：带上原因与位置，便于日志与台账定位。 */
    static SafetyCheck failure(String reason, BlockPos position) {
        return new SafetyCheck(false, reason, position);
    }
}

/**
 * 隧道区间的首末站号，两端均包含在施工范围内。
 *
 * <p>刻意存索引而不是坐标：跨度判定、长度统计都要回到中心线列表上取数，
 * 存索引可以避免「坐标反查站号」这类容易错一位的操作。</p>
 */
record Span(int start, int end) {

    /**
     * 该区间沿中心线的实际弧长（取整）。
     *
     * <p>逐段累加 XZ 平面欧氏距离 —— 不按站数乘固定步长，
     * 因为中心线站距并不均匀，那样会高估或低估长度。</p>
     */
    int length(List<BlockPos> centers) {
        double total = 0;
        for (int i = start; i < end; i++) {
            total += Math.hypot(centers.get(i + 1).getX() - centers.get(i).getX(),
                    centers.get(i + 1).getZ() - centers.get(i).getZ());
        }
        return (int) Math.round(total);
    }
}

/** 当前道路版本内的有向跨度与净空键。 */
record SpanKey(int startStation, int endStation, int clearHeight) {
}
