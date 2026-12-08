/* 文件职责：保存未知端点的共享高程及接近剖面，统一各来路的入口。 */
package net.shiroha233.roadweaver.pathlogic.grade;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;

/** 保存批次预协商结果，单个候选的试算高度只影响本次剖面。 */
public final class UnknownEndpointHeightRegistry {
    private static final int APPROACH_ANCHOR = 16;
    private static final Map<ServerLevel, UnknownEndpointHeightRegistry> BY_LEVEL = new WeakHashMap<>();
    private final Map<Long, EndpointPlan> agreed = new ConcurrentHashMap<>();

    private UnknownEndpointHeightRegistry() {}

    /** 同一世界的来路共享协商，新存档和其他维度各自持有状态。 */
    public static synchronized UnknownEndpointHeightRegistry forLevel(ServerLevel level) {
        return BY_LEVEL.computeIfAbsent(java.util.Objects.requireNonNull(level), key -> new UnknownEndpointHeightRegistry());
    }

    public static synchronized void clear(ServerLevel level) {
        BY_LEVEL.remove(level);
    }

    public static synchronized void clearAll() {
        BY_LEVEL.clear();
    }

    /** 预协商高度直接复用，其余按本候选接近高程计算，失败候选不改变后续道路。 */
    public int lockedHeight(long endpointKey, int structureSurfaceY, int[] profile, int endpointStation) {
        EndpointPlan plan = agreed.get(endpointKey);
        if (plan != null) return plan.height();
        if (profile.length == 0) return structureSurfaceY;
        int station = Math.max(0, Math.min(profile.length - 1, endpointStation));
        int anchor = station == 0 ? Math.min(profile.length - 1, APPROACH_ANCHOR)
                : Math.max(0, station - APPROACH_ANCHOR);
        int base = profile[anchor];
        return Math.min(structureSurfaceY, base);
    }

    public void preplan(long endpointKey, int height) {
        preplan(endpointKey, height, null);
    }

    /** 高度与共享剖面成对发布，冻结输入数组；仅更新高度时清除旧剖面。 */
    public void preplan(long endpointKey, int height, int[] sharedProfile) {
        agreed.put(endpointKey, new EndpointPlan(height,
                sharedProfile == null || sharedProfile.length == 0 ? null : sharedProfile.clone()));
    }

    /** 返回端点向路内排列的接近剖面副本，没有预协商剖面时返回空引用。 */
    public int[] lockedProfile(long endpointKey) {
        EndpointPlan plan = agreed.get(endpointKey);
        return plan == null || plan.profile() == null ? null : plan.profile().clone();
    }

    private record EndpointPlan(int height, int[] profile) {}
}
