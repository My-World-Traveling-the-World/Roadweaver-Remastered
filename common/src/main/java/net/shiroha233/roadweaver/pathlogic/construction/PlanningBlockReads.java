/* 文件职责：终验只读当前候选已精采列，复用已加载块或短期原始列并叠加确认河湖水位。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.BiPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionVolumes;

final class PlanningBlockReads implements TunnelConstructionVolumes.BlockLookup {
    @FunctionalInterface
    interface PlannedWater {
        StreamsReflowingCompat.SurfaceWater get(int x, int z);
    }

    private final Set<Long> authorized;
    private final Map<Long, AccurateHeightSample> prefetched;
    private final Function<BlockPos, BlockState> loaded;
    private final BridgeConstructionWater.OriginalColumns original;
    private final PlannedWater water;
    private final BiPredicate<RoadData, BlockPos> optionalProtection;
    private final Map<Long, NoiseColumn> columns = new HashMap<>();
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<StreamsReflowingCompat.SurfaceWater>
            confirmedWater = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();

    PlanningBlockReads(Set<Long> authorized, Function<BlockPos, BlockState> loaded,
            BridgeConstructionWater.OriginalColumns original, PlannedWater water) {
        this(authorized, loaded, original, water, (road, position) -> false, Map.of());
    }

    private PlanningBlockReads(Set<Long> authorized, Function<BlockPos, BlockState> loaded,
            BridgeConstructionWater.OriginalColumns original, PlannedWater water,
            BiPredicate<RoadData, BlockPos> optionalProtection, Map<Long, AccurateHeightSample> prefetched) {
        this.authorized = authorized;
        this.prefetched = prefetched;
        this.loaded = loaded;
        this.original = original;
        this.water = water;
        this.optionalProtection = optionalProtection;
    }

    static PlanningBlockReads forWorld(ServerLevel level, Map<Long, AccurateHeightSample> prefetched,
            StreamsReflowingCompat.SamplingSession streams, PlanningSnapshot prepared,
            Map<Long, SavedRoadChunks.Snapshot> saved, boolean avoidBuildings) {
        var snapshots = new IdentityHashMap<RoadData, PlanningSnapshot>();
        return new PlanningBlockReads(prefetched.keySet(), position -> {
            var chunk = level.getChunkSource().getChunkNow(position.getX() >> 4, position.getZ() >> 4);
            if (chunk != null) return chunk.getBlockState(position);
            var stored = saved.get(ChunkPos.asLong(position.getX() >> 4, position.getZ() >> 4));
            return stored == null ? null : stored.state(position.getX(), position.getY(), position.getZ());
        }, BridgeConstructionWater.originalColumns(level), (x, z) -> confirmedWater(streams, x, z), (road, position) -> {
            // 普通建筑避让可配置，独立硬保护始终查询；关闭后也不申请本来就未准备的建筑快照。
            if (HugeTreeReservation.isReserved(level, position)
                    || GreatWallRoadGuard.blocks(position.getX(), position.getY(), position.getZ())) return true;
            if (!avoidBuildings) return false;
            var snapshot = prepared != null && prepared != PlanningSnapshot.EMPTY ? prepared
                    : snapshots.computeIfAbsent(road, key -> StructureAvoidanceService.requirePlanningSnapshot(level, key));
            if (!snapshot.coveredCandidateChunks().isEmpty() && !snapshot.coveredCandidateChunks().contains(
                    ChunkPos.asLong(position.getX() >> 4, position.getZ() >> 4)))
                throw unavailable("观景外扩列缺少完整保护快照", position.getX(), position.getZ());
            return snapshot.findCollision(position.getX(), position.getZ(), position.getY(), position.getY()) != null;
        }, prefetched);
    }

    /** 只用本候选已取得的天然高度。缺列、通道矛盾或额外曲桥投影交回原始列，不查询实时区块。 */
    int firstAirY(long key) {
        var sample = prefetched.get(key);
        if (sample == null || sample.worldSurfaceWg() == Integer.MIN_VALUE
                || sample.oceanFloorWg() > sample.worldSurfaceWg()
                || sample.motionBlockingNoLeaves() > sample.worldSurfaceWg()) return Integer.MAX_VALUE;
        return sample.worldSurfaceWg();
    }

    private static StreamsReflowingCompat.SurfaceWater confirmedWater(
            StreamsReflowingCompat.SamplingSession streams, int x, int z) {
        if (streams.isFailed()) throw unavailable("河流计划读取失败", x, z);
        if (!streams.isAvailable()) return null;
        var water = streams.confirmedSurfaceWater(x, z);
        if (water != null) return water;
        if (streams.isFailed() || streams.sample(x, z).isUnknown() || streams.sampleLake(x, z).isUnknown())
            throw unavailable("河湖水位尚未确认", x, z);
        return null;
    }

    @Override public BlockState get(BlockPos position) {
        int x = position.getX(), z = position.getZ();
        long key = AccurateHeightSample.key(x, z);
        if (!authorized.contains(key)) throw unavailable("缺少候选走廊精采列", x, z);
        // 同一次终验固定已确认的河湖输入。实时方块仍按请求读取，不缓存区块是否已加载。
        var planned = confirmedWater.get(key);
        if (planned == null && !confirmedWater.containsKey(key)) {
            planned = water.get(x, z);
            if (planned == null || (planned.surfaceY() != Integer.MIN_VALUE
                    && planned.bedY() != Integer.MIN_VALUE && planned.surfaceY() >= planned.bedY())) {
                confirmedWater.put(key, planned);
            }
        }
        if (planned != null && (planned.surfaceY() == Integer.MIN_VALUE || planned.bedY() == Integer.MIN_VALUE
                || planned.surfaceY() < planned.bedY())) throw unavailable("河湖水位数值尚未确认", x, z);
        if (planned != null && position.getY() > planned.bedY() && position.getY() <= planned.surfaceY())
            return Blocks.WATER.defaultBlockState();
        var block = loaded.apply(position);
        if (block != null) return block;
        // 先核对计划水位、已加载和已保存的方块。只剩生成器回退时，天然地表以上的净空无需生成整列。
        if (position.getY() >= firstAirY(key)) return Blocks.AIR.defaultBlockState();
        // 每次终验只持有实际访问的候选列，既不发布样本也不申请世界区块。
        return columns.computeIfAbsent(key, ignored -> original.get(x, z)).getBlock(position.getY());
    }

    @Override public boolean optionalBlocked(RoadData road, BlockPos position) {
        var state = get(position);
        // 两格传送石的上半部未必带方块实体，仍按实际方块所属模组保护，不扩大到整列。
        return state.hasBlockEntity() || state.is(Blocks.BEDROCK) || state.is(BlockTags.FEATURES_CANNOT_REPLACE)
                || state.getBlockHolder().is(key -> "waystones".equals(key.location().getNamespace()))
                || optionalProtection.test(road, position);
    }

    private static PlanningSnapshotUnavailableException unavailable(String reason, int x, int z) {
        return new PlanningSnapshotUnavailableException("最终施工体积只读采样待补齐 reason=" + reason + " x=" + x + " z=" + z);
    }
}
