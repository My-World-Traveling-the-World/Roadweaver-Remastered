/* 文件职责：验收同批未落盘主路的多接点比选、发布依赖和实块半格通行。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.gametest.RoadWalkability;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

public final class InitialAttachmentGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void fartherAnchorOnAnUnpublishedDonorIsPersistedAndWalkable(GameTestHelper helper) {
        var level = helper.getLevel();
        var a = helper.absolutePos(BlockPos.ZERO).offset(24096, 0, -24096).atY(level.getSeaLevel() + 48);
        var b = a.east(96);
        var c = a.offset(32, 10, 12);
        var donor = road(IntStream.rangeClosed(0, 96).mapToObj(a::east).toList(),
                IntStream.rangeClosed(0, 96).map(i -> a.getY()).toArray(), a, b);
        long donorFingerprint = RoadShardStorage.computeFingerprint(donor);
        helper.assertTrue(RoadShardStorage.loadByFingerprint(level, donorFingerprint) == null,
                "候选比选前主路尚未落盘");
        var original = new StructureConnection(c.atY(0), b.atY(0), ConnectionStatus.PLANNED);
        var options = InitialNetworkAttachment.candidates(original, List.of(donor), Set.of(), 128);
        helper.assertTrue(options.size() >= 2 && options.stream().allMatch(option -> option.savedDonor() == 0),
                "同批主路必须提供多个未落盘接点");
        var drafts = new HashMap<PlannedPathKey, InitialGenManager.GenResult>();
        for (var option : options) {
            var key = PlannedPathKey.of(option.branch());
            var centers = new ArrayList<BlockPos>();
            int direction = Integer.signum(option.anchor().getX() - c.getX());
            for (int x = c.getX(); x != option.anchor().getX(); x += direction) {
                centers.add(new BlockPos(x, c.getY(), c.getZ()));
            }
            for (int z = c.getZ(); z >= option.anchor().getZ(); z--) {
                centers.add(new BlockPos(option.anchor().getX(), c.getY(), z));
            }
            int size = centers.size();
            int[] preferred = new int[size], lower = new int[size], upper = new int[size];
            Arrays.fill(lower, a.getY());
            Arrays.fill(upper, c.getY());
            for (int i = 0; i < size; i++) preferred[i] = c.getY() - Math.round(10F * i / (size - 1));
            lower[0] = upper[0] = c.getY();
            // 接口附近留三站同高，半砖过渡只放在支路独有列。
            for (int i = size - 3; i < size; i++) lower[i] = upper[i] = a.getY();
            var profile = ProfileFeasibility.project(preferred, lower, upper, 1, 1);
            var branch = profile.isPresent() ? road(centers, profile.get(), c, option.anchor()) : null;
            drafts.put(key, new InitialGenManager.GenResult(key, option.branch(), branch == null
                    ? RoadGenerationService.InitialTaskResult.FAILED : RoadGenerationService.InitialTaskResult.COMPLETED, branch));
        }
        helper.assertTrue(drafts.get(PlannedPathKey.of(options.getFirst().branch())).road() == null,
                "最近接点的距离须确实不足以按普通半格坡接入");
        var selected = InitialNetworkAttachment.selectCandidates(options, drafts, Map.of());
        var attachment = selected.get(PlannedPathKey.of(original));
        helper.assertTrue(attachment != null && attachment != options.getFirst(), "最近接点失败后应选中稍远接点");
        helper.assertTrue(c.distSqr(attachment.anchor()) > c.distSqr(options.getFirst().anchor()), "采纳接点须确实比最近接点更远");
        var branch = drafts.get(PlannedPathKey.of(attachment.branch())).road();
        var finalized = List.of(donor, branch);
        helper.assertTrue(finalized.stream().allMatch(road -> RoadDataValidator.validateFinalRoad(road).valid()),
                "两条定稿的整路幅几何必须通过终验");
        helper.assertTrue(InitialNetworkAttachment.rejectUnconnected(finalized, List.of(attachment), id -> null).isEmpty(),
                "发布前两路必须在同高全幅接通");
        helper.assertTrue(!InitialNetworkAttachment.rejectUnconnected(List.of(branch), List.of(attachment), id -> null).isEmpty(),
                "主路未交付时支路不可独立发布");
        prepareGround(level, finalized);
        long branchFingerprint = RoadShardStorage.computeFingerprint(branch);
        try {
            var chunks = RoadShardStorage.addRoads(level, finalized);
            helper.assertTrue(!chunks.isEmpty() && RoadShardStorage.loadByFingerprint(level, branchFingerprint) != null,
                    "同批两条路均须落盘并提交区块任务");
            for (long key : chunks) {
                var chunk = new ChunkPos(key);
                level.getChunk(chunk.x, chunk.z);
                PathFeature.replayLoadedChunk(level, chunk, 41);
            }
            for (var published : finalized) {
                long fingerprint = RoadShardStorage.computeFingerprint(published);
                for (var station : published.roadSegmentList()) for (var column : station.positions()) {
                    helper.assertTrue(RoadConstructionLedger.isComplete(level, new ChunkPos(column), fingerprint),
                            "借道支路和主路的施工台账必须完成 " + column);
                }
            }
            var walk = RoadWalkability.walk(level, finalized, c, b);
            helper.assertTrue(walk.reached(), "须沿实际半格铺面从 C 经接点走到 B " + walk);
        } finally {
            RoadShardStorage.deleteRoad(level, branchFingerprint);
            RoadShardStorage.deleteRoad(level, donorFingerprint);
        }
        helper.succeed();
    }

    private static RoadData road(List<BlockPos> centers, int[] profile, BlockPos from, BlockPos to) {
        return new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), PathPostProcessor.rasterizeStations(centers, 3),
                List.of(), Arrays.stream(profile).boxed().toList(), PlanningUtils.pos2dKey(from), PlanningUtils.pos2dKey(to));
    }

    private static void prepareGround(ServerLevel level, List<RoadData> roads) {
        var heights = new HashMap<BlockPos, Integer>();
        int lowest = roads.stream().flatMap(road -> road.targetY().stream()).mapToInt(Integer::intValue).min().orElseThrow();
        for (var road : roads) for (int i = 0; i < road.roadSegmentList().size(); i++) {
            for (var column : road.roadSegmentList().get(i).positions()) {
                heights.merge(column.atY(0), road.targetY().get(i), Math::max);
            }
        }
        for (var entry : heights.entrySet()) {
            var column = entry.getKey();
            level.getChunk(column.getX() >> 4, column.getZ() >> 4);
            for (int y = lowest - 4; y < entry.getValue(); y++) level.setBlock(column.atY(y), Blocks.STONE.defaultBlockState(), 2);
            for (int y = entry.getValue(); y <= entry.getValue() + 5; y++) level.setBlock(column.atY(y), Blocks.AIR.defaultBlockState(), 2);
        }
    }

}
