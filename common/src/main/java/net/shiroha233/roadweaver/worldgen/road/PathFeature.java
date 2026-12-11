/* 文件职责：接入世界生成与已加载区块回填，共用同一配置快照和区块施工事务。 */
package net.shiroha233.roadweaver.worldgen.road;

import com.mojang.serialization.Codec;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.PathFeatureConfig;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class PathFeature extends Feature<PathFeatureConfig> {
    public PathFeature(Codec<PathFeatureConfig> codec) {
        super(codec);
    }

    @Override
    public boolean place(FeaturePlaceContext<PathFeatureConfig> ctx) {
        WorldGenLevel world = ctx.level();
        Level lvl = world.getLevel();
        if (!(lvl instanceof ServerLevel server) || !Level.OVERWORLD.equals(server.dimension()))
            return false;

        return placeChunk(world, server, new ChunkPos(ctx.origin()), ctx.random());
    }

    /** 世界生成和已加载区块回填共用施工入口，避免两条规则链漂移。 */
    public static boolean placeChunk(WorldGenLevel world,
                                     ServerLevel server,
                                     ChunkPos currentChunk,
                                     RandomSource random) {
        if (world == null || server == null || currentChunk == null || random == null
                || !Level.OVERWORLD.equals(server.dimension())) return false;

        ModConfig cfg = ConfigService.get().snapshot();
        if (!cfg.roadAppearance().roadsEnabled()) return false;
        try { return placeChunk(world, server, currentChunk, random, cfg, null); }
        catch (RoadChunkPlan.Deferred unavailable) { return false; }
    }

    public enum LoadedPlacement { PLACED, EMPTY_PLAN, NO_PLACEMENT, DEFERRED }

    /** 回填先看当前计划再直接消费同一版本，不在两层各查一次 LRU。 */
    public static LoadedPlacement replayLoadedChunk(ServerLevel server, ChunkPos chunk, long randomSeed) {
        if (!RoadConstructionLedger.isAvailable(server)) return LoadedPlacement.DEFERRED;
        ModConfig cfg = ConfigService.get().snapshot();
        return replayPlan(() -> RoadWorldgenPlanCache.get(server, chunk, cfg),
                plan -> placeChunk(server, server, chunk, RandomSource.create(randomSeed), cfg, plan));
    }

    static LoadedPlacement replayPlan(Supplier<RoadChunkPlan> load, Predicate<RoadChunkPlan> place) {
        RoadChunkPlan plan = load.get();
        if (!plan.isAvailable()) return LoadedPlacement.DEFERRED;
        // 空计划不用进入施工，也不能提前释放仍供世界生成使用的预留。
        if (plan.slices().isEmpty()) return LoadedPlacement.EMPTY_PLAN;
        try { return place.test(plan) ? LoadedPlacement.PLACED : LoadedPlacement.NO_PLACEMENT; }
        catch (RoadChunkPlan.Deferred unavailable) { return LoadedPlacement.DEFERRED; }
    }

    private static boolean placeChunk(WorldGenLevel world, ServerLevel server, ChunkPos currentChunk,
            RandomSource random, ModConfig cfg, RoadChunkPlan checkedPlan) {
        // 读台账失败须在准备邻块和写入世界之前退出。
        if (!RoadConstructionLedger.isAvailable(server)) return false;
        return new RoadChunkConstruction(world, server, currentChunk, random, cfg, checkedPlan).run();
    }
}
