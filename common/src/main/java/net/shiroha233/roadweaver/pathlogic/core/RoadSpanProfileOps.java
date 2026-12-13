/* 文件职责：合并桥隧模式，处理端点接坡、过水路面下界和桥隧相邻站的高度衔接。 */
package net.shiroha233.roadweaver.pathlogic.core;
import net.shiroha233.roadweaver.pathlogic.structures.EndpointOwnerResolver;

import net.shiroha233.roadweaver.pathlogic.profile.ModeDpBridge;

import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeDeckProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import java.util.*;
import java.util.concurrent.CancellationException;

/**
 * 特殊跨度和端点的纵断面处理。跨度回写只调整角色，路面高度由求坡和接坡步骤处理。
 * 已知结构、村庄和出生点按固定入口识别。其他端点可由共享高度注册表提供锁定剖面。
 */
public final class RoadSpanProfileOps {
    /** 含首尾站号的物理跨度索引区间。 */
    record SpanRange(int start, int end, SpanType type) {
    }

    /**
     * 首次定稿、施工改线后重新求坡、末尾路幅旁路后共用此入口，各自消费本轮线程暂存的模式解。
     * 关闭回写或没有可用解时返回原列表。有解时只重建普通桥和隧道，保留短跨、涵洞、隧道交汇、
     * 路网借道、交汇锚点和保护缺口。端点键及阶段名仅用于诊断。
     */
    static List<RoadSpan> applySpanWriteback(List<RoadSpan> current, long ownerA2d, long ownerB2d, String phase) {
        if (!ModeDpBridge.writebackEnabled()) return current;
        ModeDpBridge.Stash stash = ModeDpBridge.consumeStash();
        if (stash == null) {
            Road.LOGGER.info("【没有暂存跨度解，保留当前跨度】 " + "RoadWeaver [SPAN-WB] phase={} no stashed solution, keeping legacy spans"
                            + " connection={}->{} {}",
                    phase, ownerA2d, ownerB2d, ModeDpBridge.writebackStats());
            return current;
        }
        List<RoadSpan> merged = ModeDpBridge.mergeByModes(
                current, stash.solution().modes(), stash.centers(), stash.stations());
        ModeDpBridge.noteWritebackApplied();
        Road.LOGGER.info("【跨度解已写回道路数据】 " + "RoadWeaver [SPAN-WB] phase={} spans written back connection={}->{}"
                        + " before={} after={} {}",
                phase, ownerA2d, ownerB2d, current.size(), merged.size(), ModeDpBridge.writebackStats());
        return merged;
    }

    /** 使用当前站序列的精确端点；拒绝靠最近坐标扩大隧道权限。 */
    public static boolean[] excavationMask(List<BlockPos> centers, List<RoadSpan> spans) {
        var positions = RoadSpanStationIndex.firstMatch(centers);
        var mask = new boolean[centers.size()];
        for (var span : spans) {
            if (span.type() != SpanType.TUNNEL && span.type() != SpanType.TUNNEL_JUNCTION) continue;
            var a = positions.findExact(span.start());
            var b = positions.findExact(span.end());
            if (a == null || b == null) throw new IllegalArgumentException("隧道跨度与当前站序列不一致");
            Arrays.fill(mask, Math.min(a, b), Math.max(a, b) + 1, true);
        }
        return mask;
    }
    /** 村庄、出生点或结构快照中已知标识的同平面位置按共享高程端点处理。 */
    public static boolean isSharedElevationEndpoint(ServerLevel level,
                                                     StructureConnection connection,
                                                     boolean from) {
        if (level == null || connection == null) return false;
        BlockPos endpoint = from ? connection.from() : connection.to();
        if (endpoint == null) return false;
        if (EndpointOwnerResolver.isVillageEndpoint(level, connection, from)) return true;
        BlockPos spawn = level.getSharedSpawnPos();
        if (spawn != null && spawn.getX() == endpoint.getX()
                && spawn.getZ() == endpoint.getZ()) {
            return true;
        }
        StructureFileStorage.StructureSnapshot snapshot =
                StructureFileStorage.getStructureSnapshot(level);
        if (snapshot == null || snapshot.locations() == null) return false;
        for (StructureInfo info : snapshot.locations().structureInfos()) {
            if (info == null || info.pos() == null) continue;
            // 未知端点通过共享高度注册表协商接坡。

            if (!StructureInfo.isKnownId(info.structureId())) continue;
            if (info.pos().getX() == endpoint.getX()
                    && info.pos().getZ() == endpoint.getZ()) {
                return true;
            }
        }
        return false;
    }

