/* 文件职责：统一管理服务端、维度与地形采样相关缓存的生命周期。 */
package net.shiroha233.roadweaver.runtime;

import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.planning.PlanningBoundsOps;
import net.shiroha233.roadweaver.pathfinding.sampling.SamplerStatics;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.decoration.text.SignTextService;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingStats;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingStats;
import net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLAvailability;
import net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLCoarseHeightBatchSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLRuntime;
import net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLWorldSupport;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileCache;
import net.shiroha233.roadweaver.persistence.RoadSpatialIndex;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;
import net.shiroha233.roadweaver.persistence.files.RoadFileStorage;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.structures.precompute.PendingRoadsideVillageStorage;
import net.shiroha233.roadweaver.structures.precompute.PendingStructureStorage;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry;
import net.shiroha233.roadweaver.structures.registry.RoadsideStructureRegistry;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 统一缓存生命周期管理器。
 */
public final class CacheManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private CacheManager() {}

    /** 预生成期间主要常驻的道路快照与区块施工计划。规划中的结构和搜索工作集另计。 */
    public static long estimatedHeapBytes() {
        return RoadFileStorage.estimatedSnapshotBytes() + RoadWorldgenPlanCache.estimatedHeapBytes();
    }

    /** 预热前跨周目清理；预热获得的同周目区块计划要留到施工。 */
    public static void onServerStarting() {
        RoadWorldgenPlanCache.clearAll();
        // prepareLevels 中的开局预热早于 SERVER_STARTED。保留本轮设备失败和校验结论至停服。
        OpenCLAvailability.reset();
        OpenCLCoarseHeightBatchSampler.clearProgramCache();
        OpenCLWorldSupport.clear();
    }

    /**
     * 服务端启动时初始化缓存状态。
     */
    public static void onServerStarted() {
        RoadsideStructureRegistry.clearCache();
        BridgeTemplateStructureRegistry.clearCache();
        TerrainSamplingStats.reset();
        AccurateSamplingStats.reset();
        TerrainSamplingSessions.clearAll();

        RoadTunnelBuilder.clearAll();
        HugeTreeReservation.clearAll();
        StructureFileStorage.resetSnapshotCache();
        LOGGER.debug("CacheManager: 缓存已初始化");
    }

    /**
     * Chunky 接管时只回收地形结果。前一选区可能还在求坡或等待河流，
     * 世界级采样器、借道关系和正在发布的施工计划要一直有效到卸载。
     */
    public static void onChunkyBegin(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;

        CoarseTerrainTileCache.evictCachedTiles();
        SamplerStatics.evictCachedSamples(level);
        LOGGER.info("RoadWeaver Chunky 独占开始，已回收粗细地形缓存，保留在途采样、规划及施工会话。");
    }

    /**
     * 服务端停止时清理所有缓存。
     */
    public static void onServerStopping(Iterable<ServerLevel> levels) {
        net.shiroha233.roadweaver.route.RouteStorage.flushQueuedWrites();
        ServerLevel overworld = null;
        for (ServerLevel level : levels) {
            if (level != null && Level.OVERWORLD.equals(level.dimension())) {
                overworld = level;
                break;
            }
        }
        if (overworld != null) {
            try {
                SignTextService.flushPersistentFallback(overworld);
            } catch (Exception e) {
                LOGGER.warn("刷新 SignTextService 失败: {}", e.getMessage());
            }
            try {
                RoadShardStorage.flushAll(overworld);
            } catch (Exception e) {
                LOGGER.warn("刷新 RoadShardStorage 失败: {}", e.getMessage());
            }
            try {
                RoadConstructionLedger.flush(overworld);
            } catch (Exception e) {
                LOGGER.warn("刷新道路区块施工账本失败: {}", e.getMessage());
            }
        }

        for (ServerLevel level : levels) {
            net.shiroha233.roadweaver.route.RouteBuildRegistry.onWorldLeave(level);
            net.shiroha233.roadweaver.route.PlayerRoutePriority.clearRuntimeFor(level);
        }
        net.shiroha233.roadweaver.generation.LoadedChunkRoadBackfill.clearRuntime();
        net.shiroha233.roadweaver.pathlogic.construction.BuildFrame.clear();
        net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegionSampler.shutdown();
        RoadShardStorage.shutdown();
        RoadConstructionLedger.clearAll();
        net.shiroha233.roadweaver.compat.GreatWallRoadGuard.resetDiagnostics();
        WorldgenFingerprintService.clearAll();
        RoadWorldgenPlanCache.clearAll();
        RoadTunnelBuilder.clearAll();
        HugeTreeReservation.clearAll();

        RoadsideStructureRegistry.clearCache();
        BridgeTemplateStructureRegistry.clearCache();
        PendingStructureStorage.clearAll();
        PendingRoadsideVillageStorage.clearAll();
        RoadSpatialIndex.clearAllCache();
        PlanningBoundsOps.resetAll();
        SignTextService.clearPending();
        TerrainSamplingStats.reset();
        TerrainSamplingSessions.clearAll();
        SamplerStatics.clearAll();
        PlannedPathCache.clearAll();
        CoarseTerrainTileCache.clearAll();
        StructureFileStorage.resetSnapshotCache();
        OpenCLRuntime.closeAll();
        OpenCLWorldSupport.clear();

        LOGGER.debug("CacheManager: 所有缓存已清理");
    }

    /**
     * 维度卸载时清理该维度关联缓存。
     */
    public static void onDimensionUnload(ServerLevel level) {
        if (level == null) return;

        net.shiroha233.roadweaver.route.RouteBuildRegistry.onWorldLeave(level);
        net.shiroha233.roadweaver.route.PlayerRoutePriority.clearRuntimeFor(level);
        StructureFileStorage.clearForLevel(level);
        TerrainSamplingSessions.clear(level);

        SamplerStatics.clearForLevel(level);
        WorldgenFingerprintService.clear(level);
        PlannedPathCache.clear(level);
        RoadWorldgenPlanCache.clear(level);
        RoadTunnelBuilder.clearForLevel(level);
        HugeTreeReservation.clearForLevel(level);
        if (!Level.OVERWORLD.equals(level.dimension())) return;

        try {
            SignTextService.flushPersistentFallback(level);
        } catch (Exception e) {
            LOGGER.warn("刷新维度 {} 路牌文本失败: {}",
                    level.dimension().location(), e.getMessage());
        }

        try {
            RoadConstructionLedger.close(level);
        } catch (Exception e) {
            LOGGER.warn("关闭维度 {} 道路区块施工账本失败: {}",
                    level.dimension().location(), e.getMessage());
        }

        try {
            RoadShardStorage.closeConnection(level);
        } catch (Exception e) {
            LOGGER.warn("关闭维度 {} 数据库连接失败: {}",
                    level.dimension().location(), e.getMessage());
        }

        RoadSpatialIndex.clearCache(level);
        PendingStructureStorage.clear(level);
        PendingRoadsideVillageStorage.clear(level);
        RoadsideStructureRegistry.clearCache();
        BridgeTemplateStructureRegistry.clearCache();
        SignTextService.onDimensionUnload(level);

        LOGGER.debug("CacheManager: 维度 {} 缓存已清理", level.dimension().location());
    }

    /**
     * 道路数据变更后使对应区块的空间索引缓存失效。
     */
    public static void invalidateRoadCache(ServerLevel level, int chunkX, int chunkZ) {
        RoadSpatialIndex.invalidateChunk(level, chunkX, chunkZ);
    }
}
