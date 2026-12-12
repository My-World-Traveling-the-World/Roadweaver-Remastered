/* 文件职责：区分水桥桥身、桥内干列和外侧旱岸，给纵断面提供连续的施工窗口。 */
package net.shiroha233.roadweaver.pathlogic.profile;

final class BridgeProfileWindows {
    private BridgeProfileWindows() {}

    static void apply(int[] terrain, boolean[] crossing, int fill, ProfileDpSource.Constraints constraints,
                      int[] lo, int[] hi, int[] pin, boolean[] fixed) {
        if (crossing == null) return;
        int[] floor = constraints.deckFloor();
        for (int start = 0; start < terrain.length; ) {
            if (!crossing[start]) { start++; continue; }
            int end = start + 1;
            while (end < terrain.length && crossing[end]) end++;
            int wet = start;
            if (floor != null) while (wet < end && floor[wet] == Integer.MIN_VALUE) wet++;
            if (floor == null || wet == end) {
                // 不涉水的跨度仍用地形弦线，没有水位证据时不能人为抬高整段。
                for (int i = start; i < end; i++) {
                    if (fixed[i]) continue;
                    int chord = end - start == 1 ? terrain[start] : terrain[start]
                            + Math.round((terrain[end - 1] - terrain[start]) * (i - start) / (float) (end - start - 1));
                    pin[i] = lo[i] = hi[i] = chord;
                    fixed[i] = true;
                }
            } else {
                // 水位决定桥身下界，桥跨内的旱站保留接岸所需的切方下界。
                bridgeStation(wet, floor[wet], fill, constraints, lo, hi, fixed);
                for (int next = wet + 1; next < end; next++) {
                    if (floor[next] == Integer.MIN_VALUE) continue;
                    // 同一桥面中间的干列不应落回沙洲，也不该被旱山坡拉高。
                    for (int i = wet + 1; i < next; i++) {
                        bridgeStation(i, Math.min(floor[wet], floor[next]), fill, constraints, lo, hi, fixed);
                    }
                    bridgeStation(next, floor[next], fill, constraints, lo, hi, fixed);
                    wet = next;
                }
                // 高岸之间的桥面可由桥墩承托。用跨外紧邻两岸限定可抬升的高度，
                // 覆盖已归入桥跨的干坡脚，跨外普通路基仍按原填方预算施工。
                if (start > 0 && end < terrain.length) {
                    int bank = Math.max(terrain[start - 1], terrain[end]);
                    for (int i = start; i < end; i++) {
                        if (!fixed[i] && !constraints.covered(i)) hi[i] = Math.max(hi[i], bank);
                    }
                }
            }
            start = end;
        }
    }

    private static void bridgeStation(int i, int floor, int fill, ProfileDpSource.Constraints constraints,
                                      int[] lo, int[] hi, boolean[] fixed) {
        if (fixed[i]) {
            lo[i] = hi[i] = Math.max(lo[i], floor);
            return;
        }
        if (constraints.covered(i)) {
            lo[i] = Math.max(lo[i], floor);
            return;
        }
        // 水底地形不限制桥面；给有限接坡余量，由整条路的坡度约束决定抬升量。
        lo[i] = floor;
        hi[i] = floor + fill;
    }
}
