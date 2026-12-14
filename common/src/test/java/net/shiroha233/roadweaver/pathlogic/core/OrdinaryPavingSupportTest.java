package net.shiroha233.roadweaver.pathlogic.core;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** .307封存横断面配离线回放高程，验证普通列取高支撑；原服地形与整路可行性另验。 */
final class OrdinaryPavingSupportTest {
    @Test
    void conflictingApproachPinsStillAllowAPlatformOnThePavingOwners() {
        // 两站共用一列，但分别从第 22、28 站取高。第 15、16 站的原生接坡不能整体压成平台。
        var column = new BlockPos(28, 0, 1);
        var heights = new ArrayList<Integer>();
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < 46; i++) {
            int height = i <= 15 ? 344 : i <= 22 ? 343 : i <= 24 ? 342 : 341;
            heights.add(height);
            var center = new BlockPos(i, height, 0);
            var positions = new ArrayList<>(List.of(center));
            if (i == 15 || i == 22) {
                for (int z = 1; z <= 5; z++) positions.add(center.offset(0, 0, z));
                positions.add(column);
            }
            segments.add(new RoadSegmentPlacement(center, positions));
        }
        for (boolean reverse : List.of(false, true)) {
            var before = new RoadProfileRecovery.Profile(reverse ? segments.reversed() : segments, List.of(),
                    reverse ? heights.reversed() : heights);
            int a = reverse ? 30 : 15, b = reverse ? 23 : 22;
            var solver = new ProfileFootprintPropagationTest.Projection(before,
                    java.util.Map.of(a, 344, reverse ? 29 : 16, 343));
            var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, b, a, 343, 344, column);
            var result = ProfileFootprintHeightRepair.tryCandidates(before, 15, conflict, solver);
            assertNotNull(result);
            var profile = reverse ? result.heights().reversed() : result.heights();
            assertEquals(344, profile.get(15));
            assertEquals(343, profile.get(16));
            assertEquals(profile.get(22), profile.get(28));
            assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 15));
        }
    }

    @Test
    void theObservedOrdinaryColumnsUseDifferentOwnersBeyondTheProjectionWindow() throws Exception {
        var road = fixture();
        var centers = centers(road);
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var column = new BlockPos(2094, 0, -1405);
        var wide = road.roadSegmentList().get(13).positions();
        var narrow = road.roadSegmentList().get(15).positions();
        assertEquals(13, wide.size());
        assertEquals(8, narrow.size());
        assertEquals(244, profile[13]);
        assertEquals(244, profile[15]);
        assertEquals(26, RoadHeightInterpolator.stationPavingOwner(column, wide, 13, centers, profile));
        assertEquals(13, RoadHeightInterpolator.stationPavingOwner(column, narrow, 15, centers, profile));
        assertEquals(246, pavingAt(column, wide, 13, centers, profile));
        assertEquals(244, pavingAt(column, narrow, 15, centers, profile));
        assertEquals(12, RoadHeightInterpolator.nearestProjectionEdgeNear(2094, -1405, centers, 13, 2));
        assertEquals(13, RoadHeightInterpolator.nearestProjectionEdgeNear(2094, -1405, centers, 15, 2));
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), RoadProfileRecovery.Profile.fromRoad(road), 5);
        assertNotNull(clash);
        assertEquals(13, clash.earlier());
        assertEquals(15, clash.later());
        assertEquals(new BlockPos(2094, 245, -1405), clash.pavementConflict().pavement());
    }

    @Test
    void equalCenterPlatformsRetainTheRealOrdinaryOwnerDuringFormalRecomputation() throws Exception {
        var before = RoadProfileRecovery.Profile.fromRoad(withLongApproach(fixture()));
        var solver = new ProfileFootprintPropagationTest.Projection(before);
        var retainedOwner = new AtomicBoolean();
        var solvedOwner = new AtomicBoolean();
        var budget = new ProfileFootprintHeightRepair.Budget(4);
        ProfileFootprintHeightRepair.tryCandidates(before, 5, platformConflict(), line -> {
            int n = line.size();
            var constraints = RoadProfileRecovery.retainHeightConstraints(line.stream()
                    .map(RoadSegmentPlacement::middlePos).toList(),
                    new ProfileDpSource.Constraints(new int[n], null, 0, null, new boolean[n]), 1, 1);
            if (constraints.pinnedStations()[26] && constraints.pin()[26] == 244) retainedOwner.set(true);
            var result = solver.apply(line);
            if (retainedOwner.get() && result.heights().get(26) == 244) solvedOwner.set(true);
            return result;
        }, candidate -> candidate, budget);
        assertTrue(retainedOwner.get(), "1049真实取高站1062须进入扩大后的平台，重复钉住1049/1051不会改变该列");
        assertTrue(solvedOwner.get(), "足长合成引道下，扩核心仍须通过真实坡限与原生端点求解");
        assertTrue(solver.calls >= 2, "扩核心后须重新执行真实坡限与原生端点约束");
    }

    @Test
    void addingTheOrdinaryOwnerStillConsumesTheSharedPlatformBudget() throws Exception {
        var before = RoadProfileRecovery.Profile.fromRoad(fixture());
        var solver = new ProfileFootprintPropagationTest.Projection(before);
        var budget = new ProfileFootprintHeightRepair.Budget(1);
        assertNull(ProfileFootprintHeightRepair.tryCandidates(before, 5, platformConflict(),
                solver, candidate -> candidate, budget));
        assertEquals(1, solver.calls);
        assertFalse(budget.take());
    }

    @Test
    void clippedCentersKeepBatchInterpolationAndDoNotInventAnOrdinaryOwner() {
        var centers = List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(2, 0, 0));
        int[] profile = {80, 81, 82};
        var columns = List.of(new BlockPos(0, 0, 1), new BlockPos(2, 0, 1));
        assertEquals(-1, RoadHeightInterpolator.stationPavingOwner(columns.getFirst(), columns, 1, centers, profile));
        assertArrayEquals(RoadHeightInterpolator.batchInterpolate(columns, 1, centers, profile),
                RoadHeightInterpolator.stationPavingHeights(columns, 1, centers, profile));
        assertEquals(-1, RoadHeightInterpolator.stationPavingOwner(BlockPos.ZERO, null, 0, centers, profile));
        assertEquals(-1, RoadHeightInterpolator.stationPavingOwner(BlockPos.ZERO, columns, 0, centers, new int[0]));
    }

    @Test
    void heightFilteringAndEqualDistanceKeepTheExistingFirstEligibleOwner() {
        var centers = List.of(new BlockPos(-1, 0, 0), new BlockPos(1, 0, 0), BlockPos.ZERO);
        var columns = List.of(centers.get(1), new BlockPos(0, 0, 1));
        int[] profile = {80, 82, 85};
        assertEquals(0, RoadHeightInterpolator.stationPavingOwner(columns.get(1), columns, 1, centers, profile));
        assertEquals(80, RoadHeightInterpolator.stationPavingHeights(columns, 1, centers, profile)[1]);
        profile[0] = 79;
        assertEquals(1, RoadHeightInterpolator.stationPavingOwner(columns.get(1), columns, 1, centers, profile));
    }

    @Test
    void thePublicOwnerQueryReadsOnlyTheActualColumnCountWindow() {
        var reads = new AtomicInteger();
        var centers = new AbstractList<BlockPos>() {
            @Override public int size() { return 100_000; }
            @Override public BlockPos get(int index) {
                assertTrue(index >= 487 && index <= 513, "普通支撑查询不得扫描全路");
                reads.incrementAndGet();
                return new BlockPos(index, 80, 0);
            }
        };
        var columns = new ArrayList<BlockPos>();
        for (int i = 0; i < 13; i++) columns.add(new BlockPos(500, 0, i));
        assertEquals(513, RoadHeightInterpolator.stationPavingOwner(new BlockPos(99_999, 0, 0), columns,
                500, centers, new int[100_000]));
        assertEquals(55, reads.get());
    }

    @Test
    void refactoringTheOwnerQueryKeepsFrozenPavingOutputsForAllColumns() {
        var random = new Random(308_1049);
        for (int trial = 0; trial < 100; trial++) {
            var centers = new ArrayList<BlockPos>();
            int[] profile = new int[40];
            for (int i = 0; i < profile.length; i++) {
                centers.add(new BlockPos(random.nextInt(20), 0, random.nextInt(20)));
                profile[i] = random.nextInt(10) + 80;
            }
            int station = random.nextInt(44) - 2;
            var columns = new ArrayList<BlockPos>();
            columns.add(centers.get(Math.clamp(station, 0, 39)));
            for (int i = 1; i < 13; i++) columns.add(new BlockPos(random.nextInt(20), 0, random.nextInt(20)));
            int[] expected = frozenHeights(columns, station, centers, profile);
            assertArrayEquals(expected, RoadHeightInterpolator.stationPavingHeights(columns, station, centers, profile));
            for (int i = 0; i < columns.size(); i++) {
                int owner = RoadHeightInterpolator.stationPavingOwner(columns.get(i), columns, station, centers, profile);
                assertEquals(expected[i], profile[owner]);
            }
        }
    }

    private static int[] frozenHeights(List<BlockPos> columns, int station, List<BlockPos> centers, int[] profile) {
        int anchor = Math.clamp(station, 0, centers.size() - 1);
        int radius = Math.max(2, columns.size());
        int[] heights = new int[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            int owner = anchor;
            long nearest = Long.MAX_VALUE;
            for (int index = Math.max(0, station - radius); index <= Math.min(centers.size() - 1, station + radius); index++) {
                if (Math.abs((long) profile[index] - profile[anchor]) > 2) continue;
                long dx = (long) centers.get(index).getX() - columns.get(i).getX();
                long dz = (long) centers.get(index).getZ() - columns.get(i).getZ();
                long distance = dx * dx + dz * dz;
                if (distance < nearest) {
                    nearest = distance;
                    owner = index;
                }
            }
            heights[i] = profile[owner];
        }
        return heights;
    }

    private static int pavingAt(BlockPos column, List<BlockPos> columns, int station,
            List<BlockPos> centers, int[] profile) {
        return RoadHeightInterpolator.stationPavingHeights(columns, station, centers, profile)[columns.indexOf(column)];
    }

    private static ProfileConflict platformConflict() {
        return new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 22, 6, 244, 244,
                new BlockPos(2094, 0, -1405));
    }

    private static RoadData withLongApproach(RoadData road) {
        // 切片终点只是夹具边界，补平直引道避免将它误作距平台过近的真实村口硬锚。
        var old = road.roadSegmentList();
        var points = new ArrayList<>(centers(road));
        var heights = new ArrayList<>(road.targetY());
        var last = points.getLast();
        var previous = points.get(points.size() - 2);
        for (int i = 1; i <= 16; i++) {
            points.add(last.offset(Integer.signum(last.getX() - previous.getX()) * i, 0,
                    Integer.signum(last.getZ() - previous.getZ()) * i));
            heights.add(road.targetY().getLast());
        }
        var segments = new ArrayList<>(PathPostProcessor.rasterizeStations(points, road.width()));
        for (int i = 0; i < old.size(); i++) segments.set(i, old.get(i));
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), segments,
                road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static List<BlockPos> centers(RoadData road) {
        return road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
    }

    private static RoadData fixture() throws Exception {
        try (var reader = new InputStreamReader(Objects.requireNonNull(OrdinaryPavingSupportTest.class
                .getResourceAsStream("/construction/e18-ordinary-paving-support.json")), StandardCharsets.UTF_8)) {
            return RoadData.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseReader(reader).getAsJsonObject()
                    .get("road")).getOrThrow();
        }
    }
}
