/* 文件职责：按水平里程累计过水距离、最长连续跨度及进出水次数。 */
package net.shiroha233.roadweaver.metric;

/** 相邻站各占连线的一半，粗格、斜线和逐格路径可以直接比较。 */
public final class WaterExposure {
    private final double mergeGap;
    private final double narrowWidth;
    private double length;
    private double wet;
    private double run;
    private double longest;
    private int crossings;
    private int wideCrossings;
    private boolean previousWet;
    private double dryGap;

    public WaterExposure() { this(0, 0); }

    /** 小于桥台合并距离的短滩计入整跨长度，水程仍只累计湿列。 */
    public WaterExposure(double mergeGap, double narrowWidth) {
        this.mergeGap = Math.max(0, mergeGap);
        this.narrowWidth = Math.max(0, narrowWidth);
    }

    /** 首站传零距离，随后传与前一站的水平距离。 */
    public void add(double distance, boolean water) {
        length += distance;
        double span = water == previousWet ? (water ? distance : 0) : distance * 0.5;
        dryGap += distance - span;
        double previousRun = run;
        if (water && !previousWet) {
            if (crossings == 0 || dryGap > mergeGap) {
                crossings++;
                previousRun = run = 0;
            } else {
                run += dryGap;
            }
            dryGap = 0;
        }
        wet += span;
        run += span;
        if (previousRun <= narrowWidth && run > narrowWidth) wideCrossings++;
        longest = Math.max(longest, run);
        previousWet = water;
    }

    public double length() { return length; }
    public double wet() { return wet; }
    public double longest() { return longest; }
    public int crossings() { return crossings; }
    public int wideCrossings() { return wideCrossings; }

    /** 两个桥头都有接坡成本。只有明显缩短水程及最长跨度才值得另开桥位。 */
    public double penalty() {
        return 4 * wet + 2 * longest + 48 * crossings;
    }
}
