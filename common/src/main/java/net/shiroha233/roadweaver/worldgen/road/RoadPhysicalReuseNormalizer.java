/* 文件职责：把互相覆盖的道路归一化成「物理归属唯一」——重复段只留一条路的方块。 */
package net.shiroha233.roadweaver.worldgen.road;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 按路宽优先、稳定指纹次序分配连续重叠路段的施工权。普通路及同层隧道逐站核对方向、高度和公共铺面列。
 * 桥身由共桥施工按实际完成的甲板处理。这里只改区块编译输入，保留存档中的原始跨度。
 *
 * @see RoadChunkPlanCompiler
 */
final class RoadPhysicalReuseNormalizer {

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private RoadPhysicalReuseNormalizer() {}

    /** 一段连续复用至少要多少站才算「真的重叠」，小于此值视为偶然擦碰。 */
    private static final int PHYSICAL_REUSE_MIN_RUN = 4;
    /** 让出方与保留方的目标高度最大差；超过说明是上下层不同的路，不能互相覆盖。 */
    private static final int PHYSICAL_REUSE_MAX_HEIGHT_DELTA = 1;
    /** 保留原匹配上界；桶宽取同样大小，每站只需查至多 3×3 个桶。 */
    private static final int MAX_OWNER_DISTANCE = 64;
    private static final int OWNER_CELL_SHIFT = 6;
    /** 沿主路前进时索引最多跳几步；跳太多说明匹配到的是另一段。 */
    private static final int PHYSICAL_REUSE_MAX_PRIMARY_INDEX_STEP = 8;

    static List<RoadData> normalizePhysicalOverlaps(List<RoadData> roads) {
        // 主路删除后可能只剩一条支路，仍要收回失去铺面支持的借道段。
        if (roads == null || roads.isEmpty()) return List.of();
        // 道路替换会改变查询顺序，实体施工所有者使用规范指纹，确保各区块选择一致。

        List<RoadData> ordered = new ArrayList<>(roads);
        ordered.sort(Comparator.comparingInt(RoadData::width).reversed()
                .thenComparingLong(RoadFingerprint::compute));
        Preparation preparation = new Preparation();
        for (int index = 0; index < ordered.size(); index++) {
            RoadData secondary = ordered.get(index);
            if (secondary == null || secondary.roadSegmentList() == null
                    || secondary.roadSegmentList().size() < PHYSICAL_REUSE_MIN_RUN) {
                continue;
            }
            boolean[] reused = new boolean[secondary.roadSegmentList().size()];
            // 密集/小批次直接枚举，避免为原本几乎全中的集合建候选和检查未来道路号。
            if (preparation.direct(ordered)) {
                for (int i = 0; i < index; i++) markPhysicalReuse(ordered.get(i), secondary, reused, false, preparation);
            } else {
                for (int candidate : preparation.candidates(ordered, secondary)) {
                    if (candidate >= index) break;
                    markPhysicalReuse(ordered.get(candidate), secondary, reused, false, preparation);
                }
            }
            RoadData body = hasTrue(reused) ? withPhysicalReuseSpans(secondary, reused) : secondary;
            // 前路收回的无主段已有人铺。后路复核旧借道时必须看到这份结果，避免重复收回。
            ordered.set(index, verifySurrenderedReuse(body, secondary, ordered, reused, preparation));
        }
        return List.copyOf(ordered);
    }

    /** 让出共用段的总量仅作节流诊断，实际归属仍由逐站掩码决定。 */
    static final java.util.concurrent.atomic.AtomicLong RECLAIMED_REUSE_STATIONS =
            new java.util.concurrent.atomic.AtomicLong();
    static volatile long lastReclaimLogNanos;

