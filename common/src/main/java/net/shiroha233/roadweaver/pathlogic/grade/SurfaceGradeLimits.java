/* 文件职责：捕获求坡与施工共用的挖填及隧道覆土上限。 */

package net.shiroha233.roadweaver.pathlogic.grade;

import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 普通路面、隧道与接坡的挖填及坡度约束。 */
public record SurfaceGradeLimits(int plainCut,
                                 int plainFill,
                                 int mountainCut,
                                 int mountainFill,
                                 int tunnelCoreOverburden,
                                 int tunnelMinRun) {

    /** 默认纵断面填方上限与施工安全常量同源。 */
    public static final int MAX_SURFACE_FILL = RoadConstructionSafety.MAX_FILL_DEPTH;

    /** 纵断面挖方上限。同 {@link #MAX_SURFACE_FILL}，与施工端 {@link RoadConstructionSafety#MAX_CUT_DEPTH} 同源。 */
    public static final int MAX_SURFACE_CUT = RoadConstructionSafety.MAX_CUT_DEPTH;

    /** 旧剖面算法使用的默认洞身覆土，当前配置快照另读规划覆土设置。 */
    public static final int TUNNEL_CORE_OVERBURDEN = 7;

    /** 最短隧道段。旧算法（{@code RoadGradePlanner}）仍在使用，故原处保留同名别名。 */
    public static final int TUNNEL_MIN_RUN = 3;

    private static final Logger LIMIT_LOGGER = LoggerFactory.getLogger("roadweaver");
    private static volatile long LIMIT_LOG_AT = 0L;

    public static SurfaceGradeLimits capture() {
        var config = ConfigService.captureRouteSettings();
        return capture(config, config.planning().terrainProfileMode());
    }

    /** 以本连接有效模式取得挖填限制，不回写全局或其他连接。 */
    public static SurfaceGradeLimits capture(PlanningConfig.TerrainProfileMode mode) {
        return capture(ConfigService.captureRouteSettings(), mode);
    }

    /** 同一次求坡的模式、挖填和隧道段长均来自调用方快照。 */
    public static SurfaceGradeLimits capture(ModConfig config, PlanningConfig.TerrainProfileMode mode) {
        var planning = config.planning();
        var terrain = config.terrainProfile();
        boolean reducedCut = mode == PlanningConfig.TerrainProfileMode.TUNNEL_FIRST
                || mode == PlanningConfig.TerrainProfileMode.LIGHT_CUT;
        boolean reducedFill = mode == PlanningConfig.TerrainProfileMode.BRIDGE_FIRST
                || mode == PlanningConfig.TerrainProfileMode.LIGHT_CUT;
        int plainCut = Math.max(0, Math.min(RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH, terrain.plainSurfaceCutMaxBlocks()));
        int plainFill = Math.max(0, Math.min(16, terrain.plainSurfaceFillMaxBlocks()));
        int mountainCut = Math.max(0, Math.min(RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH, terrain.mountainSurfaceCutMaxBlocks()));
        int mountainFill = Math.max(0, Math.min(16, terrain.mountainSurfaceFillMaxBlocks()));
        // 偏隧道与轻挖填将切方限制在三格以内，偏桥与轻挖填将正填方预算减一格。
        // 零填方配置保留零值，正填方至少保留一格。
        int effectivePlainCut = reducedCut ? Math.min(3, plainCut) : plainCut;
        int effectivePlainFill = reducedFill && plainFill > 0 ? Math.max(1, plainFill - 1) : plainFill;
        int effectiveMountainCut = reducedCut ? Math.min(3, mountainCut) : mountainCut;
        int effectiveMountainFill = reducedFill && mountainFill > 0 ? Math.max(1, mountainFill - 1) : mountainFill;
        int tunnelCoreOverburden = Math.max(2, Math.min(32, planning.mountainOverburdenBlocks()));
        int tunnelMinRun = Math.max(2, Math.min(16, planning.tunnelMinRun()));
        var limits = new SurfaceGradeLimits(effectivePlainCut, effectivePlainFill,
                effectiveMountainCut, effectiveMountainFill, tunnelCoreOverburden, tunnelMinRun);
        if (reducedCut || reducedFill) {
            var configured = new SurfaceGradeLimits(plainCut, plainFill, mountainCut, mountainFill,
                    tunnelCoreOverburden, tunnelMinRun);
            logReducedLimits(mode, configured, limits);
        }
        return limits;
    }

    public int cut(boolean mountain) {
        return mountain ? mountainCut : plainCut;
    }

    public int fill(boolean mountain) {
        return mountain ? mountainFill : plainFill;
    }

    /** 地形倾向收紧挖填时，每十秒至多记录一次配置值与实际值。 */
    private static void logReducedLimits(PlanningConfig.TerrainProfileMode mode,
                                         SurfaceGradeLimits configured, SurfaceGradeLimits effective) {
        long now = System.currentTimeMillis();
        if (now - LIMIT_LOG_AT < 10_000L) return;
        LIMIT_LOG_AT = now;
        LIMIT_LOGGER.info("【按纵断面地形倾向收紧挖填限制】 " + "RoadWeaver grade limits reduced by profile tendency: mode={} "
                        + "plainCut={}->{} plainFill={}->{} mountainCut={}->{} mountainFill={}->{}",
                mode, configured.plainCut(), effective.plainCut(),
                configured.plainFill(), effective.plainFill(),
                configured.mountainCut(), effective.mountainCut(),
                configured.mountainFill(), effective.mountainFill());
    }
}
