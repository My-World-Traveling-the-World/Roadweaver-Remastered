/* 文件职责：定义道路连接批次选择地形采样策略并产出原始路径的规划接口。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.PlannedRoute;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;

public interface RoadTerrainPlanningPort {
    Result plan(Request request);

    /** 区域规划按取消整轮重试。直连重算可单独识别本次粗搜耗尽时限。 */
    final class CoarsePathTimeout extends CancellationException {
        private final Runnable requireCurrent;

        CoarsePathTimeout(long timeoutMs, Runnable requireCurrent) {
            super("coarse path planning timed out after " + timeoutMs + "ms");
            this.requireCurrent = requireCurrent;
        }

        public void recordDirectTimeout() {
            requireCurrent.run();
            SearchBudgetPolicy.noteDeadline();
        }
    }

    /** 开局补线也保留已完成草稿，但不消费首轮寻路缓存。 */
    enum InitialSolvePass { NONE, CAPTURE, REPLAY, SUPPLEMENT }

    record Bounds(int minX, int minZ, int maxX, int maxZ) {
        public Bounds {
            if (maxX < minX || maxZ < minZ) {
                throw new IllegalArgumentException("invalid planning bounds");
            }
        }
    }

    record Request(ServerLevel level,
                   Bounds bounds,
                   List<StructureConnection> connections,
                   PathfindingCostConfig pathfinding,
                   BlockPos samplingCenter,
                   int samplingRadius,
                   InitialSolvePass initialSolvePass,
                   StructureConnection snapshotOwner) {
        public Request(ServerLevel level,
                       Bounds bounds,
                       List<StructureConnection> connections,
                       PathfindingCostConfig pathfinding) {
            this(level, bounds, connections, pathfinding, null, 0, InitialSolvePass.NONE, null);
        }

        public Request(ServerLevel level, Bounds bounds, List<StructureConnection> connections,
                       PathfindingCostConfig pathfinding, BlockPos samplingCenter, int samplingRadius) {
            this(level, bounds, connections, pathfinding, samplingCenter, samplingRadius, InitialSolvePass.NONE, null);
        }

        public Request(ServerLevel level, Bounds bounds, List<StructureConnection> connections,
                       PathfindingCostConfig pathfinding, BlockPos samplingCenter, int samplingRadius,
                       InitialSolvePass initialSolvePass) {
            this(level, bounds, connections, pathfinding, samplingCenter, samplingRadius, initialSolvePass, null);
        }

        /** 临时拼接口只负责寻路，结构快照仍属于实际道路，不给每个候选建立缓存。 */
        public static Request localSplice(ServerLevel level, Bounds bounds, StructureConnection slice,
                PathfindingCostConfig pathfinding, BlockPos center, int radius, StructureConnection owner) {
            return new Request(level, bounds, List.of(slice), pathfinding, center, radius, InitialSolvePass.NONE, owner);
        }

        public Request {
            Objects.requireNonNull(level, "level");
            Objects.requireNonNull(bounds, "bounds");
            connections = List.copyOf(connections == null ? List.of() : connections);
            PathfindingCostConfig snapshot = Objects.requireNonNull(pathfinding, "pathfinding").snapshot();
            snapshot.sanitize();
            pathfinding = snapshot;
            samplingRadius = Math.max(0, samplingRadius);
            Objects.requireNonNull(initialSolvePass, "initialSolvePass");
        }

        public boolean hasCircularSamplingMask() {
            return samplingCenter != null && samplingRadius > 0;
        }
    }

    record Result(TerrainSamplingMode mode,
                  Map<StructureConnection, List<net.minecraft.core.BlockPos>> paths) {
        public Result {
            Objects.requireNonNull(mode, "mode");
            LinkedHashMap<StructureConnection, List<net.minecraft.core.BlockPos>> copy = new LinkedHashMap<>();
            if (paths != null) {
                paths.forEach((connection, path) -> {
                    if (connection != null && path != null && !path.isEmpty()) {
                        copy.put(connection, PlannedRoute.freeze(path));
                    }
                });
            }
            paths = Map.copyOf(copy);
        }

        public static Result empty(TerrainSamplingMode mode) {
            return new Result(mode, Map.of());
        }
    }
}
