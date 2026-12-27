/* 文件职责：接入世界生成与已加载区块回填，共用同一配置快照和区块施工事务。 */
package net.shiroha233.roadweaver.worldgen.road;

import com.mojang.serialization.Codec;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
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
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionTransactionCursor;
import java.lang.ref.WeakReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class PathFeature extends Feature<PathFeatureConfig> {
    /** 世界生成与加载补建共用路面回执。监听器只转发事件，整网计时归入各自世界的施工队列。 */
    @FunctionalInterface
    public interface PavementListener {
        void committed(ServerLevel level, ChunkPos chunk, boolean backfill, long startedNanos);
    }

    private static volatile PavementListener pavementListener = (level, chunk, backfill, started) -> {};
    private static volatile BiPredicate<ServerLevel, ChunkPos> firstChunkProbe = (level, chunk) -> false;

    public static void setFirstChunkProbe(BiPredicate<ServerLevel, ChunkPos> probe) {
        firstChunkProbe = probe;
    }

    static boolean awaitingFirstChunk(ServerLevel level, ChunkPos chunk) {
        return level != null && firstChunkProbe.test(level, chunk);
    }

    public static void setPavementListener(PavementListener listener) {
        pavementListener = listener;
    }

    static void pavementCommitted(ServerLevel level, ChunkPos chunk, boolean backfill, long startedNanos) {
        pavementListener.committed(level, chunk, backfill, startedNanos);
    }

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

        var settings = ConfigService.get();
        if (!settings.roadAppearance().roadsEnabled()) return false;
        if (RoadChunkConstruction.consumeCachedEmpty(server, currentChunk, settings)) return false;
        ModConfig cfg = settings.snapshot();
        if (!cfg.roadAppearance().roadsEnabled()) return false;
        try { return placeChunk(world, server, currentChunk, random, cfg, null); }
        catch (RoadChunkPlan.Deferred unavailable) { return false; }
    }

    public enum LoadedPlacement { PLACED, EMPTY_PLAN, NO_PLACEMENT, DEFERRED }

    /** 每个世界最多保存一个回填事务。弱引用只校验区块身份，不阻止卸载。 */
    public static final class LoadedReplay {
        private WeakReference<LevelChunk> owner;
        private ModConfig configuration;
        private ConstructionTransactionCursor<RoadChunkPlan> cursor;
        private long key;

        public boolean pending() { return cursor != null; }
        public long key() { return key; }

        public void cancel() {
            if (cursor != null) {
                var previous = cursor;
                cursor = null;
                previous.cancel();
            }
        }

        /** 每次续跑重新确认区块、配置和计划归属。失效时让原队列重新读取当前版本。 */
        public LoadedPlacement advance(ServerLevel server, LevelChunk loaded, long seed, BooleanSupplier expired) {
            if (loaded == null) {
                cancel();
                return LoadedPlacement.DEFERRED;
            }
            if (!RoadConstructionLedger.isAvailable(server)) {
                cancel();
                return LoadedPlacement.DEFERRED;
            }
            if (cursor == null) {
                configuration = ConfigService.get();
                var cfg = configuration.snapshot();
                var chunk = loaded.getPos();
                var plan = RoadWorldgenPlanCache.prepared(server, chunk, cfg);
                if (plan == null || !plan.isAvailable()) return LoadedPlacement.DEFERRED;
                if (plan.slices().isEmpty()) return LoadedPlacement.EMPTY_PLAN;
                key = chunk.toLong();
                owner = new WeakReference<>(loaded);
                cursor = new RoadChunkConstruction(server, server, chunk, RandomSource.create(seed), cfg, plan).loadedCursor();
            } else if (owner.get() != loaded || configuration != ConfigService.get() || !configuration.roadAppearance().roadsEnabled()) {
                cancel();
                return LoadedPlacement.DEFERRED;
            }
            var current = cursor;
            try {
                if (!current.advanceUntil(expired) || current.stage() == ConstructionTransactionCursor.Stage.CANCELLED) {
                    return LoadedPlacement.DEFERRED;
                }
                return current.runAll() ? LoadedPlacement.PLACED : LoadedPlacement.NO_PLACEMENT;
            } catch (RoadChunkPlan.Deferred unavailable) {
                return LoadedPlacement.DEFERRED;
            } finally {
                if (cursor == current && current.terminal()) cursor = null;
            }
        }
    }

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
