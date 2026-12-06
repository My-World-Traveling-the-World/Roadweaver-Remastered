package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 同走廊调坡仍经实际纵断面DP和整幅洞身验收，覆盖实测折返形状与真实硬约束。 */
final class ProfileFootprintHeightRepairTest {
    @Test
    void equalCenterHeightsStillRepairAnActualInterpolatedTunnelFootprintConflict() {
        var before = equalCenterFootprintProfile();
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        assertNotNull(clash);
        assertEquals(5, clash.earlier());
        assertEquals(17, clash.later());
        assertEquals(81, before.heights().get(clash.earlier()));
        assertEquals(81, before.heights().get(clash.later()));
        var centers = before.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        int firstY = net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator.getInterpolatedYNear(
                clash.column().getX(), clash.column().getZ(), centers, heights, clash.earlier(), 2);
        int lastY = net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator.getInterpolatedYNear(
                clash.column().getX(), clash.column().getZ(), centers, heights, clash.later(), 2);
        assertEquals(79, firstY);
        assertEquals(81, lastY, "碰撞来自邻站插值，两中心等高仍不足以证明整幅无争用");
        var road = new net.shiroha233.roadweaver.core.model.RoadData(5, 0, List.of(), List.of(),
                before.segments(), before.spans(), before.heights(), 17, 42);
        var calls = new AtomicInteger();
        var repaired = RoadProfileRecovery.repairFinalFootprint(road, line -> {
            calls.incrementAndGet();
            return coveredCorridorProfile(line, -1, -1, -1);
        }, (line, station, conflict, accept) -> fail("同高平台可以消除插值争用，无须改XY"),
                (profile, conflict) -> fail("成功候选不应记录终态拒绝"));
        assertEquals(1, calls.get(), "低中高相同只形成一案，仍走一次原正式DP");
        assertEquals(java.util.Collections.nCopies(before.segments().size(), 81), repaired.targetY());
        assertEquals(road.ownerA2dKey(), repaired.ownerA2dKey());
        assertEquals(road.ownerB2dKey(), repaired.ownerB2dKey());
        for (int i = 0; i < before.segments().size(); i++) {
            assertSame(before.segments().get(i), repaired.roadSegmentList().get(i));
        }
        assertDoesNotThrow(() -> RoadProfileRecovery.requireFinalFootprint(repaired));
        assertSame(repaired, RoadProfileRecovery.repairFinalFootprint(repaired,
                line -> fail("没有真实整幅碰撞时不得凭空改高或重新求解"),
                (line, station, conflict, accept) -> fail("无碰撞不应改线"),
                (profile, conflict) -> fail("无碰撞不写拒绝")));
    }

