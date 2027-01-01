package net.shiroha233.roadweaver.planning;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.PlannedRoute.Mode;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.SamplerStatics;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.region.AccurateTerrainRegionSampler;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.SavedRepairWindow;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 局部拼接调用真实选窗和合并函数，外段被改写或窗口跨出去时必须报红。 */
final class LocalRouteSpliceTest {
    @Test
    void conflictPrefetchUsesTheWorldGridEvenWhenWindowCentersAreOffGrid() throws Exception {
        var connection = new StructureConnection(point(-8, 0), point(8, 0));
        for (int[] scene : List.of(new int[]{1, 1, 12, 2}, new int[]{-3, -7, 13, 4},
                new int[]{5, -6, 7, 1}, new int[]{Integer.MAX_VALUE - 2, Integer.MIN_VALUE + 2, 8, 3})) {
            var center = new BlockPos(scene[0], 64, scene[1]);
            int radius = scene[2];
            int step = scene[3];
            var expected = new HashSet<Long>();
            // 独立逐格枚举世界网格，避免与被测预取共用同一个边界实现。
            for (long x = Math.max(Integer.MIN_VALUE, (long) scene[0] - radius);
                    x <= Math.min(Integer.MAX_VALUE, (long) scene[0] + radius); x++) {
                for (long z = Math.max(Integer.MIN_VALUE, (long) scene[1] - radius);
                        z <= Math.min(Integer.MAX_VALUE, (long) scene[1] + radius); z++) {
                    long dx = x - scene[0];
                    long dz = z - scene[1];
                    if (Math.floorMod(x, step) == 0 && Math.floorMod(z, step) == 0
                            && dx * dx + dz * dz <= (long) radius * radius) {
                        expected.add(AccurateHeightSample.key((int) x, (int) z));
                    }
                }
            }
            var batches = prefetchBatches(Map.of(connection,
                    List.of(ConflictWindowOps.windowForConflictCenter(center, radius))), step);
            var columns = new HashSet<Long>();
            for (var batch : batches) {
                for (var pos : batch) columns.add(AccurateHeightSample.key(pos.getX(), pos.getZ()));
            }
            assertEquals(expected, columns, "预取必须与正式规划使用相同的世界网格 " + java.util.Arrays.toString(scene));
        }
    }

    @Test
    void overlappingConflictWindowsShareWholeTilesInBoundedBatches() throws Exception {
        var windows = new LinkedHashMap<StructureConnection, List<RoadPlanningService.LocalSamplingWindow>>();
        // 首窗覆盖一整张负坐标瓦片，含局部列号 0 和 65535。后路重复首窗并向东补列。
        var first = ConflictWindowOps.windowForConflictCenter(point(-128, -128), 182);
        var second = ConflictWindowOps.windowForConflictCenter(point(16, -128), 96);
        windows.put(new StructureConnection(point(-256, -128), point(0, -128)), List.of(first));
        windows.put(new StructureConnection(point(-64, -128), point(128, -128)), List.of(second, first));

        // 原先整批补采按瓦片和瓦片内列首次出现的顺序交给后端。
        var byTile = new LinkedHashMap<Long, LinkedHashSet<BlockPos>>();
        for (var window : List.of(first, second, first)) {
            int[] box = window.bounds();
            var bounds = AccurateTerrainRegionSampler.alignedBounds(box[0], box[1], box[2], box[3], 1);
            for (var pos : AccurateTerrainRegionSampler.maskedPositions(bounds, window.center(), window.radius(), null, null)) {
                long key = SamplerStatics.tileKey(pos.getX(), pos.getZ());
                byTile.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(pos);
            }
        }
        var expected = byTile.values().stream().flatMap(LinkedHashSet::stream).toList();
        var batches = prefetchBatches(windows, 1);
        assertTrue(batches.size() > 1);
        var submittedTiles = new HashSet<Long>();
        for (var batch : batches) {
            assertTrue(batch.size() <= 65_536);
            var tiles = new HashSet<Long>();
            for (var pos : batch) tiles.add(SamplerStatics.tileKey(pos.getX(), pos.getZ()));
            for (long key : tiles) assertTrue(submittedTiles.add(key), "同一瓦片不可拆到多个批次");
        }
        var actual = batches.stream().flatMap(List::stream).toList();
        assertEquals(expected.size(), actual.size());
        assertTrue(expected.equals(actual), "所有采样列及后端列序须与整批补采一致");
    }

