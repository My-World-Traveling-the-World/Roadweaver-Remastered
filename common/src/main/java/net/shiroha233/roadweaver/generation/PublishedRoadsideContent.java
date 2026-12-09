/* 文件职责：在道路与连接状态正式接纳后预计算沿路内容。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.structures.precompute.RoadsideStructurePrecomputer;
import net.shiroha233.roadweaver.structures.precompute.RoadsideVillagePrecomputer;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 失败的候选没有沿路待办，已接纳道路的可选内容失败不撤销道路。 */
public final class PublishedRoadsideContent {
    private PublishedRoadsideContent() {}
    /** 只对实际入库的最终道路生成沿路内容，候选回退和淘汰阶段保持只读。 */
    public static void prepare(ServerLevel level, RoadData road) {
        var cache = new TerrainSamplingCache();
        try {
            WorldgenAvoidance.markRoadCorridorPrepared(road.roadSegmentList());
            RandomSource random = RandomSource.create(level.getSeed()
                    ^ RoadShardStorage.computeFingerprint(road));
            long roadsideStructuresStartedAt = System.nanoTime();
            RoadsideStructurePrecomputer.precomputeStructures(level, road.roadSegmentList(), road.spans(),
                    road.width(), cache, null, random, road.targetY());
            DetailedRoadGenerationStats.recordRoadsideStructure(System.nanoTime() - roadsideStructuresStartedAt);
            long roadsideVillagesStartedAt = System.nanoTime();
            RoadsideVillagePrecomputer.precomputeVillages(level, road.roadSegmentList(), road.spans(),
                    road.width(), cache, null, random, road.targetY());
            DetailedRoadGenerationStats.recordRoadsideVillage(System.nanoTime() - roadsideVillagesStartedAt);
        } catch (RuntimeException roadsideFailure) {
            TaskFailures.rethrowIfCancelledOrFatal(roadsideFailure);
            InitialGenManager.LOGGER.error("【道路已处理，失败的沿路内容已跳过】 " + "RoadWeaver finalized initial road but skipped failed roadside content owners={} -> {}",
                    road.ownerA2dKey(), road.ownerB2dKey(), roadsideFailure);
        } finally {
            cache.clear();
        }
    }

}
