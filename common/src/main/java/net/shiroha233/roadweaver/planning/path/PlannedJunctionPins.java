/* 文件职责：为开局借道批次提供同一份确定路口坐标与高度。 */
package net.shiroha233.roadweaver.planning.path;

import net.shiroha233.roadweaver.core.model.PlannedPathKey;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.StructureConnection;

public final class PlannedJunctionPins implements AutoCloseable {
    private static final Map<ServerLevel, Map<PlannedPathKey, BlockPos>> ACTIVE = new ConcurrentHashMap<>();
    private final ServerLevel level;
    private final Map<PlannedPathKey, BlockPos> pins;

    public PlannedJunctionPins(ServerLevel level, Map<PlannedPathKey, BlockPos> pins) {
        this.level = level;
        this.pins = Map.copyOf(pins);
        // 粗搜和纵断面在不同的工作线程执行。按世界与连接共享，只在当前批次生效。
        if (ACTIVE.putIfAbsent(level, this.pins) != null) throw new IllegalStateException("重复的借道规划批次");
    }

    public static BlockPos end(ServerLevel level, StructureConnection connection) {
        var pins = level == null || connection == null ? null : ACTIVE.get(level);
        return pins == null ? null : pins.get(PlannedPathKey.of(connection));
    }

    @Override public void close() {
        ACTIVE.remove(level, pins);
    }
}
