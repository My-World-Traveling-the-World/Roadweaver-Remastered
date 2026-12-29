/* 文件职责：用生产站动作对拍冻结旧循环，核对分批顺序、随机消费、拒绝、逐站高程及失败后的装饰边界。 */
package net.shiroha233.roadweaver.worldgen.road;
import java.lang.reflect.Proxy;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.*;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.*;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementResult;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementRequest;
import net.shiroha233.roadweaver.pathlogic.construction.*;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelPlan;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ConstructionStationWorkTest {
    @Test void onlyPavementAndBridgeDecksProduceAFirstChunkReceipt() {
        var ordinary = new Fixture(0);
        ordinary.allowSuccess = true;
        var work = ordinary.work();
        work.accept(3);
        work.accept(5);
        work.accept(6);
        assertFalse(ordinary.state.paved(), "跳过站、借道和保护缺口均未施工路面");
        work.accept(0);
        assertTrue(ordinary.state.paved());

        var bridge = new Fixture(0);
        bridge.allowSuccess = true;
        bridge.work().accept(1);
        assertTrue(bridge.state.paved());

        var blocked = new Fixture(0);
        blocked.blockTemplate = true;
        blocked.work().accept(1);
        assertFalse(blocked.state.paved());
    }

    @Test void clearanceYieldsBetweenColumnsBeforeAnyStationPaving() {
        var fixture = new Fixture(0);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var world = (WorldGenLevel) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 320;
                    case "getBlockState" -> {
                        reads.incrementAndGet();
                        yield net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
                    }
                    default -> throw new AssertionError("空路幅扫描不能触发世界写入：" + method.getName());
                });
        var clearance = RoadsideClearance.prepare(world, fixture.inputs, fixture.state.profile());
        assertEquals(0, reads.get(), "准备阶段只创建游标，扫描应计入后续增量推进");
        fixture.allowSuccess = true;
        var slice = new RoadSliceConstruction.SliceWork(fixture.state, fixture.work(), () -> true,
                clearance::advance);
        int yields = 0;
        while (fixture.state.cursor().nextOffset() == 0) {
            int before = reads.get();
            assertFalse(slice.advance(true));
            int scanned = reads.get() - before;
            assertTrue(scanned <= RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH + 1,
                    "一次增量只扫描一列，实读=" + scanned);
            if (fixture.state.cursor().nextOffset() == 0) {
                assertTrue(fixture.events.isEmpty(), "清障未结束前不能提前取高或铺路");
            }
            assertTrue(++yields < 100, "扫描应持续推进，不能在同一列重复等待");
        }
        assertTrue(yields > 20, "真实多列路幅应有多个可让出点");
        while (!slice.advance(true)) {
            assertTrue(++yields < 150);
        }
        assertTrue(fixture.state.completed());
        assertTrue(fixture.events.stream().anyMatch(event -> event.startsWith("pave:15:")));
        int finishedReads = reads.get();
        assertTrue(clearance.advance());
        assertEquals(finishedReads, reads.get(), "已完成清障不得重扫");
    }

    @Test void synchronousAndIncrementalClearanceScanTheSameColumnsOnce() {
        var fixture = new Fixture(0);
        var synchronous = new java.util.LinkedHashSet<BlockPos>();
        var incremental = new java.util.LinkedHashSet<BlockPos>();
        RoadsideClearance.clear(emptyClearanceWorld(synchronous), fixture.inputs, fixture.state.profile());
        var cursor = RoadsideClearance.prepare(emptyClearanceWorld(incremental), fixture.inputs, fixture.state.profile());
        int steps = 0;
        while (!cursor.advance()) assertTrue(++steps < 100);
        assertEquals(synchronous, incremental);
        assertFalse(incremental.isEmpty());
        assertTrue(incremental.stream().allMatch(position -> position.getX() >= 0 && position.getX() < 16));
    }

    private WorldGenLevel emptyClearanceWorld(Set<BlockPos> visited) {
        return (WorldGenLevel) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 320;
                    case "getBlockState" -> {
                        assertTrue(visited.add(((BlockPos) args[0]).immutable()), "同列同高度不能重复读取");
                        yield net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
                    }
                    default -> throw new AssertionError("清障不应申请区块或写入：" + method.getName());
                });
    }

    @Test void failedOldDecorationScanStillAllowsTheWholePavingPass() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        var world = failingDecorationScan(new IllegalStateException("旧装饰扫描失败"));
        RoadsideClearance.clear(world, fixture.inputs, fixture.state.profile());
        fixture.state.cursor().runAll(fixture.work());
        assertTrue(fixture.state.completed());
        assertTrue(fixture.refusals.isEmpty());
        assertTrue(fixture.events.stream().anyMatch(event -> event.startsWith("pave:15:")));
    }

    @Test void oldDecorationScanPreservesCancellationAndPlanDeferral() {
        var fixture = new Fixture(0);
        for (RuntimeException signal : List.of(new java.util.concurrent.CancellationException(), new RoadChunkPlan.Deferred())) {
            var world = failingDecorationScan(signal);
            assertSame(signal, assertThrows(RuntimeException.class,
                    () -> RoadsideClearance.clear(world, fixture.inputs, fixture.state.profile())));
        }
    }

    @Test void failedOldDecorationRemovalKeepsLaterLampsAndThePavingPassRunning() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        try (var lamps = new LampRemovalWorld(new IllegalStateException("旧路灯清退写入失败"))) {
            RoadsideClearance.clear(lamps.world, fixture.inputs, fixture.state.profile());
            assertTrue(lamps.removalCalls > 1, "单件清退失败后仍须继续处理其它旧灯");
            assertTrue(lamps.blocks.get(lamps.laterBase.above(6)).isAir(), "后面的完整旧灯继续清退");
            fixture.state.cursor().runAll(fixture.work());
            assertTrue(fixture.state.completed());
            assertTrue(fixture.refusals.isEmpty());
            assertTrue(fixture.events.stream().anyMatch(event -> event.startsWith("pave:15:")));
        }
    }

    @Test void oldDecorationRemovalPreservesCancellationAndPlanDeferral() {
        var fixture = new Fixture(0);
        for (RuntimeException signal : List.of(new java.util.concurrent.CancellationException(), new RoadChunkPlan.Deferred())) {
            try (var lamps = new LampRemovalWorld(signal)) {
                assertSame(signal, assertThrows(RuntimeException.class,
                        () -> RoadsideClearance.clear(lamps.world, fixture.inputs, fixture.state.profile())));
            }
        }
    }

    @Test void oldDecorationRemovalPreservesFatalErrors() {
        var fixture = new Fixture(0);
        var fatal = new LinkageError("模拟装饰写入的类链接错误");
        try (var lamps = new LampRemovalWorld(fatal)) {
            assertSame(fatal, assertThrows(LinkageError.class,
                    () -> RoadsideClearance.clear(lamps.world, fixture.inputs, fixture.state.profile())));
        }
    }

    /** 两件正式旧灯只让第一件写入失败，覆盖识别成功后的清退边界。 */
    private static final class LampRemovalWorld implements AutoCloseable {
        private final HashMap<BlockPos, net.minecraft.world.level.block.state.BlockState> blocks = new HashMap<>();
        private final BlockPos failingBase = new BlockPos(10, 64, 0);
        private final BlockPos laterBase = new BlockPos(12, 64, 0);
        private final Map<net.minecraft.tags.TagKey<net.minecraft.world.level.block.Block>,
                List<net.minecraft.core.Holder<net.minecraft.world.level.block.Block>>> original;
        private final WorldGenLevel world;
        private int removalCalls;

        LampRemovalWorld(Throwable failure) {
            var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
            original = registry.getTags().collect(java.util.stream.Collectors.toMap(
                    pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
            original.putIfAbsent(net.minecraft.tags.BlockTags.FENCES, List.of());
            original.putIfAbsent(net.minecraft.tags.BlockTags.WOODEN_TRAPDOORS, List.of());
            var tags = new HashMap<>(original);
            tags.put(net.minecraft.tags.BlockTags.FENCES,
                    List.of(registry.wrapAsHolder(net.minecraft.world.level.block.Blocks.SPRUCE_FENCE)));
            tags.put(net.minecraft.tags.BlockTags.WOODEN_TRAPDOORS,
                    List.of(registry.wrapAsHolder(net.minecraft.world.level.block.Blocks.SPRUCE_TRAPDOOR)));
            registry.bindTags(tags);
            addLamp(failingBase);
            addLamp(laterBase);
            var biome = net.minecraft.core.Holder.direct(new net.minecraft.world.level.biome.Biome.BiomeBuilder()
                    .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
                    .specialEffects(new net.minecraft.world.level.biome.BiomeSpecialEffects.Builder()
                            .fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                    .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY)
                    .mobSpawnSettings(net.minecraft.world.level.biome.MobSpawnSettings.EMPTY).build());
            world = (WorldGenLevel) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getLevel" -> null;
                        case "getMinBuildHeight" -> -64;
                        case "getMaxBuildHeight" -> 320;
                        case "getSeaLevel" -> 63;
                        case "getBiome" -> biome;
                        case "getHeight" -> 64;
                        case "hasChunk" -> true;
                        case "getFluidState" -> blocks.getOrDefault(args[0],
                                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()).getFluidState();
                        case "getBlockState" -> blocks.getOrDefault(args[0],
                                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                        case "setBlock" -> {
                            removalCalls++;
                            if (((BlockPos) args[0]).getX() == failingBase.getX()) throw failure;
                            blocks.put(((BlockPos) args[0]).immutable(),
                                    (net.minecraft.world.level.block.state.BlockState) args[1]);
                            yield true;
                        }
                        default -> throw new AssertionError("旧灯清退不应调用：" + method.getName());
                    });
        }

        private void addLamp(BlockPos base) {
            var types = List.of(net.minecraft.world.level.block.Blocks.STONE_BRICKS,
                    net.minecraft.world.level.block.Blocks.STONE_BRICK_WALL,
                    net.minecraft.world.level.block.Blocks.SPRUCE_FENCE,
                    net.minecraft.world.level.block.Blocks.SPRUCE_FENCE,
                    net.minecraft.world.level.block.Blocks.STONE_BRICK_WALL,
                    net.minecraft.world.level.block.Blocks.REDSTONE_LAMP,
                    net.minecraft.world.level.block.Blocks.DAYLIGHT_DETECTOR);
            for (int dy = 0; dy < types.size(); dy++) blocks.put(base.above(dy), types.get(dy).defaultBlockState());
            blocks.put(base.above(6), types.getLast().defaultBlockState()
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.INVERTED, true));
            blocks.put(base.above(5).south(), net.minecraft.world.level.block.Blocks.SPRUCE_TRAPDOOR.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING,
                            net.minecraft.core.Direction.SOUTH)
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF,
                            net.minecraft.world.level.block.state.properties.Half.TOP));
        }

        @Override public void close() {
            var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
            registry.resetTags();
            registry.bindTags(original);
        }
    }

    private WorldGenLevel failingDecorationScan(RuntimeException failure) {
        return (WorldGenLevel) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 320;
                    case "getBlockState" -> throw failure;
                    default -> throw new AssertionError("扫描失败后不能改写方块：" + method.getName());
                });
    }

    @Test void generationRegionClearsTheWhole1056LampBeforeRoadbedPreflight() {
        var fixture = new Fixture(0);
        var base = new BlockPos(12, 64, 0);
        var blocks = new HashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
        var types = List.of(net.minecraft.world.level.block.Blocks.STONE_BRICKS,
                net.minecraft.world.level.block.Blocks.STONE_BRICK_WALL,
                net.minecraft.world.level.block.Blocks.SPRUCE_FENCE,
                net.minecraft.world.level.block.Blocks.SPRUCE_FENCE,
                net.minecraft.world.level.block.Blocks.STONE_BRICK_WALL,
                net.minecraft.world.level.block.Blocks.REDSTONE_LAMP,
                net.minecraft.world.level.block.Blocks.DAYLIGHT_DETECTOR);
        for (int dy = 0; dy < types.size(); dy++) blocks.put(base.above(dy), types.get(dy).defaultBlockState());
        blocks.put(base.above(6), types.getLast().defaultBlockState()
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.INVERTED, true));
        var shade = base.above(5).south();
        blocks.put(shade, net.minecraft.world.level.block.Blocks.SPRUCE_TRAPDOOR.defaultBlockState()
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING,
                        net.minecraft.core.Direction.SOUTH)
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF,
                        net.minecraft.world.level.block.state.properties.Half.TOP));
        var unrelated = new BlockPos(11, 70, 1);
        blocks.put(unrelated, types.getLast().defaultBlockState()
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.INVERTED, true));
        var unreadable = new BlockPos(4, 70, 0);
        blocks.put(unreadable, blocks.get(unrelated));
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var biome = net.minecraft.core.Holder.direct(new net.minecraft.world.level.biome.Biome.BiomeBuilder()
                .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
                .specialEffects(new net.minecraft.world.level.biome.BiomeSpecialEffects.Builder()
                        .fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY)
                .mobSpawnSettings(net.minecraft.world.level.biome.MobSpawnSettings.EMPTY).build());
        var world = (WorldGenLevel) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getLevel" -> null;
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 320;
                    case "getSeaLevel" -> 63;
                    case "getBiome" -> biome;
                    case "getHeight" -> 64;
                    case "hasChunk" -> true;
                    case "getFluidState" -> blocks.getOrDefault(args[0],
                            net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()).getFluidState();
                    case "getBlockState" -> {
                        if (unreadable.equals(args[0]) && reads.incrementAndGet() == 2) {
                            throw new IllegalStateException("候选扫描成功，识别单件装饰时读取失败");
                        }
                        yield blocks.getOrDefault(args[0], net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                    }
                    case "setBlock" -> {
                        blocks.put(((BlockPos) args[0]).immutable(), (net.minecraft.world.level.block.state.BlockState) args[1]);
                        yield true;
                    }
                    default -> throw new AssertionError("生成区清退不得申请区块：" + method.getName());
                });
        var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
        var original = registry.getTags().collect(java.util.stream.Collectors.toMap(
                pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
        original.putIfAbsent(net.minecraft.tags.BlockTags.FENCES, List.of());
        original.putIfAbsent(net.minecraft.tags.BlockTags.WOODEN_TRAPDOORS, List.of());
        var tags = new HashMap<>(original);
        tags.put(net.minecraft.tags.BlockTags.FENCES, List.of(registry.wrapAsHolder(types.get(2))));
        tags.put(net.minecraft.tags.BlockTags.WOODEN_TRAPDOORS,
                List.of(registry.wrapAsHolder(net.minecraft.world.level.block.Blocks.SPRUCE_TRAPDOOR)));
        try {
            registry.bindTags(tags);
            var preparation = net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety.prepareRoadGrade(
                    world, fixture.inputs.data(), base, List.of(base), new int[]{64}, new int[]{71},
                    new ChunkPos(0, -1), (x, z) -> 64);
            assertTrue(preparation.ready(), "邻块旧灯不能使整幅预检提前拒建");
            assertTrue(blocks.get(base.above(6)).is(types.getLast()), "预检不提前删除邻块装饰");
            RoadsideClearance.clear(world, fixture.inputs, fixture.state.profile());
            assertEquals(2, reads.get());
            assertTrue(blocks.get(unreadable).is(types.getLast()), "归属不明的装饰应保留，继续清退后面的完整旧灯");
            for (int dy = 0; dy < types.size(); dy++) assertTrue(blocks.get(base.above(dy)).isAir());
            assertTrue(blocks.get(shade).isAir(), "灯罩和整柱一并让路");
            assertTrue(blocks.get(unrelated).is(types.getLast()), "独立红石装置不能被当作旧灯删除");
        } finally {
            registry.resetTags();
            registry.bindTags(original);
        }
    }

    @Test void actualProductionBranchesMatchFrozenLoopAcrossEveryBatchSize() {
        int events=0;
        for(int mode=0;mode<4;mode++)for(int batch=1;batch<=24;batch++) {
            Fixture old=new Fixture(mode),now=new Fixture(mode);
            var publishedProfile = now.state.profile().clone();
            var publishedBridge = now.inputs.isBridge().clone();
            var publishedSkipped = now.inputs.skipSegments().clone();
            boolean completed=FrozenConstructionStationWork.run(old.inputs,old.state,old.access,
                    old::claim,old.decorations,old.random,old.refusals);
            var work=now.work();
            while(now.state.cursor().state()==ConstructionStationCursor.State.READY) {
                now.state.cursor().advance(batch,()->true,work);
                if(now.state.cursor().state()==ConstructionStationCursor.State.READY)assertFalse(now.state.completed());
            }
            // 冻结循环会给第十站的已拒建铺面规划岸边牌，当前入口须在施工失败处结束本站。
            assertEquals(old.events.stream().filter(event -> !event.equals("sign:10")).toList(), now.events);
            assertEquals(old.refusals,now.refusals);
            assertEquals(completed,now.state.completed());
            assertArrayEquals(publishedProfile, now.state.profile(), "各批次施工不得回写定稿高程");
            assertArrayEquals(publishedBridge, now.inputs.isBridge(), "桥拒建和重试不得修改共享桥掩码");
            assertArrayEquals(publishedSkipped, now.inputs.skipSegments(), "拒建应保存在切片状态内");
            for(int i=0;i<24;i++)assertEquals(old.state.refused(i),now.state.refused(i));
            assertEquals(old.random.nextLong(),now.random.nextLong());events+=now.events.size();
            assertTrue(now.events.stream().anyMatch(e->e.startsWith("pave:")));
            assertTrue(now.events.stream().anyMatch(e->e.startsWith("decorate:")));
            if(mode==0) {
                assertTrue(now.events.stream().anyMatch(e->e.startsWith("template:1:")));
                assertTrue(now.events.contains("procedural:2"));
                assertTrue(now.state.refused(10));
                assertEquals("protected-column",now.refusals.get(10));
                assertFalse(now.events.stream().anyMatch(e->e.startsWith("apply:10")));
            }
        }
        assertTrue(events>5000,"事件总量必须非空且确实覆盖大量生产操作，不能空集合空转");
    }
    @Test void cancellationAfterRealProductionPrefixCannotReplayOrComplete() {
        var fixture=new Fixture(0);var work=fixture.work();
        assertEquals(7,fixture.state.cursor().advance(7,()->true,work));
        assertTrue(fixture.events.size()>10);var prefix=List.copyOf(fixture.events);
        fixture.state.cursor().advance(24,()->false,work);
        assertEquals(ConstructionStationCursor.State.CANCELLED,fixture.state.cursor().state());
        fixture.state.cursor().runAll(work);assertEquals(prefix,fixture.events);assertFalse(fixture.state.completed());
    }
    @Test void failureAfterProductionSideEffectCannotReplayStation() {
        var fixture=new Fixture(0);fixture.throwAfterPave=true;var work=fixture.work();
        assertThrows(IllegalStateException.class,()->fixture.state.cursor().runAll(work));
        assertTrue(fixture.events.stream().anyMatch(e->e.startsWith("pave:")));
        var prefix=List.copyOf(fixture.events);fixture.state.cursor().runAll(work);
        assertEquals(prefix,fixture.events);assertEquals(ConstructionStationCursor.State.FAILED,fixture.state.cursor().state());
        assertFalse(fixture.state.completed());
    }
    @Test void successfulProductionSliceCompletesOnlyAfterLastStation() {
        var old=new Fixture(0);var now=new Fixture(0);old.allowSuccess=true;now.allowSuccess=true;
        assertTrue(FrozenConstructionStationWork.run(old.inputs,old.state,old.access,
                old::claim,old.decorations,old.random,old.refusals));
        var work=now.work();now.state.cursor().advance(23,()->true,work);assertFalse(now.state.completed());
        now.state.cursor().runAll(work);assertTrue(now.state.completed());
        assertEquals(old.events, now.events);assertTrue(now.refusals.isEmpty());
        assertEquals(old.random.nextLong(),now.random.nextLong());
    }

    @Test void decorationPlanningFailureKeepsPavedStationsAndAllowsLaterConstruction() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.throwInDecoration = true;
        fixture.state.cursor().runAll(fixture.work());
        assertTrue(fixture.state.completed(), "装饰找位失败不能撤销已铺路面或中断后续站点");
        assertTrue(fixture.refusals.isEmpty());
        assertTrue(fixture.events.contains("sign:15"), "须实际继续走到当前区块的末站");
    }

    @Test void failedBuoyDecorationDoesNotStopTheFollowingRoadStation() {
        for (int mode : new int[]{1, 2}) {
            var fixture = new Fixture(mode);
            fixture.allowSuccess = true;
            fixture.throwInBuoy = true;
            fixture.state.cursor().runAll(fixture.work());
            assertTrue(fixture.state.completed());
            assertTrue(fixture.refusals.isEmpty());
            assertTrue(fixture.events.stream().anyMatch(event -> event.startsWith("buoy:")));
            assertTrue(fixture.events.stream().anyMatch(event -> event.startsWith("pave:15:")));
        }
    }

    @Test void buoyCancellationStillStopsTheConstructionCursor() {
        var fixture = new Fixture(2);
        fixture.cancelInBuoy = true;
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> fixture.state.cursor().runAll(fixture.work()));
        assertFalse(fixture.state.completed());
    }

    @Test void nullBuoyCoordinatesAreIgnoredBeforeAnyGuardQuery() {
        assertDoesNotThrow(() -> BuoyBuilder.placeBuoy(null, null, 63, null, null));
    }

    @Test void rejectedTunnelKeepsItsGradeAndNeverPavesOnTheSurface() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.rejectTunnel = true;
        fixture.state.cursor().runAll(fixture.work());
        assertTrue(fixture.events.contains("tunnel:7:false"));
        assertFalse(fixture.events.stream().anyMatch(event -> event.startsWith("pave:7:") || event.equals("terrain:7")));
        // 拒建仅影响当前站。其余区块仍可继续用同一剖面完成原隧道。
        assertTrue(fixture.events.contains("apply:9"));
        assertEquals(65, fixture.state.profile()[7]);
        assertFalse(fixture.state.completed());
    }

    @Test void failedStationsCannotReachSignsOrOrdinaryDecorations() {
        for (int failure = 0; failure < 4; failure++) {
            var fixture = new Fixture(0);
            fixture.allowSuccess = true;
            fixture.rejectTunnel = failure == 0;
            fixture.protectTunnel = failure == 1;
            fixture.lavaPave = failure == 2;
            fixture.unexplainedPaveFailure = failure == 3;
            int station = failure == 0 ? 7 : failure == 1 ? 8 : 10;
            fixture.inputs.skipSegments()[station + 1] = true;
            fixture.state.cursor().runAll(fixture.work());
            assertFalse(fixture.state.completed());
            assertFalse(fixture.claimed.contains(station));
            assertFalse(fixture.events.contains("sign:" + station), "未完成站不能作为跳桥岸边路牌的基座");
            assertFalse(fixture.events.stream().anyMatch(event -> event.startsWith("decorate:" + station + ":")),
                    "没有拒绝原因的失败站同样不能进入路灯规划");
            assertTrue(fixture.events.stream().anyMatch(event -> event.startsWith("decorate:12:")),
                    "本站失败不能阻止后续安全站施工和装饰");
        }
    }

    @Test void deferredTunnelWorkReleasesOnlyItsClaimAndPreservesTheException() {
        for (String operation : List.of("tunnel", "grade", "pave", "apply")) {
            var fixture = new Fixture(0);
            fixture.allowSuccess = true;
            fixture.deferOperation = operation;
            assertSame(fixture.deferred, assertThrows(RoadChunkPlan.Deferred.class,
                    () -> fixture.work().accept(7)));
            assertFalse(fixture.claimed.contains(7));
            assertTrue(fixture.claimed.contains(4));
            assertTrue(fixture.refusals.isEmpty());
            assertFalse(fixture.state.refused(7));
            assertFalse(fixture.events.contains("sign:7"));
        }
    }

    @Test void protectedTunnelReportsItsGapWithoutCancellingLaterSafeStations() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.protectTunnel = true;
        fixture.state.cursor().runAll(fixture.work());
        assertEquals(Map.of(8, "protected-tunnel-volume"), fixture.refusals);
        assertTrue(fixture.state.refused(8));
        assertFalse(fixture.state.completed());
        assertFalse(fixture.events.stream().anyMatch(e -> e.startsWith("pave:8:") || e.equals("apply:8")));
        assertTrue(fixture.events.contains("apply:9"), "拒建只影响本站，后续安全断面继续施工");
        assertFalse(fixture.state.refused(5), "主路复用已有归属，不得转成本路缺口");
        assertFalse(fixture.state.refused(6), "已有保护缺口不能重复拒建");
    }

    @Test void requiredScenicSealConflictRemainsAnExplicitUnbuiltStation() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.scenicSealConflict = true;
        fixture.state.cursor().runAll(fixture.work());
        assertEquals(Map.of(7, "scenic-seal-conflicts-planned-road"), fixture.refusals);
        assertTrue(fixture.state.refused(7));
        assertFalse(fixture.state.completed());
        assertFalse(fixture.claimed.contains(7));
        assertFalse(fixture.events.stream().anyMatch(event -> event.startsWith("pave:7:") || event.equals("apply:7")));
        assertTrue(fixture.events.contains("apply:9"));
    }

    @Test void gapReplayRechecksLavaWithoutReplayingSuccessfulStations() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.protectTunnel = true;
        fixture.lavaPave = true;
        fixture.state.cursor().runAll(fixture.work());
        assertEquals(Map.of(8, "protected-tunnel-volume", 10, RoadFluidClearance.REFUSAL), fixture.refusals);
        assertFalse(fixture.claimed.contains(8));
        assertFalse(fixture.claimed.contains(10));
        long builtBefore = fixture.events.stream().filter("apply:9"::equals).count();

        // 对应事务更新保护缺口后清空拒绝表，原失败站仍必须重新报告岩浆。
        fixture.refusals.clear();
        fixture.protectTunnel = false;
        var retry = fixture.retryState();
        retry.cursor().runAll(fixture.work(retry));
        assertFalse(retry.completed());
        assertEquals(Map.of(10, RoadFluidClearance.REFUSAL), fixture.refusals);
        assertTrue(retry.refused(10));
        assertEquals(builtBefore, fixture.events.stream().filter("apply:9"::equals).count(),
                "已经完成的安全站仍保留认领，缺口重放不能重复施工");
    }

    @Test void explicitBridgeAndTunnelRefusalsReleaseTheirClaimsForRetry() {
        for (int rejection = 0; rejection < 4; rejection++) {
            var fixture = new Fixture(0);
            fixture.allowSuccess = true;
            fixture.blockTemplate = rejection == 0;
            fixture.rejectProcedural = rejection == 1;
            fixture.rejectTunnel = rejection == 2;
            fixture.protectTunnel = rejection == 3;
            fixture.state.cursor().runAll(fixture.work());
            int failed = new int[]{1, 2, 7, 8}[rejection];
            assertFalse(fixture.state.completed());
            assertFalse(fixture.claimed.contains(failed));
            assertTrue(fixture.claimed.contains(9));

            fixture.blockTemplate = false;
            fixture.rejectProcedural = false;
            fixture.rejectTunnel = false;
            fixture.protectTunnel = false;
            fixture.refusals.clear();
            var retry = fixture.retryState();
            retry.cursor().runAll(fixture.work(retry));
            assertTrue(retry.completed(), "解除实际阻挡后，只有原失败站需要补建");
            assertTrue(fixture.claimed.contains(failed));
            assertEquals(1, fixture.events.stream().filter("apply:9"::equals).count());
        }
    }

    @Test void protectedTemplateRefusalCannotSwitchBuilderOrCompleteTheSlice() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.blockTemplate = true;
        fixture.state.cursor().runAll(fixture.work());
        // 同一片段的第 2 站无模板，仍应走程序桥，才能区分拒建与无甲板。
        assertTrue(fixture.events.stream().anyMatch(e -> e.startsWith("template:1:")));
        assertFalse(fixture.events.contains("procedural:1"));
        assertTrue(fixture.events.contains("procedural:2"));
        assertEquals(Map.of(1, "protected-bridge-template"), fixture.refusals);
        assertTrue(fixture.state.refused(1));
        assertFalse(fixture.state.completed());
    }

    @Test void blockedTemplateShellWithoutALocalDeckStillRefusesTheStation() {
        var fixture = new Fixture(0, new ChunkPos(1, 0));
        fixture.allowSuccess = true;
        fixture.blockTemplate = true;
        fixture.work().accept(1);
        assertTrue(fixture.events.stream().anyMatch(event -> event.startsWith("template:1:")));
        assertEquals(Map.of(1, "protected-bridge-template"), fixture.refusals);
        assertTrue(fixture.state.refused(1));
        assertFalse(fixture.claimed.contains(1));
        assertFalse(fixture.events.contains("procedural:1"));
    }

    @Test void rejectedProceduralBridgeReportsItsGapAndKeepsLaterStationsBuilding() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.rejectProcedural = true;
        fixture.state.cursor().runAll(fixture.work());
        assertEquals(Map.of(2, "protected-bridge-construction"), fixture.refusals);
        assertTrue(fixture.state.refused(2));
        assertFalse(fixture.claimed.contains(2));
        assertFalse(fixture.state.completed());
        assertTrue(fixture.events.contains("apply:9"));
    }

    @Test void temporaryProceduralFailureLeavesNoPermanentGapAndCanBuildOnTheNextAttempt() {
        var fixture = new Fixture(0);
        fixture.allowSuccess = true;
        fixture.retryProcedural = true;
        assertThrows(RoadChunkPlan.Deferred.class, () -> fixture.state.cursor().runAll(fixture.work()));
        assertTrue(fixture.refusals.isEmpty(), "临时失败不能进入永久缺口报告或放弃台账");
        assertFalse(fixture.claimed.contains(2));
        assertFalse(fixture.state.refused(2));
        fixture.retryProcedural = false;
        var retry = fixture.retryState();
        retry.cursor().runAll(fixture.work(retry));
        assertTrue(retry.completed());
        assertTrue(fixture.claimed.contains(2));
        assertEquals(2, fixture.events.stream().filter("procedural:2"::equals).count());
    }

    @Test void deferredBridgeWorldAccessPreservesItsExceptionAndReleasesTheClaim() {
        for (int station : new int[]{1, 2}) {
            var fixture = new Fixture(0);
            fixture.allowSuccess = true;
            fixture.deferOperation = station == 1 ? "templateBridge" : "proceduralBridgeResult";
            var built = new BitSet();
            var work = fixture.work();
            work.recordBuiltBridgeStations(built);
            assertSame(fixture.deferred, assertThrows(RoadChunkPlan.Deferred.class, () -> work.accept(station)));
            assertTrue(fixture.refusals.isEmpty());
            assertFalse(fixture.claimed.contains(station));
            assertFalse(built.get(station));
            fixture.deferOperation = null;
            work.accept(station);
            assertTrue(built.get(station));
        }
    }

    private static final class Fixture {
        final List<String> events=new ArrayList<>();
        final Map<Integer,String> refusals=new TreeMap<>();
        final Set<Integer> claimed=new HashSet<>(Set.of(4));
        final Set<Decoration> decorations=new HashSet<>();
        final RandomSource random=RandomSource.create(506);
        final ConstructionSliceState state=new ConstructionSliceState(24,24,i->i);
        final ConstructionStationWork.Inputs inputs;
        final ConstructionStationAccess access;
        boolean throwAfterPave;
        boolean throwInDecoration;
        boolean throwInBuoy;
        boolean cancelInBuoy;
        boolean allowSuccess;
        boolean rejectTunnel;
        boolean protectTunnel;
        boolean blockTemplate;
        boolean rejectProcedural;
        boolean retryProcedural;
        boolean lavaPave;
        boolean scenicSealConflict;
        boolean unexplainedPaveFailure;
        boolean checkChunk;
        String deferOperation;
        final RoadChunkPlan.Deferred deferred = new RoadChunkPlan.Deferred();
        Fixture(int mode) {
            this(mode, new ChunkPos(0, 0));
        }
        Fixture(int mode, ChunkPos chunk) {
            var segments=new ArrayList<RoadSegmentPlacement>();var ys=new ArrayList<Integer>();
            for(int i=0;i<24;i++){var p=new BlockPos(i,64,0);segments.add(new RoadSegmentPlacement(p,List.of(p,p.offset(0,0,1))));ys.add(64+i%3);}
            var spans=List.of(span(segments,5,SpanType.NETWORK_REUSE),span(segments,6,SpanType.PROTECTED_GAP),
                    span(segments,7,SpanType.TUNNEL),
                    span(segments,8,SpanType.TUNNEL),span(segments,9,SpanType.TUNNEL));
            var road=new RoadData(3,0,List.of(),List.of(),segments,spans,ys,1,2);
            var cfg=new ModConfig();
            int[] indices=new int[24];for(int i=0;i<24;i++)indices[i]=i;
            var slice=new RoadChunkSlice(road,chunk,indices,new int[]{9});
            var frame=BuildFrame.of(506,segments,spans,cfg);
            boolean[] bridges=new boolean[24],skips=new boolean[24],markers=new boolean[24];
            for(int i:new int[]{1,2,16,17})bridges[i]=true;
            skips[3]=true;Arrays.fill(markers,true);
            int[] profile=ys.stream().mapToInt(Integer::intValue).toArray();state.profile(profile);
            var bridgeGeometry = new BridgeSegment(bridges, segments, profile);
            inputs=new ConstructionStationWork.Inputs(road,506,chunk,slice,cfg,mode!=3,0,3,List.of(),List.of(),
                    segments,frame.middlePositions(),bridges,List.of(new int[]{1,2},new int[]{16,17}),skips,
                    ConstructionSpanMasks.of(road,cfg.bridgeRampSegments()),mode==1,mode==2,markers,markers,
                    bridgeGeometry,BridgeSegmentPlanner.newContext(chunk, segments, bridgeGeometry,
                            slice.segmentCount(), slice::segmentIndexAt),frame);
            // 动态代理只实现世界操作，未命名操作立即报错；测试不复制生产编排分支。
            access=(ConstructionStationAccess)Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{ConstructionStationAccess.class},(proxy,method,args)->{
                if (method.getName().equals(deferOperation)) throw deferred;
                if (checkChunk && Set.of("tunnel", "grade", "pave", "apply").contains(method.getName())) {
                    Object receivedChunk = method.getName().equals("pave")
                            ? ((SegmentPaver.PaveRequest) args[0]).chunk() : args[args.length - 1];
                    assertSame(chunk, receivedChunk, "施工各阶段必须收到原当前区块");
                }
                switch(method.getName()) {
                    case "seaLevel": events.add("sea");return 63;
                    case "height": events.add("height:"+args[0]+":"+args[1]+":"+args[2]);return 70+events.size()%4;
                    case "terrain": events.add("terrain:"+args[0]);return 93;
                    case "buoy": {
                        events.add("buoy:" + args[0] + ":" + random.nextInt());
                        if (cancelInBuoy) throw new java.util.concurrent.CancellationException("模拟停止施工");
                        if (throwInBuoy) throw new IllegalStateException("模拟浮标放置失败");
                        return null;
                    }
                    case "templateBridge": {
                        var request = (PlacementRequest) args[0];
                        int i = request.middle().getX();
                        events.add("template:" + i + ":" + request.deckY() + ":" + request.landingStation());
                        assertEquals(state.profile()[i], request.deckY(), "模板桥直接使用本站定稿脚底高程");
                        assertSame(road, request.road());
                        assertSame(segments.get(i), request.segment());
                        assertSame(inputs.bridgeSegment().getLine(i), request.line());
                        assertSame(chunk, request.chunk());
                        if (i == 1 && blockTemplate) return PlacementResult.BLOCKED;
                        return i == 2 ? PlacementResult.NO_DECK : PlacementResult.PLACED;
                    }
                    case "proceduralBridge", "proceduralBridgeResult": {
                        var request = (BridgeSegmentPlanner.SegmentRequest) args[0];
                        events.add("procedural:" + request.station());
                        assertEquals(state.profile()[request.station()], request.deckY(), "程序桥沿用同一站定稿脚底高程");
                        assertSame(road, request.road());
                        assertSame(cfg, request.config());
                        assertSame(inputs.bridgeCtx(), request.context());
                        assertSame(inputs.bridgeRanges(), request.ranges());
                        assertSame(segments.get(request.station()), request.segment());
                        assertEquals(Math.min(segments.size() - 2, request.station()), request.segmentIndex());
                        if (method.getName().equals("proceduralBridge")) return !rejectProcedural;
                        if (retryProcedural) return BridgeSegmentPlanner.ConstructionResult.RETRY;
                        return rejectProcedural ? BridgeSegmentPlanner.ConstructionResult.PROTECTED
                                : BridgeSegmentPlanner.ConstructionResult.PLACED;
                    }
                    case "tunnel": {
                        int i=(int)args[2];events.add("tunnel:"+i+":"+args[5]);
                        TunnelPlan plan=i==7 && scenicSealConflict ? TunnelPlan.blockedPlan("scenic-seal-conflicts-planned-road")
                            :i==7 && rejectTunnel ? TunnelPlan.blockedPlan():i==8 && protectTunnel?TunnelPlan.protectedGapPlan():
                            i==9?new TunnelPlan(List.of(new BlockPos(i,64,0)),List.of(),null,false,road,true,false,false,false,false):TunnelPlan.none();
                        @SuppressWarnings("unchecked") var consumer=(java.util.function.Consumer<TunnelPlan>)args[6];
                        consumer.accept(plan);return null;
                    }
                    case "grade": {
                        int i=(int)args[1];events.add("grade:"+i+":"+Arrays.toString((int[])args[3])+":"+args[4]+":"+args[5]);
                        return new SegmentPaver.SegmentGrade(new int[]{i},new int[]{93},(boolean)args[4],(boolean)args[5],false);
                    }
                    case "pave": {
                        var request = (SegmentPaver.PaveRequest) args[0];
                        int i = request.station();
                        assertSame(road, request.road());
                        assertSame(segments.get(i), request.segment());
                        assertSame(inputs.middlePositions(), request.centers());
                        assertSame(cfg, request.config());
                        assertSame(random, request.random());
                        assertSame(refusals, request.refusals());
                        assertSame(inputs.materials(), request.materials());
                        assertSame(inputs.slabMaterials(), request.slabMaterials());
                        assertEquals(inputs.roadType(), request.roadType());
                        assertEquals(i, request.grade().heights()[0]);
                        if (checkChunk) {
                            assertEquals(i == 9, request.openCut(), "洞口须保留明挖模式");
                            assertEquals(i == 9, request.tunnelPavement(), "活动洞身须保留隧道铺装模式");
                        }
                        events.add("pave:" + i + ":" + Arrays.toString(request.targetY()) + ":" + random.nextInt() + ":surface");
                        if(throwAfterPave)throw new IllegalStateException("模拟已产生施工副作用后失败");
                        if(unexplainedPaveFailure && i==10)return false;
                        if(lavaPave && i==10){refusals.put(i,RoadFluidClearance.REFUSAL);return false;}
                        if(!allowSuccess && i==10){refusals.put(i,"protected-column");return false;}return true;
                    }
                    case "apply": {
                        var plan=(TunnelPlan)args[0];events.add("apply:"+(plan.interior().isEmpty()?"none":plan.interior().getFirst().getX()));return null;
                    }
                    case "bankSign":events.add("sign:"+args[6]);return null;
                    case "decorate": {
                        if (throwInDecoration) throw new IllegalStateException("模拟路灯找位失败");
                        var request = (DecorationPlanner.PlacementRequest) args[0];
                        assertSame(decorations, request.out());
                        assertSame(random, request.random());
                        assertSame(inputs.middlePositions(), request.centers());
                        assertEquals(inputs.roadWidth(), request.roadWidth());
                        assertEquals(DecorationPlanner.Mode.ARTIFICIAL, request.mode());
                        events.add("decorate:" + request.segmentIndex() + ":" + request.intervalStation()
                                + ":" + request.lampInterval() + ":" + random.nextInt());
                        return null;
                    }
                    default:throw new AssertionError("未覆盖的世界端口:"+method);
                }
            });
        }
        private static RoadSpan span(List<RoadSegmentPlacement> segments,int i,SpanType type){
            return new RoadSpan(segments.get(i).middlePos(),segments.get(i).middlePos(),type);
        }
        boolean claim(int i){events.add("claim:"+i);return claimed.add(i);}
        ConstructionStationWork work(){return work(state);}
        ConstructionStationWork work(ConstructionSliceState nextState) {
            checkChunk = true;
            return new ConstructionStationWork(inputs, nextState, access, this::claim, claimed::remove,
                    decorations, random, refusals);
        }
        ConstructionSliceState retryState() {
            var retry = new ConstructionSliceState(24, 24, i -> i);
            retry.profile(state.profile().clone());
            return retry;
        }
    }

    @Test
    void exactCompletedBridgeCanBeSharedButDifferentDeckOrFailedOwnerCannot() {
        var owner = new Fixture(0);
        var ledger = new SharedBridgeConstruction();
        var ranges = List.of(new int[]{1, 2});
        var ownerSlice = owner.inputs.slice();
        var candidate = new Fixture(0).inputs.slice();
        var candidateMask = ConstructionSpanMasks.of(candidate.road(), 0);
        assertTrue(ledger.covered(candidate.road(), ranges, candidateMask, candidate.segmentCount(), candidate::segmentIndexAt).isEmpty());
        // 真实施工端口写模板和程序桥。只用落地成功的桥站作为复用证据。
        owner.allowSuccess = true;
        var work = owner.work();
        var built = new BitSet();
        work.recordBuiltBridgeStations(built);
        owner.state.cursor().runAll(work);
        assertTrue(owner.state.completed());
        assertTrue(owner.events.contains("procedural:2"));
        assertTrue(built.get(1) && built.get(2));
        ledger.recordCompleted(ownerSlice.road(), ranges, candidateMask, built);
        assertEquals(BitSet.valueOf(new long[]{6}), ledger.covered(candidate.road(), ranges, candidateMask, candidate.segmentCount(), candidate::segmentIndexAt));
        var source = candidate.road();
        var shiftedY = source.targetY().stream().map(y -> y + 1).toList();
        var raised = new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                source.roadSegmentList(), source.spans(), shiftedY, 3, 4);
        var raisedSlice = new RoadChunkSlice(raised, candidate.chunkPos(), new int[]{1, 2}, null);
        assertTrue(ledger.covered(raised, ranges, candidateMask, raisedSlice.segmentCount(), raisedSlice::segmentIndexAt).isEmpty(),
                "同一平面站位的上层桥不能借下层桥施工");

        // 方向决定长桥的弯曲法线。即使当前短桥拥有同一条弦，也不能把反向规则扩展到长桥。
        var reversed = new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                source.roadSegmentList().reversed(), List.of(), source.targetY().reversed(), 5, 6);
        var reversedMask = ConstructionSpanMasks.of(reversed, 0);
        assertTrue(ledger.covered(reversed, List.of(new int[]{21, 22}), reversedMask, 2, i -> 21 + i).isEmpty());

        var rejected = new Fixture(0);
        rejected.allowSuccess = true;
        rejected.blockTemplate = true;
        var rejectedWork = rejected.work();
        var partial = new BitSet();
        rejectedWork.recordBuiltBridgeStations(partial);
        rejected.state.cursor().runAll(rejectedWork);
        assertFalse(rejected.state.completed());
        assertFalse(partial.get(1));
        assertTrue(partial.get(2));
        // 即使有人误报了整个跨度，已写的第二站也不能充当缺失第一站的证据。
        var incomplete = new SharedBridgeConstruction();
        incomplete.recordCompleted(rejected.inputs.data(), ranges, candidateMask, partial);
        assertTrue(incomplete.covered(candidate.road(), ranges, candidateMask, candidate.segmentCount(), candidate::segmentIndexAt).isEmpty());
    }
}