    @Test
    void anEqualHeightPlatformRejectionConsumesOnlyOneSharedTrial() {
        var before = equalCenterFootprintProfile();
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, clash.later(), clash.earlier(),
                before.heights().get(clash.later()), before.heights().get(clash.earlier()), clash.column());
        var budget = new ProfileFootprintHeightRepair.Budget(3);
        var calls = new AtomicInteger();
        assertNull(ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict, line -> {
            calls.incrementAndGet();
            throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 8, 8, 81, 80));
        }, java.util.function.Function.identity(), budget));
        assertEquals(1, calls.get(), "同高试案拒绝后也不能重复占用低中高三个名额");
        assertTrue(budget.take());
        assertTrue(budget.take());
        assertFalse(budget.take());
        assertFalse(unretainedConstraints(before.segments()).pinnedStations()[8]);
    }

    private static RoadProfileRecovery.Profile equalCenterFootprintProfile() {
        int[][] turn = {{-1,80,0},{-2,79,0},{-3,79,-1},{-4,79,-2},{-5,79,-3},{-6,80,-3},{-7,80,-2},
                {-7,81,-1},{-7,81,0},{-6,81,1},{-5,81,2},{-4,81,2},{-3,81,1},{-3,81,0}};
        var points = new java.util.ArrayList<BlockPos>();
        for (int z = 6; z >= 1; z--) points.add(new BlockPos(0, 81, z));
        points.add(new BlockPos(0, 80, 0));
        for (int[] point : turn) points.add(new BlockPos(point[0], point[1], point[2]));
        for (int z = -1; z >= -6; z--) points.add(new BlockPos(-3, 81, z));
        var stations = PathPostProcessor.rasterizeStations(points, 5);
        var tunnel = new RoadSpan(points.getFirst(), points.getLast(), SpanType.TUNNEL);
        var draft = new RoadProfileRecovery.Profile(stations, List.of(tunnel), points.stream().map(BlockPos::getY).toList());
        // 模拟已有合法中心剖面，先按逐站原高程通过正式DP，再交给真实整幅验收发现插值争用。
        return RoadProfileRecovery.solveRetainingExterior(stations, draft, stations,
                line -> coveredCorridorProfile(line, -1, -1, -1));
    }

    @Test
    void metadataInsertedStationsKeepTheExistingFlatDeckWhileNewExteriorStationsStayFree() {
        for (var type : List.of(SpanType.NETWORK_REUSE, SpanType.PROTECTED_GAP, SpanType.JUNCTION_ANCHOR)) {
            var original = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 4)
                    .mapToObj(i -> new BlockPos(i * 2, 150, 0)).toList(), 5);
            var span = new RoadSpan(original.get(1).middlePos(), original.get(3).middlePos(), type);
            var before = new RoadProfileRecovery.Profile(original, List.of(span), List.of(80, 80, 80, 80, 80));
            var candidate = unitInsertions(original);
            var solved = RoadProfileRecovery.solveRetainingExterior(original, before, candidate, line -> {
                var constraints = unretainedConstraints(line);
                assertFalse(constraints.pinnedStations()[1], "共用范围外的新列仍应按真实地形正常求解");
                assertFalse(constraints.pinnedStations()[7]);
                assertTrue(constraints.pinnedStations()[3]);
                assertTrue(constraints.pinnedStations()[5]);
                return retainedCorridorProfile(line, 78, 80, 80, -1, 0);
            });
            assertEquals(List.of(80, 79, 80, 80, 80, 80, 80, 79, 80), solved.heights(),
                    "原路面80不能因下方地形78被重算出虚拟79台阶");
            assertFalse(unretainedConstraints(candidate).pinnedStations()[3]);
        }
    }

    @Test
    void insertedHalfGradesAndExistingWholeGradesRetainTheirOwnPhysicalPermissions() {
        var halfOriginal = PathPostProcessor.rasterizeStations(List.of(new BlockPos(0, 150, 0),
                new BlockPos(4, 150, 0), new BlockPos(8, 150, 0)), 5);
        var half = new RoadProfileRecovery.Profile(halfOriginal, List.of(new RoadSpan(halfOriginal.getFirst().middlePos(),
                halfOriginal.getLast().middlePos(), SpanType.NETWORK_REUSE)), List.of(80, 82, 84));
        var halfCandidate = unitInsertions(halfOriginal);
        var halfSolved = RoadProfileRecovery.solveRetainingExterior(halfOriginal, half, halfCandidate, line -> {
            assertNull(RoadProfileRecovery.retainedWholeStepPairs(line.stream().map(RoadSegmentPlacement::middlePos).toList()));
            return retainedCorridorProfile(line, 78, 80, 84, -1, 0);
        });
        assertEquals(List.of(80, 81, 81, 82, 82, 83, 83, 84, 84), halfSolved.heights());
        var wholeOriginal = PathPostProcessor.rasterizeStations(List.of(new BlockPos(0, 150, 0),
                new BlockPos(2, 150, 0), new BlockPos(4, 150, 0)), 5).stream()
                .map(s -> new RoadSegmentPlacement(s.middlePos(), s.positions(), true)).toList();
        var whole = new RoadProfileRecovery.Profile(wholeOriginal, List.of(new RoadSpan(wholeOriginal.getFirst().middlePos(),
                wholeOriginal.getLast().middlePos(), SpanType.NETWORK_REUSE)), List.of(80, 82, 84));
        var wholeCandidate = unitInsertions(wholeOriginal);
        var solved = RoadProfileRecovery.solveRetainingExterior(wholeOriginal, whole, wholeCandidate, line -> {
            assertArrayEquals(new boolean[]{true, true, true}, RoadProfileRecovery.retainedWholeStepPairs(
                    line.stream().map(RoadSegmentPlacement::middlePos).toList()));
            return retainedCorridorProfile(line, 78, 80, 84, -1, 0);
        });
        assertEquals(List.of(80, 81, 82, 83, 84), solved.heights(),
                "正式入口关闭新建整格资格时，原路腿明确许可仍必须可用");
        assertTrue(solved.segments().stream().allMatch(RoadSegmentPlacement::steepGrade),
                "正式交付出口也要保留仍在使用的旧整格标记");
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(wholeCandidate.stream().map(RoadSegmentPlacement::middlePos).toList()));
        var unmarked = new java.util.ArrayList<>(wholeOriginal);
        var last = unmarked.getLast();
        unmarked.set(unmarked.size() - 1, new RoadSegmentPlacement(last.middlePos(), last.positions()));
        var missingPermission = new RoadProfileRecovery.Profile(unmarked, List.of(new RoadSpan(unmarked.getFirst().middlePos(),
                unmarked.getLast().middlePos(), SpanType.NETWORK_REUSE)), whole.heights());
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(unmarked,
                missingPermission, unitInsertions(unmarked), line -> retainedCorridorProfile(line, 78, 80, 84, -1, 0)),
                "只有两端共同明确标记的原路腿可延续整格许可");
    }

    @Test
    void retainedWholeGradeMarkingCannotSpreadFromMetadataOntoNewExteriorStations() {
        var original = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 4)
                .mapToObj(i -> new BlockPos(i * 2, 150, 0)).toList(), 5).stream()
                .map(s -> new RoadSegmentPlacement(s.middlePos(), s.positions(), true)).toList();
        var span = new RoadSpan(original.get(1).middlePos(), original.get(3).middlePos(), SpanType.NETWORK_REUSE);
        var before = new RoadProfileRecovery.Profile(original, List.of(span), List.of(80, 82, 84, 86, 88));
        var candidate = unitInsertions(original);
        var heights = IntStream.rangeClosed(80, 88).boxed().toList();
        RoadProfileRecovery.solveRetainingExterior(original, before, candidate, line -> {
            var marked = RoadProfileRecovery.retainPermittedSteepStations(line, heights);
            for (int i = 0; i < marked.size(); i++) {
                assertEquals(i >= 2 && i <= 6, marked.get(i).steepGrade(),
                        "只标记原共用路腿，外侧新列不能从邻近旧标记取得许可");
            }
            return new RoadProfileRecovery.Profile(marked, before.spans(), heights);
        });
        assertTrue(RoadProfileRecovery.retainPermittedSteepStations(candidate, heights).stream()
                .noneMatch(RoadSegmentPlacement::steepGrade), "退出作用域后不得泄漏旧路许可");
    }

    @Test
    void metadataInterpolationCannotOverrideANativeMainRoadPinOrAuthorizeANewDetour() {
        var original = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 4)
                .mapToObj(i -> new BlockPos(i * 2, 150, 0)).toList(), 5);
        var shared = new RoadSpan(original.get(1).middlePos(), original.get(3).middlePos(), SpanType.NETWORK_REUSE);
        var before = new RoadProfileRecovery.Profile(original, List.of(shared), List.of(80, 80, 80, 80, 80));
        var candidate = unitInsertions(original);
        var nativePin = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                original, before, candidate, line -> retainedCorridorProfile(line, 78, 80, 80, 3, 81)));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, nativePin.conflict().reason());
        assertEquals(3, nativePin.conflict().station());
        var changed = new java.util.ArrayList<>(candidate);
        var station = changed.get(3);
        changed.set(3, new RoadSegmentPlacement(station.middlePos().south(), station.positions(), true));
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                original, before, changed, line -> fail("共用区间改变XY时应先拒绝，不向新线扩散原许可")));
        assertEquals(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, rejected.conflict().reason());
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(candidate.stream().map(RoadSegmentPlacement::middlePos).toList()));
        assertFalse(unretainedConstraints(candidate).pinnedStations()[3]);
    }

    private static List<RoadSegmentPlacement> unitInsertions(List<RoadSegmentPlacement> original) {
        var source = original.stream().map(RoadSegmentPlacement::middlePos).toList();
        var dense = new java.util.ArrayList<>(PathPostProcessor.rasterizeStations(
                PathPostProcessor.densifyStationGaps(source, 1), 5));
        for (var station : original) dense.set(dense.stream().map(RoadSegmentPlacement::middlePos).toList()
                .indexOf(station.middlePos()), station);
        return dense;
    }

    private static RoadProfileRecovery.Profile retainedCorridorProfile(List<RoadSegmentPlacement> line,
            int surface, int firstHeight, int lastHeight, int nativeStation, int nativeHeight) {
        int n = line.size();
        int[] terrain = new int[n], pins = new int[n];
        Arrays.fill(terrain, surface);
        boolean[] fixed = new boolean[n];
        fixed[0] = fixed[n - 1] = true;
        pins[0] = firstHeight;
        pins[n - 1] = lastHeight;
        if (nativeStation >= 0) {
            fixed[nativeStation] = true;
            pins[nativeStation] = nativeHeight;
        }
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        var constraints = RoadProfileRecovery.retainHeightConstraints(centers,
                new ProfileDpSource.Constraints(pins, null, 8, null, fixed));
        var solved = TargetProfileRepair.solveForRoad(terrain, null, 8, 8, 1, 1, constraints,
                null, null, false, null, null, ignored -> new boolean[n], centers).orElseThrow();
        var heights = Arrays.stream(solved).boxed().toList();
        return new RoadProfileRecovery.Profile(RoadProfileRecovery.retainPermittedSteepStations(line, heights),
                List.of(), heights);
    }

    @Test
    void fixedCorridorPlatformsRepairBothObservedTunnelReturnShapesWithTheRealDp() {
        for (boolean e17 : List.of(true, false)) {
            var stations = observedReturn(e17, 28);
            var initial = coveredCorridorProfile(stations, -1, -1, -1);
            assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), initial, 5),
                    "正式DP只验中心坡限，实测折返仍应保留原来的整幅相交见证");
            var calls = new AtomicInteger();
            var repaired = RoadProfileRecovery.solve(stations, 5, candidate -> {
                calls.incrementAndGet();
                if (candidate != stations) {
                    assertNotSame(stations, candidate, "同走廊候选必须触发正式重算入口");
                    for (int i = 0; i < stations.size(); i++) assertSame(stations.get(i), candidate.get(i));
                }
                return coveredCorridorProfile(candidate, -1, -1, -1);
            }, (line, station, conflict, accept) -> fail("足长引道应先由同走廊平台修复，无须XY改线"));
            assertTrue(calls.get() > 1);
            assertEquals(initial.heights().getFirst(), repaired.heights().getFirst());
            assertEquals(initial.heights().getLast(), repaired.heights().getLast());
            assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), repaired, 5));
            for (int i = 2; i < repaired.heights().size(); i++) {
                assertTrue(Math.abs(repaired.heights().get(i) - repaired.heights().get(i - 2)) <= 1,
                        "平台外侧重排仍遵守普通半格坡");
            }
            assertFalse(unretainedConstraints(stations).pinnedStations()[stations.size() / 2]);
        }
    }

    @Test
    void aShortObservedReturnCannotFlattenByMovingItsRealEndpoints() {
        var stations = observedReturn(false, 0);
        var initial = coveredCorridorProfile(stations, -1, -1, -1);
        assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), initial, 5));
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(stations, 5,
                candidate -> coveredCorridorProfile(candidate, -1, -1, -1),
                (line, station, conflict, accept) -> {}), "可用坡长不足，平台不能移走两端真实高度");
        assertFalse(unretainedConstraints(stations).pinnedStations()[4]);
    }

    @Test
    void twoIndependentTunnelReturnsKeepTheFirstHeightRepairWhileRepairingTheSecond() {
        var points = new java.util.ArrayList<>(observedReturn(false, 28).stream()
                .map(RoadSegmentPlacement::middlePos).toList());
        points.addAll(observedReturn(true, 28).stream().map(s -> s.middlePos().offset(80, 7, -90)).toList());
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(points, 5, 1);
        var initial = coveredCorridorProfile(stations, -1, -1, -1);
        var firstAccepted = new AtomicReference<RoadProfileRecovery.Profile>();
        var result = RoadProfileRecovery.solve(stations, 5, line -> {
            var solved = coveredCorridorProfile(line, -1, -1, -1);
            var first = firstAccepted.get();
            if (first != null) {
                for (int i = 0; i < 55; i++) assertEquals(first.heights().get(i), solved.heights().get(i),
                        "处理远处第二个折返时，已验收的第一段高程须直接保留");
            }
            if (line != stations && solved.heights().get(30) != initial.heights().get(30)) firstAccepted.compareAndSet(null, solved);
            return solved;
        }, (line, station, conflict, accept) -> fail("两处有充足引道的洞内相交均应在同走廊解开"));
        assertNotNull(firstAccepted.get());
        assertNotEquals(initial.heights(), result.heights());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
        assertEquals(initial.heights().getFirst(), result.heights().getFirst());
        assertEquals(initial.heights().getLast(), result.heights().getLast());
    }

    @Test
    void aLaterConflictCanRejectOnePlatformAndTryTheNextWithinTheSharedBudget() {
        var points = new java.util.ArrayList<>(observedReturn(true, 28).stream()
                .limit(40).map(RoadSegmentPlacement::middlePos).toList());
        var last = points.getLast();
        for (int i = 1; i <= 28; i++) points.add(last.east(i));
        var stations = PathPostProcessor.rasterizeStations(points, 5);
        var before = coveredCorridorProfile(stations, -1, -1, -1);
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, clash.later(), clash.earlier(),
                before.heights().get(clash.later()), before.heights().get(clash.earlier()), clash.column());
        var accepted = new AtomicInteger();
        var repaired = ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict,
                line -> coveredCorridorProfile(line, -1, -1, -1), candidate -> {
                    if (accepted.getAndIncrement() == 0) throw new ProfileConflict.Rejected(conflict);
                    return candidate;
                }, new ProfileFootprintHeightRepair.Budget(3));
        assertNotNull(repaired, "一案局部可行而后续整路失败时，还须比较本处剩余平台高度");
        assertEquals(2, accepted.get());
        var limited = new AtomicInteger();
        assertNull(ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict,
                line -> coveredCorridorProfile(line, -1, -1, -1), candidate -> {
                    limited.incrementAndGet();
                    throw new ProfileConflict.Rejected(conflict);
                }, new ProfileFootprintHeightRepair.Budget(1)));
        assertEquals(1, limited.get(), "后续递归与当前试案共用总额度，失败重试不能重置预算");
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict,
                        line -> coveredCorridorProfile(line, -1, -1, -1), candidate -> {
                            throw new java.util.concurrent.CancellationException("cancel-planning");
                        }, new ProfileFootprintHeightRepair.Budget(3)));
        assertFalse(unretainedConstraints(stations).pinnedStations()[34]);
    }

    @Test
    void platformTrialsKeepNativePinsBridgeFloorsCoverageAndMetadata() {
        var stations = observedReturn(false, 28);
        var before = coveredCorridorProfile(stations, -1, -1, -1);
        int first = 30, last = 39, station = 34, platform = 81;
        var pin = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingPlatform(
                before, first, last, platform, line -> coveredCorridorProfile(line, station, -1, -1)));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, pin.conflict().reason());
        assertEquals(station, pin.conflict().station());
        var deck = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingPlatform(
                before, first, last, platform, line -> coveredCorridorProfile(line, -1, station, -1)));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, deck.conflict().reason());
        var cover = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingPlatform(
                before, first, last, platform, line -> coveredCorridorProfile(line, -1, -1, station)));
        assertEquals(ProfileConflict.Reason.COVER, cover.conflict().reason());
        var protectedSpan = new RoadSpan(stations.get(28).middlePos(), stations.get(41).middlePos(), SpanType.NETWORK_REUSE);
        var shared = new RoadProfileRecovery.Profile(stations, List.of(before.spans().getFirst(), protectedSpan), before.heights());
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), shared, 5);
        var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, clash.later(), clash.earlier(),
                shared.heights().get(clash.later()), shared.heights().get(clash.earlier()), clash.column());
        assertNull(ProfileFootprintHeightRepair.tryCandidates(shared, 5, conflict,
                line -> coveredCorridorProfile(line, -1, -1, -1)), "主路区间真实高程不能由平台候选压平");
        assertFalse(unretainedConstraints(stations).pinnedStations()[station], "各类拒绝后均清理临时作用域");
    }

    @Test
    void platformScopeRestoresAnEnclosingScopeAndKeepsItsOriginalWholeStepPermission() {
        var original = observedReturn(false, 28);
        var marked = new java.util.ArrayList<>(original);
        for (int i = 0; i < 3; i++) {
            var station = marked.get(i);
            marked.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), true));
        }
        var before = coveredCorridorProfile(marked, -1, -1, -1);
        RoadProfileRecovery.solveRetainingExterior(marked, before, marked, line -> {
            var outside = unretainedConstraints(line);
            var pairs = RoadProfileRecovery.retainedWholeStepPairs(line.stream().map(RoadSegmentPlacement::middlePos).toList());
            assertNotNull(pairs);
            assertThrows(IllegalStateException.class, () -> RoadProfileRecovery.solveRetainingPlatform(before, 30, 39, 81,
                    ignored -> {
                        var platformPins = unretainedConstraints(line);
                        assertEquals(81, platformPins.pin()[34]);
                        var nested = assertThrows(ProfileConflict.Rejected.class,
                                () -> RoadProfileRecovery.solveRetainingPlatform(before, 30, 39, 85, value -> before));
                        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, nested.conflict().reason());
                        assertEquals(81, unretainedConstraints(line).pin()[34], "内层冲突不能覆盖外层平台试案");
                        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                                marked, before, marked, value -> before));
                        assertArrayEquals(platformPins.pin(), unretainedConstraints(line).pin());
                        throw new IllegalStateException("platform-rejected");
                    }));
            assertArrayEquals(outside.pin(), unretainedConstraints(line).pin());
            assertArrayEquals(outside.pinnedStations(), unretainedConstraints(line).pinnedStations());
            assertArrayEquals(pairs, RoadProfileRecovery.retainedWholeStepPairs(line.stream()
                    .map(RoadSegmentPlacement::middlePos).toList()));
            return before;
        });
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(marked.stream().map(RoadSegmentPlacement::middlePos).toList()));
        assertFalse(unretainedConstraints(marked).pinnedStations()[34]);
    }

    @Test
    void insertedUnitStationsRetainAllOriginalHeightsAsAnObjectSubsequence() {
        var original = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 4)
                .mapToObj(i -> new BlockPos(i * 2, 80 + i, 0)).toList(), 5);
        var candidate = new java.util.ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < original.size(); i++) {
            candidate.add(original.get(i));
            if (i + 1 < original.size()) {
                var middle = original.get(i).middlePos().east();
                candidate.add(new RoadSegmentPlacement(middle, List.of(middle.atY(0))));
            }
        }
        var before = new RoadProfileRecovery.Profile(original, List.of(), List.of(80, 81, 82, 83, 84));
        RoadProfileRecovery.solveRetainingExterior(original, before, candidate, line -> {
            var pins = unretainedConstraints(line);
            for (int i = 0; i < line.size(); i++) {
                assertEquals((i & 1) == 0, pins.pinnedStations()[i]);
                if ((i & 1) == 0) assertEquals(80 + i / 2, pins.pin()[i]);
            }
            return before;
        });
        var draftHeights = new java.util.ArrayList<>(before.heights());
        draftHeights.set(2, 85);
        var failedDraft = new RoadProfileRecovery.Profile(original, List.of(), draftHeights);
        var calls = new AtomicInteger();
        var repaired = RoadProfileRecovery.solveRetainingExterior(original, failedDraft, candidate, line -> {
            calls.incrementAndGet();
            int n = line.size();
            int[] terrain = new int[n];
            Arrays.fill(terrain, 80);
            var constraints = unretainedConstraints(line);
            var heights = TargetProfileRepair.solveForRoad(terrain, null, 8, 8, 1, 1, constraints,
                    ignored -> new boolean[n]).orElseThrow();
            return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(heights).boxed().toList());
        });
        assertTrue(calls.get() > 1, "补单位站后，原节点中的临时尖峰仍可按正式见证释放");
        assertEquals(80, repaired.heights().getFirst());
        assertEquals(84, repaired.heights().getLast());
        assertEquals(82, repaired.heights().get(4));
    }

    private static ProfileDpSource.Constraints unretainedConstraints(List<RoadSegmentPlacement> line) {
        return RoadProfileRecovery.retainHeightConstraints(line.stream().map(RoadSegmentPlacement::middlePos).toList(),
                new ProfileDpSource.Constraints(new int[line.size()], null, 8, null, new boolean[line.size()]));
    }

    private static List<RoadSegmentPlacement> observedReturn(boolean e17, int approach) {
        int[][] offsets = e17 ? new int[][] {
                {0,0,0},{0,-1,-1},{0,-1,-2},{0,-2,-3},{0,-2,-4},{0,-3,-5},
                {0,-3,-6},{0,-4,-7},{1,-4,-6},{2,-5,-5},{3,-5,-6},{4,-6,-7}}
                : new int[][] {{0,0,0},{1,1,0},{2,1,0},{3,2,0},{4,2,0},{5,3,0},{6,3,0},
                {7,4,1},{8,4,1},{7,5,0},{6,5,-1},{5,6,-2},{4,6,-3},{4,7,-4}};
        var points = new java.util.ArrayList<BlockPos>();
        for (int i = approach; i > 0; i--) points.add(e17 ? new BlockPos(0, 80, i) : new BlockPos(-i, 80, 0));
        for (int[] offset : offsets) points.add(new BlockPos(offset[0], 80 + offset[1], offset[2]));
        var last = points.getLast();
        for (int i = 1; i <= approach; i++) points.add(last.north(i));
        return PathPostProcessor.rasterizeStations(points, 5);
    }

    private static RoadProfileRecovery.Profile coveredCorridorProfile(List<RoadSegmentPlacement> line,
            int nativePin, int deckStation, int shallowStation) {
        int n = line.size();
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] terrain = new int[n], deck = new int[n];
        Arrays.fill(terrain, 120);
        Arrays.fill(deck, Integer.MIN_VALUE);
        if (shallowStation >= 0) terrain[shallowStation] = 88;
        if (deckStation >= 0) deck[deckStation] = 82;
        boolean[] covered = new boolean[n], fixed = new boolean[n];
        Arrays.fill(covered, true);
        fixed[0] = fixed[n - 1] = true;
        if (nativePin >= 0) {
            int[] pin = new int[n];
            pin[0] = centers.getFirst().getY();
            pin[n - 1] = centers.getLast().getY();
            fixed[nativePin] = true;
            pin[nativePin] = centers.get(nativePin).getY();
            RoadProfileRecovery.retainHeightConstraints(centers,
                    new ProfileDpSource.Constraints(pin, covered, 8, deck, fixed));
        }
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        var solved = TargetProfileSolver.applyProfileSolver(null, centers, terrain, terrain, null, covered, fixed,
                centers.getFirst().getY(), centers.getLast().getY(),
                net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config),
                new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(8, 8, 8, 8, 8, 3), null,
                (ground, crossing, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(
                        ground, crossing, cut, fill, step, two, constraints, null, null, false,
                        ignored -> { var selected = new boolean[n]; Arrays.fill(selected, true); return selected; }, centers),
                (station, clearance) -> Integer.MIN_VALUE, deck).orElseThrow();
        var tunnel = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        return new RoadProfileRecovery.Profile(line, List.of(tunnel), Arrays.stream(solved).boxed().toList());
    }

}
