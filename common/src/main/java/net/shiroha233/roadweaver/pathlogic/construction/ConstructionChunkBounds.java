/* 文件职责：定稿分块施工只写当前块，临时缺列沿现有事务等待而不落永久拒单。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import org.slf4j.LoggerFactory;

public final class ConstructionChunkBounds {
    private ConstructionChunkBounds() {}

    public static boolean contains(ChunkPos chunk, BlockPos position) {
        return chunk == null || position != null && position.getX() >> 4 == chunk.x && position.getZ() >> 4 == chunk.z;
    }

    /** 先查已持有的区块，不能让施工探测调用 getChunk 补齐邻块。 */
    public static void requireAvailable(WorldGenLevel world, ChunkPos current, BlockPos column, int station) {
        if (current == null || column == null) return;
        boolean available = world instanceof ServerLevel level
                ? level.getChunkSource().getChunkNow(column.getX() >> 4, column.getZ() >> 4) != null
                : world.hasChunk(column.getX() >> 4, column.getZ() >> 4);
        if (available) return;
        LoggerFactory.getLogger("roadweaver").debug("【区块施工所需邻列暂不可读，等待加载后补建】 currentChunk={},{} station={} missingColumn={} missingChunk={},{} result=deferred",
                current.x, current.z, station, column, column.getX() >> 4, column.getZ() >> 4);
        throw new RoadChunkPlan.Deferred();
    }
}