    /** 仅未知且非村庄/出生点的端点参与共享高度协商，避免改写既有固定入口。 */
    public static boolean isUnknownStructureEndpoint(ServerLevel level,
                                                     StructureConnection connection,
                                                     boolean from) {
        if (level == null || connection == null) return false;
        BlockPos endpoint = from ? connection.from() : connection.to();
        if (endpoint == null) return false;
        if (EndpointOwnerResolver.isVillageEndpoint(level, connection, from)) return false;
        BlockPos spawn = level.getSharedSpawnPos();
        if (spawn != null && spawn.getX() == endpoint.getX()
                && spawn.getZ() == endpoint.getZ()) {
            return false;
        }
        StructureFileStorage.StructureSnapshot snapshot =
                StructureFileStorage.getStructureSnapshot(level);
        if (snapshot != null && snapshot.locations() != null) {
            for (StructureInfo info : snapshot.locations().structureInfos()) {
                if (info == null || info.pos() == null) continue;
                if (info.pos().getX() == endpoint.getX()
                        && info.pos().getZ() == endpoint.getZ()) {
                    return !StructureInfo.isKnownId(info.structureId())
                            && !StructureInfo.isVillageId(info.structureId());
                }
            }
        }
        // 快照未匹配到端点时，交由端点解析器复核，仍未识别则允许参与共享高度协商。

        return !EndpointOwnerResolver.isKnownStructureEndpoint(level, connection, from);
    }

    /** 从固定端点向指定方向逐站限制相邻高差，最多处理 limit 站，端点高度保持固定。 */
    public static void constrainEndpointRamp(int[] profile, int endpoint,
                                              int direction, int limit) {
        int previous = endpoint;
        for (int distance = 1, index = endpoint + direction;
             distance <= limit && index >= 0 && index < profile.length;
             distance++, index += direction) {
            int current = profile[index];
            if (current > profile[previous] + 1) current = profile[previous] + 1;
            else if (current < profile[previous] - 1) current = profile[previous] - 1;
            profile[index] = current;
            previous = index;
        }
    }

    public static List<Integer> toIntegerList(int[] values) {
        if (values == null || values.length == 0) return List.of();
        List<Integer> result = new ArrayList<>(values.length);
        for (int value : values) result.add(value);
        return result;
    }

    /** 以桥、短跨或涵洞的两端为锚点，在剖面副本上向外压低过陡的缓冲站和相邻桥隧段。 */
    public static int[] closeTunnelWaterBoundary(int[] profile, List<BlockPos> centers,
                                                  List<RoadSpan> spans) {
        if (profile == null || profile.length < 2 || centers == null || spans == null) return profile;
        var stationIndex = RoadSpanStationIndex.firstMatch(centers);
        boolean[] elevated = new boolean[profile.length];
        for (RoadSpan span : spans) {
            if (span == null || span.start() == null || span.end() == null) continue;
            if (span.type() != SpanType.TUNNEL && span.type() != SpanType.TUNNEL_JUNCTION
                    && span.type() != SpanType.BRIDGE) continue;
            Integer start = stationIndex.findExact(span.start());
            Integer end = stationIndex.findExact(span.end());
            if (start == null || end == null) continue;
            for (int k = Math.min(start, end); k <= Math.max(start, end); k++) elevated[k] = true;
        }
        int[] result = profile.clone();
        int k = 12;
        int maxBuffer = 2;
        for (RoadSpan span : spans) {
            if (span == null || span.start() == null || span.end() == null) continue;
            if (span.type() != SpanType.BRIDGE && span.type() != SpanType.ROAD_CROSSING && span.type() != SpanType.CULVERT) continue;
            Integer start = stationIndex.findExact(span.start());
            Integer end = stationIndex.findExact(span.end());
            if (start == null || end == null) continue;
            int lo = Math.min(start, end);
            int hi = Math.max(start, end);
            closeSpanSide(result, elevated, lo, -1, k, maxBuffer);
            closeSpanSide(result, elevated, hi, 1, k, maxBuffer);
        }
        return result;
    }

