/* 文件职责：已有公路探针 —— 回答「这个位置是否被别的路占用」，并排除当前路自身。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.persistence.chunk.RoadFootprint;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;

/**
 * 一次查询走廊内道路并按所有者端点排除当前连接，避免重算时将自身旧几何视为外部占地。
 * 保存各道路的占地位图，逐列查询在这些位图上判断。
 */
public final class ExistingRoadProbe {

    /** 没有任何其它道路时的常量探针，避免到处判空。 */
    private static final GroundBanSources.RoadProbe NONE = (x, z) -> false;

    private ExistingRoadProbe() {
    }

    /**
     * 为一条走廊建立探针。
     *
     * @param level  要查询的世界（非主世界会返回空探针）
     * @param centers 当前路的中心线站点；为空时返回空探针
     * @param ownerA2dKey 当前路的端点 A 二维键
     * @param ownerB2dKey 当前路的端点 B 二维键
     * @return 逐站查询用的探针；普通读取失败或退化输入返回空探针，取消与致命错误向调用方传播
     */
    public static GroundBanSources.RoadProbe forCorridor(ServerLevel level,
                                                         List<BlockPos> centers,
                                                         long ownerA2dKey,
                                                         long ownerB2dKey) {
        if (level == null || centers == null || centers.isEmpty()) {
            return NONE;
        }
        try {
            // ── 走廊包围盒 ──
            int minX = Integer.MAX_VALUE;
            int minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int maxZ = Integer.MIN_VALUE;
            for (BlockPos center : centers) {
                if (center == null) continue;
                minX = Math.min(minX, center.getX());
                minZ = Math.min(minZ, center.getZ());
                maxX = Math.max(maxX, center.getX());
                maxZ = Math.max(maxZ, center.getZ());
            }
            if (minX > maxX) return NONE;

            List<RoadData> existing = RoadShardStorage.queryRect(level, minX, minZ, maxX, maxZ);
            if (existing == null || existing.isEmpty()) return NONE;

            // ── 过滤自身 + 一次建表 ──
            List<RoadFootprint> footprints = new ArrayList<>(existing.size());
            for (RoadData road : existing) {
                if (road == null || isSelf(road, ownerA2dKey, ownerB2dKey)) continue;
                footprints.add(RoadFootprint.from(road));
            }
            if (footprints.isEmpty()) return NONE;

            // ── 逐站查询只是一次 Map 取位图 + 位运算 ──
            return (x, z) -> {
                long packedChunk = net.shiroha233.roadweaver.persistence.chunk.RoadChunkKey.pack(
                        Math.floorDiv(x, 16), Math.floorDiv(z, 16));
                int localX = Math.floorMod(x, 16);
                int localZ = Math.floorMod(z, 16);
                for (RoadFootprint footprint : footprints) {
                    RoadFootprint.ChunkMask mask = footprint.mask(packedChunk);
                    if (mask != null && mask.containsLocal(localX, localZ)) {
                        return true;
                    }
                }
                return false;
            };
        } catch (RuntimeException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 普通读取失败沿用缺少外部占地信息的既有语义。
            return NONE;
        }
    }

    /**
     * 这条已存在的路是不是「当前正在算剖面」的这条。
     *
     * <p>端点键是道路的身份：同一条路的两个端点在规划期就固定了，
     * 所以 {@code (ownerA, ownerB)} 相同即视为自身。
     * 注意方向敏感（A→B 与 B→A 是同一对端点，但存储里的顺序由写入方决定），
     * 因此两种顺序都要认。</p>
     */
    static boolean isSelf(RoadData road, long ownerA2dKey, long ownerB2dKey) {
        long a = road.ownerA2dKey();
        long b = road.ownerB2dKey();
        return (a == ownerA2dKey && b == ownerB2dKey)
                || (a == ownerB2dKey && b == ownerA2dKey);
    }
}