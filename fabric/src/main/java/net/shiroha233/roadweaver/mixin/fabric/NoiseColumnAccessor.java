/* 文件职责：读取原生噪声列的真实底高和裁切数组用于复制。 */
package net.shiroha233.roadweaver.mixin.fabric;

import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NoiseColumn.class)
public interface NoiseColumnAccessor {
    @Accessor("minY") int roadweaver$minY();
    @Accessor("column") BlockState[] roadweaver$column();
}
