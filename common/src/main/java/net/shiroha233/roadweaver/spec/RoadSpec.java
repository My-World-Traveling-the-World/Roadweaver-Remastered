/* 文件职责：构建道路规格诊断视图，核对站点、高程及跨度索引的一致性。 */
package net.shiroha233.roadweaver.spec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import net.minecraft.core.BlockPos;

import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;

/**
 * 道路规格诊断视图将站点、高程和跨度对齐到站索引，构造时检查长度、区间顺序与边界。
 * <p>直接构造时沿用调用方的stations和profile引用，调用方须在使用期间保持它们稳定。
 * from/of复制高度值为数组，sections在构造时冻结。道路改变后须重新创建视图。</p>
 * @see #from(RoadData)
 */
public record RoadSpec(
        /** 中心线站序列（与 {@code RoadData.roadSegmentList()} 同一对象，不复制）。 */
        List<RoadSegmentPlacement> stations,
        /** 每站目标路面高度（与 {@code RoadData.targetY()} 同尺寸）。 */
        int[] profile,
        /** 按起始站升序排列，停铺、借道和路口标记可以覆盖实体跨度。 */
        List<Section> sections,
        long ownerA2dKey,
        long ownerB2dKey) {

    /** 一个区间：类型 + 站索引闭区间。 */
    public record Section(SpanType type, int fromStation, int toStation) {

        /** 覆盖的站数。 */
        public int length() {
            return toStation - fromStation + 1;
        }

        /** 是否包含某站。 */
        public boolean covers(int station) {
            return station >= fromStation && station <= toStation;
        }
    }

    /** 构造失败时抛这个 —— 带上足够定位的上下文，不用去猜。 */
    public static final class SpecViolationException extends IllegalStateException {
        public SpecViolationException(String message) {
            super(message);
        }
    }

    public RoadSpec {
        if (stations == null) throw new SpecViolationException("stations 不能为 null");
        if (profile == null) throw new SpecViolationException("profile 不能为 null");
        if (profile.length != stations.size()) {
            throw new SpecViolationException("剖面长度与站数不一致：profile=" + profile.length
                    + " stations=" + stations.size() + "（这两者必须是同一批站，否则后面每一次"
                    + "「按站取高度」都在越界或错位）");
        }
        sections = List.copyOf(sections);
        int previousStart = -1;
        Section physical = null;
        for (Section s : sections) {
            if (s.fromStation() < 0 || s.toStation() >= stations.size()) {
                throw new SpecViolationException("区间越界：" + s + "，站数=" + stations.size());
            }
            if (s.fromStation() > s.toStation()) {
                throw new SpecViolationException("区间起止颠倒：" + s);
            }
            if (s.fromStation() < previousStart) {
                throw new SpecViolationException("区间未排序：" + s);
            }
            previousStart = s.fromStation();
            // 施工掩码独立保存保护、借道和路口信息。它们不会结束桥隧，也不能遮住桥隧冲突。
            if (overlay(s.type())) continue;
            if (physical != null && s.fromStation() <= physical.toStation()) {
                if (physical.type() != SpanType.ROAD_CROSSING || s.type() != SpanType.ROAD_CROSSING) {
                    throw new SpecViolationException("实体区间重叠：" + physical + " 与 " + s);
                }
                if (physical.toStation() >= s.toStation()) continue;
            }
            physical = s;
        }
    }

    private static boolean overlay(SpanType type) {
        return switch (type) {
            case PROTECTED_GAP, NETWORK_REUSE, JUNCTION_ANCHOR, TUNNEL_JUNCTION -> true;
            case BRIDGE, TUNNEL, CULVERT, ROAD_CROSSING -> false;
        };
    }

    /**
     * 从 {@link RoadData} 构造。
     *
     * <h2>区间如何解析成站索引</h2>
     * <p>优先用 {@code BlockPos.equals} 精确匹配中间站 —— 命中率最高、语义最硬。
     * 精确匹配不到时退到「同 XZ 且全序列唯一」的匹配（路网合并会重建站序列导致 Y 漂一格），
     * 但<b>同 XZ 出现多个站就视为歧义直接失败</b> —— 宁可报错，也不要静默错配出一条自交的路。</p>
     *
     * <p>解析失败不再「跳过这段」，而是抛 {@link SpecViolationException}：
     * 跳过正是当年那座桥被静默丢掉的机制。</p>
     */
    public static RoadSpec from(RoadData data) {
        if (data == null) throw new SpecViolationException("data 不能为 null");
        return of(data.roadSegmentList(), data.targetY(), data.spans(),
                data.ownerA2dKey(), data.ownerB2dKey());
    }

    /**
     * 直接由三套事实构造 —— 不需要先有 {@link RoadData}。
     *
     * <h2>为什么要单独开这个入口</h2>
     * <p>规划中途（区间刚提取、剖面刚算完）手里只有这三样东西，还没有 {@code RoadData}。
     * 而且 {@code RoadData} 的静态 {@code CODEC} 会触发 {@code BlockState} 类初始化，
     * 在纯 JUnit 环境里不可用 —— 解析逻辑必须能脱离它单独被测。</p>
     *
     * <p>{@link #from(RoadData)} 只是这个方法的适配器：校验与解析只写在这里一处。</p>
     */
    public static RoadSpec of(List<RoadSegmentPlacement> stations, List<Integer> targetY,
                              List<RoadSpan> spans, long ownerA2dKey, long ownerB2dKey) {
        if (stations == null) throw new SpecViolationException("roadSegmentList 为 null");
        if (targetY == null) throw new SpecViolationException("targetY 为 null");

        int[] profile = new int[targetY.size()];
        for (int i = 0; i < profile.length; i++) {
            Integer v = targetY.get(i);
            if (v == null) {
                throw new SpecViolationException("targetY[" + i + "] 为 null —— 剖面里不允许出现空洞");
            }
            profile[i] = v;
        }

        List<Section> sections = new ArrayList<>();
        if (spans != null) {
            for (RoadSpan span : spans) {
                if (span == null) continue;
                int from = resolveStation(stations, span.start(), "start", span);
                int to = resolveStation(stations, span.end(), "end", span);
                sections.add(new Section(span.type(), Math.min(from, to), Math.max(from, to)));
            }
        }
        sections.sort((a, b) -> Integer.compare(a.fromStation(), b.fromStation()));

        return new RoadSpec(stations, profile, sections, ownerA2dKey, ownerB2dKey);
    }

    private static int resolveStation(List<RoadSegmentPlacement> stations, BlockPos pos,
                                      String which, RoadSpan span) {
        if (pos == null) {
            throw new SpecViolationException("区间 " + span + " 的 " + which + " 为 null");
        }
        for (int i = 0; i < stations.size(); i++) {
            BlockPos middle = stations.get(i) == null ? null : stations.get(i).middlePos();
            if (pos.equals(middle)) return i;
        }
        int hit = -1;
        for (int i = 0; i < stations.size(); i++) {
            BlockPos middle = stations.get(i) == null ? null : stations.get(i).middlePos();
            if (middle == null) continue;
            if (middle.getX() == pos.getX() && middle.getZ() == pos.getZ()) {
                if (hit >= 0) {
                    throw new SpecViolationException("区间 " + span + " 的 " + which
                            + " 在站序列里有多个同 XZ 候选（" + hit + " 与 " + i
                            + "）—— 歧义必须失败，静默选一个会配出错误的路段归属");
                }
                hit = i;
            }
        }
        if (hit >= 0) return hit;
        throw new SpecViolationException("区间 " + span + " 的 " + which + " 在站序列里找不到对应站"
                + "（精确匹配与同 XZ 唯一匹配都失败）—— 这正是「桥被静默丢掉」的原始机制");
    }

    /** 站数。 */
    public int stationCount() {
        return stations.size();
    }

    /** 第 i 站的剖面高度。 */
    public int heightAt(int station) {
        return profile[station];
    }

    /** 优先显示停铺，其次借道，再显示实体跨度与路口标记。 */
    public Section sectionAt(int station) {
        Section result = null;
        for (Section s : sections) {
            if (s.fromStation() > station) break;
            if (!s.covers(station)) continue;
            if (s.type() == SpanType.PROTECTED_GAP) return s;
            if (result == null || s.type() == SpanType.NETWORK_REUSE
                    || (result.type() != SpanType.NETWORK_REUSE && !overlay(s.type()))) result = s;
        }
        return result;
    }

    /** 某类型的全部区间。 */
    public List<Section> sectionsOf(SpanType type) {
        List<Section> out = new ArrayList<>();
        for (Section s : sections) {
            if (s.type() == type) out.add(s);
        }
        return Collections.unmodifiableList(out);
    }

    /** 未被任何区间覆盖的站数（诊断用：应当等于「普通路面」站数）。 */
    public int uncoveredStations() {
        int covered = 0;
        int next = 0;
        for (Section section : sections) {
            int start = Math.max(next, section.fromStation());
            if (start > section.toStation()) continue;
            next = section.toStation() + 1;
            covered += next - start;
        }
        return stationCount() - covered;
    }
}