    /** 锚点外先允许有限个缓冲站，进入连续桥隧段后遇普通站即停。只降低超过每站一格上界的站。 */
    public static void closeSpanSide(int[] profile, boolean[] elevated, int boundary,
                                      int direction, int maxDistance, int maxBuffer) {
        int anchor = profile[boundary];
        int buffersSeen = 0;
        boolean sawElevated = false;
        for (int step = 1, i = boundary + direction; step <= maxDistance && i >= 0 && i < profile.length; i += direction, step++) {
            if (elevated[i]) {
                sawElevated = true;
            } else if (sawElevated) {
                break;
            } else {
                buffersSeen++;
                if (buffersSeen > maxBuffer) break;
            }
            int expected = anchor + step;
            if (profile[i] <= expected) break;
            profile[i] = expected;
        }
    }

    public static void applyCrossingProfiles(List<BlockPos> centers,
                                              int[] profile,
                                              List<SpanRange> ranges,
                                              RoadGenerationConfig cfg,
                                              java.util.function.IntUnaryOperator waterY,
                                              int[] shortDeckFloors) {
        int deckClearance = Math.max(1, cfg.bridgeDeckClearance());
        // 按起站顺序计算桥面下界，邻近长桥的后跨下界至少与前跨相同。写入剖面时沿用输入顺序。
        int nRanges = ranges.size();
        Integer[] order = new Integer[nRanges];
        for (int ri = 0; ri < nRanges; ri++) order[ri] = ri;
        java.util.Arrays.sort(order, java.util.Comparator.comparingInt(ri -> ranges.get(ri).start()));
        int[] hwByRange = new int[nRanges];
        int[] deckByRange = new int[nRanges];
        for (int ri : order) {
            SpanRange range = ranges.get(ri);
            hwByRange[ri] = Integer.MIN_VALUE;
            for (int i = range.start(); i <= range.end(); i++)
                hwByRange[ri] = Math.max(hwByRange[ri], waterY.applyAsInt(i));
            deckByRange[ri] = BridgeDeckProfile.minimumDeckY(
                    hwByRange[ri],
                    centers.get(range.start()).getY(),
                    centers.get(range.end()).getY(),
                    range.type() == SpanType.BRIDGE ? deckClearance
                            : net.shiroha233.roadweaver.core.constants.RoadConstants.SHALLOW_WATER_DECK_CLEARANCE);
        }
        SpanType[] spanTypes = new SpanType[nRanges];
        int[] spanStarts = new int[nRanges];
        int[] spanEnds = new int[nRanges];
        for (int ri = 0; ri < nRanges; ri++) {
            spanTypes[ri] = ranges.get(ri).type();
            spanStarts[ri] = ranges.get(ri).start();
            spanEnds[ri] = ranges.get(ri).end();
        }
        BridgeDeckProfile.enforceAdjacentBridgeContinuity(deckByRange, spanTypes, spanStarts, spanEnds);
        for (int ri = 0; ri < nRanges; ri++) {
            SpanRange range = ranges.get(ri);
            throwIfInterrupted();
            // 诊断中的最低桥面是按水位或两岸高度计算的下界，具体落面还取决于跨度类型与接坡。
            int highestWater = hwByRange[ri];
            int minimumDeck = deckByRange[ri];
            org.slf4j.LoggerFactory.getLogger(Road.class).info(
                    "【桥面高度下界及水位净空判定】 " + "RoadWeaver [ROAD-BRIDGE-DECK] range={}..{} type={} highestWater={} minimumDeck={}"
                            + " stationYStart={} stationYEnd={} clearance={}",
                    range.start(), range.end(), range.type(),
                    highestWater == Integer.MIN_VALUE ? "none" : highestWater,
                    minimumDeck, centers.get(range.start()).getY(), centers.get(range.end()).getY(),
                    deckClearance);
            if (highestWater == Integer.MIN_VALUE && isCanyonRange(centers, range.start(), range.end())) {
                BridgeDeckProfile.applyStableBankRanges(
                        profile, centers.stream().mapToInt(BlockPos::getY).toArray(),
                        List.of(new int[]{range.start(), range.end()}), Integer.MIN_VALUE);
            } else if (range.type() != SpanType.BRIDGE) {
                // 短跨和涵洞复用求解前的逐站水位及岸线下界，配置桥面余量只用于长桥。
                applyShortFordClearance(profile, range, shortDeckFloors, cfg);
            } else {
                BridgeDeckProfile.applyFixedRange(profile, range.start(), range.end(), minimumDeck,
                        cfg.bridgeRampSegments());
            }
        }
    }