    /** 主路可能在规划后被裁短。原借道站只有在本次编译集合中仍有人铺设时才可跳过。 */
    private static RoadData verifySurrenderedReuse(RoadData body, RoadData original,
            List<RoadData> all, boolean[] reused, Preparation preparation) {
        if (original.spans() == null || original.spans().isEmpty()) return body;
        boolean[] surrendered = RoadChunkPlanCompiler.buildSpanMask(
                original.roadSegmentList(), original.spans(), SpanType.NETWORK_REUSE);
        if (surrendered == null || !hasTrue(surrendered)) return body;
        boolean[] claimed = new boolean[surrendered.length];
        if (preparation.direct(all)) {
            for (RoadData other : all) {
                if (other == null || other == original) continue;
                markPhysicalReuse(other, original, claimed, true, preparation);
            }
        } else {
            for (int candidate : preparation.candidates(all, original)) {
                RoadData other = all.get(candidate);
                if (other == null || other == original) continue;
                markPhysicalReuse(other, original, claimed, true, preparation);
            }
        }
        boolean[] keep = new boolean[surrendered.length];
        int dropped = 0;
        for (int i = 0; i < keep.length; i++) {
            boolean owned = reused != null && i < reused.length && reused[i];
            keep[i] = owned || (surrendered[i] && claimed[i]);
            if (surrendered[i] && !keep[i]) dropped++;
        }
        if (dropped == 0) return body;
        reportReclaimedReuse(dropped);
        return rebuildReuseSpans(body, keep);
    }

    static void reportReclaimedReuse(int dropped) {
        long total = RECLAIMED_REUSE_STATIONS.addAndGet(dropped);
        long now = System.nanoTime();
        if (now - lastReclaimLogNanos < 10_000_000_000L) return;
        lastReclaimLogNanos = now;
        LOGGER.info("【复用站点没有任何主路负责铺设，已收回并由当前道路施工】 " + "RoadWeaver reclaimed {} station(s) of NETWORK_REUSE that nobody paves "
                        + "(total {} this session); the marking road lays them itself instead of a gap.",
                dropped, total);
    }

