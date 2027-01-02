/* 文件职责：验证跨度协调保留定稿水工结构，隧道裁切后仍输出可验收的跨水余段。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.FillBridgeExtender;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.OrdinaryFillPreflight;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RouteRoadDataPatcher;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PhysicalSpanContinuityTest {
    private final List<BlockPos> centers = java.util.stream.IntStream.range(0, 10)
            .mapToObj(i -> new BlockPos(i, 64, 0)).toList();

    @org.junit.jupiter.api.BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void adjacentCulvertAndShortCrossingShareBothApproaches() throws Exception {
        // 12 月 30 日扩区第 2 条路，1856..1950 站。原始路幅、精采列及河网水位均按原站序冻结。
        var stations = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        var ground = new HashMap<BlockPos, Integer>();
        var water = new HashMap<BlockPos, FinalRoadWaterValidator.WaterColumn>();
        try (var rows = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("/bridges/culvert-approach.csv"), StandardCharsets.UTF_8))) {
            for (String row : rows.lines().skip(1).toList()) {
                var fields = row.split(",");
                assertEquals(1856 + stations.size(), Integer.parseInt(fields[0]));
                var center = new BlockPos(Integer.parseInt(fields[1]), Integer.parseInt(fields[2]), Integer.parseInt(fields[3]));
                heights.add(Integer.parseInt(fields[4]));
                var columns = new ArrayList<BlockPos>();
                for (int i = 5; i < fields.length; i++) {
                    var sample = fields[i].split(":");
                    var pos = center.atY(1).offset(Integer.parseInt(sample[0]), 0, Integer.parseInt(sample[1]));
                    columns.add(pos);
                    ground.put(pos, Integer.parseInt(sample[2]));
                    if (sample.length == 5) water.put(pos, FinalRoadWaterValidator.WaterColumn.wet(
                            Integer.parseInt(sample[3]), Integer.parseInt(sample[4])));
                }
                stations.add(new RoadSegmentPlacement(center, columns));
            }
        }
        var points = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        var retained = List.of(new RoadSpan(points.get(56), points.get(57), SpanType.CULVERT),
                new RoadSpan(points.get(59), points.get(66), SpanType.ROAD_CROSSING),
                new RoadSpan(points.get(85), points.get(94), SpanType.ROAD_CROSSING));
        var spans = new ArrayList<>(retained);
        for (int i : List.of(57, 59, 66)) {
            spans.add(new RoadSpan(points.get(i), points.get(i), SpanType.PROTECTED_GAP, "profile-conflict"));
        }
        var road = new RoadData(5, 0, List.of(), List.of(), stations, spans, heights, 1, 2);
        java.util.function.Predicate<RoadData> safe = candidate -> FinalRoadWaterValidator.validate(candidate, 5, 2,
                (x, z) -> water.getOrDefault(new BlockPos(x, 1, z), FinalRoadWaterValidator.WaterColumn.dry())).safe();
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(road, RoadData::spans, safe);
        assertEquals(retained, result.spans(), "共同接坡保留两种工法，不额外架桥");
        assertEquals(75, result.targetY().get(56));
        assertTrue(result.targetY().get(66) >= 73);
        assertTrue(RoadDataValidator.validateForPublication(result).valid());
        var masks = ConstructionSpanMasks.of(result, 0);
        var profile = result.targetY().stream().mapToInt(Integer::intValue).toArray();
        for (int i = 0; i < profile.length; i++) {
            assertTrue(profile[i] >= heights.get(i));
            if (i >= 2) assertTrue(Math.abs(profile[i] - profile[i - 2]) <= 1);
            if (masks.preserveGradeAt(i)) continue;
            var paving = RoadConstructionVolumePlanner.ordinaryRoadHeights(points, profile, masks, stations.get(i), i);
            assertNull(OrdinaryFillPreflight.deepestConflict(points.get(i), stations.get(i).positions(), paving, ground::get));
        }
        // 另一处固定断点无法接回时，拆组也要把夹一站的涵洞和短跨放在一起。
        var failed = new RoadSpan(points.get(92), points.get(92), SpanType.PROTECTED_GAP, "profile-conflict");
        spans.add(failed);
        Collections.swap(spans, 1, 2);
        var abrupt = new ArrayList<>(heights);
        abrupt.set(92, 89);
        var mixed = new RoadData(5, 0, List.of(), List.of(), stations, spans, abrupt, 1, 2);
        var partial = RoadPlanConsistencyService.restoreConnectedProfiles(mixed, RoadData::spans, safe);
        assertEquals(List.of(failed), partial.spans().stream().filter(s -> s.type() == SpanType.PROTECTED_GAP).toList());
        assertEquals(89, partial.targetY().get(92));
        // 涵洞外肩的新水位高一格，接坡后必须复验这一列。
        var edge = new BlockPos(-3063, 1, 803);
        assertEquals(74, water.get(edge).waterSurfaceY());
        water.put(edge, FinalRoadWaterValidator.WaterColumn.wet(75, 73));
        assertSame(road, RoadPlanConsistencyService.restoreConnectedProfiles(road, RoadData::spans, safe));
    }

    @Test
    void culvertRepairCannotMoveThePinnedEntranceOrProtectedNeighbor() {
        // 另一条实测路的村口锁在 64，涵洞外肩过水至少需要 65，第二站已升到 66。
        var entrance = new RoadSpan(centers.getFirst(), centers.getFirst(), SpanType.PROTECTED_GAP, "profile-conflict");
        var pinned = new RoadData(3, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 3),
                List.of(span(0, 1, SpanType.CULVERT), entrance), List.of(64, 66, 66, 66, 67, 67, 67, 67, 67, 67), 1, 2);
        assertSame(pinned, RoadPlanConsistencyService.restoreConnectedProfiles(pinned, RoadData::spans, ignored -> true));

        var gap = new RoadSpan(centers.get(4), centers.get(4), SpanType.PROTECTED_GAP, "profile-conflict");
        for (var reason : List.of("building-protection", "wall-biome")) {
            var stop = new RoadSpan(centers.get(3), centers.get(3), SpanType.PROTECTED_GAP, reason);
            var blocked = new RoadData(3, 0, List.of(), List.of(), pinned.roadSegmentList(),
                    List.of(span(4, 5, SpanType.CULVERT), gap, stop), List.of(64, 64, 64, 64, 66, 65, 65, 65, 64, 64), 1, 2);
            assertSame(blocked, RoadPlanConsistencyService.restoreConnectedProfiles(blocked, RoadData::spans, ignored -> true));
        }
    }

    @Test
    void highWaterDeckAndBothBanksReopenTogetherOnlyAfterFullVerification() {
        // 两处实测的短跨定稿高度和六个断点。第二跨左侧有固定涵洞，右侧由 81 直接落到 69。
        int size = 290;
        var points = java.util.stream.IntStream.range(0, size)
                .mapToObj(i -> new BlockPos(i, i < 140 ? 72 : 68, 0)).toList();
        var terrain = points.stream().mapToInt(BlockPos::getY).toArray();
        var heights = new ArrayList<>(points.stream().map(p -> p.getY() + 1).toList());
        for (int i = 135; i < 163; i++) heights.set(i, 73 - (i - 135) / 7);
        Collections.fill(heights.subList(169, 174), 70);
        Collections.copy(heights.subList(70, 79), List.of(79, 80, 79, 80, 80, 81, 80, 81, 80));
        Collections.copy(heights.subList(190, 200), List.of(72, 72, 73, 76, 78, 79, 79, 80, 80, 81));
        Collections.copy(heights.subList(174, 179), List.of(71, 71, 71, 70, 70));
        var first = new RoadSpan(points.get(70), points.get(78), SpanType.ROAD_CROSSING);
        var second = new RoadSpan(points.get(190), points.get(199), SpanType.ROAD_CROSSING);
        var culvert = new RoadSpan(points.get(174), points.get(177), SpanType.CULVERT);
        var building = new RoadSpan(points.get(0), points.get(8), SpanType.PROTECTED_GAP, "building-protection");
        var wall = new RoadSpan(points.get(277), points.get(282), SpanType.PROTECTED_GAP, "wall-biome");
        var retained = List.of(first, second, culvert, building, wall);
        var spans = new ArrayList<>(retained);
        for (int i : List.of(70, 79, 189, 190, 193, 200)) {
            spans.add(new RoadSpan(points.get(i), points.get(i), SpanType.PROTECTED_GAP, "profile-conflict"));
        }
        var input = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(points, 5),
                spans, heights, 1, 2);
        var scans = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Function<RoadData, List<RoadSpan>> supports = trial -> {
            scans.incrementAndGet();
            return FillBridgeExtender.refineFinalFillBridgeSpans(trial.spans(), points, trial.targetY(), terrain);
        };
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(input, supports, candidate -> {
            assertTrue(candidate.spans().containsAll(retained));
            assertTrue(RoadDataValidator.validateForPublication(candidate).valid());
            var masks = ConstructionSpanMasks.of(candidate, 0);
            for (int i = 0; i < size; i++) {
                int y = candidate.targetY().get(i);
                assertTrue(y >= heights.get(i), "不得压低跨水路面 " + i);
                if (!masks.fixedGradeAt(i) && y - terrain[i] > 8) return false;
            }
            return true;
        });
        assertTrue(scans.get() <= 2, "两处短跨共用承托展开");
        assertEquals(List.of(building, wall), result.spans().stream().filter(s -> s.type() == SpanType.PROTECTED_GAP).toList());
        var mask = ConstructionSpanMasks.of(result, 0);
        assertTrue(mask.preserveGradeAt(200), "高出地面十二格的引道必须有实体承托");
        assertEquals(heights.subList(174, 178), result.targetY().subList(174, 178));
        for (int i = 0; i < size; i++) {
            int y = result.targetY().get(i);
            if (i > 0) assertTrue(Math.abs(y - result.targetY().get(i - 1)) <= 1, "相邻 " + i);
            if (i > 1) assertTrue(Math.abs(y - result.targetY().get(i - 2)) <= 1, "隔站 " + i);
            if (i >= 7 && java.util.stream.IntStream.rangeClosed(i - 7, i).noneMatch(mask::preserveGradeAt)) {
                assertTrue(Math.abs(y - result.targetY().get(i - 7)) <= 1, "普通长坡 " + i);
            }
        }
        assertSame(result, RoadPlanConsistencyService.restoreConnectedProfiles(result, supports, ignored -> fail()));
        assertSame(input, RoadPlanConsistencyService.restoreConnectedProfiles(input, supports, ignored -> false));
        var partial = RoadPlanConsistencyService.restoreConnectedProfiles(input, supports,
                candidate -> candidate.spans().contains(spans.getLast()));
        assertEquals(spans.subList(7, 11), partial.spans().stream().filter(s -> "profile-conflict".equals(s.reason())).toList());
        assertEquals(input.targetY().subList(174, size), partial.targetY().subList(174, size));
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                RoadPlanConsistencyService.restoreConnectedProfiles(input, supports, ignored -> {
                    throw new java.util.concurrent.CancellationException();
                }));
    }

    @Test
    void raisingADeckCannotPushAnExtraStepAcrossTheOuterGradeWindow() {
        var points = java.util.stream.IntStream.range(0, 170).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var heights = new ArrayList<>(Collections.nCopies(points.size(), 64));
        // 左岸接坡窗始于第 24 站。若仅钉住两站，23 到 30 会从 63 抬至 65。
        Collections.fill(heights.subList(0, 24), 63);
        Collections.fill(heights.subList(80, 84), 73);
        var deck = new RoadSpan(points.get(80), points.get(83), SpanType.ROAD_CROSSING);
        var left = new RoadSpan(points.get(80), points.get(80), SpanType.PROTECTED_GAP, "profile-conflict");
        var right = new RoadSpan(points.get(84), points.get(84), SpanType.PROTECTED_GAP, "profile-conflict");
        var input = new RoadData(3, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(points, 3),
                List.of(deck, left, right), heights, 1, 2);
        assertSame(input, RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, trial -> true));
    }

    @Test
    void independentLowCrossingsUseTheExistingDeckAndKeepBlockedAnchors() {
        var points = java.util.stream.IntStream.range(0, 960).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var heights = new ArrayList<>(Collections.nCopies(points.size(), 64));
        var spans = new ArrayList<RoadSpan>();
        for (int i = 60; i < points.size(); i += 120) {
            var start = points.get(i);
            spans.add(new RoadSpan(start, points.get(i + 3), SpanType.ROAD_CROSSING));
            Collections.fill(heights.subList(i, i + 4), 67);
            for (int gap : List.of(i, i + 4)) {
                spans.add(new RoadSpan(points.get(gap), points.get(gap), SpanType.PROTECTED_GAP, "profile-conflict"));
            }
        }
        var input = new RoadData(3, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(points, 3),
                spans, heights, 1, 2);
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(input, ignored -> fail("已有路基可接回"),
                candidate -> true);
        assertFalse(result.hasProtectedGap());
        assertEquals(8, result.spans().size());
        for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE, SpanType.JUNCTION_ANCHOR, SpanType.TUNNEL)) {
            var protectedSpans = new ArrayList<>(spans);
            var fixed = new RoadSpan(points.get(59), points.get(60), type, "wall-biome");
            protectedSpans.add(fixed);
            var blocked = new RoadData(3, 0, List.of(), List.of(), input.roadSegmentList(), protectedSpans, heights, 1, 2);
            var partial = RoadPlanConsistencyService.restoreConnectedProfiles(blocked, RoadData::spans, candidate -> true);
            assertEquals(64, partial.targetY().get(59));
            assertTrue(partial.spans().containsAll(List.of(fixed, spans.get(1), spans.get(2))));
            assertFalse(partial.spans().contains(spans.getLast()));
        }
    }

    @Test
    void restoredProfileRebuildsSupportOnceAndKeepsOverlappingProtection() {
        var building = new RoadSpan(centers.get(2), centers.get(3), SpanType.PROTECTED_GAP, "building-protection");
        var wall = new RoadSpan(centers.get(6), centers.get(8), SpanType.PROTECTED_GAP, "wall-biome");
        var first = new RoadSpan(centers.get(3), centers.get(4), SpanType.PROTECTED_GAP, "profile-conflict");
        var second = new RoadSpan(centers.get(5), centers.get(6), SpanType.PROTECTED_GAP, "profile-conflict");
        var input = road(List.of(first, building, wall, second));
        var expected = List.of(building, wall, span(4, 5, SpanType.ROAD_CROSSING));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(input, candidate -> {
            assertEquals(List.of(building, wall), candidate.spans());
            return expected;
        }, candidate -> {
            calls.incrementAndGet();
            assertEquals(expected, candidate.spans());
            return RoadDataValidator.validateForPublication(candidate).valid();
        });
        assertEquals(expected, result.spans());
        assertEquals(1, calls.get());
        assertSame(input, RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, candidate -> false));
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                RoadPlanConsistencyService.restoreConnectedProfiles(input, candidate -> {
                    throw new java.util.concurrent.CancellationException();
                }, candidate -> true));
    }

    @Test
    void aBlockedWindowDoesNotConsumeAnIndependentSingleStationRepair() {
        var window = new RoadSpan(centers.get(1), centers.get(4), SpanType.PROTECTED_GAP, "profile-conflict");
        var isolated = new RoadSpan(centers.get(7), centers.get(7), SpanType.PROTECTED_GAP, "profile-conflict");
        var input = road(List.of(window, isolated));
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(input, candidate -> {
            attempts.incrementAndGet();
            if (candidate.spans().contains(window)) return candidate.spans();
            return List.of(new RoadSpan(centers.get(1), new BlockPos(40, 0, 0), SpanType.BRIDGE));
        }, candidate -> true);
        assertEquals(2, attempts.get());
        assertEquals(List.of(window), result.spans());
    }

    @Test
    void aPhysicalRejectionKeepsOnlyItsOwnSingleStationsAndRebuildsTheShortCrossing() {
        var singles = List.of(1, 3, 5, 7, 9).stream().map(i -> new RoadSpan(centers.get(i), centers.get(i),
                SpanType.PROTECTED_GAP, "profile-conflict")).toList();
        var protectedRoad = new RoadSpan(centers.get(0), centers.get(0), SpanType.PROTECTED_GAP, "building-protection");
        var wall = new RoadSpan(centers.get(8), centers.get(8), SpanType.PROTECTED_GAP, "wall-biome");
        var spans = new ArrayList<>(List.of(protectedRoad, wall));
        spans.addAll(singles);
        var original = road(spans);
        var crossing = span(4, 6, SpanType.ROAD_CROSSING);
        for (var blocked : List.of(List.of(singles.get(0)), List.of(singles.get(1), singles.get(3)),
                List.of(singles.get(2), singles.get(4)))) {
            var result = RoadPlanConsistencyService.restoreConnectedProfiles(original, open -> {
                assertFalse(open.spans().contains(crossing), "短跨按本次实际开放的站序生成");
                var supported = new ArrayList<>(open.spans());
                if (!supported.contains(singles.get(2))) supported.add(crossing);
                return supported;
            }, candidate -> {
                assertTrue(candidate.spans().containsAll(List.of(protectedRoad, wall)));
                return candidate.spans().containsAll(blocked);
            });
            var expected = new ArrayList<>(List.of(protectedRoad, wall));
            expected.addAll(blocked);
            if (!blocked.contains(singles.get(2))) expected.add(crossing);
            assertEquals(expected, result.spans());
            assertTrue(RoadDataValidator.validateForPublication(result).valid());
        }
    }

    @Test
    void singlePhysicalFailureAmongSixtyFourSitesNeedsOnlyBoundedGroupChecks() {
        var segments = new ArrayList<RoadSegmentPlacement>();
        var gaps = new ArrayList<RoadSpan>();
        for (int i = 0; i < 257; i++) {
            var point = new BlockPos(i, 64, 0);
            segments.add(new RoadSegmentPlacement(point, List.of(point)));
            if (i % 4 == 2) gaps.add(new RoadSpan(point, point, SpanType.PROTECTED_GAP, "profile-conflict"));
        }
        var input = new RoadData(3, 0, List.of(), List.of(), segments, gaps,
                Collections.nCopies(segments.size(), 64), 1, 2);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var failed = gaps.get(43);
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(input, candidate -> {
            attempts.incrementAndGet();
            return candidate.spans();
        }, candidate -> candidate.spans().contains(failed));
        assertEquals(List.of(failed), result.spans());
        assertTrue(attempts.get() <= 13);
        attempts.set(0);
        assertSame(input, RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, candidate -> {
            attempts.incrementAndGet();
            return false;
        }));
        assertTrue(attempts.get() <= 13);
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, candidate -> {
                    if (candidate.spans().isEmpty()) return false;
                    throw new java.util.concurrent.CancellationException();
                }));
    }

    @Test
    void shortTurnMovesOneStepAndRechecksSupportsAndProtectionBeforeReopening() {
        var gap = new RoadSpan(centers.get(7), centers.get(7), SpanType.PROTECTED_GAP, "profile-conflict");
        var stations = new ArrayList<>(road(List.of()).roadSegmentList());
        stations.set(7, new RoadSegmentPlacement(centers.get(7), List.of(centers.get(7), centers.get(2))));
        var heights = List.of(64, 64, 64, 64, 65, 65, 65, 66, 66, 66);
        var input = new RoadData(3, 0, List.of(), List.of(), stations, List.of(gap), heights, 1, 2);
        var supports = new ArrayList<Integer>();
        var repaired = RoadPlanConsistencyService.restoreConnectedProfiles(input, candidate -> {
            supports.add(candidate.targetY().get(7));
            return candidate.spans();
        }, candidate -> true);
        assertEquals(List.of(66, 65), supports);
        assertTrue(repaired.spans().isEmpty());
        assertEquals(List.of(64, 64, 64, 64, 65, 65, 65, 65, 66, 66), repaired.targetY());
        assertTrue(RoadDataValidator.validateForPublication(repaired).valid());
        assertSame(input, RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, r -> false));
        var building = new RoadSpan(centers.get(8), centers.get(8), SpanType.PROTECTED_GAP, "building-protection");
        var protectedRoad = new RoadData(3, 0, List.of(), List.of(), stations, List.of(gap, building), heights, 1, 2);
        assertSame(protectedRoad, RoadPlanConsistencyService.restoreConnectedProfiles(protectedRoad, RoadData::spans,
                candidate -> fail("保护边界的两格插值范围应锁高")));
    }

    @Test
    void shiftedTurnsCanReopenTogetherWhileFixedTurnsStayBlocked() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        var gaps = new ArrayList<RoadSpan>();
        var fixed = new ArrayList<RoadSpan>();
        var heights = new ArrayList<Integer>();
        var profile = List.of(64, 64, 64, 64, 65, 65, 65, 66, 66, 66);
        // 每组局部索引 7 可向外挪一级，1 与 9 均位于平台中间，仍需停铺。
        for (int group = 0; group < 16; group++) {
            int start = stations.size();
            for (int i = 0; i < centers.size(); i++) {
                var center = centers.get(i).offset(start, 0, 0);
                var footprint = switch (i) {
                    case 7 -> List.of(center, centers.get(2).offset(start, 0, 0));
                    case 9 -> List.of(center, centers.get(1).offset(start, 0, 0));
                    default -> List.of(center);
                };
                stations.add(new RoadSegmentPlacement(center, footprint));
                heights.add(profile.get(i) + group * 2);
                if (i != 1 && i != 7) continue;
                var gap = new RoadSpan(center, center, SpanType.PROTECTED_GAP, "profile-conflict");
                gaps.add(gap);
                if (i == 1) fixed.add(gap);
            }
        }
        var input = new RoadData(3, 0, List.of(), List.of(), stations, gaps, heights, 1, 2);
        var supports = new java.util.concurrent.atomic.AtomicInteger();
        var verified = new java.util.concurrent.atomic.AtomicInteger();
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(input, candidate -> {
            supports.incrementAndGet();
            return candidate.spans();
        }, candidate -> {
            verified.incrementAndGet();
            return true;
        });
        assertEquals(fixed, result.spans());
        for (int i = 0; i < heights.size(); i++) {
            assertEquals(heights.get(i) - (i % 10 == 7 ? 1 : 0), result.targetY().get(i));
        }
        assertTrue(RoadDataValidator.validateForPublication(result).valid());
        assertTrue(supports.get() <= 3, "同批折返不得按断点数量重复展开整路承托");
        assertEquals(1, verified.get());
        assertSame(input, RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, candidate -> false));

        var free = centers.get(4);
        var extra = new ArrayList<>(gaps);
        extra.add(new RoadSpan(free, free, SpanType.PROTECTED_GAP, "profile-conflict"));
        var mixed = new RoadData(3, 0, List.of(), List.of(), stations, extra, heights, 1, 2);
        var unshifted = RoadPlanConsistencyService.restoreConnectedProfiles(mixed, RoadData::spans,
                candidate -> candidate.targetY().equals(heights));
        assertEquals(heights, unshifted.targetY());
        assertEquals(gaps, unshifted.spans(), "移阶复核未通过时，仍可按原高程接回独立断点");
    }

    @Test
    void tunnelTurnKeepsCoverAndAFixedHigherExitMovesOnlyTheEarlierStep() {
        var shared = new RoadDataValidator.FootprintClash(centers.get(5), 2, 6);
        var heights = List.of(64, 64, 64, 65, 65, 65, 66, 66, 66, 66);
        var stations = road(List.of()).roadSegmentList();
        var tunnel = new RoadData(3, 0, List.of(), List.of(), stations,
                List.of(span(0, 9, SpanType.TUNNEL)), heights, 1, 2);
        var adjusted = RoadDataValidator.shiftTurnSteps(tunnel, List.of(shared));
        assertEquals(65, adjusted.targetY().get(6));
        assertEquals(64, adjusted.targetY().get(2));
        assertEquals(tunnel.spans(), adjusted.spans());
        var exit = new RoadData(3, 0, List.of(), List.of(), stations,
                List.of(span(8, 9, SpanType.JUNCTION_ANCHOR)), heights, 1, 2);
        var earlier = RoadDataValidator.shiftTurnSteps(exit, List.of(shared));
        assertEquals(65, earlier.targetY().get(2));
        assertEquals(66, earlier.targetY().get(6));
        assertEquals(exit.spans(), earlier.spans());
    }

    @Test
    void oneSharedShoulderCannotPreventAnotherStationFromReopening() {
        var shared = new RoadSpan(centers.get(1), centers.get(1), SpanType.PROTECTED_GAP, "profile-conflict");
        var independent = new RoadSpan(centers.get(4), centers.get(4), SpanType.PROTECTED_GAP, "profile-conflict");
        var stations = new ArrayList<>(road(List.of()).roadSegmentList());
        for (int i : List.of(7, 8)) {
            stations.set(i, new RoadSegmentPlacement(centers.get(i), List.of(centers.get(i), centers.get(1))));
        }
        var elevations = List.of(64, 64, 65, 65, 66, 66, 67, 67, 67, 67);
        var open = new RoadData(3, 0, List.of(), List.of(), stations, List.of(), elevations, 1, 2);
        var mode = net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.pavementMode(open);
        assertEquals(List.of(1), RoadDataValidator.footprintGapStations(open, mode, null).stream().boxed().toList());
        var clash = RoadDataValidator.findFootprintClash(open, List.of(), i -> false, mode);
        assertNotNull(clash);
        assertSame(clash, RoadDataValidator.findFootprintClash(open, List.of(), i -> false, mode));
        assertNull(RoadDataValidator.findFootprintClash(open, stations, i -> false, mode), "局部检查只看改过的列");
        var slabs = new net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode(false, true, false);
        assertNotSame(clash, RoadDataValidator.findFootprintClash(open, List.of(), i -> false, slabs));
        var flat = new RoadData(3, 0, List.of(), List.of(), stations, List.of(), Collections.nCopies(10, 64), 1, 2);
        assertNull(RoadDataValidator.findFootprintClash(flat, List.of(), i -> false, mode));
        var moved = new RoadData(3, 0, List.of(), List.of(), road(List.of()).roadSegmentList(), List.of(), elevations, 1, 2);
        assertNull(RoadDataValidator.findFootprintClash(moved, List.of(), i -> false, mode));
        var original = new RoadData(3, 0, List.of(), List.of(), stations, List.of(shared, independent), elevations, 1, 2);
        var result = RoadPlanConsistencyService.restoreConnectedProfiles(original, RoadData::spans,
                candidate -> RoadDataValidator.validateForPublication(candidate).valid());
        assertEquals(List.of(shared), result.spans());
    }

    @Test
    void stillBrokenSlopeDoesNotPreventAnIndependentLevelGapFromClosing() {
        var broken = new RoadSpan(centers.get(2), centers.get(2), SpanType.PROTECTED_GAP, "profile-conflict");
        var level = new RoadSpan(centers.get(7), centers.get(7), SpanType.PROTECTED_GAP, "profile-conflict");
        var input = road(List.of(broken, level));
        for (int drop : List.of(2, 27)) {
            var heights = new ArrayList<>(input.targetY());
            heights.set(0, 64 + drop);
            heights.set(1, 64 + drop);
            heights.set(2, 65);
            var slope = new RoadData(3, 0, List.of(), List.of(), input.roadSegmentList(), input.spans(), heights, 1, 2);
            var result = RoadPlanConsistencyService.restoreConnectedProfiles(slope, RoadData::spans,
                    candidate -> RoadDataValidator.validateForPublication(candidate).valid());
            assertEquals(List.of(broken), result.spans());
        }
    }

    @Test
    void crossingClearsOnlyFullySupportedConstructionGapsAfterRevalidation() {
        var crossing = span(3, 5, SpanType.ROAD_CROSSING);
        var height = new RoadSpan(centers.get(4), centers.get(4), SpanType.PROTECTED_GAP, "construction-height-limit");
        var partial = new RoadSpan(centers.get(5), centers.get(6), SpanType.PROTECTED_GAP, height.reason());
        var retained = new ArrayList<>(List.of(crossing, partial));
        for (String reason : List.of("building-protection", "wall-biome", "profile-conflict")) {
            retained.add(new RoadSpan(centers.get(3), centers.get(3), SpanType.PROTECTED_GAP, reason));
        }
        var all = new ArrayList<>(retained);
        all.add(height);
        var input = road(all);
        assertSame(input, RoadPlanConsistencyService.restoreSupportedHeights(input, candidate -> false));
        assertSame(input, RoadPlanConsistencyService.restoreSupportedHeights(input, candidate -> {
            throw new IllegalStateException("补采缺列");
        }));
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                RoadPlanConsistencyService.restoreSupportedHeights(input, candidate -> {
                    throw new java.util.concurrent.CancellationException();
                }));
        var result = RoadPlanConsistencyService.restoreSupportedHeights(input, candidate -> true);
        assertEquals(retained, result.spans());
        assertSame(result, RoadPlanConsistencyService.restoreSupportedHeights(result, candidate -> fail("没有待恢复站")));
    }

    @Test
    void sameLayerSelfOverlapStaysValidWithoutManufacturingFixedJunctions() {
        var points = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(1, 64, 0), new BlockPos(2, 64, 0), new BlockPos(3, 64, 0), new BlockPos(4, 64, 0));
        var input = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(points, 5),
                List.of(), Collections.nCopies(points.size(), 64), 1, 2);

        var merged = RoadPlanConsistencyService.mergeRecomputedSpans(input, List.of());

        assertTrue(merged.spans().isEmpty(), "本路线重复经过同一列不构成外部接驳锁高依据");
        assertTrue(RoadDataValidator.validateFinalRoad(merged).valid(), "同层重复站的结构验证不依赖自动点锚");
        var masks = ConstructionSpanMasks.of(merged, 0);
        for (int i = 0; i < points.size(); i++) assertFalse(masks.fixedGradeAt(i));
    }

    @Test
    void stackedSelfPassDoesNotFreezeTheLaterLayerAsAnExternalJunction() {
        var points = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(1, 64, 1),
                new BlockPos(0, 65, 1), new BlockPos(0, 65, 0));
        var input = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(points, 5),
                List.of(), List.of(64, 64, 64, 65, 65), 1, 2);

        var merged = RoadPlanConsistencyService.mergeRecomputedSpans(input, List.of());

        assertTrue(merged.spans().isEmpty(), "重复XZ的另一层也只能来自本轮方案");
        assertTrue(RoadDataValidator.validateFinalRoad(merged).valid());
        assertFalse(ConstructionSpanMasks.of(merged, 0).fixedGradeAt(4));
    }

    @Test
    void reconciliationKeepsDifferentProtectionReasonsAtTheSameStations() {
        var wall = new RoadSpan(centers.get(3), centers.get(5), SpanType.PROTECTED_GAP, "wall-biome");
        var building = new RoadSpan(wall.start(), wall.end(), SpanType.PROTECTED_GAP, "building-protection");
        var anonymous = span(3, 5, SpanType.PROTECTED_GAP);
        var input = road(List.of(wall, building, anonymous, wall));
        var merged = RoadPlanConsistencyService.mergeRecomputedSpans(input, List.of(span(2, 7, SpanType.BRIDGE)));
        assertEquals(List.of(wall, building, anonymous), merged.spans().stream()
                .filter(span -> span.type() == SpanType.PROTECTED_GAP).toList());
        assertEquals(3, ConstructionSpanMasks.of(merged, 0).protectedGapCount());
        assertTrue(RoadDataValidator.validateFinalRoad(merged).valid());
    }

    @Test
    void explicitPointJunctionRetainsItsFixedGradeThroughReconciliationAndLegacyCodecLoading() {
        var anchor = span(4, 4, SpanType.JUNCTION_ANCHOR);
        var merged = RoadPlanConsistencyService.mergeRecomputedSpans(road(List.of(anchor)), List.of());
        assertEquals(List.of(anchor), merged.spans());
        assertTrue(ConstructionSpanMasks.of(merged, 0).fixedGradeAt(4));

        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, merged).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        var legacy = RoadDataValidator.normalizeLegacyRoad(reopened);

        assertNotNull(legacy);
        assertEquals(List.of(anchor), legacy.spans());
        assertTrue(RoadDataValidator.validateFinalRoad(legacy).valid());
        var masks = ConstructionSpanMasks.of(legacy, 0);
        assertTrue(masks.junctionAt(4));
        assertTrue(masks.fixedGradeAt(4), "旧档显式单点接驳仍须保护既有高度");
        assertFalse(masks.fixedGradeAt(3));
        assertFalse(masks.fixedGradeAt(5));
    }

    @Test
    void removingInferredJunctionsStillLeavesRealFullWidthConflictsForRecovery() {
        var points = PathPostProcessor.densifyStationGaps(List.of(new BlockPos(0, 64, 0),
                new BlockPos(4, 64, 0), new BlockPos(4, 64, 4), new BlockPos(0, 64, 4), new BlockPos(0, 64, 0)), 1);
        var heights = List.of(64, 64, 64, 64, 64, 65, 66, 67, 68, 67, 66, 65, 64, 64, 64, 64, 64);
        var input = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(points, 5),
                List.of(), heights, 1, 2);
        var clash = RoadDataValidator.findFootprintClash(input, List.of(), ignored -> false);
        assertNotNull(clash);

        var merged = RoadPlanConsistencyService.mergeRecomputedSpans(input, List.of());

        assertTrue(merged.spans().isEmpty());
        assertEquals(clash, RoadDataValidator.findFootprintClash(merged, List.of(), ignored -> false),
                "元数据整理必须保留真实铺面与净空争用见证");
    }

    @Test
    void clippedCulvertRemainderKeepsAValidWaterCrossingStation() {
        var resolved = SpanConflictResolver.resolvePhysicalSpanOverlaps(List.of(
                span(2, 5, SpanType.TUNNEL), span(5, 6, SpanType.CULVERT)), centers);
        assertTrue(RoadDataValidator.validateFinalRoad(road(resolved)).valid());
        assertTrue(resolved.stream().anyMatch(s -> s.type() == SpanType.ROAD_CROSSING
                && s.start().equals(centers.get(6)) && s.end().equals(centers.get(6))));
    }

    @Test
    void resamplingKeepsExplicitCulvertAndSubmergedTunnel() {
        var culvert = span(1, 2, SpanType.CULVERT);
        var tunnel = span(4, 8, SpanType.TUNNEL);
        var result = RoadPlanConsistencyService.mergeRecomputedSpans(road(List.of(culvert, tunnel)),
                List.of(span(4, 8, SpanType.BRIDGE)));
        assertTrue(result.spans().contains(culvert));
        assertTrue(result.spans().contains(tunnel));
        assertFalse(result.spans().stream().anyMatch(s -> s.type() == SpanType.BRIDGE));
    }

    @Test
    void waterAndTunnelSpanReconstructionKeepsTheIntentionalProtectedGap() {
        var gap = span(4, 5, SpanType.PROTECTED_GAP);
        var input = road(List.of(gap));
        for (SpanType physical : List.of(SpanType.TUNNEL, SpanType.BRIDGE, SpanType.CULVERT)) {
            var rebuilt = RoadPlanConsistencyService.mergeRecomputedSpans(input, List.of(span(2, 7, physical)));
            assertTrue(rebuilt.spans().contains(gap));
            var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, rebuilt).getOrThrow();
            var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
            var masks = ConstructionSpanMasks.of(reopened, 0);
            assertEquals(2, masks.protectedGapCount());
            assertTrue(masks.protectedGapAt(4));
            assertTrue(masks.protectedGapAt(5));
            assertFalse(masks.protectedGapAt(3));
            assertFalse(masks.protectedGapAt(6));
        }
    }

    @Test
    void resamplingDoesNotBuildABridgeOverAnExplicitCulvert() {
        var culvert = span(2, 5, SpanType.CULVERT);
        var result = RoadPlanConsistencyService.mergeRecomputedSpans(road(List.of(culvert)),
                List.of(span(2, 5, SpanType.BRIDGE)));
        assertEquals(List.of(culvert), result.spans());
    }

    @Test
    void partialCulvertOverlapKeepsTheOuterBridgeRunsInEitherOrder() {
        var culvert = span(3, 5, SpanType.CULVERT);
        var bridge = span(1, 8, SpanType.BRIDGE);
        for (var input : List.of(List.of(culvert, bridge), List.of(bridge, culvert))) {
            var resolved = SpanConflictResolver.resolvePhysicalSpanOverlaps(input, centers);
            assertTrue(resolved.contains(culvert));
            assertEquals(List.of(span(1, 2, SpanType.BRIDGE), span(6, 8, SpanType.BRIDGE)),
                    resolved.stream().filter(s -> s.type() == SpanType.BRIDGE).toList());
            assertTrue(RoadDataValidator.validateFinalRoad(road(resolved)).valid());
            assertEquals(resolved, SpanConflictResolver.resolvePhysicalSpanOverlaps(resolved, centers));
        }
    }

    @Test
    void singleStationTunnelSurvivesSpanNormalizationAndLegacyLoading() {
        var tunnel = span(4, 4, SpanType.TUNNEL);
        var resolved = SpanConflictResolver.resolvePhysicalSpanOverlaps(List.of(tunnel), centers);
        assertEquals(List.of(tunnel), resolved);
        var loaded = RoadDataValidator.normalizeLegacyRoad(road(resolved));
        assertNotNull(loaded);
        assertEquals(resolved, loaded.spans());
        assertTrue(ConstructionSpanMasks.of(loaded, 0).tunnelAt(4));
    }

    @Test
    void localHeightRepairLocksEveryExistingSpecialRole() {
        for (var type : SpanType.values()) {
            var masks = ConstructionSpanMasks.of(road(List.of(span(3, 5, type))), 0);
            assertTrue(masks.fixedGradeAt(4), "局部改高必须保留跨度角色 " + type);
            assertFalse(masks.fixedGradeAt(2));
            assertFalse(masks.fixedGradeAt(6));
        }
    }

    @Test
    void singleStationPlayerTunnelReachesTheConstructionMask() {
        var route = PlayerRoute.create("短洞身")
                .append(centers.get(0), RouteKind.ROAD)
                .append(centers.get(3), RouteKind.TUNNEL)
                .append(centers.get(4), RouteKind.ROAD)
                .append(centers.get(9), RouteKind.ROAD);
        var patched = RouteRoadDataPatcher.patch(road(List.of()), route, centers);
        assertTrue(patched.spans().contains(span(4, 4, SpanType.TUNNEL)));
        assertTrue(RoadDataValidator.validateFinalRoad(patched).valid());
        var masks = ConstructionSpanMasks.of(patched, 0);
        assertEquals(1, masks.tunnelCount());
        assertTrue(masks.tunnelAt(4));
    }

    @Test
    void localPlayerFallbackRestoresTheWholeIntersectingPipelineSpan() {
        var pipeline = road(List.of(span(1, 8, SpanType.CULVERT)));
        var raised = new RoadData(3, 0, List.of(), List.of(), pipeline.roadSegmentList(),
                List.of(span(2, 7, SpanType.BRIDGE)), Collections.nCopies(10, 76), 1, 2);
        var reverted = RouteRoadDataPatcher.revertRangeToPipeline(raised, pipeline, 2);
        assertEquals(pipeline.spans(), reverted.spans());
        assertEquals(Collections.nCopies(9, 64), reverted.targetY().subList(0, 9));
        assertEquals(76, reverted.targetY().get(9));
    }

    @Test
    void singleDryApproachBetweenCulvertsReceivesSupportAtThePlannedGrade() {
        var culverts = List.of(span(1, 3, SpanType.CULVERT), span(5, 8, SpanType.CULVERT));
        var terrain = new int[]{64, 64, 64, 64, 54, 64, 64, 64, 64, 64};
        var result = FillBridgeExtender.refineFinalFillBridgeSpans(culverts, centers,
                Collections.nCopies(10, 64), terrain);
        assertTrue(result.containsAll(culverts));
        assertTrue(ConstructionSpanMasks.forSpans(centers, result, 0).directCrossingAt(4));
    }

    @Test
    void approvedWholeStepsReopenOnlyAfterFootprintAndTerrainChecks() {
        var point = centers.get(4);
        var gap = new RoadSpan(point, point, SpanType.PROTECTED_GAP, "profile-conflict");
        var heights = List.of(68, 67, 66, 65, 64, 63, 62, 61, 60, 59);
        for (boolean permitted : List.of(false, true)) {
            var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p), permitted)).toList();
            var input = new RoadData(3, 0, List.of(), List.of(), stations, List.of(gap), heights, 1, 2);
            var result = RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, candidate -> true);
            assertEquals(permitted, result.spans().isEmpty());
            assertEquals(heights, result.targetY());
            assertSame(input, RoadPlanConsistencyService.restoreConnectedProfiles(input, RoadData::spans, candidate -> false));
        }
    }

    private RoadSpan span(int from, int to, SpanType type) {
        return new RoadSpan(centers.get(from), centers.get(to), type);
    }

    private RoadData road(List<RoadSpan> spans) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (var center : centers) stations.add(new RoadSegmentPlacement(center, List.of(center)));
        return new RoadData(3, 0, List.of(), List.of(), stations, spans,
                Collections.nCopies(centers.size(), 64), 1, 2);
    }
}
