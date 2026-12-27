package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 同走廊调坡仍经实际纵断面DP和整幅洞身验收，覆盖实测折返形状与真实硬约束。 */
final class ProfileFootprintHeightRepairTest {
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
    void largeEndpointDeficitUsesConfirmedTerrainBeforeGeometrySearch() {
        var source = steepFallbackCorridor();
        var result = RoadProfileRecovery.solve(source.roadSegmentList(), 5, true, line -> {
            throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                    0, line.size() - 1, 100, 76));
        }, (line, conflict, accept) -> fail("接坡已可用，不重复换口"),
                (line, station, conflict, accept) -> fail("接坡已可用，不做长距离改线"),
                line -> new RoadProfileRecovery.Profile(line, List.of(), java.util.Collections.nCopies(line.size(), 100)),
                (profile, conflict) -> fail("可用路幅不应记失败"));
        assertEquals(source.roadSegmentList().size(), result.heights().size());
    }

    @Test
    void aSteepFallbackStillRunsTheFormalPlatformAndFullWidthRecovery() {
        var source = steepFallbackCorridor();
        var calls = new AtomicInteger();
        var steepCalls = new AtomicInteger();
        var result = RoadProfileRecovery.solve(source.roadSegmentList(), 5, line -> {
            calls.incrementAndGet();
            return steepFallbackProfile(source, line, false);
        }, (line, conflict, accept) -> {}, (line, station, conflict, accept) -> {}, line -> {
            steepCalls.incrementAndGet();
            return steepFallbackProfile(source, line, true);
        });
        assertEquals(1, steepCalls.get(), "整格剖面交接之后不能重新调用整格回落重置恢复额度");
        assertTrue(calls.get() > 1, "整格剖面仍须进入已有平台约束和正式求解");
        assertEquals(100, result.heights().getFirst());
        assertEquals(84, result.heights().getLast());
        assertNotEquals(source.targetY(), result.heights());
        var road = new RoadData(5, 0, source.materials(), source.slabMaterials(), result.segments(),
                result.spans(), result.heights(), source.ownerA2dKey(), source.ownerB2dKey());
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateForPublication(road).valid(),
                "真实端点、铺面形状和全幅净空必须在同一候选中通过");
        assertFalse(unretainedConstraints(result.segments()).pinnedStations()[20], "试案退出后不能泄漏平台锁高");
    }

    @Test
    void aRejectedSteepProfileKeepsItsFullWidthWitnessAndDoesNotRestartTheFallback() {
        var source = steepFallbackCorridor();
        var calls = new AtomicInteger();
        var searches = new AtomicInteger();
        var steepCalls = new AtomicInteger();
        var recorded = new AtomicReference<ProfileConflict>();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(
                source.roadSegmentList(), 5, line -> {
                    calls.incrementAndGet();
                    if (line.stream().anyMatch(RoadSegmentPlacement::steepGrade)) {
                        throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER,
                                20, 23, 88, 85));
                    }
                    return steepFallbackProfile(source, line, false);
                }, (line, conflict, accept) -> {},
                (line, station, conflict, accept) -> searches.incrementAndGet(), line -> {
                    steepCalls.incrementAndGet();
                    return steepFallbackProfile(source, line, true);
                }, (profile, conflict) -> recorded.set(conflict)));
        assertEquals(ProfileConflict.Reason.SLOPE_WINDOW, failure.conflict().reason(),
                "取得可定高整格剖面之后，最终失败应保留其全幅冲突，不能回报最初普通坡长不足");
        assertEquals(23, failure.conflict().station());
        assertEquals(20, failure.conflict().limitingStation());
        assertEquals(source.roadSegmentList().get(23).middlePos(), failure.conflict().repairCenter(),
                "再次精采仍按当前失败站的中心定位");
        assertNotNull(recorded.get());
        assertEquals(failure.conflict().reason(), recorded.get().reason());
        assertEquals(failure.conflict().station(), recorded.get().station());
        assertEquals(failure.conflict().limitingStation(), recorded.get().limitingStation());
        assertEquals(new BlockPos(15, 0, 3), recorded.get().repairCenter(), "失败快照保留实际争用列");
        assertEquals(1, steepCalls.get());
        assertEquals(4, calls.get(), "原普通求解一次、三个平台高度各一次，覆土失败不得额外解锁重试");
        assertEquals(2, searches.get(), "普通约束和随后全幅冲突各交接一次几何搜索");
    }

    @Test
    void aRejectedSteepSolverStillReportsTheOriginalOrdinaryEndpointConflict() {
        var source = steepFallbackCorridor();
        var steepCalls = new AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(
                source.roadSegmentList(), 5, line -> steepFallbackProfile(source, line, false),
                (line, conflict, accept) -> {}, (line, station, conflict, accept) -> {}, line -> {
                    steepCalls.incrementAndGet();
                    throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER,
                            20, 23, 88, 85));
                }));
        assertEquals(1, steepCalls.get());
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, failure.conflict().reason());
        assertEquals(100, failure.conflict().requiredMinY());
        assertEquals(96, failure.conflict().reachableMaxY());
    }

    private static RoadData steepFallbackCorridor() {
        var points = new java.util.ArrayList<BlockPos>();
        for (int i = -8; i < 0; i++) points.add(new BlockPos(i, 100, 0));
        for (var point : new int[][]{{0, 100, 0}, {4, 96, 0}, {8, 92, 1}, {12, 88, 3}, {16, 84, 6}}) {
            points.add(new BlockPos(point[0], point[1], point[2]));
        }
        // 24 格走廊下降 16 格，普通坡长真实不足。取得整格许可后，折弯路幅仍需平台修复。
        return RoadUnitStations.normalize(new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(points, 5),
                List.of(), points.stream().map(BlockPos::getY).toList(), 1, 2));
    }

    private static RoadProfileRecovery.Profile steepFallbackProfile(RoadData source,
            List<RoadSegmentPlacement> line, boolean whole) {
        var planned = whole ? line.stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions(), true)).toList() : line;
        var centers = planned.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] terrain = source.targetY().stream().mapToInt(Integer::intValue).toArray();
        int[] pin = new int[terrain.length];
        boolean[] fixed = new boolean[terrain.length], covered = new boolean[terrain.length];
        fixed[0] = fixed[fixed.length - 1] = true;
        pin[0] = terrain[0];
        pin[pin.length - 1] = terrain[terrain.length - 1];
        var constraints = RoadProfileRecovery.retainHeightConstraints(centers,
                new ProfileDpSource.Constraints(pin, covered, 0, null, fixed));
        boolean[] permitted = null;
        if (whole) {
            permitted = new boolean[Math.max(0, terrain.length - 2)];
            Arrays.fill(permitted, true);
        }
        int[] heights = TargetProfileRepair.solveForRoad(terrain, null, 5, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, whole, permitted, null, null, ignored -> covered, centers)).orElseThrow();
        return new RoadProfileRecovery.Profile(planned, List.of(), Arrays.stream(heights).boxed().toList(),
                SegmentPaver.pavementMode(source));
    }

    @Test
    void everyWitnessBasedCoreExpansionConsumesTheExistingSharedBudget() {
        var stations = observedReturn(false, 28);
        var before = coveredCorridorProfile(stations, -1, -1, -1);
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        assertNotNull(clash);
        var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, clash.later(), clash.earlier(),
                before.heights().get(clash.later()), before.heights().get(clash.earlier()), clash.column());
        var budget = new ProfileFootprintHeightRepair.Budget(3);
        var limitedCandidates = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<List<RoadSegmentPlacement>, Boolean>());
        assertNull(ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict, line -> {
            limitedCandidates.add(line);
            return coveredCorridorProfile(line, -1, -1, -1);
        }, java.util.function.Function.identity(), budget));
        assertEquals(3, limitedCandidates.size(), "扩核心的每次正式试案都须消耗同一额度，不能按高度另建重试预算");
        assertFalse(budget.take());
        var candidates = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<List<RoadSegmentPlacement>, Boolean>());
        var repaired = ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict, line -> {
            candidates.add(line);
            return coveredCorridorProfile(line, -1, -1, -1);
        }, java.util.function.Function.identity(), new ProfileFootprintHeightRepair.Budget(24));
        assertNotNull(repaired, "实际邻接争用可在既有总额度内按见证收口");
        assertTrue(candidates.size() > limitedCandidates.size());
        assertTrue(candidates.size() <= 24);
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), repaired, 5));
    }

    @Test
    void repairHaloReleasesOnlyDraftHeightsAndRestoresItsScope() {
        var stations = observedReturn(false, 28);
        var heights = stations.stream().map(station -> station.middlePos().getY()).toList();
        for (var type : List.of(SpanType.NETWORK_REUSE, SpanType.PROTECTED_GAP, SpanType.JUNCTION_ANCHOR)) {
            var span = new RoadSpan(stations.get(30).middlePos(), stations.get(31).middlePos(), type);
            var before = new RoadProfileRecovery.Profile(stations, List.of(span), heights);
            assertThrows(java.util.concurrent.CancellationException.class, () -> RoadProfileRecovery.solveRetainingPlatform(
                    before, 33, 38, 83, 5, line -> {
                        var constraints = unretainedConstraints(line);
                        assertTrue(constraints.pinnedStations()[0]);
                        assertTrue(constraints.pinnedStations()[line.size() - 1]);
                        for (int i : new int[]{30, 31}) {
                            assertTrue(constraints.pinnedStations()[i]);
                            assertEquals(heights.get(i), constraints.pin()[i]);
                        }
                        for (int i : new int[]{28, 29, 32, 39, 43}) assertFalse(constraints.pinnedStations()[i]);
                        for (int i = 33; i <= 38; i++) {
                            assertTrue(constraints.pinnedStations()[i]);
                            assertEquals(83, constraints.pin()[i]);
                        }
                        assertTrue(constraints.pinnedStations()[27], "固定接坡窗口之外的正常草稿先保留原高");
                        int[] nativePins = new int[line.size()];
                        boolean[] nativeFixed = new boolean[line.size()];
                        nativePins[32] = 84;
                        nativeFixed[32] = true;
                        var nativeConstraints = RoadProfileRecovery.retainHeightConstraints(
                                line.stream().map(RoadSegmentPlacement::middlePos).toList(),
                                new ProfileDpSource.Constraints(nativePins, null, 8, null, nativeFixed));
                        assertTrue(nativeConstraints.pinnedStations()[32]);
                        assertEquals(84, nativeConstraints.pin()[32], "释放草稿不能消除正式求解原生接点约束");
                        throw new java.util.concurrent.CancellationException("stop-halo-trial");
                    }));
            assertFalse(unretainedConstraints(stations).pinnedStations()[30]);
            assertFalse(unretainedConstraints(stations).pinnedStations()[33]);
        }
    }

    private static RoadData narrowTunnelCorner() throws Exception {
        try (var input = new java.io.InputStreamReader(java.util.Objects.requireNonNull(
                ProfileFootprintHeightRepairTest.class.getResourceAsStream("/construction/1056-sparse-corner.json")),
                java.nio.charset.StandardCharsets.UTF_8)) {
            var source = com.google.gson.JsonParser.parseReader(input).getAsJsonObject();
            return RoadData.CODEC.parse(com.mojang.serialization.JsonOps.INSTANCE,
                    source.getAsJsonObject("case").get("road")).getOrThrow();
        }
    }

    @Test
    void aLaterBlockedCornerKeepsTheEarlierVerifiedPlatform() throws Exception {
        var corner = narrowTunnelCorner();
        var stations = new java.util.ArrayList<>(corner.roadSegmentList());
        var heights = new java.util.ArrayList<>(corner.targetY());
        var end = stations.getLast().middlePos();
        for (int i = 1; i <= 32; i++) {
            var point = end.east(i);
            stations.add(new RoadSegmentPlacement(point, List.of(point)));
            heights.add(heights.getLast());
        }
        int second = stations.size();
        var offset = stations.getLast().middlePos().east().subtract(stations.getFirst().middlePos()).atY(0);
        for (var segment : corner.roadSegmentList()) {
            stations.add(new RoadSegmentPlacement(segment.middlePos().offset(offset),
                    segment.positions().stream().map(pos -> pos.offset(offset)).toList()));
        }
        int rise = heights.getLast() - heights.getFirst();
        corner.targetY().forEach(y -> heights.add(y + rise));
        var road = new RoadData(corner.width(), corner.roadType(), corner.materials(), corner.slabMaterials(), stations,
                List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), SpanType.TUNNEL)),
                heights, corner.ownerA2dKey(), corner.ownerB2dKey());
        var before = RoadProfileRecovery.Profile.fromRoad(road);
        var blocked = new AtomicInteger();
        var result = ProfileCandidateScope.inRoadCandidate(() -> RoadProfileRecovery.repairFinalFootprint(road, line -> {
            if (!ProfileCandidateGeometry.sameGeometry(stations, line)
                    || RoadProfileRecovery.retainedTrialStations(line)[second + 9]) {
                blocked.incrementAndGet();
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER,
                        second + 9, second + 7, 154, 153));
            }
            return narrowCornerProfile(line, before);
        }, (line, station, conflict, accept) -> {}, (profile, conflict) -> {}));
        assertTrue(blocked.get() > 0);
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(result, 0);
        assertFalse(masks.protectedGapAt(9), "后段无解不能撤掉先前通过全幅净空的平台");
        assertTrue(masks.protectedGapAt(second + 9));
        assertNotEquals(heights.subList(0, 21), result.targetY().subList(0, 21));
        assertEquals(heights.subList(second, heights.size()), result.targetY().subList(second, heights.size()));
        assertEquals(stations, result.roadSegmentList());
        assertTrue(result.spans().containsAll(road.spans()));
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateForPublication(result).valid());
    }

    @Test
    void narrowTunnelCornerRepairsItsCoreWithoutPinningTheApproachToThePlatform() throws Exception {
        var road = narrowTunnelCorner();
        assertEquals(21, road.roadSegmentList().size());
        assertEquals(180, road.roadSegmentList().stream().mapToInt(station -> station.positions().size()).sum());
        var before = RoadProfileRecovery.Profile.fromRoad(road);
        var originalClash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, road.width());
        assertNotNull(originalClash);
        assertEquals(7, originalClash.earlier());
        assertEquals(9, originalClash.later());
        var wide = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solveRetainingPlatform(
                before, 2, 14, 147, line -> narrowCornerProfile(line, before)));
        assertEquals(ProfileConflict.Reason.LOCKED_HEIGHT, wide.conflict().reason());
        assertEquals(0, wide.conflict().limitingStation());
        var repaired = RoadProfileRecovery.repairFinalFootprint(road, line -> narrowCornerProfile(line, before),
                (line, station, conflict, accept) -> fail("原路线有合法半格接坡，平台不应占用引道迫使改XY"),
                (profile, conflict) -> fail("通过整幅验收的候选不应写终态拒绝"));
        assertEquals(road.targetY().getFirst(), repaired.targetY().getFirst());
        assertEquals(road.targetY().getLast(), repaired.targetY().getLast());
        assertEquals(road.spans(), repaired.spans());
        assertEquals(road.ownerA2dKey(), repaired.ownerA2dKey());
        assertEquals(road.ownerB2dKey(), repaired.ownerB2dKey());
        for (int i = 0; i < road.roadSegmentList().size(); i++) {
            assertSame(road.roadSegmentList().get(i), repaired.roadSegmentList().get(i));
            assertEquals(road.roadSegmentList().get(i).positions(), repaired.roadSegmentList().get(i).positions());
            if (i > 0) assertTrue(Math.abs(repaired.targetY().get(i) - repaired.targetY().get(i - 1)) <= 1);
            if (i > 1) assertTrue(Math.abs(repaired.targetY().get(i) - repaired.targetY().get(i - 2)) <= 1,
                    "释放引道草稿仍须满足普通半格坡限");
        }
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateForPublication(repaired).valid());
        assertDoesNotThrow(() -> RoadProfileRecovery.requireFinalFootprint(repaired));
        var centers = repaired.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = repaired.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(repaired, 0);
        assertTrue(SegmentPaver.plannedTunnelPavement(repaired, 11, centers, profile, masks).stream()
                .anyMatch(cell -> cell.position().equals(new BlockPos(9, 148, 2))
                        && cell.material() == SegmentPaver.PavementMaterial.SLAB_CHOICE),
                "同一拐点仍由实际半砖铺面几何覆盖，不能删除原验收位置来换取通过");
        assertFalse(unretainedConstraints(road.roadSegmentList()).pinnedStations()[11]);
    }

    private static RoadProfileRecovery.Profile narrowCornerProfile(List<RoadSegmentPlacement> line,
            RoadProfileRecovery.Profile before) {
        int n = line.size();
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] terrain = new int[n];
        Arrays.fill(terrain, 169);
        int[] reference = before.heights().stream().mapToInt(Integer::intValue).toArray();
        boolean[] covered = new boolean[n], pinned = new boolean[n];
        Arrays.fill(covered, true);
        pinned[0] = pinned[n - 1] = true;
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.roadAppearance().setSlopeLimitEnabled(true);
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(1);
        TargetProfileSolver.Solver optimizer = (t, crossing, cut, fill, step, two, constraints) ->
                ProfileDpSource.solve(t, crossing, cut, fill, step, two, constraints, reference);
        TargetProfileSolver.Solver repair = (t, crossing, cut, fill, step, two, constraints) ->
                TargetProfileRepair.solveForRoad(t, crossing, cut, fill, step, two, constraints,
                new TargetProfileRepair.Options(null, null, false, null, crossing, null, ignored -> covered, centers));
        var solved = TargetProfileSolver.solve(new TargetProfileSolver.Request(null, centers, reference, terrain, null, covered, pinned, reference[0], reference[n - 1], net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config), new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(8, 8, 8, 8, 8, 3), null),
                (station, clearance) -> Integer.MIN_VALUE, optimizer, repair, null, null).orElseThrow();
        return new RoadProfileRecovery.Profile(line, before.spans(), Arrays.stream(solved).boxed().toList(),
                before.pavementMode());
    }

    @Test
    void actualPavementModesReachTheInitialAndPostprocessedPlatformRecovery() {
        for (int mode = 0; mode < 4; mode++) {
            var road = sharedPavementRoad(8, mode);
            var before = RoadProfileRecovery.Profile.fromRoad(road);
            assertEquals(SegmentPaver.pavementMode(road), before.pavementMode(),
                    "实际道路进入薄剖面后仍保留自然路、半砖和整砖回落模式");
            var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, road.width());
            assertNotNull(clash, "真实铺面模式不能因薄剖面材料列表为空而丢失共列争用");
            assertNotNull(clash.pavementConflict());
            var initialCalls = new AtomicInteger();
            var initial = RoadProfileRecovery.solve(road.roadSegmentList(), road.width(), line -> {
                if (line == road.roadSegmentList()) return before;
                initialCalls.incrementAndGet();
                return sharedPavementProfile(line, before);
            }, (line, station, conflict, accept) -> fail("坡长有余量时正式平台应先完成修复"));
            assertTrue(initialCalls.get() > 0);
            assertEquals(before.pavementMode(), initial.pavementMode());
            assertEquals(100, initial.heights().getFirst());
            assertEquals(84, initial.heights().getLast());
            assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), initial, road.width()));

            var finalCalls = new AtomicInteger();
            var repaired = RoadProfileRecovery.repairFinalFootprint(road, line -> {
                finalCalls.incrementAndGet();
                return sharedPavementProfile(line, before);
            }, (line, station, conflict, accept) -> fail("后处理应复用同一正式平台修复"),
                    (profile, conflict) -> fail("通过的平台不应记录终态拒绝"));
            assertTrue(finalCalls.get() > 0);
            assertNotSame(road, repaired);
            assertEquals(road.materials(), repaired.materials());
            assertEquals(road.slabMaterials(), repaired.slabMaterials());
            assertDoesNotThrow(() -> RoadProfileRecovery.requireFinalFootprint(repaired));
        }
    }

    @Test
    void saturatedWholeGradeSharedPavementDefersToGeometryAndCannotPublish() {
        var road = sharedPavementRoad(0, 0);
        var before = RoadProfileRecovery.Profile.fromRoad(road);
        var profileCalls = new AtomicInteger();
        var searches = new java.util.ArrayList<ProfileConflict>();
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(
                road.roadSegmentList(), road.width(), line -> {
                    if (line == road.roadSegmentList()) return before;
                    profileCalls.incrementAndGet();
                    return sharedPavementProfile(line, before);
                }, (line, station, conflict, accept) -> searches.add(conflict)));
        assertTrue(profileCalls.get() > 0, "平台仍须进入正式坡限求解，不能凭几何直接宣称无解");
        assertEquals(2, searches.size(), "先比较平台暴露的端点接坡，再保留原净空冲突的几何搜索");
        assertTrue(searches.getFirst().hasGradeDeficit());
        assertTrue(searches.getFirst().station() == 0
                || searches.getFirst().station() == road.roadSegmentList().size() - 1);
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, road.width());
        assertEquals(clash.later(), searches.getLast().station());
        assertEquals(clash.earlier(), searches.getLast().limitingStation());
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.requireFinalFootprint(road));
    }

    @Test
    void aSharedPavementPlatformCannotMoveTheAcceptedMainRoadHeights() {
        var source = sharedPavementRoad(8, 0);
        var mainRoad = new RoadSpan(source.roadSegmentList().get(20).middlePos(),
                source.roadSegmentList().get(23).middlePos(), SpanType.NETWORK_REUSE);
        var road = new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                source.roadSegmentList(), List.of(mainRoad), source.targetY(), source.ownerA2dKey(), source.ownerB2dKey());
        var before = RoadProfileRecovery.Profile.fromRoad(road);
        var calls = new AtomicInteger();
        var searches = new AtomicInteger();
        var retained = RoadProfileRecovery.repairFinalFootprint(road, line -> {
            calls.incrementAndGet();
            return sharedPavementProfile(line, before);
        }, (line, station, conflict, accept) -> searches.incrementAndGet(), (profile, conflict) -> {});
        assertTrue(calls.get() > 0);
        assertEquals(1, searches.get());
        assertEquals(road.targetY(), retained.targetY(), "局修失败不能改动已接受的主路高度");
        assertEquals(88, retained.targetY().get(20));
        assertEquals(85, retained.targetY().get(23));
        assertTrue(retained.spans().contains(mainRoad));
        assertTrue(retained.hasProtectedGap());
    }

    @Test
    void bridgeFinishingAndLayerCanonicalizationKeepTheActualPavementMode() {
        var mode = SegmentPaver.pavementMode(1, List.of());
        var centers = List.of(new BlockPos(0, 150, 0), new BlockPos(1, 150, 0), new BlockPos(1, 150, 1),
                new BlockPos(0, 150, 1), new BlockPos(0, 150, 0));
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var upper = new RoadSpan(centers.get(3), centers.getLast(), SpanType.TUNNEL);
        var before = new RoadProfileRecovery.Profile(stations, List.of(upper), List.of(64, 64, 80, 80, 80), mode);
        var canonical = RoadUnitStations.canonicalize(before);
        assertNotSame(before, canonical);
        assertEquals(mode, canonical.pavementMode());
        var bridge = new RoadSpan(canonical.segments().getFirst().middlePos(),
                canonical.segments().get(1).middlePos(), SpanType.BRIDGE);
        var finished = RoadProfileRecovery.finish(canonical,
                spans -> List.of(upper, bridge),
                spans -> new RoadProfileRecovery.Profile(canonical.segments(), spans, canonical.heights(), mode),
                RoadProfileRecovery.Profile::spans);
        assertEquals(mode, finished.pavementMode());
    }

    private static RoadData sharedPavementRoad(int spare, int mode) {
        int[][] sparse = {{0,100,0},{4,96,0},{8,92,1},{12,88,3},{16,84,6}};
        var points = new java.util.ArrayList<BlockPos>();
        for (int i = spare; i > 0; i--) points.add(new BlockPos(-i, 100, 0));
        for (int[] point : sparse) points.add(new BlockPos(point[0], point[1], point[2]));
        var stations = PathPostProcessor.rasterizeStations(points, 5).stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions(), true)).toList();
        int type = mode == 3 ? 1 : 0;
        List<BlockState> materials = type == 1 ? List.of() : List.of(Blocks.STONE_BRICKS.defaultBlockState());
        List<BlockState> slabs = switch (mode) {
            case 0 -> List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState());
            case 1 -> List.of(Blocks.STONE.defaultBlockState());
            default -> List.of();
        };
        return RoadUnitStations.normalize(new RoadData(5, type, materials, slabs, stations, List.of(),
                points.stream().map(BlockPos::getY).toList(), 1, 2));
    }

    private static RoadProfileRecovery.Profile sharedPavementProfile(List<RoadSegmentPlacement> line,
            RoadProfileRecovery.Profile before) {
        int n = line.size();
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] terrain = before.heights().stream().mapToInt(Integer::intValue).toArray();
        int[] pin = new int[n];
        boolean[] fixed = new boolean[n];
        pin[0] = before.heights().getFirst();
        pin[n - 1] = before.heights().getLast();
        fixed[0] = fixed[n - 1] = true;
        var constraints = RoadProfileRecovery.retainHeightConstraints(centers,
                new ProfileDpSource.Constraints(pin, null, 8, null, fixed));
        var heights = TargetProfileRepair.solveForRoad(terrain, null, 8, 8, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> new boolean[n], centers)).orElseThrow();
        return new RoadProfileRecovery.Profile(line, before.spans(), Arrays.stream(heights).boxed().toList(),
                before.pavementMode());
    }

    @Test
    void equalCenterHeightsStillRepairAnActualInterpolatedTunnelFootprintConflict() {
        var before = equalCenterFootprintProfile();
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        assertNotNull(clash);
        assertEquals(4, clash.earlier());
        assertEquals(8, clash.later());
        assertNotNull(clash.pavementConflict());
        assertEquals(new BlockPos(-2, 80, 2), clash.pavementConflict().pavement());
        assertEquals(79, clash.pavementConflict().clearanceMinY());
        assertEquals(83, clash.pavementConflict().clearanceMaxY());
        // 原5/17两中心等高的洞壳见证仍保留，新检查只是更早发现4/8的真实铺面争用。
        var equalCenterColumn = new BlockPos(-4, 81, 1);
        assertEquals(81, before.heights().get(5));
        assertEquals(81, before.heights().get(17));
        var centers = before.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        int firstY = net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator.getInterpolatedYNear(
                equalCenterColumn.getX(), equalCenterColumn.getZ(), centers, heights, 5, 2);
        int lastY = net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator.getInterpolatedYNear(
                equalCenterColumn.getX(), equalCenterColumn.getZ(), centers, heights, 17, 2);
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
        assertTrue(calls.get() > 0, "更早的铺面争用和原等高洞壳争用都须交给正式DP重算");
        assertEquals(81, repaired.targetY().getFirst());
        assertEquals(81, repaired.targetY().getLast());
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
        // 明确重放原5/17等高洞壳见证，去重预算不应依赖整路“最先发现哪处冲突”的遍历顺序。
        var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 17, 5,
                before.heights().get(17), before.heights().get(5), new BlockPos(-4, 81, 1));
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
                .map(s -> new RoadSegmentPlacement(s.middlePos(), s.positions(),
                        s.middlePos().getX() >= 2 && s.middlePos().getX() <= 6)).toList();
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
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> new boolean[n], centers)).orElseThrow();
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
            // 求解回调也会收到尚未通过整幅的扩核心中间案，只把本处已验收剖面作为后续保高基准。
            if (line != stations && solved.heights().get(30) != initial.heights().get(30)
                    && RoadProfileRecovery.localFootprintClash(initial, solved, 5, stations.get(30).middlePos()) == null) {
                firstAccepted.compareAndSet(null, solved);
            }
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
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> new boolean[n], null)).orElseThrow();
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
        var solved = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(null, centers, terrain, terrain, null, covered, fixed, centers.getFirst().getY(), centers.getLast().getY(), net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(config), new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(8, 8, 8, 8, 8, 3), null),
                (ground, crossing, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(ground, crossing, cut, fill, step, two, constraints,
                new TargetProfileRepair.Options(null, null, false, null, crossing, null, ignored -> { var selected = new boolean[n]; Arrays.fill(selected, true); return selected; }, centers)), (station, clearance) -> Integer.MIN_VALUE, deck).orElseThrow();
        var tunnel = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        return new RoadProfileRecovery.Profile(line, List.of(tunnel), Arrays.stream(solved).boxed().toList());
    }

}
