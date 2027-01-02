/* 文件职责：RoadWeaver 模组主类（Fabric）：注册入口，把平台实现挂到 common 的契约上。 */
package net.shiroha233.roadweaver;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.shiroha233.roadweaver.command.MapAccessCommand;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.features.config.RoadFeatureRegistry;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.network.fabric.MapNetworkFabric;
import net.shiroha233.roadweaver.pathlogic.junction.StoredRoadJunctionCoordinator;
import net.shiroha233.roadweaver.persistence.attachments.WorldDataAttachment;
import net.shiroha233.roadweaver.planning.fabric.ServerPlanningHooks;
import net.shiroha233.roadweaver.runtime.CacheManager;
import net.shiroha233.roadweaver.structures.fabric.StructureRegistryFabric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.api.RoadWeaverApi;
import net.shiroha233.roadweaver.apiimpl.ApiBackendImpl;
import net.shiroha233.roadweaver.apiimpl.LoadSignalBridge;
import java.util.function.LongSupplier;

/**
 * RoadWeaver 模组主类 (Fabric)
 */
public class RoadWeaver implements ModInitializer {
    public static final String MOD_ID = RoadConstants.MOD_ID;
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info("【初始化云游四海道路模组】 " + "Initializing RoadWeaver (Fabric)...");

        // 把实现注入 roadweaver-api 契约模块。必须**尽可能早**：
        // 外部 mod 在各自 onInitialize 里调 PlanningLifecycleApi.addListener 注册回调，
        // 若本行晚于它们的注册时机，backend 仍是 null，注册会返回 false。
        // fabric.mod.json 的 depends 保证 roadweaver_api 先于本 mod 加载。
        RoadWeaverApi.installBackend(ApiBackendImpl.INSTANCE);
        FabricLoader.getInstance().getObjectShare().put(MOD_ID + ":heap_bytes_v1",
                (LongSupplier) CacheManager::estimatedHeapBytes);
        // 单次接驳会同时改写主次路，等本批提交结束再向地图发布各路的最终版本。
        StoredRoadJunctionCoordinator.setCommitListener(MapPatchService::publishRoads);
        net.shiroha233.roadweaver.worldgen.road.RoadPreviewProvider.register();
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % 5 == 0) {
                net.shiroha233.roadweaver.worldgen.road.RoadStepAdvancements.tick(server.overworld());
            }
        });
        net.shiroha233.roadweaver.map.RoadOverlayProvider.register();
        LOGGER.info("【道路公共接口状态】 " + "RoadWeaver api: {}", RoadWeaverApi.describe());

        // 跨 mod 信号注册表的解析结果：进入世界（集成/专用服务端启动完成）后再打一行。
        // 记录当前运行期 API 接线状态，便于判断关联模组是否已注册。
        ServerLifecycleEvents.SERVER_STARTED.register(server ->
                LOGGER.info("【服务端跨模组负载信号接入状态】 " + "RoadWeaver {}", LoadSignalBridge.describeResolution()));

        WorldDataAttachment.registerWorldDataAttachment();

        ConfigService.load();
        LOGGER.info("【道路配置加载完成】 " + "Configuration loaded");

        StructureRegistryFabric.register();
        LOGGER.info("【道路结构类型注册完成】 " + "Structure types registered");

        RoadFeatureRegistry.register();
        net.shiroha233.roadweaver.generation.DeferredInitialRoadConstructionService.registerListeners();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                MapAccessCommand.register(dispatcher));

        MapNetworkFabric.registerServerReceivers();

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            MapNetworkFabric.syncMapAccess(handler.player);
            MapNetworkFabric.syncMapWorld(handler.player);
        });

        ServerPlanningHooks.register();
    }
}