    /** 从保留掩码重建NETWORK_REUSE，其他跨度保留，避免归一时丢桥隧信息。 */
    static RoadData rebuildReuseSpans(RoadData road, boolean[] keep) {
        List<RoadSpan> spans = new ArrayList<>();
        for (RoadSpan span : road.spans()) {
            if (span != null && span.type() != SpanType.NETWORK_REUSE) spans.add(span);
        }
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        int start = -1;
        for (int i = 0; i <= keep.length; i++) {
            boolean value = i < keep.length && keep[i];
            if (value && start < 0) start = i;
            if (!value && start >= 0) {
                BlockPos from = segments.get(start).middlePos();
                BlockPos to = segments.get(i - 1).middlePos();
                if (from != null && to != null) {
                    spans.add(new RoadSpan(from, to, SpanType.NETWORK_REUSE));
                }
                start = -1;
            }
        }
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    static boolean hasTrue(boolean[] values) {
        if (values == null) return false;
        for (boolean value : values) if (value) return true;
        return false;
    }

    static void markPhysicalReuse(RoadData primary, RoadData secondary, boolean[] reused) {
        markPhysicalReuse(primary, secondary, reused, false);
    }

    /** 新增借道跳过原有标记，复核旧借道时则允许这些站参与匹配。 */
    static void markPhysicalReuse(RoadData primary, RoadData secondary, boolean[] reused,
                                          boolean matchReuseStations) {
        markPhysicalReuse(primary, secondary, reused, matchReuseStations, new Preparation());
    }

    private static void markPhysicalReuse(RoadData primary, RoadData secondary, boolean[] reused,
            boolean matchReuseStations, Preparation preparation) {
        if (primary == null || secondary == null || reused == null
                || primary.roadSegmentList() == null || primary.roadSegmentList().size() < 2) return;
        var owners = preparation.owner(primary);
        if (owners.buckets.isEmpty()) return;
        SecondaryPrepared prepared = preparation.secondary(secondary, !matchReuseStations);
        boolean[] secondaryBlocked = prepared.blocked();
        List<RoadSegmentPlacement> sec = secondary.roadSegmentList();
        SpanKind[] secondaryKinds = prepared.kinds();
        int[] matches = new int[sec.size()];
        Arrays.fill(matches, -1);
        for (int i = 0; i < sec.size(); i++) {
            if (secondaryBlocked[i]) continue;
            RoadSegmentPlacement candidate = sec.get(i);
            if (candidate == null || candidate.middlePos() == null) continue;
            matches[i] = closestReuseOwner(owners, secondary, prepared.geometry(), i, secondaryKinds[i], candidate);
        }

        int runStart = -1;
        int previousPrimary = -1;
        for (int i = 0; i <= matches.length; i++) {
            int current = i < matches.length ? matches[i] : -1;
            boolean contiguous = current >= 0 && (runStart < 0
                    || Math.abs(current - previousPrimary) <= PHYSICAL_REUSE_MAX_PRIMARY_INDEX_STEP);
            if (contiguous) {
                if (runStart < 0) runStart = i;
                previousPrimary = current;
                continue;
            }
            if (runStart >= 0 && i - runStart >= PHYSICAL_REUSE_MIN_RUN) {
                for (int index = runStart; index < i; index++) reused[index] = true;
            }
            runStart = current >= 0 ? i : -1;
            previousPrimary = current;
        }
    }

    /** 只活在一次归一化调用中；归属依赖本次道路集合，不能跨编译缓存。 */
    static final class Preparation {
        private final Map<RoadData, OwnerStationIndex> owners = new java.util.IdentityHashMap<>();
        private final Map<RoadData, SecondaryPrepared[]> secondaries = new java.util.IdentityHashMap<>();
        // 归一化只改spans而不改站点；按精确道路实例准备，调用结束即释放，不能跨编译缓存归属。
        private Map<RoadData, RoadReuseGeometry> geometries;
        private final Map<RoadData, RoadReuseStationIndex> stationIndices = new java.util.IdentityHashMap<>();
        private RoadReuseCandidates candidates;
        boolean direct(List<RoadData> roads) {
            if (roads.size() < 16) return true;
            if (candidates == null) candidates = new RoadReuseCandidates(roads, MAX_OWNER_DISTANCE);
            return candidates.usesDirectEnumeration();
        }
        int[] candidates(List<RoadData> roads, RoadData road) {
            // 索引只依赖中心线；本轮归一化仅改spans，原/归一道路共用道路号但准备状态仍按实例隔离。
            if (candidates == null) candidates = new RoadReuseCandidates(roads, MAX_OWNER_DISTANCE);
            return candidates.nearby(road);
        }
        OwnerStationIndex owner(RoadData road) {
            return owners.computeIfAbsent(road, value -> indexPrimaryStations(value, geometry(value), stations(value)));
        }
        RoadReuseStationIndex stations(RoadData road) {
            // 相同实例的主人、次路和旧让出复核共用索引；跨度变更创建的新实例仍单独准备。
            return stationIndices.computeIfAbsent(road, value -> new RoadReuseStationIndex(value.roadSegmentList()));
        }
        RoadReuseGeometry geometry(RoadData road) {
            if (geometries == null) geometries = new java.util.IdentityHashMap<>();
            return geometries.computeIfAbsent(road, value -> new RoadReuseGeometry(value.roadSegmentList()));
        }
        SecondaryPrepared secondary(RoadData road, boolean blockReuse) {
            SecondaryPrepared[] modes = secondaries.computeIfAbsent(road, ignored -> new SecondaryPrepared[2]);
            int slot = blockReuse ? 1 : 0;
            if (modes[slot] == null) modes[slot] = new SecondaryPrepared(
                    physicalReuseBlocked(road, blockReuse, stations(road)),
                    spanKinds(road, blockReuse, stations(road)), geometry(road));
            return modes[slot];
        }
    }
    private record SecondaryPrepared(boolean[] blocked, SpanKind[] kinds, RoadReuseGeometry geometry) {}

    private static OwnerStationIndex indexPrimaryStations(RoadData road, RoadReuseGeometry geometry,
                                                          RoadReuseStationIndex index) {
        List<RoadSegmentPlacement> stations = road.roadSegmentList();
        boolean[] blocked = physicalReuseBlocked(road, false, index);
        var buckets = new Long2ObjectOpenHashMap<IntArrayList>();
        for (int i = 0; i < stations.size(); i++) {
            RoadSegmentPlacement station = stations.get(i);
            if (blocked[i] || station == null || station.middlePos() == null) continue;
            BlockPos center = station.middlePos();
            buckets.computeIfAbsent(ownerCellKey(center.getX() >> OWNER_CELL_SHIFT,
                    center.getZ() >> OWNER_CELL_SHIFT), key -> new IntArrayList()).add(i);
        }
        return new OwnerStationIndex(road, stations, spanKinds(road, true, index), buckets, geometry);
    }

    private static int closestReuseOwner(OwnerStationIndex primary, RoadData secondary, RoadReuseGeometry geometry,
                                                int i, SpanKind secondaryKind,
                                                RoadSegmentPlacement candidate) {
        BlockPos center = candidate.middlePos();
        int x = center.getX();
        int z = center.getZ();
        // 对负坐标也向下取整；先用 long 算窗口两端，避免偏移在边界回绕。
        int minX = (int) (((long) x - MAX_OWNER_DISTANCE) >> OWNER_CELL_SHIFT);
        int maxX = (int) (((long) x + MAX_OWNER_DISTANCE) >> OWNER_CELL_SHIFT);
        int minZ = (int) (((long) z - MAX_OWNER_DISTANCE) >> OWNER_CELL_SHIFT);
        int maxZ = (int) (((long) z + MAX_OWNER_DISTANCE) >> OWNER_CELL_SHIFT);
        int best = -1;
        long bestDistance = MAX_OWNER_DISTANCE + 1;
        int targetY = RoadChunkPlanCompiler.targetAt(secondary.targetY(), i, center.getY());
        for (int bz = minZ; bz <= maxZ; bz++) {
            for (int bx = minX; bx <= maxX; bx++) {
                IntArrayList bucket = primary.buckets.get(ownerCellKey(bx, bz));
                if (bucket == null) continue;
                for (int k = 0; k < bucket.size(); k++) {
                    int j = bucket.getInt(k);
                    RoadSegmentPlacement owner = primary.stations.get(j);
                    BlockPos ownerCenter = owner.middlePos();
                    long distance = Math.max(Math.abs((long) x - ownerCenter.getX()),
                            Math.abs((long) z - ownerCenter.getZ()));
                    // 桶的遍历顺序不同于原全扫；等距时显式保留主路站序最早者。
                    if (distance > MAX_OWNER_DISTANCE || distance > bestDistance
                            || (distance == bestDistance && j >= best)) continue;
                    SpanKind primaryKind = primary.kinds[j];
                    // XZ足迹不含高度；隧道也必须处于同层，否则次路会整段让出给根本不在该层的主人。
                    // 先比较持久目标Y，顺便避免为已确定分层的候选准备方向和占地；long差防溢出误认。
                    if (Math.abs((long) targetY - RoadChunkPlanCompiler.targetAt(primary.road.targetY(), j,
                            ownerCenter.getY())) > PHYSICAL_REUSE_MAX_HEIGHT_DELTA
                            || !physicalSpanKindCompatible(primaryKind, secondaryKind)
                            || !geometry.directionCompatible(i, primary.geometry, j)) continue;
                    // 借道会跳过整站施工，保留方须覆盖全部铺面列。
                    if (!primary.geometry.covers(j, candidate)) continue;
                    best = j;
                    bestDistance = distance;
                }
            }
        }
        return best;
    }

    private static long ownerCellKey(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    private record OwnerStationIndex(RoadData road, List<RoadSegmentPlacement> stations,
                                     SpanKind[] kinds, Long2ObjectOpenHashMap<IntArrayList> buckets,
                                     RoadReuseGeometry geometry) {
    }

    static boolean[] physicalReuseBlocked(RoadData road, boolean blockNetworkReuse) {
        return physicalReuseBlocked(road, blockNetworkReuse, new RoadReuseStationIndex(road.roadSegmentList()));
    }

    private static boolean[] physicalReuseBlocked(RoadData road, boolean blockNetworkReuse,
                                                  RoadReuseStationIndex index) {
        boolean[] blocked = new boolean[road.roadSegmentList().size()];
        // 无跨度的普通道路无需为查不到的端点建索引。
        if (road.spans() == null || road.spans().isEmpty()) return blocked;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.start() == null || span.end() == null) continue;
            boolean blocksReuse = switch (span.type()) {
                // 涵洞不是普通路面，不能交给另一条道路的切填或铺装。
                case BRIDGE, ROAD_CROSSING, CULVERT, PROTECTED_GAP -> true;
                case NETWORK_REUSE -> blockNetworkReuse;
                // 隧道可以提供实体共用，认领前须核对跨度类型兼容。

                default -> false;
            };
            if (!blocksReuse) continue;
            int start = index.last(span.start());
            int end = index.last(span.end());
            if (start < 0 || end < 0) continue;
            for (int i = Math.min(start, end); i <= Math.max(start, end); i++) blocked[i] = true;
        }
        return blocked;
    }

