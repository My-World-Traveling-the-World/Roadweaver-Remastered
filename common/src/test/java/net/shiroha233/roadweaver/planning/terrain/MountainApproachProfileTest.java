/* 文件职责：区分高山接坡路肩和方窗边角的积水、缺采与陡坎。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.terrain.region.AccurateRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.AccurateTerrainRegion;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MountainApproachProfileTest {
    @Test
    void existingWaterApproachKeepsCapturedClearanceAcrossConfigChanges() {
        int width = 5;
        var line = IntStream.rangeClosed(0, 140).mapToObj(x -> new BlockPos(x, 64 + x / 7, 0)).toList();
        var samples = new HashMap<Long, AccurateHeightSample>();
        for (int x = -2; x <= 142; x++) {
            int ground = 64 + Math.floorDiv(x, 7);
            for (int z = -2; z <= 2; z++) {
                samples.put(AccurateHeightSample.key(x, z), new AccurateHeightSample(ground, ground, ground));
            }
        }
        // 已有低位过水段位于本次折返之前，四格净空可与后方缓坡接上，一格净空会压低整段上界。
        samples.put(AccurateHeightSample.key(14, 0), new AccurateHeightSample(63, 61, 63));
        var settings = new ModConfig();
        settings.bridge().setDeckClearance(4);
        PinnedMountainDetour.Terrain captured;
        List<BlockPos> expected;
        try (var ignored = ConfigService.useRouteSettings(settings)) {
            captured = new PinnedMountainDetour.Terrain(96, width, points -> samples,
                    AccurateHeightSample::motionBlockingNoLeaves, SurfaceGradeLimits.capture());
            expected = MountainApproachProfile.solve(line, 50, 7, 84, captured);
            assertNotNull(expected);
        }
        var changed = settings.snapshot();
        changed.bridge().setDeckClearance(1);
        try (var ignored = ConfigService.useRouteSettings(changed)) {
            assertEquals(expected, MountainApproachProfile.solve(line, 50, 7, 84, captured));
            var next = new PinnedMountainDetour.Terrain(96, width, points -> samples,
                    AccurateHeightSample::motionBlockingNoLeaves, SurfaceGradeLimits.capture());
            assertNull(MountainApproachProfile.solve(line, 50, 7, 84, next), "新候选应读取下一轮净空设置");
        }
    }

    @Test
    void dryViaductDistinguishesShoulderCutWaterAndMissingSamples() {
        var line = IntStream.rangeClosed(0, 20).mapToObj(x -> new BlockPos(x, 80, 0)).toList();
        var samples = new HashMap<Long, AccurateHeightSample>();
        for (var section : PathPostProcessor.rasterizeStations(line, 5)) {
            for (var pos : section.positions()) {
                samples.put(AccurateHeightSample.key(pos.getX(), pos.getZ()), new AccurateHeightSample(80, 80, 80));
            }
        }
        var terrain = new PinnedMountainDetour.Terrain(96, 5, points -> samples,
                AccurateHeightSample::motionBlockingNoLeaves, SurfaceGradeLimits.capture());
        assertFalse(MountainApproachProfile.dryApproach(line, terrain), "平地无需高架");
        samples.put(AccurateHeightSample.key(9, 0), new AccurateHeightSample(62, 62, 62));
        long edge = AccurateHeightSample.key(10, 2);
        assertNotNull(samples.put(edge, new AccurateHeightSample(90, 90, 90)));
        assertTrue(MountainApproachProfile.dryApproach(line, terrain));
        samples.put(edge, new AccurateHeightSample(91, 91, 91));
        assertFalse(MountainApproachProfile.dryApproach(line, terrain), "第十一格应另查隧道或改线");
        samples.put(edge, new AccurateHeightSample(80, 79, 80));
        assertFalse(MountainApproachProfile.dryApproach(line, terrain), "水边应按实际水位求解");
        samples.remove(edge);
        assertFalse(MountainApproachProfile.dryApproach(line, terrain));
    }

    @Test
    void shortMountainApproachKeepsBothPinsAndEnoughSpaceForTheWideBend() {
        var high = new BlockPos(0, 206, 0);
        var low = new BlockPos(48, 188, 64);
        var bounds = AccurateRegionBounds.aligned(-16, -32, 64, 80, 1);
        int size = (int) bounds.sampleCount();
        var flags = new byte[size];
        var terrain = new AccurateTerrainRegion(bounds, 63, new short[size], new short[size], flags,
                new net.minecraft.core.Holder[size]);
        var line = MountainApproachBend.proposal(high, low, 15, 7, terrain);
        assertEquals(high, line.getFirst());
        assertEquals(low, line.getLast());
        assertEquals(line.reversed(), MountainApproachBend.proposal(low, high, 15, 7, terrain));
        assertTrue(line.size() > 18 * 7);
        for (int i = 7; i < line.size(); i++) {
            assertTrue(line.get(i - 7).getY() - line.get(i).getY() <= 1);
        }
        assertTrue(MountainApproachBend.proposal(high, low.atY(200), 15, 7, terrain).isEmpty());
        // 第一条路腿的外肩涉水时，应交回桥涵和常规绕行。
        flags[bounds.indexOf(-7, -6)] = 1;
        assertTrue(MountainApproachBend.proposal(high, low, 15, 7, terrain).isEmpty());
    }

    @Test
    void pavementFallbackReusesTheWindowHeights() {
        var line = IntStream.rangeClosed(0, 140).mapToObj(i -> new BlockPos(i, 64 + i / 7, i)).toList();
        var settings = new ModConfig();
        settings.roadAppearance().setRoadWidth(7);
        try (var ignored = ConfigService.useRouteSettings(settings)) {
            // 第 70 站的方窗外角有深坑，只有按真实铺面复算才能接回高端。
            var reads = new AtomicInteger();
            var result = solve(line, 7, null, null, new BlockPos(67, 54, 73), column -> {
                reads.incrementAndGet();
                return column.motionBlockingNoLeaves();
            });
            assertNotNull(result);
            assertEquals(solve(line, 7, null), result);
            assertTrue(reads.get() <= line.size() * 7 * 7, () -> "方窗复读了铺面列，读取次数为 " + reads.get());
        }
    }

    @Test
    void dryCliffOutsideTheDiagonalRoadDoesNotConsumeTheGradeBudget() {
        var line = IntStream.rangeClosed(0, 140)
                .mapToObj(i -> new BlockPos(i, 64 + i / 7, i)).toList();
        var settings = new ModConfig();
        for (int width : new int[]{5, 7}) {
            settings.roadAppearance().setRoadWidth(width);
            try (var ignored = ConfigService.useRouteSettings(settings)) {
                var corner = new BlockPos(70 - width / 2, 0, 70 + width / 2);
                assertTrue(PathPostProcessor.rasterizeStations(line, width).stream()
                        .flatMap(station -> station.positions().stream()).noneMatch(corner::equals));
                var edge = findPavedWindowColumn(line, width);
                var baseline = solve(line, width, null);
                assertNotNull(baseline);
                // 第 70 站地面为 74，方窗角落单列的深坑或高岩都不占用实际铺面。
                for (int y : new int[]{54, 94}) {
                    assertEquals(baseline, solve(line, width, null, null, corner.atY(y)));
                    assertNull(solve(line, width, null, null, edge.atY(y)), "同样的陡坎移到路肩后仍须约束接坡");
                }
            }
        }
    }

    @Test
    void waterBesideADiagonalPavementDoesNotRejectTheApproach() {
        var line = IntStream.rangeClosed(0, 140)
                .mapToObj(i -> new BlockPos(i, 64 + i / 7, i)).toList();
        var settings = new ModConfig();
        boolean checkedFringe = false;
        for (int width : new int[]{3, 5, 7}) {
            settings.roadAppearance().setRoadWidth(width);
            try (var ignored = ConfigService.useRouteSettings(settings)) {
                var paved = PathPostProcessor.rasterizeStations(line, width).stream()
                        .flatMap(station -> station.positions().stream())
                        .map(pos -> AccurateHeightSample.key(pos.getX(), pos.getZ())).toList();
                assertNotNull(solve(line, width, null));
                var outsideWater = findUnpavedWindowColumn(line, width, paved);
                var pavementEdge = findPavedWindowColumn(line, width);
                if (outsideWater != null) {
                    checkedFringe = true;
                    assertNotNull(solve(line, width, outsideWater));
                    assertNotNull(solve(line, width, null, outsideWater), "路幅外缺采列不应拒绝接坡");
                }
                assertNull(solve(line, width, line.get(70)), "实际铺面涉水仍应交给桥涵规划");
                assertNull(solve(line, width, pavementEdge), "实际铺面边缘涉水仍应交给桥涵规划");
                assertNull(solve(line, width, null, line.get(70)), "实际铺面缺采仍应拒绝接坡");
                assertNull(solve(line, width, null, pavementEdge), "实际铺面边缘缺采仍应拒绝接坡");
            }
        }
        assertTrue(checkedFringe, "五格或七格宽路应覆盖方窗内的非铺面列");
    }

    private static List<BlockPos> solve(List<BlockPos> line, int width, BlockPos wet) {
        return solve(line, width, wet, null);
    }

    private static BlockPos findUnpavedWindowColumn(List<BlockPos> line, int width, List<Long> paved) {
        int half = width / 2;
        var center = line.get(70);
        for (int x = -half; x <= half; x++) {
            for (int z = -half; z <= half; z++) {
                var point = new BlockPos(center.getX() + x, 0, center.getZ() + z);
                if (!paved.contains(AccurateHeightSample.key(point.getX(), point.getZ()))) return point;
            }
        }
        return null;
    }

    private static BlockPos findPavedWindowColumn(List<BlockPos> line, int width) {
        var center = line.get(70);
        int half = width / 2;
        return PathPostProcessor.rasterizeStations(line, width).get(70).positions().stream()
                .filter(pos -> pos.getX() >= center.getX() - half && pos.getX() <= center.getX() + half
                        && pos.getZ() >= center.getZ() - half && pos.getZ() <= center.getZ() + half)
                .filter(pos -> pos.getX() != center.getX() || pos.getZ() != center.getZ())
                .findFirst().orElseThrow();
    }

    private static List<BlockPos> solve(List<BlockPos> line, int width, BlockPos wet, BlockPos missing) {
        return solve(line, width, wet, missing, null);
    }

    private static List<BlockPos> solve(List<BlockPos> line, int width, BlockPos wet, BlockPos missing, BlockPos cliff) {
        return solve(line, width, wet, missing, cliff, AccurateHeightSample::motionBlockingNoLeaves);
    }

    private static List<BlockPos> solve(List<BlockPos> line, int width, BlockPos wet, BlockPos missing, BlockPos cliff,
                                        ToIntFunction<AccurateHeightSample> height) {
        var terrain = new PinnedMountainDetour.Terrain(96, width, points -> {
            var samples = new HashMap<Long, AccurateHeightSample>();
            for (var point : points) {
                if (missing != null && point.getX() == missing.getX() && point.getZ() == missing.getZ()) continue;
                int ground = 64 + Math.floorDiv(point.getX() + point.getZ(), 14);
                if (cliff != null && point.getX() == cliff.getX() && point.getZ() == cliff.getZ()) ground = cliff.getY();
                boolean isWet = wet != null && point.getX() == wet.getX() && point.getZ() == wet.getZ();
                long key = AccurateHeightSample.key(point.getX(), point.getZ());
                samples.put(key, new AccurateHeightSample(ground, isWet ? ground - 2 : ground, ground));
            }
            return Map.copyOf(samples);
        }, height, SurfaceGradeLimits.capture());
        return MountainApproachProfile.solve(line, 1, 7, 84, terrain);
    }
}
