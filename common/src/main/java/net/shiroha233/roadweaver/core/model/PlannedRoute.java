/* 文件职责：在同一不可变值中交接粗路径、标高及逐站施工模式。 */
package net.shiroha233.roadweaver.core.model;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;
import net.minecraft.core.BlockPos;

public final class PlannedRoute extends AbstractList<BlockPos> implements RandomAccess {
    public enum Mode { ROAD, CULVERT, SHORT_CROSSING, BRIDGE, TUNNEL }

    private final List<BlockPos> stations;
    private final List<Mode> modes;
    private final List<PlannedRoute> alternatives;

    public PlannedRoute(List<BlockPos> stations, List<Mode> modes) {
        this(stations, modes, List.of());
    }

    private PlannedRoute(List<BlockPos> stations, List<Mode> modes, List<PlannedRoute> alternatives) {
        if (stations.size() != modes.size()) throw new IllegalArgumentException("粗路线和模式的站数不同");
        this.stations = List.copyOf(stations);
        this.modes = List.copyOf(modes);
        this.alternatives = List.copyOf(alternatives);
    }

    /** 备选只在同一次规划会话内使用，落盘仍只保存选中的站序和模式。 */
    public static List<PlannedRoute> alternativesOf(List<BlockPos> path) {
        return path instanceof PlannedRoute planned ? planned.alternatives : List.of();
    }

    public List<BlockPos> withAlternatives(List<PlannedRoute> alternatives) {
        return alternatives.isEmpty() ? this : new PlannedRoute(stations, modes, alternatives);
    }

    /** 批次和异步缓存还使用 List 接口，保留施工模式与其对应站序的关联。 */
    public static List<BlockPos> freeze(List<BlockPos> path) {
        return path instanceof PlannedRoute ? path : List.copyOf(path);
    }

    public Mode modeAt(int station) { return modes.get(station); }

    /** 仅调整选中路线的站序，备选路线保持原连接方向。 */
    @Override public PlannedRoute reversed() {
        return new PlannedRoute(stations.reversed(), modes.reversed(), alternatives);
    }

    /** 共用桥面只调整标高，站位对应关系可以直接复用。 */
    public static List<BlockPos> keepOnVerticalAdjustment(List<BlockPos> original, List<BlockPos> adjusted) {
        return original instanceof PlannedRoute route ? new PlannedRoute(adjusted, route.modes) : adjusted;
    }

    @Override public BlockPos get(int index) { return stations.get(index); }
    @Override public int size() { return stations.size(); }
}
