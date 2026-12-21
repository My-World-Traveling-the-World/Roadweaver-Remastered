/* 文件职责：核对局部路幅修复暴露的终点拒因能够回到原站序，并启动扩大绕行。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProfileConstraintFeedbackTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void saved1056WitnessIncludesTheRemoteEndpointBeforeRepeatingTheNarrowBend() throws Exception {
        RoadData road;
        try (var input = getClass().getResourceAsStream("/construction/1056-postprocessed-clearance.json.gz");
             var reader = new java.io.InputStreamReader(new java.util.zip.GZIPInputStream(input),
                     java.nio.charset.StandardCharsets.UTF_8)) {
            road = RoadData.CODEC.parse(com.mojang.serialization.JsonOps.INSTANCE,
                    com.google.gson.JsonParser.parseReader(reader)).getOrThrow();
        }
        var clash = net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.findFootprintClash(
                road, List.of(), i -> false);
        assertNotNull(clash);
        assertEquals(921, clash.earlier());
        assertEquals(925, clash.later());
        var witnesses = new java.util.ArrayList<ProfileConflict>();
        var retained = RoadProfileRecovery.repairFinalFootprint(road,
                candidate -> {
                    int limiter = candidate.indexOf(road.roadSegmentList().get(749));
                    throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                            candidate.size() - 1, limiter, road.targetY().getLast(), 178));
                }, (path, station, conflict, accept) -> witnesses.add(conflict), (profile, conflict) -> {});
        assertEquals(road.targetY(), retained.targetY());
        assertEquals(road.roadSegmentList(), retained.roadSegmentList());
        assertTrue(retained.hasProtectedGap(), "扩大绕行无解后保留缺口，其余路段继续交付");
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator
                .findFootprintClash(retained, List.of(), i -> false) == null);
        assertFalse(witnesses.isEmpty());
        var endpoint = witnesses.getFirst();
        assertEquals(954, endpoint.station());
        assertEquals(749, endpoint.limitingStation());
        assertEquals(215, endpoint.requiredMinY());
        assertEquals(178, endpoint.reachableMaxY());
        assertTrue(witnesses.stream().anyMatch(conflict -> conflict.station() == 925),
                "扩大绕行未找到方案时，原来的真实净空冲突仍须保留");
    }

    @Test
    void footprintRepairCanExpandToTheEndpointWitnessWithoutChangingItsHeight() {
        var source = returnRoute(2);
        var wide = returnRoute(8);
        var stations = PathMetricsOps.rasterizeLocalRepair(source, 5);
        var heights = stations.stream().map(station -> station.middlePos().getY()).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), stations, List.of(), heights, 12, 34);
        var expanded = new AtomicBoolean();
        var searches = new AtomicInteger();
        var repaired = RoadProfileRecovery.repairFinalFootprint(road, candidate -> {
            if (expanded.get()) {
                return new RoadProfileRecovery.Profile(candidate, List.of(),
                        candidate.stream().map(station -> station.middlePos().getY()).toList());
            }
            // 注入远端硬约束拒因，测试恢复编排；真实坡度与地形由整路回放另行核对。
            throw new ProfileConflict.Rejected(new ProfileConflict(
                    ProfileConflict.Reason.LOCKED_HEIGHT, candidate.size() - 1, 1, 72, 40));
        }, (path, station, conflict, accept) -> {
            searches.incrementAndGet();
            assertEquals(stations.size() - 1, conflict.station(), "不能继续只围绕原来的共列冲突重搜");
            assertEquals(1, conflict.limitingStation());
            assertEquals(stations.get(1).middlePos(), conflict.repairCenter());
            assertEquals(72, conflict.requiredMinY(), "扩大绕行必须保留原终点高程");
            expanded.set(true);
            assertTrue(accept.test(wide));
        }, (profile, conflict) -> fail("已交付无全幅冲突的扩大绕行，不应记录终态失败"));
        assertEquals(1, searches.get());
        assertEquals(road.ownerA2dKey(), repaired.ownerA2dKey());
        assertEquals(road.ownerB2dKey(), repaired.ownerB2dKey());
        assertEquals(heights.getFirst(), repaired.targetY().getFirst());
        assertEquals(heights.getLast(), repaired.targetY().getLast());
        assertDoesNotThrow(() -> RoadProfileRecovery.requireFinalFootprint(repaired));
    }

    @Test
    void aNewLimiterKeepsTheLocalRerouteWhileTheRemoteEndpointIsRepaired() {
        var original = PathMetricsOps.rasterizeLocalRepair(returnRoute(2), 5);
        var heights = original.stream().map(station -> station.middlePos().getY()).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), original, List.of(), heights, 12, 34);
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(),
                new RoadProfileRecovery.Profile(original, List.of(), heights), 5);
        assertNotNull(clash);
        var calls = new AtomicInteger();
        var complete = new java.util.ArrayList<>(returnRoute(8).subList(0, 6));
        complete.addAll(List.of(new BlockPos(60, 68, 18), new BlockPos(60, 72, 45),
                new BlockPos(32, 72, 45), returnRoute(8).getLast()));
        var repaired = RoadProfileRecovery.repairFinalFootprint(road, candidate -> {
            boolean localMoved = candidate.stream().anyMatch(p -> p.middlePos().getX() == 6
                    && p.middlePos().getZ() == 8);
            if (!localMoved) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW,
                        clash.later(), clash.earlier(), heights.get(clash.later()), heights.get(clash.earlier())));
            }
            if (candidate.stream().noneMatch(p -> p.middlePos().getX() == 60 && p.middlePos().getZ() == 45)) {
                int limiter = java.util.stream.IntStream.range(0, candidate.size())
                        .filter(i -> candidate.get(i).middlePos().getX() == 6
                                && candidate.get(i).middlePos().getZ() == 8).findFirst().orElseThrow();
                assertTrue(original.stream().noneMatch(station -> station == candidate.get(limiter)),
                        "限制站确实来自新改线，不能靠旧站对象身份才能回传");
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                        candidate.size() - 1, limiter, 72, 40));
            }
            return new RoadProfileRecovery.Profile(candidate, List.of(),
                    candidate.stream().map(station -> station.middlePos().getY()).toList());
        }, (path, station, conflict, accept) -> {
            if (calls.getAndIncrement() == 0) {
                assertFalse(accept.test(returnRoute(8)), "局部冲突已绕开，远端真实锁高仍需修复");
                return;
            }
            assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, conflict.reason());
            assertEquals(path.size() - 1, conflict.station(), "端点站号属于当前已改线候选");
            assertEquals(72, conflict.requiredMinY());
            assertTrue(path.stream().anyMatch(p -> p.getX() == 6 && p.getZ() == 8),
                    "接坡搜索须带上上一处改线，不能重新丢回原窄弯");
            assertEquals(new BlockPos(6, 0, 8), path.get(conflict.limitingStation()).atY(0));
            assertEquals(path.get(conflict.limitingStation()), conflict.repairCenter());
            assertTrue(accept.test(complete));
        }, (profile, conflict) -> fail("联立修复成功后不应留下原冲突"));
        assertEquals(2, calls.get());
        assertEquals(heights.getFirst(), repaired.targetY().getFirst());
        assertEquals(heights.getLast(), repaired.targetY().getLast());
        assertDoesNotThrow(() -> RoadProfileRecovery.requireFinalFootprint(repaired));
        assertEquals(road.roadSegmentList(), original, "原路稿在试案期间保持原样");
    }

    private static List<BlockPos> returnRoute(int separation) {
        return List.of(new BlockPos(0, 64, 0), new BlockPos(12, 64, 0),
                new BlockPos(12, 64, separation), new BlockPos(0, 68, separation),
                new BlockPos(0, 68, 18), new BlockPos(44, 68, 18),
                new BlockPos(44, 68, 28), new BlockPos(32, 72, 28), new BlockPos(32, 72, 36));
    }
}
