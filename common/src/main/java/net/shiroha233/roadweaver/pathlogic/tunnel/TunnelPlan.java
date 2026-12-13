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
                protectedGap, halfOpen, refusalReason, TunnelBuildSettings.from(ConfigService.routeSettings()));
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

    /** 本段无需隧道施工。 */
    static final TunnelPlan NONE =
            new TunnelPlan(List.of(), List.of(), null, false, null, false, false, false, false, false);

    /** 地形或结构阻挡了本段开挖。 */
    static final TunnelPlan BLOCKED =
            new TunnelPlan(List.of(), List.of(), null, false, null, false, false, false, true, false);

    /** 为保护区或既有建筑保留缺口。 */
    static final TunnelPlan PROTECTED_GAP =
            new TunnelPlan(List.of(), List.of(), null, false, null, false, false, false, true, true);

    /** 断面列表复制为不可变快照，供预检和施工共用。 */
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

    /** 计划是否包含待施工的洞内列。 */
    public boolean active() {
        return !interior.isEmpty();
    }

    /** 洞内与墙列按XZ去重，同列重叠时采用墙列的高度。 */
    public List<BlockPos> shell() {
        Map<Long, BlockPos> all = unique(interior);
        all.putAll(unique(walls));
        return List.copyOf(all.values());
    }
}

// 以下辅助类型只服务本包的安全判定、跨度索引与缓存。

/** 预检结果携带拒建原因和位置，供日志与施工结算定位。 */
record SafetyCheck(boolean safe, String reason, BlockPos position) {

    /** 本次预检通过。 */
    static SafetyCheck success() {
        return new SafetyCheck(true, "ready", null);
    }

    /** 本次预检拒绝，保留实际原因与位置。 */
    static SafetyCheck failure(String reason, BlockPos position) {
        return new SafetyCheck(false, reason, position);
    }
}

/** 隧道区间的首末站号，两端均包含在施工范围内。 */
record Span(int start, int end) {

    /** 累加相邻中心站的XZ欧氏距离，返回四舍五入后的弧长。 */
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
