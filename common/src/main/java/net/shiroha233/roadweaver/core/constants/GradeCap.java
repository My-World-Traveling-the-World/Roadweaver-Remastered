/* 文件职责：最大坡度档位—— 三档常量、运行时解析、纯函数折算。 */
package net.shiroha233.roadweaver.core.constants;

import java.util.Locale;

/**
 * 按坡度档位把水平距离换算为允许的整数升降。
 * 系统属性支持 tight、normal、loose，非法值使用默认档。
 */
public final class GradeCap {

    /** 三种坡度档位，默认使用 {@link Mode#LOOSE}。 */
    public enum Mode {
        /** 每 10 站抬 1 格 ≈ 10%。 */
        TIGHT,
        /** 每 8 站抬 1 格 ≈ 12.5%。 */
        NORMAL,
        /** 每 7 站抬 1 格 ≈ 14.29%。 */
        LOOSE
    }

    /** 默认使用宽松档，每七格水平距离允许抬升一格。 */
    public static final Mode DEFAULT_MODE = Mode.LOOSE;

    private GradeCap() {
    }

    /** 解析档位字符串，空值、空白与非法值均回落默认档。 */
    public static Mode resolve(String raw) {
        if (raw == null) return DEFAULT_MODE;
        String value = raw.trim();
        if (value.isEmpty()) return DEFAULT_MODE;
        try {
            return Mode.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return DEFAULT_MODE;
        }
    }

    /** {@return 当前生效档位}（每次都读系统属性，所以运行时可切换，不必重开游戏）。 */
    public static Mode current() {
        return resolve(System.getProperty(RoadConstants.GRADE_CAP_PROPERTY));
    }

    /** {@return 该档位「每多少站允许抬 M 格」里的站数 N} */
    public static int riseStations(Mode mode) {
        if (mode == null) return RoadConstants.DEFAULT_GRADE_CAP_RISE_STATIONS;
        return switch (mode) {
            case TIGHT -> RoadConstants.GRADE_CAP_TIGHT_RISE_STATIONS;
            case NORMAL -> RoadConstants.GRADE_CAP_NORMAL_RISE_STATIONS;
            case LOOSE -> RoadConstants.GRADE_CAP_LOOSE_RISE_STATIONS;
        };
    }

    /** {@return 该档位「每 N 站允许抬多少格」里的格数 M}（当前三档恒为 1） */
    public static int riseBlocks(Mode mode) {
        return RoadConstants.GRADE_CAP_RISE_BLOCKS;
    }

    /** {@return 实测轴向站距（格/站）} */
    public static double stationSpacing(Mode mode) {
        return RoadConstants.MEASURED_STATION_SPACING_BLOCKS;
    }

    /** {@return 该档位在实测站距下折算出的坡度百分比（轴向，正常坡向）} */
    public static double gradePercent(Mode mode) {
        double run = riseStations(mode) * stationSpacing(mode);
        return run <= 0.0D ? 0.0D : 100.0D * riseBlocks(mode) / run;
    }

    /**
     * <b>纯函数</b>：水平跑 {@code distance} 格允许抬多少格。
     *
     * <p>向下取整（只收不放）：{@code floor(distance * M / (N * 站距))}。取整方向是有意的 ——
     * 短窗口只会更严格，绝不会因为浮点误差放宽一档。</p>
     *
     * <p>边界（见 {@code GradeCapTest}）：10 格 @tight = 1；10 格 @normal = 1；
     * 20 格 @normal = 2；7 格 @loose = 1；6 格 @loose = 0；任何负数/NaN = 0。</p>
     */
    public static int maxRise(double distance, Mode mode) {
        if (Double.isNaN(distance) || distance <= 0.0D) return 0;
        double run = riseStations(mode) * stationSpacing(mode);
        if (run <= 0.0D) return 0;
        double rise = distance * riseBlocks(mode) / run;
        if (rise >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) Math.floor(rise + 1e-9D);
    }

    /** {@return 小写档位名，供 {@code [GRADE-CAP]} 日志行使用} */
    public static String label(Mode mode) {
        Mode effective = mode == null ? DEFAULT_MODE : mode;
        return effective.name().toLowerCase(Locale.ROOT);
    }

    /**
     * {@code [GRADE-CAP]} 汇总行（纯函数，便于单元测试钉住字段与顺序）。
     *
     * <p>字段：{@code mode / risePerStations / blocks / maxGradePct / cappedStations /
     * totalStations / cappedPct}。{@code cappedStations} = 被这一道窗口约束实际压低的站数，
     * 是判断三档怎么选的唯一依据。</p>
     */
    public static String summary(Mode mode, int cappedStations, int totalStations) {
        int total = Math.max(0, totalStations);
        int capped = Math.max(0, Math.min(cappedStations, total));
        double cappedPct = total <= 0 ? 0.0D : 100.0D * capped / total;
        return String.format(Locale.ROOT,
                "[GRADE-CAP] mode=%s risePerStations=%d blocks=%d maxGradePct=%.2f "
                        + "cappedStations=%d totalStations=%d cappedPct=%.2f",
                label(mode), riseStations(mode), riseBlocks(mode), gradePercent(mode),
                capped, total, cappedPct);
    }
}
