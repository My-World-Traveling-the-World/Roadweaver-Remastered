/* 文件职责：单片段可变施工状态与结案条件，不携带世界、配置或持久化服务。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.BitSet;
import java.util.Objects;
import java.util.function.IntUnaryOperator;

/** 拒建与结案由本切片持有，定稿高程供桥隧及铺装只读。 */
public final class ConstructionSliceState {
    private final ConstructionStationCursor cursor;
    private final int stations;
    // 正常切片没有拒建，无需分配整路长度的数组。位图在首次拒建时才扩容。
    private final BitSet refused = new BitSet();
    private boolean completed = true;
    private boolean paved;
    private int[] profile;

    public ConstructionSliceState(int stations, int count, IntUnaryOperator stationAt) {
        if (stations < 0) throw new NegativeArraySizeException(Integer.toString(stations));
        this.stations = stations;
        cursor = new ConstructionStationCursor(count, stationAt);
    }

    /** 安装只读剖面，后续改高程应先创建副本，再替换本引用。 */
    public void profile(int[] value) {
        profile = value;
    }

    public int[] profile() {
        return profile;
    }

    public ConstructionStationCursor cursor() {
        return cursor;
    }

    public void fail() {
        completed = false;
    }

    /** 记录本块成功施工的路面或桥面。仅跳过保护站、借道、补墩和放置装饰均不计入。 */
    void markPaved() {
        paved = true;
    }

    public boolean paved() {
        return paved;
    }

    public void refuse(int station) {
        refused.set(Objects.checkIndex(station, stations));
        completed = false;
    }

    public boolean refused(int station) {
        return refused.get(Objects.checkIndex(station, stations));
    }

    /** 业务成功和遍历结案均满足后才完成，暂停、取消和异常保留未完成状态。 */
    public boolean completed() {
        return completed && cursor.state() == ConstructionStationCursor.State.COMPLETE;
    }
}