    static boolean physicalSpanKindCompatible(SpanKind first, SpanKind second) {
        if (first == SpanKind.TUNNEL || second == SpanKind.TUNNEL) {
            return first == SpanKind.TUNNEL && second == SpanKind.TUNNEL;
        }
        return first == SpanKind.ORDINARY && second == SpanKind.ORDINARY;
    }

    static SpanKind[] spanKinds(RoadData road) {
        return spanKinds(road, true);
    }

    /** 按调用用途解释共用段的物理类别，匹配复用时可看真实表面，所有权分配时不能二次认领。
    *
    * @param networkReuseIsOther 为 true（原有语义）时 NETWORK_REUSE 站点算
    *        {@link SpanKind#OTHER}，于是既不能当主人、也不能被认领；
    *        为 false 时它们保留物理类别（通常是 ORDINARY）—— 只用于
    *        {@code matchReuseStations == true} 那一问：「这段让出去的路，
    *        真的有人铺吗」。让出这个标记本身不该成为「没人能铺」的理由。
    */
    static SpanKind[] spanKinds(RoadData road, boolean networkReuseIsOther) {
        return spanKinds(road, networkReuseIsOther, new RoadReuseStationIndex(
                road == null ? List.of() : road.roadSegmentList()));
    }

    private static SpanKind[] spanKinds(RoadData road, boolean networkReuseIsOther, RoadReuseStationIndex index) {
        int size = road == null || road.roadSegmentList() == null ? 0 : road.roadSegmentList().size();
        SpanKind[] kinds = new SpanKind[size];
        Arrays.fill(kinds, SpanKind.ORDINARY);
        markSpanKind(kinds, road, SpanType.TUNNEL, SpanKind.TUNNEL, index);
        markSpanKind(kinds, road, SpanType.TUNNEL_JUNCTION, SpanKind.TUNNEL, index);
        markSpanKind(kinds, road, SpanType.BRIDGE, SpanKind.OTHER, index);
        markSpanKind(kinds, road, SpanType.ROAD_CROSSING, SpanKind.OTHER, index);
        // 验证已经让出去的施工段时，也不能用涵洞承接普通铺装。
        markSpanKind(kinds, road, SpanType.CULVERT, SpanKind.OTHER, index);
        markSpanKind(kinds, road, SpanType.PROTECTED_GAP, SpanKind.OTHER, index);
        if (networkReuseIsOther) {
            markSpanKind(kinds, road, SpanType.NETWORK_REUSE, SpanKind.OTHER, index);
        }
        return kinds;
    }

