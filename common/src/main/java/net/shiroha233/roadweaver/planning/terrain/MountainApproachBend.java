/* 文件职责：在局部精采窗口内给两端锁高的短陡坡补足绕行里程。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 高端沿山腰后退，转到另一条平行路腿下山。回转方向只由两端位置和锁高决定。 */
final class MountainApproachBend {
    private MountainApproachBend() {}

    static CoarseTerrainProfilePlanner.CoarseProfile find(BlockPos start, BlockPos goal,
            PathTerrainField terrain, PathfindingCostConfig config, ServerLevel level,
            StreamsReflowingCompat.SamplingSession streams) {
        var settings = ConfigService.routeSettings();
        if (!settings.roadAppearance().slopeLimitEnabled() || !settings.planning().coarseHeightAwareEnabled()
                || config.corridorAttract() != null && !config.corridorAttract().isEmpty()) return null;
        int width = settings.roadAppearance().roadWidth();
        var line = proposal(start, goal, width, GradeCap.riseStations(GradeCap.current()), terrain);
        if (line.isEmpty() || !RawPathSearch.allowedByCorridor(config, line)
                || !CoarseHeightAwarePlanner.clearsBuildings(line, 1)) return null;
        var box = Bounds.around(line, 0, 1);
        var trees = ObstacleJudge.planningTreeMask(level, box.minX(), box.minZ(), box.maxX(), box.maxZ(),
                ObstacleJudge.planningRoadRadius());
        for (int i = 1; i < line.size(); i++) {
            var from = line.get(i - 1);
            var to = line.get(i);
            if (trees.intersects(from.getX(), from.getZ(), to.getX(), to.getZ())) return null;
        }
        // 使用接坡标高提取桥隧草图，平面重搜会再次把折返缩短到无法接回的长度。
        var profile = CoarseTerrainProfilePlanner.applyHeightAwareModes(line, terrain, config, streams);
        return !profile.hasWater() && profile.sketch().gradeDeficit() == 0 ? profile : null;
    }

    /** 仅当两个坐标轴的行程合计也不够时才向外借坡长，三个转角均用斜边过渡。 */
    static List<BlockPos> proposal(BlockPos start, BlockPos goal, int width, int run, PathTerrainField terrain) {
        boolean downhill = start.getY() > goal.getY();
        var high = downhill ? start : goal;
        var low = downhill ? goal : start;
        int dx = low.getX() - high.getX(), dz = low.getZ() - high.getZ();
        int rise = high.getY() - low.getY();
        int length = Math.max(Math.abs(dx), Math.abs(dz));
        int lateral = Math.min(Math.abs(dx), Math.abs(dz));
        int missing = rise * run - length - lateral;
        int turn = Math.max((width + 2) / 3, run - 2);
        // 下端横向连接也要留出一次斜切，再把余量均分给两条路腿。
        int pitch = (lateral - turn + 1) / 2;
        if (missing <= 0 || pitch <= Math.max(width, 2 * turn)) return List.of();

        // 三处斜切各少走 turn 站，另留一次转弯的平滑余量，两条平行路腿分摊缺口。
        int reach = (missing + 4 * turn + 1) / 2;
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        int[] across = {0, 0, turn, pitch - turn, pitch, pitch, pitch + turn, lateral};
        int[] forward = {0, turn - reach, -reach, -reach, turn - reach, length - turn, length, length};
        var controls = new ArrayList<BlockPos>(across.length);
        for (int i = 0; i < across.length; i++) {
            int x = Integer.signum(dx) * (alongX ? forward[i] : across[i]);
            int z = Integer.signum(dz) * (alongX ? across[i] : forward[i]);
            var point = high.offset(x, 0, z);
            if (!terrain.contains(point.getX(), point.getZ())) return List.of();
            controls.add(point);
        }
        var line = PathPostProcessor.densifyStationGaps(controls, 1);
        for (int i = 0; i < line.size(); i++) {
            int descent = (int) Math.round((double) rise * i / (line.size() - 1));
            line.set(i, line.get(i).atY(high.getY() - descent));
        }
        // 新弯必须有完整的旱地采样。涉水、缺采或越窗时交回普通局部搜索。
        for (var station : PathPostProcessor.rasterizeStations(line, width)) {
            TaskFailures.throwIfInterrupted();
            for (var point : station.positions()) {
                int x = point.getX(), z = point.getZ();
                if (!terrain.hasAccurateSample(x, z) || terrain.isRoutingWater(x, z)) return List.of();
            }
        }
        return downhill ? line : line.reversed();
    }
}
