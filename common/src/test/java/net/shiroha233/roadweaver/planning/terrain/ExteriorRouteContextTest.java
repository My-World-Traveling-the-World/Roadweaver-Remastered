package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExteriorRouteContextTest {
    @Test
    void theRecorded1056ReturnSeesTheRetainedLegWithoutHardRejectingItsHeight() {
        var path = recordedReturn();
        var context = new ExteriorRouteContext(path, 6, 13, 5, true, AccurateGradeRepairPlanner.EdgeObstacle.NONE);
        assertTrue(context.penalty(path.get(10), path.get(11)) > 0.0D,
                "实测窗口从976起，972外腿仍应参与选线代价");
        assertFalse(context.blocked(path.get(10), path.get(11)), "外腿仍可联动调高，不能按草稿高程直接硬剪");
        assertEquals(0.0D, context.penalty(path.get(6), path.get(7)), "正常离开入口的连续接坡保持原造价");
        assertEquals(0.0D, context.penalty(path.get(10).above(20), path.get(11).above(20)),
                "足够高的另一层仍可比较");
        assertTrue(context.penalized() > 0);
    }

    @Test
    void eachSearchReadsTheLatestExteriorDraftAndKeepsTheExistingHardObstacle() {
        var path = new ArrayList<>(recordedReturn());
        var old = new ExteriorRouteContext(path, 6, 13, 5, true, (from, to) -> to.getZ() == -2);
        assertTrue(old.penalty(path.get(10), path.get(11)) > 0.0D);
        assertTrue(old.blocked(path.get(10), path.get(11)));
        for (int i = 0; i <= 6; i++) path.set(i, path.get(i).atY(86));
        var refitted = new ExteriorRouteContext(path, 6, 13, 5, true, AccurateGradeRepairPlanner.EdgeObstacle.NONE);
        assertEquals(0.0D, refitted.penalty(path.get(10), path.get(11)),
                "外腿已由正式重算调平时，新搜索不能继续使用旧高度罚价");
        var flat = List.of(new BlockPos(-8, 80, 0), new BlockPos(0, 80, 0), new BlockPos(8, 80, 0));
        var allInside = new ExteriorRouteContext(flat, 0, 2, 5, true, AccurateGradeRepairPlanner.EdgeObstacle.NONE);
        assertEquals(0, allInside.edgeCount());
        assertEquals(0.0D, allInside.penalty(flat.get(0), flat.get(1)));
    }

    @Test
    void negativeTilesAndTwoOldLayersCannotHideTheLowerRetainedLeg() {
        var path = List.of(new BlockPos(-24, 80, -16), new BlockPos(-16, 80, -16),
                new BlockPos(-8, 80, -16), new BlockPos(-8, 100, -8), new BlockPos(-16, 100, -16),
                new BlockPos(0, 100, -16), new BlockPos(16, 100, -16), new BlockPos(24, 100, -16));
        var context = new ExteriorRouteContext(path, 6, 7, 5, true, AccurateGradeRepairPlanner.EdgeObstacle.NONE);
        assertTrue(context.penalty(new BlockPos(-17, 85, -16), new BlockPos(-15, 85, -16)) > 0.0D,
                "同列两层均须留在文脉中，不能只保留最后一次经过的高层");
        assertEquals(0.0D, context.penalty(new BlockPos(-17, 80, -16), new BlockPos(-15, 80, -16)),
                "同高汇入与高处足净空路腿不增加罚价");
    }

    @Test
    void aLaterReturnNearTheEntryDoesNotInheritTheInitialApproachExemption() {
        var path = List.of(new BlockPos(-8, 80, 0), new BlockPos(0, 80, 0), new BlockPos(8, 80, 0));
        var context = new ExteriorRouteContext(path, 1, 2, 5, true, AccurateGradeRepairPlanner.EdgeObstacle.NONE);
        assertEquals(0.0D, context.penalty(path.get(1), new BlockPos(2, 81, 0), 0.0D));
        assertTrue(context.penalty(new BlockPos(1, 85, 0), new BlockPos(3, 85, 0), 20.0D) > 0.0D,
                "绕离入口后从前半平面返回仍要比较外腿净空");
        assertTrue(context.penalty(new BlockPos(1, 85, 0), new BlockPos(3, 85, 0)) > 0.0D,
                "调用方没有行程证据时只给实际入口首边豁免");
    }

    @Test
    void theNormalLocalSearchUsesSoftEdgeCostToChooseAnOpenAlternative() throws ReflectiveOperationException {
        var calls = new AtomicInteger();
        var obstacle = new AccurateGradeRepairPlanner.EdgeObstacle() {
            @Override public boolean blocked(BlockPos from, BlockPos to) { return false; }
            @Override public double penalty(BlockPos from, BlockPos to) {
                calls.incrementAndGet();
                return to.getZ() == 0 && to.getX() > 2 && to.getX() < 14 ? 10_000.0D : 0.0D;
            }
        };
        var path = List.of(new BlockPos(0, 80, 0), new BlockPos(16, 80, 0));
        var route = LocalRouteSearch.findLocalRoute(path, flatSampler(), new PathfindingCostConfig(),
                new LocalRouteSearch.Window(8, 2, null, null),
                new LocalRouteSearch.Constraints(obstacle, true, 0, 64, false, 3, 1),
                candidate -> true);
        assertNotNull(route);
        assertTrue(calls.get() > 0, "正式搜索入口必须消费外腿软代价");
        assertTrue(route.stream().anyMatch(pos -> pos.getZ() != 0), "代价较高的直线旁仍有可选通路");
        assertEquals(path.getFirst(), route.getFirst());
        assertEquals(path.getLast(), route.getLast());
    }

    private static List<BlockPos> recordedReturn() {
        int[][] relative = {{0,0,0},{1,1,0},{2,1,0},{3,2,0},{4,2,0},{5,3,0},{6,3,0},
                {7,4,1},{8,4,1},{7,5,0},{6,5,-1},{5,6,-2},{4,6,-3},{4,7,-4}};
        var path = new ArrayList<BlockPos>();
        for (var point : relative) path.add(new BlockPos(point[0], 80 + point[1], point[2]));
        return path;
    }

    private static AccurateHeightSampler flatSampler() throws ReflectiveOperationException {
        var backend = new AccurateHeightBackend() {
            @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                throw new AssertionError("局部搜索应只采请求列");
            }
            @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                var samples = new HashMap<Long, AccurateHeightSample>();
                for (var pos : positions) samples.put(AccurateHeightSample.key(pos.getX(), pos.getZ()),
                        new AccurateHeightSample(96, 96, 96));
                return samples;
            }
            @Override public String backendName() { return "exterior-route-context"; }
        };
        var constructor = AccurateHeightSampler.class.getDeclaredConstructor(ServerLevel.class, AccurateHeightBackend.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, backend);
    }
}
