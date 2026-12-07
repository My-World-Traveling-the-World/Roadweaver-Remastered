/* 文件职责：保存未知端点的共享高程及接近剖面，统一各来路的入口。 */
package net.shiroha233.roadweaver.pathlogic.grade;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 预协商共享高度优先，动态来路按端点原子更新，村庄与出生点沿用各自锁高。 */
public final class UnknownEndpointHeightRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int APPROACH_ANCHOR = 16;
    private static final Map<Long, EndpointState> CHOSEN = new ConcurrentHashMap<>();
    private static final Map<Long, EndpointPlan> AGREED = new ConcurrentHashMap<>();

    private UnknownEndpointHeightRegistry() {}

    public static void clearAll() {
        CHOSEN.clear();
        AGREED.clear();
    }

    /** 预协商高度直接复用。动态协商按端点原子更新，已见的更低来路不会被并发结果覆盖。 */
    public static int lockedHeight(long endpointKey, int structureSurfaceY, int[] terrainY,
                                   int[] profile, int endpointStation, SurfaceGradeLimits limits) {
        EndpointPlan agreed = AGREED.get(endpointKey);
        if (agreed != null) return agreed.height();
        if (profile.length == 0) return structureSurfaceY;
        int station = Math.max(0, Math.min(profile.length - 1, endpointStation));
        int anchor = station == 0 ? Math.min(profile.length - 1, APPROACH_ANCHOR)
                : Math.max(0, station - APPROACH_ANCHOR);
        int base = profile[anchor];
        EndpointState state = CHOSEN.compute(endpointKey, (key, previous) -> {
            int lowest = previous == null ? base : Math.min(previous.lowestBase(), base);
            int chosen = previous == null ? structureSurfaceY : Math.min(previous.chosen(), structureSurfaceY);
            return new EndpointState(Math.min(chosen, lowest), lowest);
        });
        LOGGER.info("【未知端点的共享接近高度已确定】 RoadWeaver unknown endpoint height chosen={} structureSurfaceY={} "
                        + "approachBaseY={} lowestBase={} window={}",
                state.chosen(), structureSurfaceY, base, state.lowestBase(), APPROACH_ANCHOR);
        return state.chosen();
    }

    public static void preplan(long endpointKey, int height) {
        preplan(endpointKey, height, null);
    }

    /** 高度与共享剖面成对发布，冻结输入数组；仅更新高度时清除旧剖面。 */
    public static void preplan(long endpointKey, int height, int[] sharedProfile) {
        AGREED.put(endpointKey, new EndpointPlan(height,
                sharedProfile == null || sharedProfile.length == 0 ? null : sharedProfile.clone()));
    }

    /** 返回端点向路内排列的接近剖面副本，没有预协商剖面时返回空引用。 */
    public static int[] lockedProfile(long endpointKey) {
        EndpointPlan plan = AGREED.get(endpointKey);
        return plan == null || plan.profile() == null ? null : plan.profile().clone();
    }

    private record EndpointState(int chosen, int lowestBase) {}
    private record EndpointPlan(int height, int[] profile) {}
}
