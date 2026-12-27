/* 文件职责：记录粗稿查询过的保护范围，核对跨批次复用时的建筑变化。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** 粗稿实际查询的保护范围，包含落选入口、软势、整幅路肩和跨边探测。 */
public record RoutingObstacleArea(int minX, int minZ, int maxX, int maxZ) {
    private static final ThreadLocal<Survey> ACTIVE = new ThreadLocal<>();

    /** 空桶也记录范围，新出现的建筑可能让原先的空地变为障碍。 */
    static void include(int x, int z, int radius) {
        Survey survey = ACTIVE.get();
        if (survey != null) {
            int r = Math.max(0, radius);
            survey.extend(x - r, z - r, x + r, z + r);
        }
    }

    public static void include(RoutingObstacleArea area) {
        Survey survey = ACTIVE.get();
        if (survey != null) survey.extend(area.minX, area.minZ, area.maxX, area.maxZ);
    }

    /** 缓存命中时继承上次查过的范围，避免跨多次补稿后丢掉已复用部分的证据。 */
    public static final class Survey implements AutoCloseable {
        private final Survey previous = ACTIVE.get();
        private int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        public Survey(RoutingObstacleArea inherited) {
            if (inherited != null) extend(inherited.minX, inherited.minZ, inherited.maxX, inherited.maxZ);
            ACTIVE.set(this);
        }

        private void extend(int left, int top, int right, int bottom) {
            minX = Math.min(minX, left);
            minZ = Math.min(minZ, top);
            maxX = Math.max(maxX, right);
            maxZ = Math.max(maxZ, bottom);
        }

        public RoutingObstacleArea bounds() {
            return minX > maxX ? null : new RoutingObstacleArea(minX, minZ, maxX, maxZ);
        }

        @Override public void close() {
            if (previous == null) ACTIVE.remove();
            else {
                ACTIVE.set(previous);
                if (minX <= maxX) previous.extend(minX, minZ, maxX, maxZ);
            }
        }
    }

    /** 端点归属和村口选址影响整条连接。群盒可跨过查询区，即使两端建筑片本身都在区外。 */
    public boolean unchanged(PlanningSnapshot before, PlanningSnapshot after) {
        if (before == after) return true;
        if (after == null || after == PlanningSnapshot.EMPTY || before == PlanningSnapshot.EMPTY
                || before.roadRadius() != after.roadRadius() || !before.endpointOwners().equals(after.endpointOwners())
                || !before.forcedVerticalOwners().equals(after.forcedVerticalOwners())) return false;
        if (before.boxes() == after.boxes()) return true;
        var changed = new HashSet<StructureOwnerKey>();
        if (affected(before, after, changed) || affected(after, before, changed)) return false;
        if (changed.isEmpty()) return true;
        return outsideGroups(before, changed) && outsideGroups(after, changed);
    }

    private boolean affected(PlanningSnapshot from, PlanningSnapshot to, Set<StructureOwnerKey> changed) {
        for (var piece : from.boxes()) {
            if (to.boxes().contains(piece)) continue;
            if (piece.box() == null || intersects(piece.box())) return true;
            if (piece.owner() != null) {
                if (from.endpointOwners().contains(piece.owner())) return true;
                changed.add(piece.owner());
            }
        }
        return false;
    }

    private boolean outsideGroups(PlanningSnapshot snapshot, Set<StructureOwnerKey> changed) {
        return PlanningSnapshot.aggregateByOwner(snapshot.boxes(), changed::contains)
                .values().stream().noneMatch(this::intersects);
    }

    private boolean intersects(BoundingBox box) {
        return box.minX() <= maxX && box.maxX() >= minX && box.minZ() <= maxZ && box.maxZ() >= minZ;
    }
}
