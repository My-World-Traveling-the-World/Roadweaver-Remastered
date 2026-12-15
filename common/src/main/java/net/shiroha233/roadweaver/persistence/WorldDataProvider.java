/* 文件职责：世界数据的提供方接口 —— 隔离存档实现与调用方。 */
package net.shiroha233.roadweaver.persistence;

import dev.architectury.injectables.annotations.ExpectPlatform;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨平台世界数据访问抽象，由 Fabric/Forge 平台端提供实现
 */
public abstract class WorldDataProvider {

    @ExpectPlatform
    public static WorldDataProvider getInstance() {
        throw new AssertionError();
    }

    public abstract StructureLocationData getStructureLocations(ServerLevel level);
    public abstract void setStructureLocations(ServerLevel level, StructureLocationData data);

    public abstract List<StructureConnection> getStructureConnections(ServerLevel level);
    public abstract void setStructureConnections(ServerLevel level, List<StructureConnection> connections);
    /** 返回提交后实际保留的连接，改线重合时以归并结果为准。原边已删除或状态过期时返回 null。 */
    public abstract StructureConnection updateStructureConnection(ServerLevel level, StructureConnection original,
            StructureConnection updated, ConnectionStatus... allowedFrom);

    /** 同一版连接表的只读视图。恢复和调度都保留原请求对象及其顺序。 */
    public record ConnectionSnapshot(List<StructureConnection> all, List<StructureConnection> active) {
        public ConnectionSnapshot {
            all = List.copyOf(all);
            active = List.copyOf(active);
        }

        public static ConnectionSnapshot of(List<StructureConnection> connections) {
            var all = connections == null ? List.<StructureConnection>of() : List.copyOf(connections);
            var active = new ArrayList<StructureConnection>();
            for (var edge : all) {
                if (edge.status() != null && edge.status().requiresPlannedPath()) active.add(edge);
            }
            return new ConnectionSnapshot(all, active.size() == all.size() ? all : active);
        }
    }

    public ConnectionSnapshot connectionSnapshot(ServerLevel level) {
        return ConnectionSnapshot.of(getStructureConnections(level));
    }

    public abstract Set<Long> getPlannedTileKeys(ServerLevel level);
    public abstract void setPlannedTileKeys(ServerLevel level, Set<Long> keys);
    public abstract Map<Long, Long> getPlannedTileCenters(ServerLevel level);
    public abstract void setPlannedTileCenters(ServerLevel level, Map<Long, Long> centers);

    /**
     * 添加单个结构位置（幂等）
     */
    public void addStructureLocation(ServerLevel level, BlockPos pos) {
        StructureLocationData data = getStructureLocations(level);
        List<BlockPos> locations = new ArrayList<>(data != null ? data.structureLocations() : new ArrayList<>());
        List<StructureInfo> infos = new ArrayList<>(data != null ? data.structureInfos() : new ArrayList<>());
        if (!locations.contains(pos)) {
            locations.add(pos);
            setStructureLocations(level, new StructureLocationData(locations, infos));
        }
    }
}
