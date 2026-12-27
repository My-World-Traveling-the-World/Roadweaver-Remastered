/* 文件职责：接线 Fabric 服务端道路初始化，并按需观测完整 Tick 调用耗时。 */
package net.shiroha233.roadweaver.mixin.fabric;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.progress.ChunkProgressListener;
import net.minecraft.server.MinecraftServer;
import net.shiroha233.roadweaver.compat.GreatWallPrewarmCompat;
import net.shiroha233.roadweaver.compat.RoadStartupGate;
import net.shiroha233.roadweaver.compat.RoadRiverStartupProbe;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.runtime.ServerTickTimingStats;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.BooleanSupplier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 服务端生命周期Mixin负责道路启动和关闭接线，不能与纯世界算法职责混淆。 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver");
    @Unique private final ServerTickTimingStats roadweaver$serverTickTimings = ServerTickTimingStats.createIfEnabled();

    @WrapOperation(method = "runServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;tickServer(Ljava/util/function/BooleanSupplier;)V"),
            require = 1, allow = 1)
    private void roadweaver$measureCompleteTick(MinecraftServer server, BooleanSupplier hasTimeLeft,
            Operation<Void> original) {
        if (roadweaver$serverTickTimings == null) {
            original.call(server, hasTimeLeft);
            return;
        }
        // 在调用外侧收尾，Fabric 的全部 END 回调和单人服覆盖方法均已同步结束。
        roadweaver$serverTickTimings.measureTick(() -> original.call(server, hasTimeLeft));
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void roadweaver$flushCompleteTickTimings(CallbackInfo ci) {
        if (roadweaver$serverTickTimings != null) roadweaver$serverTickTimings.flush();
    }

    @Inject(method = "prepareLevels", at = @At("HEAD"))
    private void roadweaver$preloadBeforePrepareLevels(ChunkProgressListener listener, CallbackInfo ci) {
        MinecraftServer server = (MinecraftServer)(Object)this;
        ServerLevel level = server.overworld();
        if (level == null) return;
        RoadShardStorage.preload(level);
        RoadConstructionLedger.preload(level);
        if (InitialGenManager.shouldRunInitialGeneration(level)) {
            // API 的就绪是前置条件，不能用 Mixin 的优先级或“没装长城”推断河流已完成。
            boolean riversInstalled = net.fabricmc.loader.api.FabricLoader.getInstance()
                    .isModLoaded("streamsreflowing");
            var prerequisites = RoadStartupGate.await(
                    RoadRiverStartupProbe.forWorld(level, riversInstalled),
                    GreatWallPrewarmCompat::isPrewarmComplete,
                    () -> GreatWallPrewarmCompat.awaitPrewarmForInitialGeneration(level));
            if (prerequisites.isDone() && !prerequisites.isCompletedExceptionally()) {
                LOGGER.info("【河流已就绪且长城就绪或缺席，开始初始道路生成】 " + "ROAD_INITIAL_GEN_START path=server-thread rivers=ready wall=ready-or-absent");
                InitialGenManager.begin(level);
                InitialGenManager.blockUntilDone(level);
                return;
            }
            // 让当前注入返回，河流/长城自己的后续启动钩子才能运行，避免同线程相互等候。
            LOGGER.info("【初始道路异步等待前置条件，顺序为河流再长城】 " + "ROAD_INITIAL_GEN_WAIT path=async prerequisites=river-then-wall");
            InitialGenManager.reserveStartup(level);
            prerequisites.whenComplete((ignored, failure) -> {
                if (failure != null) {
                    InitialGenManager.releaseStartup(level);
                    LOGGER.warn("【前置条件失败或取消，初始道路尚未启动】 " + "ROAD_INITIAL_GEN_NOT_STARTED reason=prerequisite-failed-or-cancelled", failure);
                    return;
                }
                server.execute(() -> {
                    // 完成通知可能排在停服之后，不能向旧服务端重新投放初始道路任务。
                    if (!InitialGenManager.releaseStartup(level) || roadweaver$stopping(server) || prerequisites.isCancelled()) return;
                    InitialGenManager.begin(level);
                    InitialGenManager.blockUntilDone(level);
                });
            });
        }
    }


    /** 所有 HEAD 前置钩子都已运行。等异步交接回到本服线程并跑完全网，再允许准备世界返回。 */
    @Inject(method = "prepareLevels", at = @At("RETURN"))
    private void roadweaver$awaitInitialNetwork(ChunkProgressListener listener, CallbackInfo ci) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (!InitialGenManager.waitingForStartup()) return;
        // 回调会向本线程提交开局任务，等待时必须继续处理队列。
        server.managedBlock(() -> !InitialGenManager.waitingForStartup() || roadweaver$stopping(server));
    }

    @Unique
    private static boolean roadweaver$stopping(MinecraftServer server) {
        return server.isStopped() || net.shiroha233.roadweaver.runtime.RoadLifecycle.isStopping();
    }
}