    @SuppressWarnings("unchecked")
    private static List<List<BlockPos>> prefetchBatches(
            Map<StructureConnection, List<RoadPlanningService.LocalSamplingWindow>> windows, int step) throws Exception {
        var unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        var level = (DraftLevel) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(DraftLevel.class);
        var batches = new ArrayList<List<BlockPos>>();
        var backend = new AccurateHeightBackend() {
            public Map<Long, AccurateHeightChunk> sampleChunks(
                    java.util.Collection<Long> chunks) { throw new AssertionError("圆窗只按列采样"); }
            public Map<Long, AccurateHeightSample> samplePositions(
                    java.util.Collection<BlockPos> positions) {
                batches.add(List.copyOf(positions));
                var samples = new Long2ObjectOpenHashMap<AccurateHeightSample>(positions.size());
                var sample = new AccurateHeightSample(64, 64, 64);
                for (var position : positions) {
                    long key = AccurateHeightSample.key(
                            position.getX(), position.getZ());
                    samples.put(key, sample);
                }
                return samples;
            }
            public String backendName() { return "prefetch-grid-test"; }
        };
        var type = AccurateHeightSampler.class;
        var constructor = type.getDeclaredConstructor(ServerLevel.class,
                AccurateHeightBackend.class);
        constructor.setAccessible(true);
        var field = type.getDeclaredField("SHARED_SAMPLERS");
        field.setAccessible(true);
        var shared = (Map<ServerLevel, AccurateHeightSampler>) field.get(null);
        var sampler = constructor.newInstance(null, backend);
        synchronized (shared) {
            shared.put(level, sampler);
        }
        try {
            RouteRefinementOps.prefetchConflictWindowsAsync(level, windows, step)
                    .get(10, java.util.concurrent.TimeUnit.SECONDS);
            return batches;
        } finally {
            SamplerStatics.clearForLevel(level);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingConflictWindowKeepsTheDraftForTheNormalGenerationRetry() throws Exception {
        var unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        var level = (DraftLevel) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(DraftLevel.class);
        var connection = new StructureConnection(point(-8, 0), point(8, 0));
        var path = List.of(connection.from(), point(0, 0), connection.to());
        // 只装入内存粗稿，不读写世界或启动服务器。缺少存档指纹时生产入口也会使用这份内存稿。
        var entryType = Class.forName(PlannedPathCache.class.getName() + "$Entry");
        var entryConstructor = entryType.getDeclaredConstructor(String.class, List.class);
        entryConstructor.setAccessible(true);
        var memory = new ConcurrentHashMap<PlannedPathKey, Object>();
        var key = PlannedPathKey.of(connection);
        memory.put(key, entryConstructor.newInstance("", path));
        var worldsField = PlannedPathCache.class.getDeclaredField("BY_LEVEL");
        worldsField.setAccessible(true);
        var worlds = (Map<ServerLevel, Object>) worldsField.get(null);
        worlds.put(level, memory);
        var settings = ConfigService.captureRouteSettings();
        settings.structurePrediction().setStructureAvoidanceEnabled(false);
        try (var ignored = ConfigService.useRouteSettings(settings)) {
            RouteRefinementOps.refineInitialRoutesAsync(level, List.of(connection), 4, 2, Map.of()).join();
            var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
            assertEquals(path, PlannedPathCache.find(level, connection, mode,
                    settings.pathfindingCost().withPathGridStep(4)).orElseThrow());
        } finally {
            PlannedPathCache.clear(level);
            TerrainSamplingSessions.clear(level);
        }
    }

    /** 只提供内存粗稿读取需要的维度，任何真实世界访问均暴露为缺输入。 */
    private static final class DraftLevel extends ServerLevel {
        private DraftLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public long getSeed() { return 20261222L; }
        @Override public MinecraftServer getServer() { throw new IllegalStateException("离线粗稿没有服务器"); }
    }

    @Test
    void onlyEndpointSlopeDeficitsRequestFullWidthUnitGuidance() {
        var base = new PathfindingCostConfig();
        var route = new StructureConnection(point(0, 0), point(80, 0));
        var slope = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, 0, 42, 198, 186, route.from());
        var locked = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 16, 347, 339, route.from());
        for (var endpoint : List.of(route.from(), route.to())) {
            var retry = RouteRefinementOps.localSearchConfig(base, 1, slope.atRepairCenter(endpoint), route);
            assertEquals(PathfindingCostConfig.GradeGuide.FOOTPRINT, retry.snapshot().gradeGuide());
        }
        assertEquals(PathfindingCostConfig.GradeGuide.CENTER,
                RouteRefinementOps.localSearchConfig(base, 1, locked, route).gradeGuide());
        assertFalse(RouteRefinementOps.localSearchConfig(base, 2, slope, route).pinnedGradeRetry());
        assertFalse(RouteRefinementOps.localSearchConfig(base, 1, slope.atRepairCenter(point(40, 0)), route).pinnedGradeRetry());
        assertFalse(base.pinnedGradeRetry());
    }

