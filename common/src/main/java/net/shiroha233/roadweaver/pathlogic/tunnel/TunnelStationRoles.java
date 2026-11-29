/* 文件职责：用定稿剖面及原始地形，为终验与施工判定同一隧道断面。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder.PortalSplit;
import net.shiroha233.roadweaver.util.WeakIdentityCache;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/** 露天缺覆土的站是明挖，水下缺岩层的站仍需要封水洞身。 */
public final class TunnelStationRoles {
    private TunnelStationRoles() {}

    private static final Map<ServerLevel, WeakIdentityCache<RoadData, Roles>> ROLES =
            new WeakHashMap<>();

    private record Roles(Map<Integer, Boolean> stations, Map<Integer, PortalSplit> spans) {
        Roles() { this(new ConcurrentHashMap<>(), new ConcurrentHashMap<>()); }
    }

    @FunctionalInterface
    public interface Ground {
        boolean open(int x, int z, int roofY);
    }

    public static Ground originalGround(ServerLevel level) {
        var source = level.getChunkSource();
        var generator = source.getGenerator();
        var random = source.getGeneratorState().randomState();
        return (x, z, roofY) -> generator.getBaseHeight(x, z,
                Heightmap.Types.WORLD_SURFACE_WG, level, random) <= roofY;
    }

    public static void clear() {
        synchronized (ROLES) { ROLES.clear(); }
    }

    public static boolean isPortal(ServerLevel level, RoadData road, List<BlockPos> centers,
                                   int[] profile, int index, int first, int last, PlannedSection section) {
        Roles roles;
        synchronized (ROLES) {
            // 弱键让淘汰的路线可回收。RoadData 不可变，重算或改线后的数据各有自己的判定。
            var roads = ROLES.computeIfAbsent(level, ignored -> new WeakIdentityCache<>(4096));
            roles = roads.get(road);
            if (roles == null) {
                roles = new Roles();
                roads.put(road, roles);
            }
        }
        Span span = new Span(first, last);
        PortalSplit split = roles.spans().computeIfAbsent(first, ignored ->
                RoadTunnelBuilder.announcePortalSplit(
                        RoadTunnelBuilder.resolvePortalSplit(level, road, centers, profile, span)));
        return roles.stations().computeIfAbsent(index, ignored ->
                RoadTunnelBuilder.isSpanMouthSegment(split, span, index)
                        || isPortal(section, originalGround(level)));
    }

    public static boolean isPortal(PlannedSection section, Ground ground) {
        int roof = RoadTunnelBuilder.roofOffset();
        for (BlockPos column : section.road()) {
            if (ground.open(column.getX(), column.getZ(), column.getY() + roof)) return true;
        }
        return false;
    }
}
