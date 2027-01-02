/* 文件职责：注册 Fabric 服务端生命周期与 Tick 钩子。 */
package net.shiroha233.roadweaver.planning.fabric;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Unit;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.shiroha233.roadweaver.config.structure.StructureDiscoveryService;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.decoration.text.SignTextService;
import net.shiroha233.roadweaver.generation.LoadedChunkRoadBackfill;
import net.shiroha233.roadweaver.generation.IdleRoadGenerationService;
import net.shiroha233.roadweaver.planning.PlanningBoundsOps;
import net.shiroha233.roadweaver.generation.RoadTaskExecutor;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.generation.DeferredInitialRoadConstructionService;
import net.shiroha233.roadweaver.generation.RoadGenerationService;
import net.shiroha233.roadweaver.map.search.MapStructureSearchService;
import net.shiroha233.roadweaver.network.fabric.MapNetworkFabric;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.route.RouteChunkPreloader;
import net.shiroha233.roadweaver.runtime.CacheManager;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.NonBlockingChunkFutureAccess;
import net.shiroha233.roadweaver.runtime.RuntimePlayerActivity;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ServerTickStallProbe;

/**
 * Fabric 服务端规划钩子
 */
public final class ServerPlanningHooks {
    private ServerPlanningHooks() {}

    private static int tick;
    private static ServerTickStallProbe tickProbe;

    private static final TicketType<Unit> ROUTE_PRELOAD_TICKET =
            TicketType.create("roadweaver_route_preload", (left, right) -> 0);

    private static RouteChunkPreloader.ChunkRequest requestHandDrawnChunk(ServerLevel level, ChunkPos pos) {
        var source = level.getChunkSource();
        // 公共 getChunkFuture 在服务端线程会等待；复用已有 Mixin 端口直接提交请求。
        if (!(source instanceof NonBlockingChunkFutureAccess nonBlocking)) {
            throw new IllegalStateException("Nonblocking ServerChunkCache port unavailable");
        }
        source.addRegionTicket(ROUTE_PRELOAD_TICKET, pos, 0, Unit.INSTANCE);
        Runnable release = () -> source.removeRegionTicket(ROUTE_PRELOAD_TICKET, pos, 0, Unit.INSTANCE);
        try {
            return new RouteChunkPreloader.ChunkRequest(nonBlocking.roadweaver$invokeGetChunkFutureMainThread(
                    pos.x, pos.z, ChunkStatus.FULL, true), release);
        } catch (RuntimeException | LinkageError failure) {
            release.run();
            throw failure;
        }
    }

    /** 记录本次Chunky独占是否已释放可重建缓存，独占结束后复位。 */
    private static boolean chunkyCacheReleased;

