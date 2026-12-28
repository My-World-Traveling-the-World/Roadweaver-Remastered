/* 文件职责：按最终施工几何核对主次路依赖，失配时恢复独立原路。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;

public final class NetworkJunctionDependencies {
    private NetworkJunctionDependencies() {}

    public record Dependency(RoadData original, RoadData donor) {}

    /** 每条失配依赖只恢复一次，主路失败或恢复后继续检查依赖它的后路。 */
    public static void restoreIndependentRoads(List<RoadData> roads, List<Dependency> dependencies,
            Function<RoadData, RoadData> restore, Function<RoadData, RoadData> savedDonor) {
        restoreIndependentRoads(roads, dependencies, restore, savedDonor, (branch, donor) -> {});
    }

    /** 记录通过终验的支路实际借用的存档版本，提交方据此在写锁内复查。 */
    public static void restoreIndependentRoads(List<RoadData> roads, List<Dependency> dependencies,
            Function<RoadData, RoadData> restore, Function<RoadData, RoadData> savedDonor,
            java.util.function.BiConsumer<RoadData, RoadData> recordDependency) {
        var pending = new ArrayList<>(dependencies);
        boolean changed;
        do {
            changed = false;
            var iterator = pending.iterator();
            while (iterator.hasNext()) {
                var dependency = iterator.next();
                RoadData branch = find(roads, dependency.original());
                if (branch == null || branch == dependency.original()) { iterator.remove(); continue; }
                RoadData donor = find(roads, dependency.donor());
                boolean fromStorage = donor == null;
                if (fromStorage) donor = savedDonor.apply(dependency.donor());
                if (supports(donor, branch)
                        && RoadPavementConnectivity.retainsAccess(dependency.original(), branch, donor)) {
                    if (fromStorage && donor != null) recordDependency.accept(branch, donor);
                    continue;
                }
                RoadData original = restore.apply(dependency.original());
                int index = roads.indexOf(branch);
                if (original == null) roads.remove(index);
                else roads.set(index, original);
                iterator.remove();
                changed = true;
            }
        } while (changed);
    }

    private static RoadData find(List<RoadData> roads, RoadData identity) {
        for (RoadData road : roads) {
            if (sameRoad(road, identity)) return road;
        }
        return null;
    }

    /** 有所有者时沿用连接身份，旧档无所有者道路按冻结内容匹配。 */
    static boolean sameRoad(RoadData road, RoadData identity) {
        return road.hasSameOwnerPair(identity) || road.equals(identity)
                || !road.hasOwnerPair() && !identity.hasOwnerPair()
                && road.width() == identity.width() && road.roadType() == identity.roadType()
                && road.roadSegmentList().equals(identity.roadSegmentList());
    }

    /** 逐站核对借道中段，另确认各路口窗口实际接触主路，允许接坡外侧独立施工。 */
    public static boolean supports(RoadData donor, RoadData branch) {
        var mask = ConstructionSpanMasks.of(branch, 0);
        if (mask.unmatchedCount() > 0) return false;
        Map<Long, Set<Integer>> surface = null;
        boolean inJunction = false;
        boolean junctionMatched = false;
        for (int i = 0; i <= mask.size(); i++) {
            boolean junction = i < mask.size() && mask.junctionAt(i);
            boolean reused = i < mask.size() && mask.networkReuseAt(i) && !mask.protectedGapAt(i);
            if (!junction) {
                if (inJunction && !junctionMatched) return false;
                inJunction = false;
                junctionMatched = false;
            }
            if (!junction && !reused) continue;
            if (donor == null) return false;
            if (surface == null) surface = surface(donor);
            boolean matched = !mask.protectedGapAt(i) && matches(surface, branch, mask, i);
            // 次路在共用中段跳过施工，每站都须有主路路面。接坡锚点窗口保留一次实际接触即可。
            if (reused && !matched) return false;
            if (junction) {
                inJunction = true;
                junctionMatched |= matched;
            }
        }
        return true;
    }

    /** 原主路失去支撑时仍核对其它实际路面，同高供体可接替，上下层道路按高程区分。 */
    public static List<RoadData> dependentsLosingSupport(RoadData before, RoadData after,
                                                        Collection<RoadData> roads) {
        var previous = surface(before);
        var replacement = after == null ? Map.<Long, Set<Integer>>of() : surface(after);
        var otherSurfaces = new java.util.IdentityHashMap<RoadData, Map<Long, Set<Integer>>>();
        var affected = new ArrayList<RoadData>();
        for (RoadData branch : roads) {
            if (branch == before || branch == after) continue;
            var mask = ConstructionSpanMasks.of(branch, 0);
            boolean oldJunction = false, newJunction = false;
            for (int i = 0; i <= mask.size(); i++) {
                boolean junction = i < mask.size() && mask.junctionAt(i);
                if (!junction) {
                    if (oldJunction && !newJunction) { affected.add(branch); break; }
                    oldJunction = newJunction = false;
                }
                if (i == mask.size() || mask.protectedGapAt(i)) continue;
                boolean reuse = mask.networkReuseAt(i);
                if (!junction && !reuse) continue;
                boolean supportedBefore = matches(previous, branch, mask, i);
                boolean supportedAfter = matches(replacement, branch, mask, i);
                if (!supportedAfter) {
                    for (RoadData other : roads) {
                        if (other == before || other == after || other == branch) continue;
                        if (matches(otherSurfaces.computeIfAbsent(other, NetworkJunctionDependencies::surface), branch, mask, i)) {
                            supportedAfter = true;
                            break;
                        }
                    }
                }
                if (reuse && supportedBefore && !supportedAfter) { affected.add(branch); break; }
                if (junction) {
                    oldJunction |= supportedBefore;
                    newJunction |= supportedAfter;
                }
            }
        }
        return List.copyOf(affected);
    }

    public static List<Integer> reuseStationsLosingSupport(RoadData before, RoadData after,
                                                            RoadData branch, Collection<RoadData> roads) {
        return new ReuseSupport(before, after, roads).lostStations(branch);
    }

    /** 一次供体变更中的支路共用实体路面。下一次级联使用新的供体集合，旧索引随本次检查释放。 */
    public static final class ReuseSupport {
        private final RoadData before;
        private final RoadData after;
        private final Collection<RoadData> roads;
        private final IdentityHashMap<RoadData, Map<Long, Set<Integer>>> surfaces = new IdentityHashMap<>();

        public ReuseSupport(RoadData before, RoadData after, Collection<RoadData> roads) {
            this.before = before;
            this.after = after;
            this.roads = roads;
        }

        public int indexedRoads() { return surfaces.size(); }

        private Map<Long, Set<Integer>> columns(RoadData road) {
            return surfaces.computeIfAbsent(road, NetworkJunctionDependencies::surface);
        }

        /** 返回主路更新后确实失去所有实体供体的借道站，保留仍由另一条路面支撑的站。 */
        public List<Integer> lostStations(RoadData branch) {
            if (before == null || branch == null) return List.of();
            var mask = ConstructionSpanMasks.of(branch, 0);
            if (mask.networkReuseCount() == 0) return List.of();
            var lost = new ArrayList<Integer>();
            for (int station = 0; station < mask.size(); station++) {
                if (!mask.networkReuseAt(station) || mask.protectedGapAt(station)
                        || !matches(columns(before), branch, mask, station)
                        || after != null && matches(columns(after), branch, mask, station)) continue;
                boolean supported = false;
                for (RoadData other : roads) {
                    if (other == before || other == after || other == branch) continue;
                    if (matches(columns(other), branch, mask, station)) {
                        supported = true;
                        break;
                    }
                }
                if (!supported) lost.add(station);
            }
            return List.copyOf(lost);
        }
    }

    /** 只给失去共桥借道支撑的站叠加本地缺口，其它路段继续施工。 */
    public static RoadData retainLostReuseGaps(RoadData branch, List<Integer> stations) {
        if (branch == null || stations.isEmpty()) return branch;
        var mask = ConstructionSpanMasks.of(branch, 0);
        var spans = new ArrayList<>(branch.spans());
        int first = -1, last = -1;
        for (int station : stations) {
            if (mask.protectedGapAt(station)) continue;
            if (first >= 0 && station != last + 1) {
                spans.add(dependencyGap(branch, first, last));
                first = -1;
            }
            if (first < 0) first = station;
            last = station;
        }
        if (first >= 0) spans.add(dependencyGap(branch, first, last));
        return spans.size() == branch.spans().size() ? branch
                : new RoadData(branch.width(), branch.roadType(), branch.materials(), branch.slabMaterials(),
                        branch.roadSegmentList(), spans, branch.targetY(), branch.ownerA2dKey(), branch.ownerB2dKey());
    }

    private static RoadSpan dependencyGap(RoadData branch, int first, int last) {
        return new RoadSpan(branch.roadSegmentList().get(first).middlePos(),
                branch.roadSegmentList().get(last).middlePos(), SpanType.PROTECTED_GAP, "dependency-lost-support");
    }

    private static boolean matches(Map<Long, Set<Integer>> surface, RoadData branch,
                                   ConstructionSpanMasks.Masks mask, int index) {
        var station = branch.roadSegmentList().get(index);
        int height = stationHeight(branch, index), minimum = height - 1, maximum = height + 1;
        if (mask.networkReuseAt(index)) {
            // 借道站不落块，接缝台阶取决于主路高程与相邻自建站。
            for (int neighbor : new int[]{index - 1, index + 1}) {
                if (neighbor < 0 || neighbor >= mask.size() || mask.networkReuseAt(neighbor)
                        || mask.protectedGapAt(neighbor)) continue;
                int adjacent = stationHeight(branch, neighbor);
                minimum = Math.max(minimum, adjacent - 1);
                maximum = Math.min(maximum, adjacent + 1);
            }
        }
        if (matches(surface, station.middlePos(), minimum, maximum)) return true;
        for (BlockPos point : station.positions()) if (matches(surface, point, minimum, maximum)) return true;
        return false;
    }

    private static Map<Long, Set<Integer>> surface(RoadData donor) {
        var columns = new HashMap<Long, Set<Integer>>();
        var mask = ConstructionSpanMasks.of(donor, 0);
        for (int i = 0; i < donor.roadSegmentList().size(); i++) {
            if (mask.protectedGapAt(i) || mask.networkReuseAt(i)) continue;
            var station = donor.roadSegmentList().get(i);
            int height = i < donor.targetY().size() ? donor.targetY().get(i) : station.middlePos().getY();
            columns.computeIfAbsent(key(station.middlePos()), ignored -> new HashSet<>()).add(height);
            for (BlockPos point : station.positions()) {
                columns.computeIfAbsent(key(point), ignored -> new HashSet<>()).add(height);
            }
        }
        return columns;
    }

    private static boolean matches(Map<Long, Set<Integer>> surface, BlockPos point, int minimum, int maximum) {
        var heights = surface.get(key(point));
        if (heights == null) return false;
        for (int height : heights) if (height >= minimum && height <= maximum) return true;
        return false;
    }

    private static int stationHeight(RoadData road, int index) {
        return index < road.targetY().size() ? road.targetY().get(index)
                : road.roadSegmentList().get(index).middlePos().getY();
    }

    private static long key(BlockPos point) {
        return ((long) point.getX() << 32) | (point.getZ() & 0xffffffffL);
    }
}