    @Test
    void exhaustedGridKeepsTheExactDraftForOneUnitRetry() {
        var path = new PlannedRoute(List.of(point(0, 0), point(8, 0), point(16, 0)),
                List.of(Mode.ROAD, Mode.TUNNEL, Mode.ROAD));
        var key = PlannedPathKey.of(path.getFirst(), path.getLast());
        var failure = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 2, 69, 65, point(8, 0));
        var drafts = new RouteRefinementOps.UnitRetryDrafts();
        var windows = List.of(ConflictWindowOps.windowForConflictCenter(point(8, 0), 32));
        // 两格网格只能采到偶数列，唯一通道的中心在 z=3。
        var coarse = new SavedRepairWindow(new NarrowPass(2), failure, 32);
        assertTrue(SavedRouteSplice.firstAvailable(path, coarse).isEmpty());
        assertTrue(drafts.retain(key, path, 2, failure, windows));
        assertTrue(drafts.contains(key));
        var retained = drafts.take(key).path();
        assertSame(path, retained, "保留原站序和桥隧模式");
        assertFalse(drafts.contains(key));
        var fine = new SavedRepairWindow(new NarrowPass(1), failure, 32);
        var repaired = SavedRouteSplice.firstAvailable(retained, fine).orElseThrow().merged();
        assertEquals(path.getFirst(), repaired.getFirst());
        assertEquals(path.getLast(), repaired.getLast());
        assertTrue(repaired.contains(point(8, 3)));

