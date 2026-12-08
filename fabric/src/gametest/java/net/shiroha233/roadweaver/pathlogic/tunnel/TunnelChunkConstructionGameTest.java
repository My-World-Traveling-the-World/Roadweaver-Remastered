/* 文件职责：经真实区块施工入口验证邻块断面、写入归属和加载等待后的续建。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;

public final class TunnelChunkConstructionGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void shellOnlyNeighborBuildsInEitherOrderAndRebuildKeepsItsPavement(GameTestHelper helper) {
        for (boolean reverse : List.of(false, true)) {
            var site = prepare(helper, reverse ? -62336 : -62272, 12, SpanType.TUNNEL);
            try {
                var order = reverse ? List.of(site.neighbor(), site.owner()) : List.of(site.owner(), site.neighbor());
                var untouched = snapshot(helper.getLevel(), site, order.get(1));
                build(helper, site, order.getFirst());
                assertSnapshot(helper, untouched, "当前块不得提前改变邻块断面");
                build(helper, site, order.get(1));
                var wall = site.origin().offset(4, 1, 4);
                helper.assertTrue(helper.getLevel().getBlockState(wall).is(Blocks.STONE_BRICKS),
                        "只有洞壁进入的邻块也必须实际铺出衬砌 " + wall);
                var floor = site.origin().south(4).below();
                helper.assertTrue(helper.getLevel().getBlockState(floor).is(Blocks.STONE_BRICKS), "中心铺面须保留");
                helper.assertTrue(helper.getLevel().isEmptyBlock(site.origin().south(4).above()), "完整洞内净空须贯通");
                var completed = snapshot(helper.getLevel(), site, null);
                for (var chunk : order) build(helper, site, chunk);
                assertSnapshot(helper, completed, "重复执行不得改掉已交付铺面和洞壳");
            } finally {
                cleanup(helper.getLevel(), site);
            }
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void explicitTunnelJunctionClearsItsNeighborInteriorWithoutATunnelSpan(GameTestHelper helper) {
        var site = prepare(helper, -62400, 13, SpanType.TUNNEL_JUNCTION);
        try {
            build(helper, site, site.neighbor());
            var crossing = site.origin().offset(3, 1, 4);
            helper.assertTrue(helper.getLevel().isEmptyBlock(crossing), "显式洞内路口的邻块通行列须真实挖开");
            build(helper, site, site.owner());
            helper.assertTrue(RoadConstructionLedger.isComplete(helper.getLevel(), site.neighbor(), site.fingerprint()),
                    "邻块只完成自己的洞内路口体积后才能记完工");
        } finally {
            cleanup(helper.getLevel(), site);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void ordinaryRoadWidthAlsoBuildsByItsActualChunkColumns(GameTestHelper helper) {
        var site = prepare(helper, -62464, 15, null);
        try {
            var ownerBefore = snapshot(helper.getLevel(), site, site.owner());
            build(helper, site, site.neighbor());
            assertSnapshot(helper, ownerBefore, "普通路侧列施工不得跨块替中心铺路");
            helper.assertTrue(helper.getLevel().getBlockState(site.origin().east().south(4).below()).is(Blocks.STONE_BRICKS),
                    "中心在别块的普通路幅也须实际落块");
            build(helper, site, site.owner());
            helper.assertTrue(helper.getLevel().getBlockState(site.origin().south(4).below()).is(Blocks.STONE_BRICKS),
                    "随后中心块仍按同一定稿高度落块");
        } finally {
            cleanup(helper.getLevel(), site);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void unavailableNeighborDefersWithoutSettlingAndBuildsAfterItBecomesReadable(GameTestHelper helper) {
        var site = prepare(helper, -62528, 12, SpanType.TUNNEL);
        var ready = new AtomicBoolean(false);
        try {
            var untouched = snapshot(helper.getLevel(), site, null);
            var restricted = scopedWorld(helper, site.owner(), site.neighbor(), ready);
            helper.assertTrue(!PathFeature.placeChunk(restricted, helper.getLevel(), site.owner(), RandomSource.create(309)),
                    "缺邻列的施工应等待");
            helper.assertTrue(!RoadConstructionLedger.isSettled(helper.getLevel(), site.owner(), site.fingerprint()),
                    "临时缺块不能落成完工、保护缺口或永久放弃");
            assertSnapshot(helper, untouched, "缺依赖时不能先挖开未封护断面");
            ready.set(true);
            helper.assertTrue(PathFeature.placeChunk(restricted, helper.getLevel(), site.owner(), RandomSource.create(309)),
                    "相同正式入口在依赖就绪后须可重新施工");
            build(helper, site, site.neighbor());
            helper.assertTrue(RoadConstructionLedger.isComplete(helper.getLevel(), site.owner(), site.fingerprint())
                            && RoadConstructionLedger.isComplete(helper.getLevel(), site.neighbor(), site.fingerprint()),
                    "就绪重放后两块分别完成自己的体积");
        } finally {
            cleanup(helper.getLevel(), site);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void protectedNeighborWallKeepsItsBlockAndLaterSafeSectionsStillBuild(GameTestHelper helper) {
        var site = prepare(helper, -62592, 13, SpanType.TUNNEL);
        var protectedBlock = site.origin().offset(4, 1, 3);
        helper.getLevel().setBlock(protectedBlock, Blocks.BEDROCK.defaultBlockState(), 2);
        try {
            build(helper, site, site.neighbor());
            build(helper, site, site.owner());
            helper.assertTrue(helper.getLevel().getBlockState(protectedBlock).is(Blocks.BEDROCK), "受保护墙格不得修改");
            helper.assertTrue(helper.getLevel().getBlockState(site.origin().offset(4, 1, 6)).is(Blocks.STONE_BRICKS),
                    "后续安全邻块洞壁仍须继续施工");
            var stored = RoadShardStorage.loadByFingerprint(helper.getLevel(), site.fingerprint());
            // 旧版逐格保留洞壁外的保护块，只有真正占用通道的阻挡才登记断路。
            helper.assertTrue(stored != null && !stored.hasProtectedGap(), "洞壁外保护块须原位保留并维持通道完整");
            helper.assertTrue(RoadConstructionLedger.isComplete(helper.getLevel(), site.owner(), site.fingerprint())
                            && RoadConstructionLedger.isComplete(helper.getLevel(), site.neighbor(), site.fingerprint()),
                    "外壁保留保护块后两块仍须完成各自施工");
        } finally {
            cleanup(helper.getLevel(), site);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void protectedNeighborPassageRecordsItsGapAndBuildsTheRemainingSections(GameTestHelper helper) {
        var site = prepare(helper, -62656, 13, SpanType.TUNNEL);
        var protectedBlock = site.origin().offset(3, 1, 3);
        helper.getLevel().setBlock(protectedBlock, Blocks.BEDROCK.defaultBlockState(), 2);
        try {
            build(helper, site, site.neighbor());
            build(helper, site, site.owner());
            helper.assertTrue(helper.getLevel().getBlockState(protectedBlock).is(Blocks.BEDROCK), "通道内的保护块须保留");
            var stored = RoadShardStorage.loadByFingerprint(helper.getLevel(), site.fingerprint());
            helper.assertTrue(stored != null && stored.spans().stream().anyMatch(span ->
                            span.type() == SpanType.PROTECTED_GAP && span.start().equals(site.origin().south(3))
                                    && span.end().equals(site.origin().south(3))),
                    "邻块通道内的真实阻挡须准确登记受影响站的缺口");
            helper.assertTrue(stored.targetY().equals(site.road().targetY())
                            && stored.roadSegmentList().equals(site.road().roadSegmentList()),
                    "施工拒建保留定稿路线及高度");
            helper.assertTrue(helper.getLevel().getBlockState(site.origin().offset(4, 1, 6)).is(Blocks.STONE_BRICKS)
                            && helper.getLevel().getBlockState(site.origin().south(6).below()).is(Blocks.STONE_BRICKS)
                            && helper.getLevel().isEmptyBlock(site.origin().south(6).above()),
                    "缺口之外的洞壁、铺面和净空须继续交付");
        } finally {
            cleanup(helper.getLevel(), site);
        }
        helper.succeed();
    }

    private record Site(RoadData road, long fingerprint, BlockPos origin, ChunkPos owner, ChunkPos neighbor,
                        boolean signs) {}

    private static Site prepare(GameTestHelper helper, int offset, int localX, SpanType type) {
        var level = helper.getLevel();
        var owner = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(offset, 0, 62720));
        var origin = new BlockPos(owner.getMinBlockX() + localX, level.getSeaLevel() + 80, owner.getMinBlockZ() + 4);
        for (int x = owner.x - 1; x <= owner.x + 2; x++) for (int z = owner.z - 1; z <= owner.z + 1; z++) level.getChunk(x, z);
        for (var pos : BlockPos.betweenClosed(origin.offset(-8, -4, -4), origin.offset(12, 18, 12))) {
            level.setBlock(pos, (type != null || pos.getY() < origin.getY() ? Blocks.STONE : Blocks.AIR).defaultBlockState(), 2);
        }
        var centers = IntStream.range(0, 9).mapToObj(origin::south).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p,
                IntStream.rangeClosed(-2, 2).mapToObj(dx -> p.offset(dx, 0, 0).atY(0)).toList())).toList();
        var spans = type == null ? List.<RoadSpan>of() : List.of(new RoadSpan(centers.getFirst(), centers.getLast(), type));
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                spans, centers.stream().map(BlockPos::getY).toList(), -offset * 2L, -offset * 2L + 1);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        boolean signs = ConfigService.get().roadAppearance().roadSignsEnabled();
        ConfigService.get().roadAppearance().setRoadSignsEnabled(false);
        var chunks = RoadShardStorage.addRoads(level, List.of(road));
        for (long key : chunks) for (var stored : RoadShardStorage.queryChunk(level, new ChunkPos(key))) {
            if (RoadShardStorage.computeFingerprint(stored) == fingerprint && type != null) {
                TunnelStationRoles.prepare(level, stored, (x, z, roof) -> false);
            }
        }
        return new Site(road, fingerprint, origin, owner, new ChunkPos(owner.x + 1, owner.z), signs);
    }

    private static void build(GameTestHelper helper, Site site, ChunkPos chunk) {
        var world = scopedWorld(helper, chunk, null, new AtomicBoolean(true));
        PathFeature.placeChunk(world, helper.getLevel(), chunk, RandomSource.create(309));
    }

    private static WorldGenLevel scopedWorld(GameTestHelper helper, ChunkPos chunk, ChunkPos missing, AtomicBoolean ready) {
        var level = helper.getLevel();
        return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> {
                    if (method.getName().equals("hasChunk") && missing != null && !ready.get()
                            && (int) args[0] == missing.x && (int) args[1] == missing.z) return false;
                    if (args != null && args.length > 0 && args[0] instanceof BlockPos position) {
                        if (method.getName().equals("setBlock") || method.getName().equals("removeBlock")
                                || method.getName().equals("destroyBlock")) {
                            helper.assertTrue(ConstructionChunkBounds.contains(chunk, position),
                                    "真实施工写入越过当前块 " + chunk + " pos=" + position);
                        }
                        if (missing != null && !ready.get() && new ChunkPos(position).equals(missing)) {
                            throw new AssertionError("读取缺块之前必须先交回等待 " + position);
                        }
                    }
                    if (missing != null && !ready.get() && method.getName().equals("getHeight")
                            && args.length == 3 && args[1] instanceof Integer x && args[2] instanceof Integer z
                            && x >> 4 == missing.x && z >> 4 == missing.z) {
                        throw new AssertionError("不得为施工读取缺块高度");
                    }
                    try {
                        return method.invoke(level, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static Map<BlockPos, BlockState> snapshot(ServerLevel level, Site site, ChunkPos chunk) {
        var result = new LinkedHashMap<BlockPos, BlockState>();
        for (var pos : BlockPos.betweenClosed(site.origin().offset(-8, -1, -2), site.origin().offset(9, 10, 10))) {
            if (ConstructionChunkBounds.contains(chunk, pos)) result.put(pos.immutable(), level.getBlockState(pos));
        }
        return result;
    }

    private static void assertSnapshot(GameTestHelper helper, Map<BlockPos, BlockState> expected, String message) {
        for (var entry : expected.entrySet()) helper.assertTrue(helper.getLevel().getBlockState(entry.getKey()).equals(entry.getValue()),
                message + " " + entry.getKey());
    }

    private static void cleanup(ServerLevel level, Site site) {
        ConfigService.get().roadAppearance().setRoadSignsEnabled(site.signs());
        RoadShardStorage.deleteRoad(level, site.fingerprint());
    }
}
