/* 文件职责：观景玻璃廊道的共享几何与调色板（两个建造器共用同一个拱顶，避免两套实现走样）。 */
package net.shiroha233.roadweaver.decoration;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** 共用观景洞壳的颜色与玻璃材质规则。 */
public final class ScenicGlassShell {
    /** 圆拱半径决定宽度与拱高，避免把圆顶画成平顶楔形。 */
    public static final int RADIUS = 3;

    private ScenicGlassShell() {
    }

    /** 按纵向进度取得渐变玻璃材质。 */
    public static BlockState glass(double progress) {
        BlockState[] palette = {
                Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState(),
                Blocks.CYAN_STAINED_GLASS.defaultBlockState(),
                Blocks.BLUE_STAINED_GLASS.defaultBlockState(),
                Blocks.LIGHT_BLUE_STAINED_GLASS.defaultBlockState(),
                Blocks.CYAN_STAINED_GLASS.defaultBlockState(),
        };
        double clamped = Math.max(0.0D, Math.min(1.0D, progress));
        double folded = clamped < 0.5D ? clamped * 2.0D : (1.0D - clamped) * 2.0D;
        int step = (int) Math.round(folded * (palette.length - 1));
        return palette[Math.floorMod(step, palette.length)];
    }

    /** 由圆方程计算侧向拱高；超出拱宽返回负值，防止外侧列误建拱顶。 */
    public static int archRise(int lateral) {
        int offset = Math.abs(lateral);
        if (offset > RADIUS) return -1;
        return (int) Math.round(Math.sqrt(
                (double) RADIUS * RADIUS - (double) offset * offset));
    }
}