        assertFalse(drafts.retain(key, path, 1, failure, windows));
        assertFalse(drafts.retain(key, path, 2, null, windows));
        assertFalse(drafts.retain(key, path, 2,
                new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 0, 69, 65, point(8, 0)), windows));
        assertFalse(drafts.contains(key));
    }

    @Test
    void shortGapRouteUsesItsOwnEndpointsAndRetainsOnlyPendingWindows() {
        var path = List.of(point(0, 0), point(8, 0), point(16, 0));
        var route = new StructureConnection(path.getFirst(), path.getLast());
        var key = PlannedPathKey.of(route);
        PlanningWorkState.forLevel(null).protectedGapHints.put(key, List.of(point(8, 0), point(12, 0)));
        var windows = ConflictWindowOps.conflictSamplingWindows(null, route, 32, path, null);
        assertEquals(2, windows.size());
        assertTrue(RoadPlanningService.localRouteSlices(path, point(8, 0), 32).isEmpty());
        var slices = RouteRefinementOps.slicesForWindow(path, windows.getFirst(), null);
        assertEquals(1, slices.size());
        assertEquals(path, slices.getFirst().path());
        var drafts = new RouteRefinementOps.UnitRetryDrafts();
        var pending = windows.subList(1, windows.size());
        assertTrue(drafts.retain(key, path, 2, null, pending));
        assertEquals(pending, drafts.take(key).pending());
        assertFalse(drafts.retain(key, path, 1, null, pending));
        assertFalse(drafts.contains(key));
    }

    private record NarrowPass(int step) implements PathTerrainField {
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return 64; }
        public int oceanFloor(int x, int z) { return 64; }
        public boolean isColumnWater(int x, int z) { return false; }
        public boolean isNearWater(int x, int z, int distance) { return false; }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return x < 6 || x > 10 || z == 3; }
    }

    @Test
    void shortProfileFailureGetsOneBoundedRetryWithItsActualEndpoints() {
        var shortPath = List.of(point(1, 0), point(5, 0), point(12, 0), point(19, 0));
        var center = point(7, 0);
        assertTrue(RoadPlanningService.localRouteSlices(shortPath, center, 32).isEmpty());
        var slices = RoadPlanningService.localRouteSlices(shortPath, center, 32, true);
        assertEquals(1, slices.size());
        var slice = slices.getFirst();
        assertEquals(shortPath.getFirst(), slice.start());
        assertEquals(shortPath.getLast(), slice.end());
        var repaired = new PlannedRoute(List.of(slice.start(), point(6, 1), slice.end()),
                List.of(Mode.ROAD, Mode.TUNNEL, Mode.ROAD));
        var merged = RoadPlanningService.spliceRouteSlice(shortPath, slice.startIndex(), slice.endIndex(), repaired);
        assertEquals(Mode.TUNNEL, ((PlannedRoute) merged).modeAt(1));
    }

    @Test
    void partialSpliceKeepsExteriorAndJointModesWithoutPromotingLocalAlternatives() {
        var path = new PlannedRoute(IntStream.rangeClosed(0, 4).mapToObj(x -> point(x, 0)).toList(),
                List.of(Mode.BRIDGE, Mode.BRIDGE, Mode.ROAD, Mode.CULVERT, Mode.SHORT_CROSSING));
        var local = new PlannedRoute(List.of(path.get(1), point(2, 1), path.get(3)),
                List.of(Mode.ROAD, Mode.TUNNEL, Mode.ROAD));
        var merged = (PlannedRoute) RoadPlanningService.spliceRouteSlice(
                path, 1, 3, local.withAlternatives(List.of(local)));
        assertEquals(List.of(Mode.BRIDGE, Mode.BRIDGE, Mode.TUNNEL, Mode.CULVERT, Mode.SHORT_CROSSING),
                IntStream.range(0, merged.size()).mapToObj(merged::modeAt).toList());
        assertTrue(PlannedRoute.alternativesOf(merged).isEmpty());
    }

    @Test
    void reroutesOnlyTheSelectedSpanAndPreservesBothTails() {
        List<BlockPos> original = IntStream.rangeClosed(-24, 24).mapToObj(x -> point(x, 0)).toList();
        var slices = RoadPlanningService.localRouteSlices(original, point(0, 0), 16);
        var slice = slices.getFirst();
        assertEquals(point(-8, 0), slice.start());
        assertEquals(point(8, 0), slice.end(), "首个成功候选会直接进入定稿，应先给足接坡距离");
        assertTrue(slices.stream().anyMatch(s -> s.end().equals(point(0, 0))), "边界不可达时仍能内缩");
        // 两锚点接回原路线，中间确实走不同的列；只返回原路也必须失败。
        List<BlockPos> detour = IntStream.rangeClosed(-8, 8)
                .mapToObj(x -> point(x, Math.abs(x) == 8 ? 0 : 1)).toList();
        List<BlockPos> expected = IntStream.rangeClosed(-24, 24)
                .mapToObj(x -> point(x, Math.abs(x) < 8 ? 1 : 0)).toList();
        assertEquals(expected,
                RoadPlanningService.spliceRouteSlice(original, slice.startIndex(), slice.endIndex(), detour));
    }

    @Test
    void leavingAndReenteringTheWindowDoesNotMergeTheTwoSlices() {
        // 一条连续的回折路两次经过冲突圆；远处的折返不能夹在同一个局部候选里。
        List<BlockPos> original = new ArrayList<>();
        for (int x = -24; x <= 24; x++) original.add(point(x, 0));
        for (int z = 1; z <= 4; z++) original.add(point(24, z));
        for (int x = 23; x >= -24; x--) original.add(point(x, 4));
        var route = new StructureConnection(original.getFirst(), original.getLast());
        PlanningWorkState.forLevel(null).protectedGapHints.put(PlannedPathKey.of(route), List.of(point(0, 4)));
        var gap = ConflictWindowOps.conflictSamplingWindows(null, route, 16, original, null).getFirst();
        var selected = RouteRefinementOps.slicesForWindow(original, gap, null);
        assertFalse(selected.isEmpty());
        assertTrue(selected.stream().allMatch(slice -> slice.path().contains(point(0, 4))));
        var slices = RoadPlanningService.localRouteSlices(original, point(0, 0), 16);
        assertTrue(slices.stream().anyMatch(slice -> slice.start().getZ() == 0 && slice.end().getZ() == 0));
        assertTrue(slices.stream().anyMatch(slice -> slice.start().getZ() == 4 && slice.end().getZ() == 4));
        for (var slice : slices) {
            assertEquals(slice.start().getZ(), slice.end().getZ(), "圆窗外的折返不能被替换");
        }
        assertTrue(RoadPlanningService.localRouteSlices(original, point(0, 40), 16).isEmpty());
    }

    private static BlockPos point(int x, int z) {
        return new BlockPos(x, 64, z);
    }

    @Test
    void readsOriginalGridOnlyWhenTheRepairedGridHasNoPath() {
        var source = new PathfindingCostConfig().withPathGridStep(4);
        var repair = source.withPathGridStep(2);
        var original = List.of(point(0, 0), point(4, 0), point(8, 0));
        var patched = List.of(point(0, 0), point(4, 2), point(8, 0));
        var lookups = new ArrayList<Integer>();
        assertEquals(original, RouteRefinementOps.repairSourcePath(source, repair, config -> {
            int step = config.effectivePathGridStep();
            lookups.add(step);
            return step == 4 ? Optional.of(original) : Optional.empty();
        }));
        assertEquals(List.of(2, 4), lookups, "查不到此档时只读原档，不按新档假造底稿");
        assertEquals(patched, RouteRefinementOps.repairSourcePath(source, repair, config -> {
            assertEquals(2, config.effectivePathGridStep(), "不能用原路线覆盖已修好的走廊");
            return Optional.of(patched);
        }));
    }

    @Test
    void exactProfileConflictDoesNotTriggerRoughSlopeScansElsewhere() {
        var path = List.of(point(0, 0), new BlockPos(16, 120, 0), point(320, 0), point(360, 0));
        var route = new StructureConnection(path.getFirst(), path.getLast(), ConnectionStatus.PLANNED);
        var center = point(300, 2);
        // 有精确见证时不需要查询世界，也不该把远方粗网格的假陡点变成精采任务。
        var windows = ConflictWindowOps.conflictSamplingWindows(null, route, 40, path, center);
        assertEquals(1, windows.size());
        assertEquals(center, windows.getFirst().center());
        assertEquals(40, windows.getFirst().radius());
    }
}