    static int shortCrossingMaxWidth() {
        return ConfigService.routeSettings().planning().shortCrossingMaxWidthBlocks();
    }

    /** 为短涉水段整理连续净空与岸边接坡。 */
    public static void applyShortFordClearance(int[] profile,
                                                SpanRange range,
                                                int[] floors,
                                                RoadGenerationConfig cfg) {
        if (floors == null) return;
        boolean lifted = false;
        for (int i = range.start(); i <= range.end(); i++) {
            if (floors[i] != Integer.MIN_VALUE && profile[i] < floors[i]) {
                profile[i] = floors[i];
                lifted = true;
            }
        }
        if (!lifted) return;
        int ramp = Math.max(0, cfg.bridgeRampSegments());
        rampOntoBank(profile, range.start() - 1, -1, ramp);
        rampOntoBank(profile, range.end() + 1, +1, ramp);
    }

    /** 从抬高的跨度向岸侧逐站延伸，每站至多在原高度上增加一格，遇到齐平或更高的岸面即停。 */
    public static void rampOntoBank(int[] profile, int from, int direction, int ramp) {
        int previousIndex = from - direction;
        if (previousIndex < 0 || previousIndex >= profile.length) return;
        int previous = profile[previousIndex];
        for (int step = 0; step < ramp; step++) {
            int index = from + direction * step;
            if (index < 0 || index >= profile.length) return;
            if (profile[index] >= previous) return;
            profile[index] = Math.min(previous, profile[index] + 1);
            previous = profile[index];
        }
    }

    public static boolean isCanyonRange(List<BlockPos> centers, int start, int end) {
        if (centers == null || centers.size() < 5) return false;
        int left = Math.max(0, start - 2);
        int right = Math.min(centers.size() - 1, end + 2);
        if (left >= start || right <= end) return false;
        int bank = Math.min(centers.get(left).getY(), centers.get(right).getY());
        int lowest = Integer.MAX_VALUE;
        for (int i = start; i <= end; i++) {
            throwIfInterrupted();
            lowest = Math.min(lowest, centers.get(i).getY());
        }
        return bank - lowest >= 10;
    }

    public static void throwIfInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Road generation interrupted");
        }
    }

    public static String summarizeSpans(List<RoadSpan> spans) {
        if (spans == null || spans.isEmpty()) return "tunnel=0 bridge=0 crossing=0 netReuse=0";
        int tunnel = 0;
        int bridge = 0;
        int crossing = 0;
        int netReuse = 0;
        int protectedGap = 0;
        for (RoadSpan span : spans) {
            if (span == null) continue;
            switch (span.type()) {
                case TUNNEL, TUNNEL_JUNCTION -> tunnel++;
                case BRIDGE -> bridge++;
                case ROAD_CROSSING -> crossing++;
                case NETWORK_REUSE -> netReuse++;
                case PROTECTED_GAP -> protectedGap++;
                default -> { }
            }
        }
        return "tunnel=" + tunnel + " bridge=" + bridge + " crossing=" + crossing
                + " netReuse=" + netReuse + " protectedGap=" + protectedGap;
    }
}
