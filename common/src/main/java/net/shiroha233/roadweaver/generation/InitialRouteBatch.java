/* 文件职责：持有单次开局道路波次的输入、候选与修复结果，由协调器顺序推进。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.planning.ConflictWindowOps;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;

/** 状态只属于当前开局，工作线程结果由协调器收集后再合入，候选阶段不持久化。 */
final class InitialRouteBatch {
    final List<StructureConnection> tasks;
    final List<BlockPos> prewarmedPositions;
    final int configuredStep;
    final int localRepairStep;
    final int[] bounds;
    final List<Integer> tiers;
    final Map<PlannedPathKey, GenResult> resolved = new HashMap<>();
    final Map<PlannedPathKey, GenResult> protectedGapFallbacks = new HashMap<>();
    final Map<PlannedPathKey, ProfileConflict> profileFailures = new HashMap<>();
    final List<RoadData> generatedRoads = new ArrayList<>();
    List<StructureConnection> remaining;

    InitialRouteBatch(ServerLevel level, List<StructureConnection> tasks, List<BlockPos> prewarmedPositions) {
        this.tasks = List.copyOf(tasks);
        this.prewarmedPositions = prewarmedPositions;
        var pathfinding = ConfigService.get().pathfindingCost();
        configuredStep = pathfinding.effectivePathGridStep();
        localRepairStep = pathfinding.localRepairGridStep();
        bounds = ConflictWindowOps.initialSamplingBounds(level, tasks);
        tiers = RoutePrecisionRetryPolicy.initialBatchSteps(configuredStep);
        remaining = new ArrayList<>(tasks);
    }
}