    private static void markSpanKind(SpanKind[] kinds, RoadData road,
                                     SpanType type, SpanKind kind, RoadReuseStationIndex index) {
        // 只索引确实出现的跨度类型，避免一条长路为不存在的类型反复装箱。
        if (road == null || road.spans() == null || kinds.length == 0
                || road.spans().stream().noneMatch(span -> span != null && span.type() == type)) return;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != type || span.start() == null || span.end() == null) continue;
            int start = index.last(span.start());
            int end = index.last(span.end());
            if (start < 0 || end < 0) continue;
            for (int i = Math.min(start, end); i <= Math.max(start, end) && i < kinds.length; i++) {
                kinds[i] = kind;
            }
        }
    }

    private enum SpanKind {
        ORDINARY,
        TUNNEL,
        OTHER
    }

    static RoadData withPhysicalReuseSpans(RoadData road, boolean[] reused) {
        List<RoadSpan> spans = new ArrayList<>(road.spans());
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        int start = -1;
        for (int i = 0; i <= reused.length; i++) {
            boolean value = i < reused.length && reused[i];
            if (value && start < 0) start = i;
            if (!value && start >= 0) {
                int end = i - 1;
                if (end - start + 1 >= PHYSICAL_REUSE_MIN_RUN) {
                    BlockPos from = segments.get(start).middlePos();
                    BlockPos to = segments.get(end).middlePos();
                    if (from != null && to != null) spans.add(new RoadSpan(from, to, SpanType.NETWORK_REUSE));
                }
                start = -1;
            }
        }
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    static boolean footprintsIntersect(RoadSegmentPlacement first, RoadSegmentPlacement second) {
        return RoadReuseGeometry.intersects(first, second);
    }

}
