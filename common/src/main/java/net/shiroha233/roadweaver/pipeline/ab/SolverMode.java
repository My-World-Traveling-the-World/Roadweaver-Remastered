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

    /** 读取诊断模式标签，未设置或无法识别时使用CLASSIC标签。 */
    public static SolverMode fromProperty() {
        return parse(System.getProperty(PROPERTY));
    }

    /** 解析历史标签，正式工厂对各标签使用当前统一实现。 */
    public static SolverMode parse(String raw) {
        if (raw == null) return CLASSIC;
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (SolverMode mode : values()) {
            if (mode.configKey.equals(normalized)) return mode;
        }
        return CLASSIC;
    }
}
