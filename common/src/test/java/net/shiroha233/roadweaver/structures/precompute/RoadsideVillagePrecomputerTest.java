package net.shiroha233.roadweaver.structures.precompute;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.RoadsideVillageConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplerFixture;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 使用正式采样、窗口与布局阶段核对左右顺序，公开入口另行核对随机消费和提前返回。 */
final class RoadsideVillagePrecomputerTest {
    private Field configField;
    private ModConfig previousConfig;
    private RoadsideVillageConfig settings;

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void selectWindowSettings() throws Exception {
        configField = ConfigService.class.getDeclaredField("INSTANCE");
        configField.setAccessible(true);
        previousConfig = ConfigService.get();
        var config = new ModConfig();
        config.roadsideStructure().setEnabled(true);
        settings = config.roadsideVillage();
        settings.setEnabled(true);
        settings.setMaxVillagesPerRoad(1);
        settings.setSpawnChance(1);
        settings.setMinRoadSegments(41);
        settings.setWindowSegments(41);
        settings.setTargetNodeCountMin(3);
        settings.setTargetNodeCountMax(7);
        settings.setMinCurveAngle(0);
        settings.setMaxCurveAngle(0);
        settings.setRoadBufferBlocks(12);
        settings.setBuildingGapInterval(4);
        settings.setMaxStepHeight(1);
        settings.setMaxHeightDiff(2);
        settings.setMaxLocalSlope(2);
        configField.set(null, config);
    }

    @AfterEach
    void restoreConfig() throws Exception {
        configField.set(null, previousConfig);
    }

    @Test
    void overlappingWindowsUseSparseColumnsAndKeepTheSameRankingAndSlots() throws Exception {
        var road = road(241);
        var heights = Collections.nCopies(road.size(), 64);
        var reference = site(road, heights, terrain((x, z) -> z > 0));
        var backend = new VillageColumns();
        var cache = new TerrainSamplingCache();
        var sampler = TerrainSamplingCache.class.getDeclaredField("accurateSampler");
        sampler.setAccessible(true);
        sampler.set(cache, AccurateSamplerFixture.create(backend));
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var level = (SeaLevelOnly) ((sun.misc.Unsafe) field.get(null)).allocateInstance(SeaLevelOnly.class);
        var constructor = reference.getClass().getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var sparse = constructor.newInstance(level, road, heights, 3, cache, null, settings);

        var excluded = Set.copyOf(IntStream.range(0, road.size()).boxed().toList());
        assertEquals(List.of(), call(sparse, "chooseCandidateWindows", excluded));
        assertEquals(0, backend.calls, "几何初筛淘汰的窗口不应发起地形请求");
        var candidates = (List<?>) call(sparse, "chooseCandidateWindows", Set.of());
        assertEquals(41, candidates.size());
        assertEquals(call(reference, "chooseCandidateWindows", Set.of()), candidates);
        var window = candidates.getFirst();
        assertEquals(slots(call(reference, "createSlots", window)), slots(call(sparse, "createSlots", window)));
        assertTrue(backend.calls > 0 && backend.calls < candidates.size(), "按窗口批次精采");
        assertTrue(backend.columns.size() < backend.chunks.size() * 128, "实际请求列数应少于整块的一半");
    }

    /** 左侧浅水，右侧平地。任何整块请求和重复精算都会导致测试失败。 */
    private static final class VillageColumns implements AccurateHeightBackend {
        private final Set<Long> columns = new HashSet<>();
        private final Set<Long> chunks = new HashSet<>();
        private int calls;

        @Override public String backendName() { return "village-columns"; }

        @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
            throw new AssertionError("沿路村庄只取圆形占地内的采样列");
        }

