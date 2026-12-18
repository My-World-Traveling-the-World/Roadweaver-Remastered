/* 文件职责：冻结生产拒绝时的完整数学输入，避免只录地形却无法复现锁高冲突。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Objects;

/** 诊断文件独立于道路存档；全长数组不截断，负高度和无桥面下界的哨兵按原值保存。 */
public record ProfileFailureSnapshot(int format, String dimension, String connection,
        long[] stationXZ, int[] terrain, boolean[] crossing, int[] pin, boolean[] pinnedStations,
        boolean[] mustBeCovered, int minCover, int[] deckFloor,
        int cut, int fill, int step, int perTwo, Conflict conflict, ProfileGradeWindow gradeWindow, int[] ceilingY,
        Projection projection) {
    /** 第一版快照只保存公共施工窗口，实际采用的候选偏好和局部坡限不可从地形推断。 */
    public ProfileFailureSnapshot(int format, String dimension, String connection,
            long[] stationXZ, int[] terrain, boolean[] crossing, int[] pin, boolean[] pinnedStations,
            boolean[] mustBeCovered, int minCover, int[] deckFloor,
            int cut, int fill, int step, int perTwo, Conflict conflict, ProfileGradeWindow gradeWindow, int[] ceilingY) {
        this(format, dimension, connection, stationXZ, terrain, crossing, pin, pinnedStations,
                mustBeCovered, minCover, deckFloor, cut, fill, step, perTwo, conflict, gradeWindow, ceilingY, null);
    }

    /** 空数组表示该次调用没有此输入。全假数组表示已经核实并且各站均不适用。 */
    public record Projection(String source, int[] preferredY, boolean[] wholeStepPairs,
                             boolean[] gradeCrossing, boolean[] excavation) {
        public Projection {
            if (source == null || source.isBlank()) throw new IllegalArgumentException("缺少纵坡候选来源");
            preferredY = preferredY.clone();
            wholeStepPairs = wholeStepPairs.clone();
            gradeCrossing = gradeCrossing.clone();
            excavation = excavation.clone();
        }
        @Override public int[] preferredY() { return preferredY.clone(); }
        @Override public boolean[] wholeStepPairs() { return wholeStepPairs.clone(); }
        @Override public boolean[] gradeCrossing() { return gradeCrossing.clone(); }
        @Override public boolean[] excavation() { return excavation.clone(); }

        private void checkLength(int stations) {
            if (preferredY.length != 0 && preferredY.length != stations
                    || wholeStepPairs.length != 0 && wholeStepPairs.length != stations - 2
                    || gradeCrossing.length != 0 && gradeCrossing.length != stations
                    || excavation.length != 0 && excavation.length != stations) {
                throw new IllegalArgumentException("纵坡候选输入与原站序长度不一致");
            }
        }
    }
    /** 早期长坡快照没有独立物理上界，沿用原先记录的覆土与水位约束。 */
    public ProfileFailureSnapshot(int format, String dimension, String connection,
            long[] stationXZ, int[] terrain, boolean[] crossing, int[] pin, boolean[] pinnedStations,
            boolean[] mustBeCovered, int minCover, int[] deckFloor,
            int cut, int fill, int step, int perTwo, Conflict conflict, ProfileGradeWindow gradeWindow) {
        this(format, dimension, connection, stationXZ, terrain, crossing, pin, pinnedStations,
                mustBeCovered, minCover, deckFloor, cut, fill, step, perTwo, conflict, gradeWindow, null);
    }
    /** 旧诊断没有长坡字段，重放沿用当时仅相邻与隔站的约束。 */
    public ProfileFailureSnapshot(int format, String dimension, String connection,
            long[] stationXZ, int[] terrain, boolean[] crossing, int[] pin, boolean[] pinnedStations,
            boolean[] mustBeCovered, int minCover, int[] deckFloor,
            int cut, int fill, int step, int perTwo, Conflict conflict) {
        this(format, dimension, connection, stationXZ, terrain, crossing, pin, pinnedStations,
                mustBeCovered, minCover, deckFloor, cut, fill, step, perTwo, conflict, null);
    }
    /** 文件只携带拒绝见证的值，避免诊断格式把数学输入层反向绑定到施工异常类。 */
    public record Conflict(String reason,int station,int limitingStation,int requiredMinY,int reachableMaxY) {}
    public ProfileFailureSnapshot {
        if (format != (projection == null ? 1 : 2)) throw new IllegalArgumentException("纵断面诊断版本与候选输入不匹配");
        Objects.requireNonNull(dimension);Objects.requireNonNull(connection);Objects.requireNonNull(conflict);
        int n=terrain.length;
        if (projection != null) projection.checkLength(n);
        if(n==0||stationXZ.length!=n||crossing.length!=n||pin.length!=n||pinnedStations.length!=n
                ||mustBeCovered.length!=n||deckFloor.length!=n||ceilingY!=null&&ceilingY.length!=n)
            throw new IllegalArgumentException("失败快照必须保留每站的全部约束");
        // 求解器与调度器仍持有原数组；写盘以及离线重放都不能被后续改动污染。
        stationXZ=stationXZ.clone();terrain=terrain.clone();crossing=crossing.clone();pin=pin.clone();
        pinnedStations=pinnedStations.clone();mustBeCovered=mustBeCovered.clone();deckFloor=deckFloor.clone();
        ceilingY=ceilingY==null?null:ceilingY.clone();
    }
    @Override public long[] stationXZ(){return stationXZ.clone();}
    @Override public int[] terrain(){return terrain.clone();}
    @Override public boolean[] crossing(){return crossing.clone();}
    @Override public int[] pin(){return pin.clone();}
    @Override public boolean[] pinnedStations(){return pinnedStations.clone();}
    @Override public boolean[] mustBeCovered(){return mustBeCovered.clone();}
    @Override public int[] deckFloor(){return deckFloor.clone();}
    @Override public int[] ceilingY(){return ceilingY==null?null:ceilingY.clone();}
    public ProfileDpSource.Constraints constraints(){
        return new ProfileDpSource.Constraints(pin(),mustBeCovered(),minCover,deckFloor(),pinnedStations(),gradeWindow,ceilingY());
    }
    /** 锁高和覆土冲突先于本轮选洞，已选洞身的物理上界也随数学输入保存。 */
    public boolean beforePhysicalSelection(){
        if (projection != null) return projection.excavation.length == 0;
        return conflict.reason().equals("LOCKED_HEIGHT")||conflict.reason().equals("COVER");
    }
}
