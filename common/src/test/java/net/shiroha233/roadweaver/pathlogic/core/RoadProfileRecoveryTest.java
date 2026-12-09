package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntBiFunction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.atomic.AtomicReference;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 模拟勘测中一列深凹和旁边的缓坡；用真实施工剖面验证候选，不能靠 fake 宣称绕路成功。 */
final class RoadProfileRecoveryTest {
    private String previousProfileMode;

    @org.junit.jupiter.api.BeforeEach
    void selectDpForDpRegression() {
        previousProfileMode = System.getProperty("roadweaver.profileSolver");
        System.setProperty("roadweaver.profileSolver", "dp");
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProfileMode() {
        if (previousProfileMode == null) System.clearProperty("roadweaver.profileSolver");
        else System.setProperty("roadweaver.profileSolver", previousProfileMode);
    }

    @Test
    void aLocalRerouteCanRepairConflictingDraftHeightsBeyondItsGeometryWindow() {
        var stations = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 30)
                .mapToObj(x -> new BlockPos(x, 80, 0)).toList(), 5);
        var draft = new java.util.ArrayList<>(Collections.nCopies(stations.size(), 80));
        draft.set(9, 82);
        var before = new RoadProfileRecovery.Profile(stations, List.of(), List.copyOf(draft));
        var candidate = new java.util.ArrayList<>(stations);
        candidate.set(20, new RoadSegmentPlacement(new BlockPos(20, 80, 1), stations.get(20).positions()));
        var calls = new AtomicInteger();
        var solved = RoadProfileRecovery.solveRetainingExterior(stations, before, candidate, line -> {
            calls.incrementAndGet();
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            var constraints = new ProfileDpSource.Constraints(new int[line.size()], null, 8, null,
                    new boolean[line.size()]);
            var enclosing = RoadProfileRecovery.retainHeightConstraints(centers, constraints);
            var nested = new RoadProfileRecovery.Profile(line, List.of(), Collections.nCopies(line.size(), 60));
            assertThrows(IllegalStateException.class, () -> RoadProfileRecovery.solveRetainingExterior(line, nested, line,
                    ignored -> { throw new IllegalStateException("nested-rejected"); }));
            var restored = RoadProfileRecovery.retainHeightConstraints(centers, constraints);
            assertArrayEquals(enclosing.pin(), restored.pin(), "嵌套拒绝必须恢复本轮已扩大的外层锁高范围");
            assertArrayEquals(enclosing.pinnedStations(), restored.pinnedStations());
            return flatRetainedProfile(line, 80, -1);
        });
        assertTrue(calls.get() > 1, "先保留草稿，再按真实高度见证扩大修复范围");
        assertEquals(Collections.nCopies(stations.size(), 80), solved.heights(),
                "几何窗口在20站，9站的临时两格尖峰也应能由正式DP消除");
        assertSame(stations.get(3), solved.segments().get(3));
        assertEquals(80, solved.heights().get(3), "限制区间之外仍接回原高程");
        var outside = RoadProfileRecovery.retainHeightConstraints(candidate.stream()
                .map(RoadSegmentPlacement::middlePos).toList(), new ProfileDpSource.Constraints(
                        new int[candidate.size()], null, 8, null, new boolean[candidate.size()]));
        assertFalse(outside.pinnedStations()[9], "整个求解退出后不能泄漏临时锁高");
    }

    @Test
    void sharedRoadHeightsCannotBeReleasedWithConflictingDraftHeights() {
        var stations = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 30)
                .mapToObj(x -> new BlockPos(x, 80, 0)).toList(), 5);
        var draft = new java.util.ArrayList<>(Collections.nCopies(stations.size(), 80));
        draft.set(9, 82);
        var shared = new RoadSpan(stations.get(8).middlePos(), stations.get(10).middlePos(), SpanType.NETWORK_REUSE);
        var before = new RoadProfileRecovery.Profile(stations, List.of(shared), List.copyOf(draft));
        var candidate = new java.util.ArrayList<>(stations);
        candidate.set(20, new RoadSegmentPlacement(new BlockPos(20, 80, 1), stations.get(20).positions()));
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(stations, before,
                candidate, line -> flatRetainedProfile(line, 80, -1)),
                "主路实际标高必须保持，不可借解锁草稿改高");
    }

    @Test
    void provisionalTunnelAndBridgeSpansFollowTheProfileExpansion() {
        var stations = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 30)
                .mapToObj(x -> new BlockPos(x, 80, 0)).toList(), 5);
        var candidate = new java.util.ArrayList<>(stations);
        candidate.set(20, new RoadSegmentPlacement(new BlockPos(20, 80, 1), stations.get(20).positions()));
        var heights = new java.util.ArrayList<>(Collections.nCopies(stations.size(), 80));
        heights.set(9, 82);
        for (var type : List.of(SpanType.TUNNEL, SpanType.TUNNEL_JUNCTION, SpanType.BRIDGE)) {
            var span = new RoadSpan(stations.get(8).middlePos(), stations.get(10).middlePos(), type);
            var before = new RoadProfileRecovery.Profile(stations, List.of(span), heights);
            var calls = new AtomicInteger();
            var solved = RoadProfileRecovery.solveRetainingExterior(stations,
                    before, candidate, line -> {
                        calls.incrementAndGet();
                        return flatRetainedProfile(line, 80, -1);
                    });
            assertTrue(calls.get() > 1, "临时桥隧跨度不能把失败草稿锁成硬约束");
            assertEquals(Collections.nCopies(stations.size(), 80), solved.heights(),
                    "尚未终验的洞身和桥跨要跟随接坡重新安排高度");
        }
    }

    @Test
    void expandingDraftHeightsStillRejectsImpossibleRealEndpointAndCoveredPins() {
        var stations = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 30)
                .mapToObj(x -> new BlockPos(x, 80, 0)).toList(), 5);
        var candidate = new java.util.ArrayList<>(stations);
        candidate.set(20, new RoadSegmentPlacement(new BlockPos(20, 80, 1), stations.get(20).positions()));
        var draft = new java.util.ArrayList<>(Collections.nCopies(stations.size(), 80));
        draft.set(draft.size() - 1, 110);
        var endpoint = new RoadProfileRecovery.Profile(stations, List.of(), List.copyOf(draft));
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(stations,
                endpoint, candidate, line -> flatRetainedProfile(line, 110, -1)),
                "真实端点无法接坡时仍拒绝");
        var covered = new RoadProfileRecovery.Profile(stations, List.of(), Collections.nCopies(stations.size(), 80));
        var calls = new AtomicInteger();
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                stations, covered, candidate, line -> {
                    calls.incrementAndGet();
                    return flatRetainedProfile(line, 80, 15);
                }));
        assertEquals(ProfileConflict.Reason.COVER, rejected.conflict().reason());
        assertEquals(1, calls.get(), "覆土拒绝不应被解释为临时接坡锁高");
    }

    @Test
    void realBridgeDeckFloorCannotBeReleasedWithProvisionalSpanHeights() {
        var stations = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 30)
                .mapToObj(x -> new BlockPos(x, 80, 0)).toList(), 5);
        var candidate = new java.util.ArrayList<>(stations);
        candidate.set(20, new RoadSegmentPlacement(new BlockPos(20, 80, 1), stations.get(20).positions()));
        var bridge = new RoadSpan(stations.getFirst().middlePos(), stations.get(2).middlePos(), SpanType.BRIDGE);
        var before = new RoadProfileRecovery.Profile(stations, List.of(bridge), Collections.nCopies(stations.size(), 80));
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                stations, before, candidate, line -> flatRetainedProfile(line, 80, -1, 0)));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, rejected.conflict().reason());
        assertEquals(0, rejected.conflict().station(), "实际村口80低于桥面下界81时必须拒绝");
        assertEquals(81, rejected.conflict().requiredMinY());
        assertEquals(80, rejected.conflict().reachableMaxY());
    }

    @Test
    void localCandidateDensifiesOnlyTheChangedWindowAndKeepsSparseExteriorStations() {
        var source = IntStream.rangeClosed(0, 30).mapToObj(i -> new BlockPos(i * 2, 68 + i, 0)).toList();
        var original = new java.util.ArrayList<>(PathPostProcessor.rasterizeStations(source, 5));
        var candidate = new java.util.ArrayList<>(source);
        candidate.set(15, new BlockPos(30, 83, 3));
        candidate.set(16, new BlockPos(32, 84, 4));
        var rebuilt = ProfileCandidateGeometry.rebuildLocalCandidate(source, original, candidate, 5);
        assertSame(original.get(1), rebuilt.get(1), "改变窗口外仍复用旧站对象");
        assertSame(original.getLast(), rebuilt.getLast(), "尾部旧站对象仍保留");
        assertTrue(rebuilt.stream().map(RoadSegmentPlacement::middlePos)
                .anyMatch(p -> p.getX() == 29 || p.getX() == 31), "新窗口应补一格施工站");
        assertTrue(rebuilt.stream().filter(s -> s.middlePos().getX() >= 24 && s.middlePos().getX() <= 36)
                .noneMatch(RoadSegmentPlacement::steepGrade), "普通半格接坡的单位密化不能生成整格许可");
        for (int i = 1; i < rebuilt.size(); i++) {
            BlockPos previous = rebuilt.get(i - 1).middlePos(), current = rebuilt.get(i).middlePos();
            if (previous.getX() >= 24 && current.getX() <= 36) {
                assertTrue(Math.max(Math.abs(current.getX() - previous.getX()),
                        Math.abs(current.getZ() - previous.getZ())) <= 1,
                        "改变窗口内的施工站距必须按一格密化");
            }
        }
        int exteriorGap = Math.max(Math.abs(rebuilt.get(1).middlePos().getX()
                - rebuilt.get(0).middlePos().getX()), Math.abs(rebuilt.get(1).middlePos().getZ()
                - rebuilt.get(0).middlePos().getZ()));
        assertEquals(2, exteriorGap, "旧路外段仍保持两格稀疏站距");
        var wholeSource = source.stream().map(p -> p.atY(p.getY() + p.getX() / 2)).toList();
        var wholeCandidate = candidate.stream().map(p -> p.atY(p.getY() + p.getX() / 2)).toList();
        var wholeRebuilt = ProfileCandidateGeometry.rebuildLocalCandidate(wholeSource,
                PathPostProcessor.rasterizeStations(wholeSource, 5), wholeCandidate, 5);
        assertTrue(wholeRebuilt.stream().filter(s -> s.middlePos().getX() >= 24 && s.middlePos().getX() <= 36)
                .anyMatch(RoadSegmentPlacement::steepGrade), "连续整格接坡应在新窗口标记");
        var alternating = PathPostProcessor.rasterizeStations(List.of(
                new BlockPos(0, 80, 0), new BlockPos(1, 80, 0),
                new BlockPos(2, 81, 0), new BlockPos(3, 81, 0)), 5);
        assertTrue(ProfileCandidateGeometry.markSteepStations(alternating,
                alternating.stream().map(s -> s.middlePos().getY()).toList()).stream()
                .noneMatch(RoadSegmentPlacement::steepGrade), "交错半格坡不能误标整格许可");
    }

    @Test
    void unpermittedCandidateGradesAreClearedBeforeConstructionWithoutLosingTunnelSides() {
        var placements = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 5)
                .mapToObj(x -> new BlockPos(x, 80 + x, 0)).toList(), 5);
        var candidate = new java.util.ArrayList<>(placements);
        for (int i = 1; i <= 3; i++) {
            var station = candidate.get(i);
            candidate.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), true, i == 2 ? -1 : 1));
        }
        var ordinary = ProfileCandidateGeometry.clearSteepStations(candidate);
        assertTrue(ordinary.stream().noneMatch(RoadSegmentPlacement::steepGrade),
                "普通首轮通过也不能将搜索草稿的未许可整格标记交给施工或下次重算");
        assertNull(TargetYComputation.plannedWholeStepPairs(ordinary));
        assertSame(candidate.getFirst(), ordinary.getFirst(), "未标记的旧站继续复用原对象");
        assertSame(candidate.getLast(), ordinary.getLast());
        for (int i = 1; i <= 3; i++) {
            assertEquals(candidate.get(i).middlePos(), ordinary.get(i).middlePos());
            assertEquals(candidate.get(i).positions(), ordinary.get(i).positions());
            assertEquals(candidate.get(i).openTunnelSide(), ordinary.get(i).openTunnelSide(),
                    "取消整格许可不能丢失已选的挂壁开放侧");
        }
        assertTrue(candidate.get(2).steepGrade(), "候选原数据保持独立");
        assertSame(ordinary, ProfileCandidateGeometry.clearSteepStations(ordinary), "无整格标记时直接复用列表");
        assertSame(placements, ProfileCandidateGeometry.clearSteepStations(placements));
    }

    private static RoadProfileRecovery.Profile flatRetainedProfile(List<RoadSegmentPlacement> line,
            int lastBoundary, int coveredStation) {
        return flatRetainedProfile(line, lastBoundary, coveredStation, -1);
    }

    private static RoadProfileRecovery.Profile flatRetainedProfile(List<RoadSegmentPlacement> line,
            int lastBoundary, int coveredStation, int deckStation) {
        int n = line.size();
        int[] terrain = new int[n];
        Arrays.fill(terrain, 80);
        boolean[] fixed = new boolean[n], covered = new boolean[n];
        fixed[0] = fixed[n - 1] = true;
        if (coveredStation >= 0) covered[coveredStation] = true;
        int[] deckFloor = new int[n];
        Arrays.fill(deckFloor, Integer.MIN_VALUE);
        if (deckStation >= 0) deckFloor[deckStation] = 81;
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        var solved = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, centers, terrain, terrain, null, covered, fixed, 80, lastBoundary, net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config), new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(8, 8, 8, 8, 4, 3), null),
                (ground, crossing, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(ground, crossing, cut, fill, step, two, constraints,
                new TargetProfileRepair.Options(null, null, false, null, crossing, null, ignored -> new boolean[n], centers)), (station, clearance) -> Integer.MIN_VALUE, deckFloor)
                .orElseThrow();
        return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(solved).boxed().toList());
    }

    @Test
    void mixedGradeFailureNamesTheActualDistantLimiter() {
        var stations = IntStream.range(0, 5).mapToObj(i -> new RoadSegmentPlacement(new BlockPos(i, 10, 0),
                List.of(new BlockPos(i, 0, 0)), i < 3)).toList();
        var before = new RoadProfileRecovery.Profile(stations, List.of(), List.of(10, 9, 8, 9, 6));
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingExterior(
                stations, before, stations, next -> {
                    int[] terrain = {10, 10, 10, 10, 10};
                    TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, centers, terrain, terrain, null, null, new boolean[5], 10, 10, net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config), new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(10, 10, 8, 8, 4, 3), null),
                (ground, crossing, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(ground, crossing, cut, fill, step, two, constraints,
                new TargetProfileRepair.Options(null, null, false, null, crossing, null, ignored -> new boolean[5], centers)), null, null);
                    throw new AssertionError("原高程有真实坡限冲突，不能发布");
                }));
        assertEquals(0, rejected.conflict().station());
        assertEquals(4, rejected.conflict().limitingStation(),
                "0到2属于已许可整格对，真正压低0号站的是4号站，不能用统一半格公式虚报2号站");
        assertEquals(10, rejected.conflict().requiredMinY());
        assertEquals(9, rejected.conflict().reachableMaxY());
    }

    @Test
    void retainedWholeBlockGradesStayLocalAndThePinScopeClosesAfterRejection() {
        var source = IntStream.rangeClosed(0, 30).mapToObj(x -> new BlockPos(x, 88, 0)).toList();
        var stations = new java.util.ArrayList<>(PathPostProcessor.rasterizeStations(source, 5));
        for (int i = 0; i < 9; i++) {
            var station = stations.get(i);
            stations.set(i, new RoadSegmentPlacement(station.middlePos(), station.positions(), true));
        }
        var profile = new RoadProfileRecovery.Profile(stations, List.of(),
                IntStream.range(0, stations.size()).map(i -> 80 + Math.min(i, 8)).boxed().toList());
        var line = IntStream.range(0, stations.size()).mapToObj(i -> source.get(i).atY(profile.heights().get(i))).toList();
        var candidate = new java.util.ArrayList<>(line);
        candidate.set(20, candidate.get(20).south(4));
        var rebuilt = ProfileCandidateGeometry.rebuildLocalCandidate(line, stations, candidate, 5);
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        var result = RoadProfileRecovery.solveRetainingExterior(stations, profile, rebuilt, next -> {
            var centers = next.stream().map(RoadSegmentPlacement::middlePos).toList();
            int[] terrain = new int[next.size()];
            Arrays.fill(terrain, 88);
            var solved = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, centers, terrain, terrain, null, null, new boolean[terrain.length], 88, 88, net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config), new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(8, 8, 8, 8, 4, 3), null),
                (ground, crossing, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(ground, crossing, cut, fill, step, two, constraints,
                new TargetProfileRepair.Options(null, null, false, null, crossing, null, ignored -> new boolean[terrain.length], centers)), null, null).orElseThrow();
            assertArrayEquals(IntStream.range(0, 9).map(i -> 80 + i).toArray(), Arrays.copyOf(solved, 9));
            var allowed = RoadProfileRecovery.retainedWholeStepPairs(centers);
            assertTrue(allowed[0]);
            assertFalse(allowed[18], "新改线窗口不能继承远处旧山路的整格许可");
            return new RoadProfileRecovery.Profile(next, List.of(), Arrays.stream(solved).boxed().toList());
        });
        var centers = result.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers));
        assertThrows(IllegalStateException.class, () -> RoadProfileRecovery.solveRetainingExterior(stations, profile, rebuilt,
                next -> { throw new IllegalStateException("rejected-candidate"); }));
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers), "拒绝路径也必须释放锁高作用域");
    }

    @Test
    void localProfileDpKeepsRetainedDeckHeightsAndReleasesThePins() {
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(twoReturns(false, true), 5);
        var profile = new RoadProfileRecovery.Profile(stations, List.of(),
                stations.stream().map(s -> s.middlePos().getY()).toList());
        java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> solve = candidate -> {
            var centers = candidate.stream().map(RoadSegmentPlacement::middlePos).toList();
            int[] terrain = centers.stream().mapToInt(p -> p.getY() + 2).toArray();
            var config = new net.shiroha233.roadweaver.config.ModConfig();
            config.roadAppearance().setMaxSlopeStepPerTwoSegments(2);
            var heights = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, centers, terrain, terrain, null, null, new boolean[terrain.length], terrain[0], terrain[terrain.length - 1], net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config), new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(8, 8, 8, 8, 4, 3), null),
                null, null, null).orElseThrow();
            return new RoadProfileRecovery.Profile(candidate, List.of(), Arrays.stream(heights).boxed().toList());
        };
        // 本例专验几何恢复后的外段锁高；同走廊调坡也可合法修复，故直接交接原实际改线候选。
        var source = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        var rebuilt = ProfileCandidateGeometry.rebuildLocalCandidate(source, stations, twoReturns(true, true), 5);
        var repaired = RoadProfileRecovery.solveRetainingExterior(stations, profile, rebuilt, solve);
        int retained = 0;
        for (int i = 0; i < repaired.segments().size(); i++) {
            int previous = -1;
            for (int j = 0; j < stations.size(); j++) if (repaired.segments().get(i) == stations.get(j)) previous = j;
            if (previous < 0) continue;
            retained++;
            assertEquals(profile.heights().get(previous), repaired.heights().get(i),
                    "远处几何未变的站点必须接回原定稿高度，不能被整路DP拉向新的地表偏好");
        }
        assertTrue(retained > 20);
        int prefix = 0;
        while (stations.get(prefix).middlePos().atY(0).equals(repaired.segments().get(prefix).middlePos().atY(0))) {
            assertEquals(profile.heights().get(prefix), repaired.heights().get(prefix),
                    "连接缝横断面虽需重建，其原接点高度同样必须固定");
            prefix++;
        }
        var unpinned = solve.apply(repaired.segments());
        assertEquals(repaired.segments().getLast().middlePos().getY() + 2, unpinned.heights().getLast(),
                "局部求解结束后不能把锁高泄漏给后续路线或独立求解");
    }

    @Test
    void localRasterizationKeepsTheOriginalTerrainFootprintAndFlagsOutsideTheWindow() {
        var centers = IntStream.rangeClosed(0, 40).filter(x -> (x & 1) == 0)
                .mapToObj(x -> new BlockPos(x, 150, 0)).toList();
        var original = new java.util.ArrayList<>(PathPostProcessor.rasterizeStations(centers, 5));
        var clipped = new RoadSegmentPlacement(centers.get(3), List.of(centers.get(3).atY(0)), true, -1);
        original.set(3, clipped);
        var source = centers.stream().map(p -> p.atY(70)).toList();
        var candidate = new java.util.ArrayList<>(source);
        candidate.set(10, candidate.get(10).south(6));
        var rebuilt = ProfileCandidateGeometry.rebuildLocalCandidate(source, original, candidate, 5);
        assertSame(clipped, rebuilt.get(3), "局部改线不能重造远处已裁路幅和整格开敞标记");
        assertEquals(150, rebuilt.get(3).middlePos().getY(), "原地形提示必须保留，定稿Y另行存储");
        assertSame(original.getLast(), rebuilt.getLast(), "变长后的候选仍按尾部对齐原站点");
        assertTrue(rebuilt.stream().anyMatch(s -> s.middlePos().getZ() == 6), "实际改线段必须重新落列");
        assertSame(original, ProfileCandidateGeometry.rebuildLocalCandidate(source, original, source, 5),
                "无几何改动时继续复用全部站点");
        var recovered = RoadProfileRecovery.solve(original, 5, stations -> {
            if (stations == original) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.CUT_BUDGET, 10, 9, 70, 69));
            }
            assertSame(clipped, stations.get(3), "正式恢复入口也必须复用窗口外已裁横断面");
            return new RoadProfileRecovery.Profile(stations, List.of(), Collections.nCopies(stations.size(), 70));
        }, (line, station, conflict, accept) -> {
            var detour = new java.util.ArrayList<>(line);
            detour.set(10, detour.get(10).south(6));
            assertTrue(accept.test(detour));
        });
        assertSame(clipped, recovered.segments().get(3));
    }

    @Test
    void rawSurfaceHeightDoesNotTurnASecondOldFootprintConflictIntoANewOne() {
        var original = twoReturns(false, false);
        var firstFixed = twoReturns(true, false);
        var bothFixed = twoReturns(true, true);
        var raw = original.stream().map(p -> p.above(80)).toList();
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(raw, 5);
        var calls = new AtomicInteger();
        var profiles = new CandidateProfiles(stations,
                line -> new RoadProfileRecovery.Profile(line, List.of(), line.stream()
                        .map(s -> s.middlePos().getY() > 100 ? s.middlePos().getY() - 80 : s.middlePos().getY()).toList()));
        var selected = RoadProfileRecovery.solve(stations, 5, profiles,
                (line, station, conflict, accept) -> {
                    int round = calls.getAndIncrement();
                    assertTrue(profiles.accept(accept, round == 0 ? firstFixed : bothFixed),
                            "原地形Y与定稿Y不同，远处同一旧冲突仍应留给下一轮处理");
                });
        assertEquals(2, calls.get(), "两处旧冲突应逐处修复，不能在第一处改线后就否决整条路");
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), selected, 5));
    }

    @Test
    void postprocessingConflictCanReturnToLocalPlanningBeforeTheFinalGates() {
        var line = twoReturns(false, true);
        var fixed = twoReturns(true, true);
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(line, 5);
        var original = new RoadData(5, 0, List.of(), List.of(), stations, List.of(),
                stations.stream().map(s -> s.middlePos().getY()).toList(), 12, 34);
        var searches = new AtomicInteger();
        var profiles = new CandidateProfiles(stations,
                candidate -> new RoadProfileRecovery.Profile(candidate, List.of(), candidate.stream()
                        .map(s -> s.middlePos().getY()).toList()));
        var recovered = RoadProfileRecovery.repairFinalFootprint(original, profiles,
                (path, station, conflict, accept) -> {
                    searches.incrementAndGet();
                    assertTrue(profiles.accept(accept, fixed), "后处理改坏的路幅应仍可交出同端点的合法旁路");
                }, (profile, conflict) -> fail("已修复的后处理路线不应留下终态失败快照"));
        assertEquals(1, searches.get());
        assertEquals(original.ownerA2dKey(), recovered.ownerA2dKey());
        assertEquals(original.ownerB2dKey(), recovered.ownerB2dKey());
        assertDoesNotThrow(() -> RoadProfileRecovery.requireFinalFootprint(recovered));
        assertSame(recovered, RoadProfileRecovery.repairFinalFootprint(recovered,
                candidate -> { throw new AssertionError("无冲突不应重算剖面"); },
                (path, station, conflict, accept) -> fail("无冲突不应重搜"),
                (profile, conflict) -> fail("无冲突不应写快照")));
    }

    @Test
    void latePublicationFootprintFailureAlsoDeliversItsActualProfile() {
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(twoReturns(false, true), 5);
        var road = new RoadData(5, 0, List.of(), List.of(), stations, List.of(),
                stations.stream().map(s -> s.middlePos().getY()).toList(), 12, 34);
        var captured = new AtomicReference<RoadProfileRecovery.Profile>();
        var witness = new AtomicReference<ProfileConflict>();
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.requireFinalFootprint(road,
                (profile, conflict) -> { captured.set(profile); witness.set(conflict); }));
        assertNotNull(captured.get(), "末尾验收也必须保留后处理后的完整输入");
        assertEquals(road.roadSegmentList(), captured.get().segments());
        assertEquals(road.targetY(), captured.get().heights());
        assertEquals(rejected.conflict(), witness.get());
        assertNotNull(witness.get().repairCenter());
    }

    @Test
    void terminalFootprintRejectionWritesAndReopensEveryActualStation(@TempDir Path directory) throws IOException {
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(twoReturns(false, true), 5);
        var profile = new RoadProfileRecovery.Profile(stations, List.of(),
                stations.stream().map(s -> s.middlePos().getY()).toList());
        var expected = RoadProfileRecovery.clashAtNewFootprint(List.of(), profile, 5);
        assertNotNull(expected);
        var snapshot = new AtomicReference<Path>();
        var witness = new AtomicReference<ProfileConflict>();
        var road = new RoadData(5, 0, List.of(), List.of(), stations, profile.spans(), profile.heights(), 1280, 1840);
        var json = RoadData.CODEC.encodeStart(JsonOps.INSTANCE, road).getOrThrow();
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(stations, 5,
                line -> profile, (line, conflict, accept) -> {}, (line, station, conflict, accept) -> {}, null,
                (rejected, conflict) -> {
                    assertSame(profile, rejected, "写入的是实际物理定稿站序");
                    witness.set(conflict);
                    try {
                        snapshot.set(ProfileFailureFiles.writeFootprint(directory.resolve("save-a"),
                                "minecraft:overworld", "1280->1840", conflict.toString(), json));
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }));
        assertNotNull(snapshot.get(), "最终SLOPE_WINDOW必须留下完整路幅夹具");
        var saved = JsonParser.parseString(Files.readString(snapshot.get())).getAsJsonObject();
        assertEquals("physical_footprint", saved.get("phase").getAsString());
        assertEquals(witness.get().toString(), saved.get("conflict").getAsString());
        var reopened = RoadData.CODEC.parse(JsonOps.INSTANCE, saved.get("road")).getOrThrow();
        assertEquals(road, reopened, "横断面、所有站点高度、跨度和所有者均须完整保存");
        assertEquals(expected, RoadProfileRecovery.clashAtNewFootprint(List.of(),
                new RoadProfileRecovery.Profile(reopened.roadSegmentList(), reopened.spans(), reopened.targetY()), 5));
        assertEquals(snapshot.get(), ProfileFailureFiles.writeFootprint(directory.resolve("save-a"),
                "minecraft:overworld", "1280->1840", witness.get().toString(), json));
        var other = ProfileFailureFiles.writeFootprint(directory.resolve("save-b"),
                "minecraft:overworld", "1280->1840", witness.get().toString(), json);
        assertNotEquals(snapshot.get(), other);
        assertEquals(snapshot.get().getFileName(), other.getFileName());
        try (var files = Files.list(snapshot.get().getParent())) {
            assertEquals(1, files.count(), "重复拒绝不能堆积相同快照和临时文件");
        }
    }

    @Test
    void footprintDiagnosticFailurePreservesTheRealPlanningRejection() {
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(twoReturns(false, true), 5);
        var profile = new RoadProfileRecovery.Profile(stations, List.of(), stations.stream().map(s -> s.middlePos().getY()).toList());
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), profile, 5);
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(stations, 5,
                line -> profile, (line, conflict, accept) -> {}, (line, station, conflict, accept) -> {}, null,
                (rejected, conflict) -> { throw new IllegalStateException("diagnostic-full-disk"); }));
        assertEquals(ProfileConflict.Reason.SLOPE_WINDOW, failure.conflict().reason());
        assertEquals(clash.earlier(), failure.conflict().limitingStation());
        assertEquals(clash.later(), failure.conflict().station());
    }

    @Test
    void acceptedProfileDoesNotWriteAFootprintFailure() {
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(twoReturns(true, true), 5);
        var profile = new RoadProfileRecovery.Profile(stations, List.of(), stations.stream().map(s -> s.middlePos().getY()).toList());
        assertSame(profile, RoadProfileRecovery.solve(stations, 5, line -> profile,
                (line, conflict, accept) -> fail("有效路线不需换入口"),
                (line, station, conflict, accept) -> fail("有效路线不需局部重搜"), null,
                (rejected, conflict) -> fail("有效路线不能记录失败快照")));
    }

    @Test void footprintRepairUsesFinalDeckHeightsWhenTheRawLineStillSamplesTheSurface() {
        var original = twoReturns(false, true);
        var fixed = twoReturns(true, true);
        var raw = original.stream().map(p -> p.above(80)).toList();
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(raw, 5);
        var searches = new AtomicInteger();
        var profiles = new CandidateProfiles(stations,
                line -> new RoadProfileRecovery.Profile(line, List.of(), line.stream()
                        .map(s -> s.middlePos().getY() > 100 ? s.middlePos().getY() - 80 : s.middlePos().getY()).toList()));
        var result = RoadProfileRecovery.solve(stations, 5, profiles,
                (line, station, conflict, accept) -> {
                    searches.incrementAndGet();
                    assertTrue(line.stream().allMatch(p -> p.getY() < 100),
                            "完整路幅冲突的修复高程必须来自定稿，不能重新把洞身端点锁到山顶");
                    assertTrue(profiles.accept(accept, fixed));
                });
        assertEquals(1, searches.get());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
    }

    @Test void theNextFootprintRepairKeepsTheProfileThatWasJustAccepted() {
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(twoReturns(false, false), 5);
        var accepted = new AtomicReference<RoadProfileRecovery.Profile>();
        var searches = new AtomicInteger();
        var solvedGeometries = new java.util.HashSet<List<BlockPos>>();
        var recomputedAccepted = new AtomicInteger();
        var profiles = new CandidateProfiles(stations, candidate -> {
            var geometry = candidate.stream().map(s -> s.middlePos().atY(0)).toList();
            solvedGeometries.add(geometry);
            var previous = accepted.get();
            // 模拟脱离局部锁高作用域后，全局地形偏好把未改动路面拉高。
            int offset = previous != null && previous.segments() == candidate ? 8 : 0;
            if (offset != 0) recomputedAccepted.incrementAndGet();
            var profile = new RoadProfileRecovery.Profile(candidate, List.of(), candidate.stream()
                    .map(s -> s.middlePos().getY() + offset).toList());
            if (!geometry.equals(stations.stream().map(s -> s.middlePos().atY(0)).toList()) && previous == null) accepted.set(profile);
            return profile;
        });
        var result = RoadProfileRecovery.solve(stations, 5, profiles, (line, station, conflict, accept) -> {
            int pass = searches.incrementAndGet();
            if (pass == 2) assertEquals(accepted.get().heights().getFirst(), line.getFirst().getY(),
                    "继续下一处时须带上刚通过的逐站高度，不能在无锁高作用域中整路重算");
            assertTrue(profiles.accept(accept, twoReturns(true, pass == 2)));
        });
        assertEquals(2, searches.get());
        assertEquals(3, solvedGeometries.size(), "同走廊高程试案之外，仍只有首稿与两条实际改线");
        assertEquals(0, recomputedAccepted.get(), "已验收中间剖面必须直接交接，不能脱离其作用域再次求解");
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
    }

    @Test void independentFullWidthConflictsCanBeRepairedBeforeTheWholeRouteIsPublished() {
        var original = twoReturns(false, false);
        var firstFixed = twoReturns(true, false);
        var bothFixed = twoReturns(true, true);
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(original, 5);
        var searches = new AtomicInteger();
        var profiles = new CandidateProfiles(stations,
                line -> new RoadProfileRecovery.Profile(line, List.of(),
                        line.stream().map(s -> s.middlePos().getY()).toList()));
        var result = RoadProfileRecovery.solve(stations, 5, profiles,
                (line, station, conflict, accept) -> {
                    int pass = searches.incrementAndGet();
                    assertTrue(pass <= 2, "修复应持续推进到下一处冲突");
                    assertTrue(profiles.accept(accept, pass == 1 ? firstFixed : bothFixed),
                            "当前折返已修好时，要保留候选继续处理远处旧冲突");
                });
        assertEquals(2, searches.get());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5),
                "允许中间修复推进，但最终返回必须没有任何完整路幅冲突");
    }

    private static List<BlockPos> twoReturns(boolean firstWide, boolean secondWide) {
        int firstZ = firstWide ? 8 : 2;
        int secondZ = secondWide ? 28 : 20;
        return List.of(new BlockPos(0,64,0), new BlockPos(12,64,0), new BlockPos(12,64,firstZ),
                new BlockPos(0,68,firstZ), new BlockPos(0,68,18), new BlockPos(44,68,18),
                new BlockPos(44,68,secondZ), new BlockPos(32,72,secondZ), new BlockPos(32,72,36));
    }

    private static final class CandidateProfiles implements java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> {
        private final java.util.Set<List<BlockPos>> known = new java.util.HashSet<>();
        private final java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles;
        private boolean offered;

        CandidateProfiles(List<RoadSegmentPlacement> initial,
                java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles) {
            known.add(initial.stream().map(station -> station.middlePos().atY(0)).toList());
            this.profiles = profiles;
        }

        boolean accept(java.util.function.Predicate<List<BlockPos>> accept, List<BlockPos> candidate) {
            offered = true;
            try { return accept.test(candidate); }
            finally { offered = false; }
        }

        @Override public RoadProfileRecovery.Profile apply(List<RoadSegmentPlacement> line) {
            var geometry = line.stream().map(station -> station.middlePos().atY(0)).toList();
            if (!known.contains(geometry)) {
                // 这些用例只提供首稿和回调候选的地形，自动侧移必须按未知地形拒绝。
                if (!offered) throw new ProfileConflict.Rejected(
                        new ProfileConflict(ProfileConflict.Reason.COVER, 0, 0, 88, 80));
                offered = false;
                known.add(geometry);
            }
            return profiles.apply(line);
        }
    }

    @Test void aPartialFootprintRepairStillCannotPublishTheRemainingConflict() {
        var original = twoReturns(false, false);
        var firstFixed = twoReturns(true, false);
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(original, 5);
        var searches = new AtomicInteger();
        var profiles = new CandidateProfiles(stations,
                line -> new RoadProfileRecovery.Profile(line, List.of(),
                        line.stream().map(s -> s.middlePos().getY()).toList()));
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(stations, 5, profiles,
                (line, station, conflict, accept) -> {
                    if (searches.incrementAndGet() == 1) assertFalse(profiles.accept(accept, firstFixed),
                            "当前候选须在锁高作用域内完成其余冲突，未完成整路不能报告接受");
                }), "第二处冲突没有候选时，已经修好第一处的中间结果仍不可返回发布");
        assertEquals(2, searches.get());
    }

    @Test void successiveGeometryRepairsRetainAnEarlierVerifiedPlatform() {
        var original = twoReturns(false, false);
        var stations = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(original, 5);
        var before = new RoadProfileRecovery.Profile(stations, List.of(),
                stations.stream().map(station -> station.middlePos().getY()).toList());
        var searches = new AtomicInteger();
        var verifiedSolves = new AtomicInteger();
        var profiles = new CandidateProfiles(stations, line -> {
            assertTrue(RoadProfileRecovery.retainedTrialStations(line)[1],
                    "每次正式求解仍须继承侧移之前已经验收的平台");
            verifiedSolves.incrementAndGet();
            return new RoadProfileRecovery.Profile(line, List.of(),
                    line.stream().map(station -> station.middlePos().getY()).toList());
        });
        var result = RoadProfileRecovery.solveRetainingPlatform(before, 1, 2, 64, 0, 3,
                outer -> RoadProfileRecovery.solve(outer, 5, profiles, (line, station, conflict, accept) -> {
                    assertTrue(RoadProfileRecovery.retainedTrialStations(
                            net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(line, 5))[1],
                            "后续几何搜索期间也必须保留先前平台");
                    int pass = searches.incrementAndGet();
                    assertTrue(pass <= 2);
                    assertTrue(profiles.accept(accept, twoReturns(true, pass == 2)));
                }));
        assertEquals(2, searches.get());
        assertTrue(verifiedSolves.get() >= 3);
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
        assertFalse(RoadProfileRecovery.retainedTrialStations(result.segments())[1]);
    }

    @Test void initialOrdinaryProfileRejectsTightFullWidthReturnBeforePublishing() {
        // E17 第 286～301 站，中心不重合，但两条路腿的完整铺面在不同高度争用同列。
        int[][] offsets = {{0,0,0},{2,-2,0},{4,-4,0},{6,-6,0},{8,-8,-1},{6,-8,-1},
                {4,-10,-2},{2,-12,-3},{4,-12,-4},{6,-12,-4},{8,-14,-5},{6,-14,-6},
                {4,-14,-6},{2,-14,-7},{0,-14,-8},{-2,-14,-7}};
        var centers = Arrays.stream(offsets).map(p -> new BlockPos(p[0], 111 + p[2], p[1])).toList();
        var stations = PathPostProcessor.rasterizeStations(centers, 5);
        var profile = new RoadProfileRecovery.Profile(stations, List.of(), centers.stream().map(BlockPos::getY).toList());
        assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), profile, 5),
                "已有完整路幅检查应识别这个旧定稿的重叠");
        var searches = new AtomicInteger();
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(stations, 5,
                candidate -> profile, (line, station, conflict, accept) -> searches.incrementAndGet()),
                "首稿也必须验全路幅，失败时交回规划比选，不能等施工互相挖掉路底");
        assertEquals(ProfileConflict.Reason.SLOPE_WINDOW, rejected.conflict().reason());
        assertEquals(1, searches.get());
        var finalRoad = new RoadData(5, 0, List.of(), List.of(), stations, List.of(), profile.heights(), 1, 2);
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.requireFinalFootprint(finalRoad),
                "后续编辑过的定稿在最终返回前仍需拒绝同一完整路幅冲突");
        var sameLevel = new RoadData(5, 0, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), 111), 1, 2);
        assertDoesNotThrow(() -> RoadProfileRecovery.requireFinalFootprint(sameLevel), "同高汇入仍允许");
    }

    @Test
    void aContinuousDryApproachUsesTheTunnelShellWidthAtItsMouth() {
        var centers = List.of(new BlockPos(1958, 131, -1531), new BlockPos(1958, 132, -1530),
                new BlockPos(1958, 133, -1529), new BlockPos(1959, 134, -1529), new BlockPos(1960, 135, -1529),
                new BlockPos(1960, 136, -1528), new BlockPos(1960, 137, -1527),
                new BlockPos(1960, 138, -1526), new BlockPos(1961, 139, -1526), new BlockPos(1962, 140, -1526),
                new BlockPos(1962, 141, -1525), new BlockPos(1962, 142, -1524), new BlockPos(1963, 143, -1524),
                new BlockPos(1964, 144, -1524), new BlockPos(1965, 145, -1524), new BlockPos(1965, 146, -1523));
        var stations = PathPostProcessor.rasterizeStations(centers, 5);
        var tunnel = new RoadSpan(centers.get(11), centers.getLast(), SpanType.TUNNEL);
        var profile = new RoadProfileRecovery.Profile(stations, List.of(tunnel), centers.stream().map(BlockPos::getY).toList());
        var conflict = RoadProfileRecovery.clashAtNewFootprint(stations, profile, 5, i -> true);
        assertNotNull(conflict, "原始整格窄弯的高位铺面落入低站净空，连续路腿也必须交回规划");
        assertNotNull(conflict.pavementConflict());
        assertEquals(new BlockPos(1960, 134, -1531), conflict.pavementConflict().pavement());
        var gentleGrade = new RoadProfileRecovery.Profile(stations, List.of(tunnel),
                IntStream.range(0, centers.size()).map(i -> 131 + i / 4).boxed().toList());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(stations, gentleGrade, 5, i -> true),
                "缓坡实际铺面可并存时，洞口仍按包含侧壁的宽度保留连续接入");
    }

    @Test
    void tunnelLegsMayShareColumnsWhenTheirCompleteSectionsHaveRoom() {
        var high = layeredTunnel(20);
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(high.segments().getFirst()), high, 3),
                "上下层洞顶和路基之外有岩层时，应允许同列折返");
        var low = layeredTunnel(6);
        assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(low.segments().getFirst()), low, 3),
                "只给中心线错开几格仍会侵入全幅洞身，必须拒绝");
    }

    private static RoadProfileRecovery.Profile layeredTunnel(int rise) {
        var centers = new java.util.ArrayList<BlockPos>();
        for (int x = 0; x <= 50; x++) centers.add(new BlockPos(x, 64 + Math.max(0, x - 10) * rise / 40, 0));
        for (int z = 1; z <= 10; z++) centers.add(new BlockPos(50, 64 + rise, z));
        for (int x = 49; x >= 0; x--) centers.add(new BlockPos(x, 64 + rise, 10));
        for (int z = 9; z >= 0; z--) centers.add(new BlockPos(0, 64 + rise, z));
        return new RoadProfileRecovery.Profile(PathPostProcessor.rasterizeStations(centers, 3),
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList());
    }

    private static final BoundingBox VILLAGE = new BoundingBox(-10, 0, -12, 0, 100, 12);
    private static final CulvertPlanner.Probe WET_SHOULDER = (x, z) -> x == 1 && z == 1
            ? CulvertPlanner.Water.wet(63, 62) : CulvertPlanner.Water.dry();
    private static final CulvertPlanner.Probe DRY = (x, z) -> CulvertPlanner.Water.dry();

    @Test void floodedVillageBoundaryUsesTheSameSideDryLandingAndKeepsTheTail() {
        var road = PathPostProcessor.rasterizeStations(
                IntStream.rangeClosed(1, 18).mapToObj(x -> new BlockPos(x, 64, 0)).toList(), 3);
        var village = new net.minecraft.world.level.levelgen.structure.BoundingBox(-10, 0, -12, 0, 100, 12);
        var water = (net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Probe) (x, z) ->
                x <= 2 && Math.abs(z) < 3
                        ? net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.wet(63, 40)
                        : net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.dry();
        var candidate = VillageDryApproach.tryEnd(road, true, 3, village, water, (x, z) -> 64);
        assertNotSame(road, candidate);
        assertEquals(1, candidate.getFirst().middlePos().getX());
        assertTrue(candidate.getFirst().positions().stream().noneMatch(p -> water.at(p.getX(), p.getZ()).water()));
        assertTrue(candidate.stream().allMatch(s -> s.middlePos().getX() > 0));
        assertSame(road.getLast(), candidate.getLast());
        // 全是水时不得生成悬空的“旱岸入口”。
        assertSame(road, VillageDryApproach.tryEnd(road, true, 3, village,
                (x, z) -> net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.wet(63, 40), (x, z) -> 64));
        var checked = new java.util.ArrayList<Integer>();
        var second = VillageDryApproach.tryEnd(road, true, 3, village, water, (x, z) -> 64, next -> {
            checked.add(next.getFirst().middlePos().getZ());
            return checked.size() == 2;
        });
        // 首个旱口被纵断面否决仍应换点，否则第一次命中干地就会结束搜索。
        assertEquals(2, checked.size());
        assertNotEquals(checked.getFirst(), checked.getLast());
        assertEquals(checked.getLast().intValue(), second.getFirst().middlePos().getZ());
    }

    @Test void floodedSideCanReachDryAdjacentFaceWithoutEnteringVillage() {
        var village = new net.minecraft.world.level.levelgen.structure.BoundingBox(-12, 0, -8, 0, 100, 8);
        var line = IntStream.rangeClosed(1, 42).mapToObj(i -> new BlockPos(i / 3 + 1, 64, i - 1)).toList();
        var road = PathPostProcessor.rasterizeStations(line, 3);
        var result = VillageDryApproach.tryEnd(road, true, 3, village, (x, z) -> z <= 8
                ? net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.wet(63, 40)
                : net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water.dry(), (x, z) -> 64);
        // 整个原边涉水，须从邻面接回，并沿用原路线尾部。
        assertNotSame(road, result);
        assertEquals(9, result.getFirst().middlePos().getZ());
        assertSame(road.getLast(), result.getLast());
        assertTrue(result.stream().flatMap(station -> station.positions().stream()).noneMatch(village::isInside));
    }

    @Test void aDryCenterWithAWetShoulderStillMovesTheLanding() {
        var road = villageLine();
        assertFalse(WET_SHOULDER.at(1, 0).water());
        assertTrue(road.getFirst().positions().contains(new BlockPos(1, 0, 1)), "路幅确实覆盖涉水列");
        var rejection = assertThrows(ProfileConflict.Rejected.class, () -> entranceProfile(road, WET_SHOULDER, (x, z) -> 64));
        assertEquals(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 0, 65, 64), rejection.conflict());
        var replacement = VillageDryApproach.tryEnd(road, true, 3, VILLAGE, WET_SHOULDER, (x, z) -> 64);
        // 入口处的路肩必须通过原来拒绝它的完整横截面和正式高度下界。
        assertNotSame(road, replacement);
        assertEquals(64, entranceProfile(replacement, WET_SHOULDER, (x, z) -> 64).heights().getFirst());
        assertSame(road.getLast(), replacement.getLast());
    }

    @Test void narrowDryMouthBeyondTheNearSearchWorksFromEitherDirection() {
        var village = new BoundingBox(0, 0, 0, 16, 100, 40);
        var original = new BlockPos(-1, 64, 8);
        var gate = new BlockPos(-1, 64, 33);
        var line = IntStream.rangeClosed(0, 84)
                .mapToObj(i -> new BlockPos(-1 - i, 64, Math.min(33, 8 + i))).toList();
        var road = PathPostProcessor.rasterizeStations(line, 3);
        // 村界同侧只有三格宽的岸口，中心以外的两列也必须是干地。
        CulvertPlanner.Probe water = (x, z) -> x == -1 && Math.abs(z - 33) > 1
                ? CulvertPlanner.Water.wet(63, 40) : CulvertPlanner.Water.dry();
        for (boolean fromStart : new boolean[]{true, false}) {
            var input = fromStart ? road : road.reversed();
            int endpoint = fromStart ? 0 : input.size() - 1;
            assertEquals(original, input.get(endpoint).middlePos());
            var fault = assertThrows(ProfileConflict.Rejected.class, () -> entranceProfile(input, water, (x, z) -> 64));
            assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, fault.conflict().reason());
            assertEquals(endpoint, fault.conflict().station());
            var result = RoadProfileRecovery.solve(input, 3, path -> entranceProfile(path, water, (x, z) -> 64),
                    (path, conflict, accept) -> VillageDryApproach.tryEnd(path, fromStart, 3, village,
                            water, (x, z) -> 64, accept),
                    (path, station, conflict, accept) -> fail("全幅旱口可接通，应在局部绕行前通过纵断面"));
            var mouth = fromStart ? result.segments().getFirst() : result.segments().getLast();
            assertEquals(gate, mouth.middlePos());
            assertEquals(List.of(32, 33, 34), mouth.positions().stream().map(BlockPos::getZ).distinct().sorted().toList(),
                    "原面旱口要保留横跨三格的路幅");
            assertTrue(mouth.positions().stream().noneMatch(p -> water.at(p.getX(), p.getZ()).water()));
            assertTrue(result.segments().stream().flatMap(s -> s.positions().stream()).noneMatch(village::isInside));
            assertSame(fromStart ? input.getLast() : input.getFirst(),
                    fromStart ? result.segments().getLast() : result.segments().getFirst());
            assertEquals(64, fromStart ? result.heights().getFirst() : result.heights().getLast());
        }
    }

    @Test void wetMouthCanRiseWhileAnAddedApproachMeetsDryGround() {
        var village = new BoundingBox(0, 0, -8, 12, 100, 8);
        var road = PathPostProcessor.rasterizeStations(IntStream.rangeClosed(0, 32)
                .mapToObj(i -> new BlockPos(-2 - i, 63, 8)).toList(), 3);
        // 原面没有旱口可换。拐角外侧有岸，原湿站留在路线中才有足够距离接坡。
        CulvertPlanner.Probe isolated = (x, z) -> x >= -8 && z <= 10
                ? CulvertPlanner.Water.wet(63, 40) : CulvertPlanner.Water.dry();
        CulvertPlanner.Probe water = (x, z) -> x == 0 && z >= 8 ? CulvertPlanner.Water.dry() : isolated.at(x, z);
        ToIntBiFunction<Integer, Integer> terrain = (x, z) -> water.at(x, z).water() ? 63 : 64;
        for (boolean fromStart : new boolean[]{true, false}) {
            var input = fromStart ? road : road.reversed();
            int endpoint = fromStart ? 0 : input.size() - 1;
            var original = assertThrows(ProfileConflict.Rejected.class, () -> entranceProfile(input, water, terrain));
            assertEquals(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, endpoint, endpoint, 65, 63),
                    original.conflict());
            var result = RoadProfileRecovery.solve(input, 3, path -> entranceProfile(path, water, terrain),
                    (path, conflict, accept) -> VillageDryApproach.tryWetEnd(path, fromStart, 3, village,
                            water, terrain, true, accept),
                    (path, station, conflict, accept) -> fail("旱岸引道可抬升原湿端，应在局部换线前通过"));
            var stations = fromStart ? result.segments() : result.segments().reversed();
            var heights = fromStart ? result.heights() : result.heights().reversed();
            int raisedStation = stations.indexOf(road.getFirst());
            assertTrue(raisedStation >= 2, "湿端应保留在引道中间并留出接坡距离");
            assertEquals(64, heights.getFirst(), "新端点仍落在实际岸上");
            assertEquals(65, heights.get(raisedStation), "只抬到水面所需的净空");
            assertTrue(stations.getFirst().positions().size() >= 3, "首站保留道路全宽的干岸");
            assertTrue(stations.getFirst().positions().stream().noneMatch(p -> water.at(p.getX(), p.getZ()).water()));
            assertSame(road.getLast(), stations.getLast());
            assertTrue(stations.stream().flatMap(s -> s.positions().stream()).noneMatch(village::isInside));
            for (int i = 2; i <= raisedStation; i++) assertTrue(Math.abs(heights.get(i) - heights.get(i - 2)) <= 1);
        }
        // 外侧干岸仍然存在，只隔断干岸与村子的接触，不能宣布村口已经连通。
        assertSame(road, VillageDryApproach.tryWetEnd(road, true, 3, village, isolated,
                (x, z) -> isolated.at(x, z).water() ? 63 : 64, true, candidate -> fail("孤立干岸不可进入纵断面")));
    }

    @Test void lateWaterConflictPublishesTheNewMouthAndTheSolvedProfile() {
        var stations = villageLine();
        var gap = new RoadSpan(stations.get(11).middlePos(), stations.get(12).middlePos(), SpanType.PROTECTED_GAP);
        var input = new RoadData(3, 0, List.of(), List.of(), stations, List.of(gap),
                Collections.nCopies(stations.size(), 66), 17L, 42L);
        var result = RoadProfileRecovery.resettleConstructionRepair(input, line -> {
            var solved = entranceProfile(line, WET_SHOULDER, (x, z) -> 64);
            return new RoadProfileRecovery.Profile(line,
                    RoadProfileRecovery.retainConstructionMetadata(solved.spans(), input.spans()), solved.heights());
        }, (line, rejection, accept) -> {
            assertEquals(0, rejection.station(), "晚期冲突应仍能进入实际岸口搜索");
            VillageDryApproach.tryEnd(line, true, 3, VILLAGE, WET_SHOULDER, (x, z) -> 64, accept);
        }, road -> road.targetY().getFirst() == 64);
        assertNotSame(input, result);
        assertNotEquals(stations.getFirst().middlePos(), result.roadSegmentList().getFirst().middlePos());
        assertEquals(64, result.targetY().getFirst(), "施工收到的是换口后求出的高度");
        assertEquals(result.roadSegmentList().size(), result.targetY().size());
        assertEquals(List.of(gap), result.spans());
        assertEquals(17L, result.ownerA2dKey());
        assertEquals(42L, result.ownerB2dKey());
    }

    @Test void anUpperVillageMouthCanUseAnActuallyLowerDryMouth() {
        var road = villageLine().reversed();
        ToIntBiFunction<Integer, Integer> terrain = (x, z) -> x == 1 && z == 0 ? 84 : 64;
        var rejection = assertThrows(ProfileConflict.Rejected.class, () -> entranceProfile(road, DRY, terrain));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, rejection.conflict().reason());
        assertEquals(road.size() - 1, rejection.conflict().station());
        assertNotEquals(rejection.conflict().station(), rejection.conflict().limitingStation());
        var selected = RoadProfileRecovery.solve(road, 3, line -> entranceProfile(line, DRY, terrain),
                (line, conflict, accept) -> VillageDryApproach.tryLowerEnd(line, false, 3, VILLAGE,
                        DRY, terrain, conflict.requiredMinY(), accept),
                (line, station, conflict, accept) -> fail("实际低村口可施工时无需再做局部绕行"));
        assertSame(road.getFirst(), selected.segments().getFirst());
        assertEquals(1, selected.segments().getLast().middlePos().getX());
        assertNotEquals(road.getLast().middlePos(), selected.segments().getLast().middlePos());
        assertEquals(64, selected.heights().getLast());
    }

    @Test void lateLandingCannotMoveAProtectedPortionEvenWhenBothItsEndsRemain() {
        var stations = villageLine();
        var shared = new RoadSpan(stations.getFirst().middlePos(), stations.get(12).middlePos(), SpanType.NETWORK_REUSE);
        var input = new RoadData(3, 0, List.of(), List.of(), stations, List.of(shared),
                Collections.nCopies(stations.size(), 64), 17L, 42L);
        var changed = new java.util.ArrayList<>(stations);
        changed.set(1, new RoadSegmentPlacement(new BlockPos(2, 64, -1), stations.get(1).positions()));
        var first = new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 0, 65, 64));
        // 即使替代求解能通过，保护跨度中间换了一站也不能挂回原有共用桥。
        // 拒绝移动保护段的替代线，原施工稿仍有效时保留它。
        assertSame(input, RoadProfileRecovery.resettleConstructionRepair(input, line -> {
            if (line == input.roadSegmentList()) throw first;
            return new RoadProfileRecovery.Profile(line, List.of(shared), input.targetY());
        }, (line, rejected, accept) -> assertFalse(accept.test(List.copyOf(changed))), proposed -> true));
    }

    private static List<RoadSegmentPlacement> villageLine() {
        return PathPostProcessor.rasterizeStations(
                IntStream.rangeClosed(1, 18).mapToObj(x -> new BlockPos(x, 64, 0)).toList(), 3);
    }

    private static RoadProfileRecovery.Profile entranceProfile(List<RoadSegmentPlacement> segments,
            CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> ground) {
        int n = segments.size();
        int[] terrain = new int[n], deck = new int[n], pin = new int[n];
        Arrays.fill(deck, Integer.MIN_VALUE);
        boolean[] fixed = new boolean[n], crossing = new boolean[n];
        for (int i = 0; i < n; i++) {
            var station = segments.get(i);
            var center = station.middlePos();
            terrain[i] = ground.applyAsInt(center.getX(), center.getZ());
            if (station.positions().stream().anyMatch(p -> water.at(p.getX(), p.getZ()).water())) {
                deck[i] = 65;
                crossing[i] = true;
            }
        }
        pin[0] = terrain[0];
        pin[n - 1] = terrain[n - 1];
        fixed[0] = fixed[n - 1] = true;
        var cfg = new ProfileDpSource.Constraints(pin, null, 8, deck, fixed);
        var solution = TargetProfileRepair.solveForRoad(terrain, crossing, 5, 4, 1, 1, cfg,
                new TargetProfileRepair.Options(null, null, false, null, crossing, null, ignored -> new boolean[n], null));
        return new RoadProfileRecovery.Profile(segments, List.of(), Arrays.stream(solution.orElseThrow()).boxed().toList());
    }

    private static final List<BlockPos> STRAIGHT = IntStream.rangeClosed(0, 12)
            .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
    private static final List<BlockPos> AROUND = List.of(STRAIGHT.getFirst(), new BlockPos(2, 64, 3),
            new BlockPos(10, 64, 3), STRAIGHT.getLast());

    @Test void aCrestLockCanKeepBothEndsAndUseASideSlope() {
        var line = PathPostProcessor.rasterizeStations(STRAIGHT, 5);
        var original = assertThrows(ProfileConflict.Rejected.class, () -> profile(line));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, original.conflict().reason());
        int expectedLimiter = original.conflict().limitingStation();
        assertEquals(6, expectedLimiter);
        var chosen = RoadProfileRecovery.solve(line, 5, RoadProfileRecoveryTest::profile, (seen, station, witness, perform) -> {
            assertEquals(STRAIGHT, seen);
            assertEquals(expectedLimiter, station);
            assertEquals(original.conflict(), witness, "地表搜索必须收到锁高端和限制端的同一份见证");
            assertFalse(perform.test(STRAIGHT), "原线不能假装是替代线");
            assertTrue(perform.test(AROUND), "相同端点有可施工的地表旁路");
        });
        assertEquals(STRAIGHT.getFirst(), chosen.segments().getFirst().middlePos());
        assertEquals(STRAIGHT.getLast(), chosen.segments().getLast().middlePos());
        assertTrue(chosen.segments().stream().anyMatch(s -> s.middlePos().getZ() == 3));
        assertEquals(64, chosen.heights().getFirst());
        assertEquals(64, chosen.heights().getLast());
        for (int i = 2; i < chosen.heights().size(); i++)
            assertTrue(Math.abs(chosen.heights().get(i) - chosen.heights().get(i - 2)) <= 1);
    }

    @Test void validRoutesDoNotSearchAndAnInvalidCandidateDoesNotPublish() {
        var valid = PathPostProcessor.rasterizeStations(PathPostProcessor.densifyStationGaps(AROUND, 2), 5);
        var untouched = RoadProfileRecovery.solve(valid, 5, RoadProfileRecoveryTest::profile,
                (line, station, witness, accept) -> fail("有效线路不应再次预采样或搜索"));
        assertSame(valid, untouched.segments());
        var input = PathPostProcessor.rasterizeStations(STRAIGHT, 5);
        var calls = new AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(input, 5,
                RoadProfileRecoveryTest::profile, (line, station, witness, accept) -> {
                    calls.incrementAndGet();
                    assertFalse(accept.test(List.of(STRAIGHT.getFirst(), new BlockPos(11, 64, 3))));
                }));
        assertEquals(1, calls.get());
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, failure.conflict().reason());
        assertEquals(STRAIGHT.get(6), failure.conflict().repairCenter(),
                "下一轮必须用精采坐标选窗，正式站号不能作为粗线路下标");
    }

    @Test
    void anApproachMayShareItsShoulderButSeparateTunnelLegsCannot() {
        var shared = new BlockPos(1889, 0, -891);
        var start = new BlockPos(1889, 153, -892);
        var end = new BlockPos(1889, 178, -890);
        // 复现原实机拒绝中第 925..929 站的端点与施工高差，中间构造连续五格路幅内的拐弯。
        var approach = List.of(start, start.east(), start.east().south(), end.east(), end);
        var stations = sharingColumn(approach, shared);
        var old = List.of(stations.getFirst());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(old,
                new RoadProfileRecovery.Profile(stations, List.of(), List.of(177, 177, 178, 178, 179)), 5));

        // 保持同一对端点、同一高差，把中间路线绕出路幅后折回来。原候选的路幅不得压住另一条腿。
        var folded = sharingColumn(List.of(start, start.west(), start.west(2), start.west(3),
                start.west(4).south(), end.west(3), end.west(2), end.west(), end), shared);
        var clash = RoadProfileRecovery.clashAtNewFootprint(old,
                new RoadProfileRecovery.Profile(folded, List.of(), List.of(177, 177, 177, 178, 178, 179, 179, 179, 179)), 5);
        assertNotNull(clash);
        assertEquals(shared, clash.column());
        assertEquals(0, clash.earlier());
        assertEquals(8, clash.later());
    }

    @Test
    void aLocalEndBendCanShareAColumnAcrossSevenStations() {
        var shared = new BlockPos(1887, 0, -896);
        var centers = List.of(new BlockPos(1887, 157, -898), new BlockPos(1888, 157, -898),
                new BlockPos(1889, 157, -898), new BlockPos(1889, 157, -897), new BlockPos(1889, 157, -896),
                new BlockPos(1889, 157, -895), new BlockPos(1889, 157, -894), new BlockPos(1888, 177, -894));
        var stations = sharingColumn(centers, shared);
        // 精度二的拒绝见证相隔七站，固定按六站豁免仍会丢失这条合理弯道。
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(stations.getFirst()),
                new RoadProfileRecovery.Profile(stations, List.of(), List.of(174, 174, 174, 175, 175, 175, 176, 176)), 5));
    }

    private static List<RoadSegmentPlacement> sharingColumn(List<BlockPos> centers, BlockPos shared) {
        var stations = new java.util.ArrayList<RoadSegmentPlacement>(centers.size());
        for (int i = 0; i < centers.size(); i++) {
            var center = centers.get(i);
            // 两次落列之间的站仍有各自路面，避免测试把重叠误当成空集合无冲突。
            var columns = i == 0 || i == centers.size() - 1 ? List.of(center.atY(0), shared) : List.of(center.atY(0));
            stations.add(new RoadSegmentPlacement(center, columns));
        }
        return stations;
    }

    private static RoadProfileRecovery.Profile profile(List<RoadSegmentPlacement> segments) {
        int n = segments.size();
        var y = segments.stream().map(RoadSegmentPlacement::middlePos)
                .mapToInt(p -> p.getX() == 6 && p.getZ() == 0 ? 48 : 64).toArray();
        int[] pin = new int[n];
        boolean[] fixed = new boolean[n];
        pin[0] = pin[n - 1] = 64;
        fixed[0] = fixed[n - 1] = true;
        var cfg = new ProfileDpSource.Constraints(pin, null, 8, null, fixed);
        var solution = TargetProfileRepair.solveForRoad(y, new boolean[n], 5, 4, 1, 1, cfg,
                new TargetProfileRepair.Options(null, null, false, null, new boolean[n], null, ignored -> new boolean[n], null));
        return new RoadProfileRecovery.Profile(segments, List.of(), java.util.Arrays.stream(solution.orElseThrow()).boxed().toList());
    }
}
