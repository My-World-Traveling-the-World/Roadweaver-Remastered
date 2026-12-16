/* 文件职责：通过真实Fabric存储门面检查迟到状态发布与已接纳手绘连接保护。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;

public final class RuntimeConnectionUpdatesGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE)
    public void deletedOriginalDiscardsItsPersistedAttachmentBeforeBackfill(GameTestHelper helper) {
        var level = helper.getLevel();
        var point = helper.absolutePos(BlockPos.ZERO).offset(8000, 0, 5000);
        var original = new StructureConnection(point, point.east(30));
        var effective = new StructureConnection(point, point.east(15));
        var road = road(effective);
        RoadShardStorage.addRoads(level, List.of(road));
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        helper.assertTrue(RoadShardStorage.loadByFingerprint(level, fingerprint) != null, "夹具道路必须实际入库");
        var accepted = new AtomicBoolean();
        var released = new AtomicBoolean();
        var attempt = new RoadGenerationService.GenerationAttempt(effective,
                RoadGenerationService.GenerationOutcome.completed(road));
        RuntimeConnectionUpdates.publish(level, ThreadPoolManager.currentEpoch(), original, attempt,
                route -> accepted.set(true), () -> released.set(true));
        helper.runAfterDelay(4, () -> {
            try {
                helper.assertTrue(released.get(), "迟到结果必须释放调度登记");
                helper.assertTrue(!accepted.get(), "已删除原连接不得启动挂接补建");
                helper.assertTrue(RoadShardStorage.loadByFingerprint(level, fingerprint) == null,
                        "未被接纳的挂接道路必须撤销");
                helper.succeed();
            } finally {
                RoadShardStorage.deleteRoad(level, fingerprint);
            }
        });
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void staleEpochDiscardsItsResultBeforeUpdatingAPlannedConnection(GameTestHelper helper) {
        var level = helper.getLevel();
        var provider = WorldDataProvider.getInstance();
        var point = helper.absolutePos(BlockPos.ZERO).offset(9000, 0, 5000);
        var original = new StructureConnection(point, point.east(15));
        var connections = new ArrayList<>(provider.getStructureConnections(level));
        connections.add(original);
        provider.setStructureConnections(level, connections);
        helper.assertTrue(provider.getStructureConnections(level).stream().anyMatch(connection ->
                PlanningUtils.sameEdge(connection, original) && connection.status() == ConnectionStatus.PLANNED),
                "发布前应有待建连接");
        var road = road(original);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        RoadShardStorage.addRoads(level, List.of(road));
        var accepted = new AtomicBoolean();
        var attempt = new RoadGenerationService.GenerationAttempt(original,
                RoadGenerationService.GenerationOutcome.completed(road));
        // 在发布完成的回调里核对状态，避免后一刻正常的后台续建抢先消费这条待建边。
        RuntimeConnectionUpdates.publish(level, ThreadPoolManager.currentEpoch() - 1, original, attempt,
                route -> accepted.set(true), () -> {
            try {
                helper.assertTrue(!accepted.get(), "旧纪元只能清理结果");
                helper.assertTrue(RoadShardStorage.loadByFingerprint(level, fingerprint) == null, "旧结果不得遗留道路");
                helper.assertTrue(provider.getStructureConnections(level).stream().anyMatch(connection ->
                        PlanningUtils.sameEdge(connection, original) && connection.status() == ConnectionStatus.PLANNED),
                        "旧结果不能覆盖待建状态");
                helper.succeed();
            } finally {
                RoadShardStorage.deleteRoad(level, fingerprint);
                provider.setStructureConnections(level, provider.getStructureConnections(level).stream()
                        .filter(connection -> !PlanningUtils.sameEdge(connection, original)).toList());
            }
        });
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void rejectedDuplicateKeepsTheRoadUsedByACompletedConnection(GameTestHelper helper) {
        var level = helper.getLevel();
        var provider = WorldDataProvider.getInstance();
        var point = helper.absolutePos(BlockPos.ZERO).offset(10000, 0, 5000);
        var completed = new StructureConnection(point, point.east(15), ConnectionStatus.COMPLETED);
        var connections = new ArrayList<>(provider.getStructureConnections(level));
        connections.add(completed);
        provider.setStructureConnections(level, connections);
        var road = road(completed);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        RoadShardStorage.addRoads(level, List.of(road));
        try {
            RuntimeConnectionUpdates.discard(level, new RoadGenerationService.GenerationAttempt(completed,
                    RoadGenerationService.GenerationOutcome.completed(road)));
            helper.assertTrue(RoadShardStorage.loadByFingerprint(level, fingerprint) != null,
                    "另一请求拒绝时保留已完成连接实际使用的道路");
            helper.succeed();
        } finally {
            provider.setStructureConnections(level, provider.getStructureConnections(level).stream()
                    .filter(connection -> !PlanningUtils.sameEdge(connection, completed)).toList());
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
    }

    private static RoadData road(StructureConnection connection) {
        var stations = java.util.stream.IntStream.rangeClosed(0, 15).mapToObj(offset -> {
            var center = connection.from().east(offset);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        return new RoadData(1, 0, List.of(), List.of(), stations, List.of(),
                java.util.Collections.nCopies(stations.size(), connection.from().getY()),
                PlanningUtils.pos2dKey(connection.from()), PlanningUtils.pos2dKey(connection.to()));
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void nestedAttachmentKeepsTheOriginalCancellationIdentity(GameTestHelper helper) {
        var level = helper.getLevel();
        var provider = WorldDataProvider.getInstance();
        var point = helper.absolutePos(BlockPos.ZERO).offset(7000, 0, 5000);
        var original = new StructureConnection(point, point.east(30));
        var attached = new StructureConnection(point, point.east(15));
        var connections = new ArrayList<>(provider.getStructureConnections(level));
        connections.add(original);
        provider.setStructureConnections(level, connections);
        try (var root = ConnectionDeletionService.beginTask(level, original)) {
            helper.assertTrue(ConnectionDeletionService.delete(level, original.from(), original.to())
                    == ConnectionDeletionService.Result.DELETED, "原连接应可撤销");
            try (var nested = ConnectionDeletionService.beginTask(level, attached)) {
                helper.assertTrue(ConnectionDeletionService.shouldAbort(level, attached),
                        "挂接分支必须继承原请求的取消信号");
            }
            helper.assertTrue(ConnectionDeletionService.shouldAbort(level, attached), "内层退出后仍属原请求");
        } finally {
            ConnectionDeletionService.allow(level, original.from(), original.to());
            provider.setStructureConnections(level, provider.getStructureConnections(level).stream()
                    .filter(connection -> !PlanningUtils.sameEdge(connection, original)).toList());
        }
        helper.assertTrue(!ConnectionDeletionService.shouldAbort(level, attached), "请求退出后应释放线程内归属");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void lateResultCannotRecreateAnAbsentConnection(GameTestHelper helper) {
        var point = helper.absolutePos(BlockPos.ZERO).offset(5000, 0, 5000);
        var original = new StructureConnection(point, point.east(30));
        var effective = new StructureConnection(point, point.east(15));
        helper.assertTrue(!RuntimeConnectionUpdates.result(helper.getLevel(), original, effective,
                ConnectionStatus.COMPLETED), "已删除连接不能被迟到结果复活");
        helper.assertTrue(WorldDataProvider.getInstance().getStructureConnections(helper.getLevel()).stream()
                .noneMatch(connection -> PlanningUtils.sameEdge(connection, effective)), "不能加入替代边");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void expectedPreviousStateControlsPublication(GameTestHelper helper) {
        var level = helper.getLevel();
        var provider = WorldDataProvider.getInstance();
        var point = helper.absolutePos(BlockPos.ZERO).offset(6000, 0, 5000);
        var original = new StructureConnection(point, point.east(30), ConnectionStatus.GENERATING);
        var connections = new ArrayList<>(provider.getStructureConnections(level));
        connections.add(original);
        provider.setStructureConnections(level, connections);
        try {
            helper.assertTrue(!RuntimeConnectionUpdates.status(level, original, ConnectionStatus.FAILED,
                    ConnectionStatus.PLANNED), "旧状态不符时不得覆盖");
            helper.assertTrue(RuntimeConnectionUpdates.status(level, original, ConnectionStatus.FAILED,
                    ConnectionStatus.GENERATING), "实际生成状态应可按结果结算");
        } finally {
            provider.setStructureConnections(level, provider.getStructureConnections(level).stream()
                    .filter(connection -> !PlanningUtils.sameEdge(connection, original)).toList());
        }
        helper.succeed();
    }
}
