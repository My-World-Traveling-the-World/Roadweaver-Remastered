/* 文件职责：自动地形剖面的按地形覆盖配置。 */
package net.shiroha233.roadweaver.config.sub;

import net.shiroha233.roadweaver.core.constants.RoadConstants;

import net.shiroha233.roadweaver.config.SubConfig;

/** 自动地形配置按地形类别覆盖默认值，不回写其他类别。 */
public final class TerrainProfileConfig implements SubConfig {
    private int mountainSurfaceCutMaxBlocks = PlanningConfig.DEFAULT_SURFACE_CUT;
    private int mountainSurfaceFillMaxBlocks = 1;
    private int plainSurfaceCutMaxBlocks = 5;
    private int plainSurfaceFillMaxBlocks = 2;
    private double mountainDetourMultiplier = 1.25D;
    private double coastDetourMultiplier = 1.30D;
    private double riverDetourMultiplier = 1.15D;
    private double lakeDetourMultiplier = 1.30D;
    private double oceanDetourMultiplier = 1.10D;
    private double oceanUnderseaChance = 0.50D;

    @Override
    public void sanitize() {
        mountainSurfaceCutMaxBlocks = clampCut(mountainSurfaceCutMaxBlocks, PlanningConfig.DEFAULT_SURFACE_CUT);
        mountainSurfaceFillMaxBlocks = clampFill(mountainSurfaceFillMaxBlocks, 1);
        plainSurfaceCutMaxBlocks = clampCut(plainSurfaceCutMaxBlocks, 5);
        plainSurfaceFillMaxBlocks = clampFill(plainSurfaceFillMaxBlocks, 2);
        mountainDetourMultiplier = clampMultiplier(mountainDetourMultiplier, 1.25D);
        coastDetourMultiplier = clampMultiplier(coastDetourMultiplier, 1.30D);
        riverDetourMultiplier = clampMultiplier(riverDetourMultiplier, 1.15D);
        lakeDetourMultiplier = clampMultiplier(lakeDetourMultiplier, 1.30D);
        oceanDetourMultiplier = clampMultiplier(oceanDetourMultiplier, 1.10D);
        // 配置导入时也守住概率的有限区间，避免NaN令海底转换分支永远为假。
        oceanUnderseaChance = Math.max(0.0D, Math.min(1.0D,
                Double.isFinite(oceanUnderseaChance) ? oceanUnderseaChance : 0.5D));
    }

    @Override
    public TerrainProfileConfig snapshot() {
        TerrainProfileConfig copy = new TerrainProfileConfig();
        copy.mountainSurfaceCutMaxBlocks = mountainSurfaceCutMaxBlocks;
        copy.mountainSurfaceFillMaxBlocks = mountainSurfaceFillMaxBlocks;
        copy.plainSurfaceCutMaxBlocks = plainSurfaceCutMaxBlocks;
        copy.plainSurfaceFillMaxBlocks = plainSurfaceFillMaxBlocks;
        copy.mountainDetourMultiplier = mountainDetourMultiplier;
        copy.coastDetourMultiplier = coastDetourMultiplier;
        copy.riverDetourMultiplier = riverDetourMultiplier;
        copy.lakeDetourMultiplier = lakeDetourMultiplier;
        copy.oceanDetourMultiplier = oceanDetourMultiplier;
        copy.oceanUnderseaChance = oceanUnderseaChance;
        return copy;
    }

    public int mountainSurfaceCutMaxBlocks() { return mountainSurfaceCutMaxBlocks; }
    public void setMountainSurfaceCutMaxBlocks(int v) { mountainSurfaceCutMaxBlocks = clampCut(v, PlanningConfig.DEFAULT_SURFACE_CUT); }
    public int mountainSurfaceFillMaxBlocks() { return mountainSurfaceFillMaxBlocks; }
    public void setMountainSurfaceFillMaxBlocks(int v) { mountainSurfaceFillMaxBlocks = clampFill(v, 1); }
    public int plainSurfaceCutMaxBlocks() { return plainSurfaceCutMaxBlocks; }
    public void setPlainSurfaceCutMaxBlocks(int v) { plainSurfaceCutMaxBlocks = clampCut(v, 5); }
    public int plainSurfaceFillMaxBlocks() { return plainSurfaceFillMaxBlocks; }
    public void setPlainSurfaceFillMaxBlocks(int v) { plainSurfaceFillMaxBlocks = clampFill(v, 2); }
    public double mountainDetourMultiplier() { return mountainDetourMultiplier; }
    public void setMountainDetourMultiplier(double v) { mountainDetourMultiplier = clampMultiplier(v, 1.25D); }
    public double coastDetourMultiplier() { return coastDetourMultiplier; }
    public void setCoastDetourMultiplier(double v) { coastDetourMultiplier = clampMultiplier(v, 1.30D); }
    public double riverDetourMultiplier() { return riverDetourMultiplier; }
    public void setRiverDetourMultiplier(double v) { riverDetourMultiplier = clampMultiplier(v, 1.15D); }
    public double lakeDetourMultiplier() { return lakeDetourMultiplier; }
    public void setLakeDetourMultiplier(double v) { lakeDetourMultiplier = clampMultiplier(v, 1.30D); }
    public double oceanDetourMultiplier() { return oceanDetourMultiplier; }
    public void setOceanDetourMultiplier(double v) { oceanDetourMultiplier = clampMultiplier(v, 1.10D); }
    public double oceanUnderseaChance() { return oceanUnderseaChance; }
    public void setOceanUnderseaChance(double v) {
        oceanUnderseaChance = Math.max(0.0D, Math.min(1.0D, v));
    }

    private static int clampCut(int value, int fallback) {
        if (value < 0 || value > 16) return fallback;
        return Math.min(value, RoadConstants.MAX_OPEN_CUT_DEPTH);
    }

    private static int clampFill(int value, int fallback) {
        if (value < 0 || value > 16) return fallback;
        return value;
    }

    private static double clampMultiplier(double value, double fallback) {
        if (!Double.isFinite(value) || value < 0.25D || value > 4.0D) return fallback;
        return value;
    }
}
