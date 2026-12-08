/* 文件职责：解析历史求解模式标签，供正式入口兼容与离线对照使用。 */
package net.shiroha233.roadweaver.pipeline.ab;

import java.util.Locale;

/** 保留历史模式标签及离线对照臂语义，正式工厂各模式统一使用Band实现。 */
public enum SolverMode {

    /** 默认历史标签；正式入口使用当前Band实现。 */
    CLASSIC("classic"),

    /** 新三层内核（metric + topology + band）。 */
    BAND("band"),

    /** 历史对照标签；正式入口使用单个Band实例，双臂对照归离线工具。 */
    AB("ab");

    /** 系统属性名：`-Droadweaver.solverMode=classic|band|ab`。 */
    public static final String PROPERTY = "roadweaver.solverMode";

    private final String configKey;

    SolverMode(String configKey) {
        this.configKey = configKey;
    }

    /** 配置里使用的字符串键。 */
    public String configKey() {
        return configKey;
    }

    /** 离线对照标签是否包含Band臂。 */
    public boolean runsBand() {
        return this == BAND || this == AB;
    }

    /** 离线对照标签是否包含CLASSIC臂。 */
    public boolean runsClassic() {
        return this == CLASSIC || this == AB;
    }

    /** 离线对照中采用的权威臂标签。 */
    public SolverMode effective() {
        return this == BAND ? BAND : CLASSIC;
    }

    /**
     * 从系统属性读当前模式。
     *
     * <p>用系统属性而不是配置键，是因为这个开关属于<b>开发期诊断</b>：
     * 它不该出现在玩家的配置界面里 —— 换算法必须由我们显式决定，
     * 而不是让玩家在 UI 上点一下就把整片地图的路形改掉。</p>
     *
     * <p>没设、设了空、设了不认识的值，一律回落 {@link #CLASSIC}。</p>
     */
    public static SolverMode fromProperty() {
        return parse(System.getProperty(PROPERTY));
    }

    /**
     * 解析配置字符串。
     *
     * <p>无法识别时<b>回落到 CLASSIC</b> 并返回它 —— 静默换算法是绝对不能接受的行为，
     * 所以「不认识」必须等价于「不换」。</p>
     */
    public static SolverMode parse(String raw) {
        if (raw == null) return CLASSIC;
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (SolverMode mode : values()) {
            if (mode.configKey.equals(normalized)) return mode;
        }
        return CLASSIC;
    }
}
