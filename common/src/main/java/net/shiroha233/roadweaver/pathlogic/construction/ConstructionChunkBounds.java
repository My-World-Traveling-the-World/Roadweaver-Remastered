/* 文件职责：定稿分块施工只写当前块，临时缺列沿现有事务等待而不落永久拒单。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.List;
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

    /** 每次预检只复用同一站、本次读写前的可用性。临界列才需要另外探测四邻块。 */
    static void requireColumns(WorldGenLevel world, ChunkPos current, List<BlockPos> columns, int station,
                               boolean fluidNeighbors) {
        if (current == null) return;
        int checked = 0;
        for (var column : columns) {
            if (column == null) continue;
            checked = requireOnce(world, current, column, station, checked);
            if (!fluidNeighbors) continue;
            int x = column.getX() & 15;
            int z = column.getZ() & 15;
            if (z == 0) checked = requireOnce(world, current, column.north(), station, checked);
            if (x == 15) checked = requireOnce(world, current, column.east(), station, checked);
            if (z == 15) checked = requireOnce(world, current, column.south(), station, checked);
            if (x == 0) checked = requireOnce(world, current, column.west(), station, checked);
        }
    }

    /** 九邻块按相对坐标各占一位，超宽断面在此范围外仍逐列实查。 */
    private static int requireOnce(WorldGenLevel world, ChunkPos current, BlockPos column, int station, int checked) {
        int dx = (column.getX() >> 4) - current.x;
        int dz = (column.getZ() >> 4) - current.z;
        int bit = dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1 ? 1 << ((dz + 1) * 3 + dx + 1) : 0;
        if ((checked & bit) == 0) requireAvailable(world, current, column, station);
        return checked | bit;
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