    public static void register() {
        StreamsReflowingCompat.installPrewarmLimit(RuntimeLoadPolicy::streamsPrewarmLimit);
        // 只有手绘路线走这个主动加载端口，延迟施工保持只消费已加载区块。
        RouteChunkPreloader.installChunkRequester(ServerPlanningHooks::requestHandDrawnChunk);
        // 玩家和预生成均可唤醒待施工区块；实际施工仍交给服务端 Tick 的预算。
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk) ->
                DeferredInitialRoadConstructionService.onChunkLoaded(level, chunk.getPos().toLong()));

        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            RoadLifecycle.beginStarting();
            StreamsReflowingCompat.clearPrewarmState();
            MapNetworkFabric.clearRuntime();
            MapStructureSearchService.clearRuntime();
            // 先清上一周目的区块计划和队列，保留本轮进世界前已经准备的结果。
            CacheManager.onServerStarting();
            DeferredInitialRoadConstructionService.clearAll();
            RoadGenerationService.onServerStarting();
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            tickProbe = new ServerTickStallProbe();
            RoadLifecycle.onServerStarted();
            CacheManager.onServerStarted();
            ThreadPoolManager.onServerStarted(server);
            RuntimePlayerActivity.reset();
            SignTextService.clearPending();
            IdleRoadGenerationService.onServerStarted();

            ServerLevel level = server.getLevel(net.minecraft.world.level.Level.OVERWORLD);
            if (level == null) return;

            StructureDiscoveryService.discoverFromLevel(level);
            RoadGenerationService.recoverInterrupted(level);
            // 服务端重载时也要重建手绘路线意图，不能依赖客户端 JOIN 回调。
            net.shiroha233.roadweaver.route.RouteBuildService.rebuildRegistryFromStorage(level, java.util.List.of());
            // 与存档里的未完工区块取并集，保留本轮预热已进入队列的区块。
            DeferredInitialRoadConstructionService.recover(level);
            // 开局状态由prepareLevels混入入口管理，此处重置会抹除待交付路径和精确结构快照。

        });

        ServerTickEvents.START_SERVER_TICK.register(server -> {
            if (tickProbe != null) tickProbe.beginTick();
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            RuntimePlayerActivity.observe(server);
            RuntimeLoadPolicy.tickGameplayPolicy();
            // 在推进道路调度前清理失去外部任务支撑的Chunky独占标志。
            RuntimeLoadPolicy.watchChunkyExclusiveLeak();
            ServerLevel overworld = server.getLevel(Level.OVERWORLD);
            if (overworld != null) MapNetworkFabric.flushConstructionGapChanges(overworld);
            // 等待河流和长城时保持预热可运行，避免闲时任务抢先写出首条连接。
            if (InitialGenManager.waitingForStartup()) return;
            boolean pauseOverworldRuntime = overworld != null
                    && overworld.players().isEmpty()
                    && !InitialGenManager.isActive()
                    && !RuntimeLoadPolicy.isChunkyActive();
            RoadPlanningReadinessIndex.setRuntimePausedForDimension(pauseOverworldRuntime);
            RoadGenerationService.setRuntimePausedForDimension(overworld, pauseOverworldRuntime);
            IdleRoadGenerationService.setRuntimePausedForDimension(pauseOverworldRuntime);
            StreamsReflowingCompat.setPrewarmPausedForDimension(pauseOverworldRuntime);
            if (overworld != null) {
                try {
                    if ((tick++ % 1200) == 0) {
                        for (ServerPlayer player : overworld.players()) {
                            SignTextService.onChunkReady(overworld, player.chunkPosition());
                            if (!RuntimeLoadPolicy.isChunkyActive()) {
                                LoadedChunkRoadBackfill.placeLoadedPlayerChunks(player, 8);
                            }
                            IdleRoadGenerationService.tickPlayer(player);
                        }
                    }
                    IdleRoadGenerationService.tick(overworld);
                    // 延迟队列每十刻优先一次，其他刻和本刻余额留给手绘，避免长期持票占满所有额度。
                    DeferredInitialRoadConstructionService.tick(overworld);
                    RoadTaskExecutor.tick(overworld);
                } finally {
                    DeferredInitialRoadConstructionService.finishTick(overworld);
                }
                SignTextService.tick(overworld);
                // 独占开始时释放一次可重建缓存。
                boolean chunkyNow = RuntimeLoadPolicy.isChunkyRunning();
                if (chunkyNow && !chunkyCacheReleased) {
                    chunkyCacheReleased = true;
                    RuntimeLoadPolicy.onChunkyOwnershipStarted(overworld);
                } else if (!chunkyNow) {
                    chunkyCacheReleased = false;
                }
                // 新增及手动道路围绕自身连接做有界协调；整档几何重整曾在登录后占住集成服线程，影响大路网交互。

                // 历史路网维护由显式离线维护入口处理。

            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (tickProbe != null) tickProbe.endTick();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (tickProbe != null) {
                tickProbe.close();
                tickProbe = null;
            }
            tick = 0;
            chunkyCacheReleased = false;
            RoadLifecycle.beginStopping();
            ThreadPoolManager.onServerStopping();
            // 等待只属于当前服务端，退出后不再消费旧河流或长城的迟到完成。
            net.shiroha233.roadweaver.compat.RoadStartupGate.cancelPending();
            // 服务端关停前释放手绘预加载票据，迟到 Future 不再持有施工状态。
            net.shiroha233.roadweaver.route.RouteBuildService.clearPreloadState(server.overworld());
            StreamsReflowingCompat.clearPrewarmState();
            MapNetworkFabric.clearRuntime();
            MapStructureSearchService.clearRuntime();
            RoadGenerationService.onServerStopping();
            RoadPlanningReadinessIndex.clearRuntime();
            PlanningBoundsOps.resetAll();
            RuntimePlayerActivity.reset();
            // 关停时复位开局静态状态，下次世界启动可重新进入。
            net.shiroha233.roadweaver.generation.InitialGenManager.resetForServerStop();
            CacheManager.onServerStopping(server.getAllLevels());
            SignTextService.clearPending();
            DeferredInitialRoadConstructionService.clearAll();
        });

        ServerWorldEvents.UNLOAD.register((server, level) -> {
            // 世界卸载时不能留下持有该区块源的手绘加载任务。
            net.shiroha233.roadweaver.route.RouteBuildService.clearPreloadState(level);
            DeferredInitialRoadConstructionService.clear(level);
            CacheManager.onDimensionUnload(level);
        });
    }
}