        @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
            calls++;
            var result = new HashMap<Long, AccurateHeightSample>();
            for (BlockPos pos : positions) {
                long key = AccurateHeightSample.key(pos.getX(), pos.getZ());
                assertTrue(columns.add(key), "批次和布局之间应复用同一列");
                chunks.add(new ChunkPos(pos).toLong());
                result.put(key, new AccurateHeightSample(64, pos.getZ() > 0 ? 61 : 64, 64));
            }
            return result;
        }
    }

    private static final class SeaLevelOnly extends ServerLevel {
        private SeaLevelOnly() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public int getSeaLevel() { return 63; }
    }

    @Test
    void flatWindowKeepsLeftThenRightPhaseSpacingAndFinalKinds() throws Exception {
        var road = road(41);
        var site = site(road, Collections.nCopies(road.size(), 64), terrain((x, z) -> false));
        var layout = call(site, "createSlots", onlyWindow(site));
        var slots = slots(layout);
        assertEquals(List.of(0, 18, 36, 2, 20, 38), slots.stream().map(PendingRoadsideVillageSlot::roadIndex).toList());
        assertEquals(List.of(PendingRoadsideVillageSlot.Side.LEFT, PendingRoadsideVillageSlot.Side.LEFT,
                PendingRoadsideVillageSlot.Side.LEFT, PendingRoadsideVillageSlot.Side.RIGHT,
                PendingRoadsideVillageSlot.Side.RIGHT, PendingRoadsideVillageSlot.Side.RIGHT),
                slots.stream().map(PendingRoadsideVillageSlot::side).toList());
        assertEquals(List.of(PendingRoadsideVillageSlot.SlotKind.HOUSE, PendingRoadsideVillageSlot.SlotKind.HOUSE,
                PendingRoadsideVillageSlot.SlotKind.HOUSE, PendingRoadsideVillageSlot.SlotKind.DECOR,
                PendingRoadsideVillageSlot.SlotKind.HOUSE, PendingRoadsideVillageSlot.SlotKind.VILLAGER),
                slots.stream().map(PendingRoadsideVillageSlot::kind).toList());
        for (var slot : slots) {
            boolean left = slot.side() == PendingRoadsideVillageSlot.Side.LEFT;
            assertEquals(new BlockPos(slot.roadIndex(), 64, left ? 14 : -14), slot.anchor());
            assertEquals(left ? Direction.SOUTH : Direction.NORTH, slot.outward());
            assertEquals(8, slot.footprintRadius());
        }
        assertEquals(slots.size(), ((List<?>) call(layout, "footprintBounds")).size());
    }

    @Test
    void unusableLeftFootprintsLeaveRightSlotsAndBothSidesShareOccupiedBounds() throws Exception {
        var road = road(41);
        var heights = Collections.nCopies(road.size(), 64);
        var wetLeft = site(road, heights, terrain((x, z) -> z > 0));
        var rightSlots = slots(call(wetLeft, "createSlots", onlyWindow(wetLeft)));
        assertEquals(List.of(2, 20, 38), rightSlots.stream().map(PendingRoadsideVillageSlot::roadIndex).toList());
        assertTrue(rightSlots.stream().allMatch(slot -> slot.side() == PendingRoadsideVillageSlot.Side.RIGHT));
        assertEquals(PendingRoadsideVillageSlot.SlotKind.VILLAGER, rightSlots.getLast().kind());

        settings.setRoadBufferBlocks(0);
        var narrow = site(road, heights, terrain((x, z) -> false));
        var leftSlots = slots(call(narrow, "createSlots", onlyWindow(narrow)));
        assertEquals(List.of(0, 18, 36), leftSlots.stream().map(PendingRoadsideVillageSlot::roadIndex).toList());
        assertTrue(leftSlots.stream().allMatch(slot -> slot.side() == PendingRoadsideVillageSlot.Side.LEFT));
    }

    @Test
    void candidateScanKeepsStrideStableTiesAndGeometryOrTerrainRejections() throws Exception {
        var road = road(81);
        var heights = Collections.nCopies(road.size(), 64);
        var site = site(road, heights, terrain((x, z) -> false));
        assertEquals(IntStream.rangeClosed(0, 8).map(i -> i * 5).boxed().toList(),
                windowStarts(call(site, "chooseCandidateWindows", Set.of())));
        assertEquals(List.of(25, 30, 35, 40), windowStarts(call(site, "chooseCandidateWindows", Set.of(20))));
        assertEquals(List.of(), call(site, "chooseCandidateWindows", Set.of(40)));

        var shortRoad = road(41);
        var extreme = new ArrayList<>(Collections.nCopies(shortRoad.size(), 64));
        extreme.set(extreme.size() - 1, 90);
        assertEquals(List.of(), call(site(shortRoad, extreme, terrain((x, z) -> false)),
                "chooseCandidateWindows", Set.of()));
        assertEquals(List.of(), call(site(shortRoad, Collections.nCopies(shortRoad.size(), 64), terrain((x, z) -> true)),
                "chooseCandidateWindows", Set.of()));
        settings.setMinCurveAngle(10);
        settings.setMaxCurveAngle(180);
        assertEquals(List.of(), call(site, "chooseCandidateWindows", Set.of()));
    }

    @Test
    void publicEntryKeepsChanceNodeDrawAndPlacementSeedOrderAcrossEarlyReturns() throws Exception {
        var road = road(41);
        var heights = Collections.nCopies(road.size(), 64);
        var cache = biomeCache(road.get(20).middlePos());
        var events = new ArrayList<String>();
        var random = random(events);
        assertEquals(0, RoadsideVillagePrecomputer.precomputeVillages(null, road, List.of(), 3,
                cache, terrain((x, z) -> false), random, heights));
        assertEquals(List.of("chance", "nodes:5", "seed"), events);

        events.clear();
        var bridge = new RoadSpan(road.getFirst().middlePos(), road.getLast().middlePos(), SpanType.BRIDGE);
        assertEquals(0, RoadsideVillagePrecomputer.precomputeVillages(null, road, List.of(bridge), 3,
                cache, terrain((x, z) -> false), random, heights));
        assertEquals(List.of("chance"), events);

        events.clear();
        assertEquals(0, RoadsideVillagePrecomputer.precomputeVillages(null, road.subList(0, 30), List.of(), 3,
                cache, terrain((x, z) -> false), random, heights.subList(0, 30)));
        assertEquals(List.of("chance"), events);

        events.clear();
        ConfigService.get().roadsideStructure().setEnabled(false);
        assertEquals(0, RoadsideVillagePrecomputer.precomputeVillages(null, road, List.of(), 3,
                cache, terrain((x, z) -> false), random, heights));
        assertTrue(events.isEmpty());
    }

    @Test
    void interruptionDiscardsWindowsBeforeNodeDrawAndPreservesTheInterruptFlag() throws Exception {
        var road = road(41);
        var events = new ArrayList<String>();
        Thread.currentThread().interrupt();
        try {
            assertEquals(0, RoadsideVillagePrecomputer.precomputeVillages(null, road, List.of(), 3,
                    null, terrain((x, z) -> false), random(events), Collections.nCopies(road.size(), 64)));
            assertEquals(List.of("chance"), events);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private Object site(List<RoadSegmentPlacement> road, List<Integer> heights, PathTerrainField terrain) throws Exception {
        var type = Class.forName(RoadsideVillagePrecomputer.class.getName() + "$VillageSite");
        var constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return constructor.newInstance(null, road, heights, 3, null, terrain, settings);
    }

    private static Object onlyWindow(Object site) throws Exception {
        var windows = (List<?>) call(site, "chooseCandidateWindows", Set.of());
        assertEquals(1, windows.size());
        return windows.getFirst();
    }

    @SuppressWarnings("unchecked")
    private static List<PendingRoadsideVillageSlot> slots(Object layout) throws Exception {
        return (List<PendingRoadsideVillageSlot>) call(layout, "slots");
    }

    private static List<Integer> windowStarts(Object result) throws Exception {
        var starts = new ArrayList<Integer>();
        for (var candidate : (List<?>) result) starts.add((Integer) call(candidate, "startIndex"));
        return starts;
    }

    private static Object call(Object target, String name, Object... args) throws Exception {
        var method = Arrays.stream(target.getClass().getDeclaredMethods())
                .filter(candidate -> candidate.getName().equals(name) && candidate.getParameterCount() == args.length)
                .findFirst().orElseThrow();
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            throw (Error) failure.getCause();
        }
    }

    private static List<RoadSegmentPlacement> road(int stations) {
        return PathPostProcessor.rasterizeStations(IntStream.range(0, stations)
                .mapToObj(x -> new BlockPos(x, 64, 0)).toList(), 3);
    }

    private static RandomSource random(List<String> events) {
        return (RandomSource) Proxy.newProxyInstance(RoadsideVillagePrecomputerTest.class.getClassLoader(),
                new Class<?>[]{RandomSource.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "nextDouble" -> {
                        events.add("chance");
                        yield 0.25;
                    }
                    case "nextInt" -> {
                        events.add("nodes:" + args[0]);
                        yield 2;
                    }
                    case "nextLong" -> {
                        events.add("seed");
                        yield 42L;
                    }
                    default -> throw new AssertionError("未约定的随机调用 " + method.getName());
                });
    }

    @SuppressWarnings("unchecked")
    private static TerrainSamplingCache biomeCache(BlockPos center) throws Exception {
        var cache = new TerrainSamplingCache();
        var field = TerrainSamplingCache.class.getDeclaredField("biomeCache");
        field.setAccessible(true);
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());
        long key = ((long) (center.getX() >> 2) << 32) | ((center.getZ() >> 2) & 0xffffffffL);
        ((Map<Long, Holder<Biome>>) field.get(cache)).put(key, biome);
        return cache;
    }

    private static PathTerrainField terrain(BiPredicate<Integer, Integer> water) {
        return new PathTerrainField() {
            public int seaLevel() { return 63; }
            public int height(int x, int z) { return 64; }
            public int oceanFloor(int x, int z) { return 40; }
            public boolean isColumnWater(int x, int z) { return water.test(x, z); }
            public boolean isNearWater(int x, int z, int distance) { return water.test(x, z); }
            public Holder<Biome> biome(int x, int z) { return null; }
            public boolean contains(int x, int z) { return true; }
            public int step() { return 4; }
        };
    }
}
