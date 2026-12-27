/* 文件职责：告示牌方块实体注入：路面上的告示牌内容/更新保护。 */
package net.shiroha233.roadweaver.mixin.fabric;

import net.minecraft.nbt.CompoundTag;
import net.shiroha233.roadweaver.decoration.text.SignTextRepair;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.core.HolderLookup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 原生告示牌codec解码前修正畸形四行文本，避免整块内容因错误文本被拒。 */
@Mixin(SignBlockEntity.class)
public abstract class SignBlockEntityMixin {
    @Inject(method = "loadAdditional", at = @At("HEAD"))
    private void roadweaver$sanitizeMalformedSignText(CompoundTag tag,
                                                       HolderLookup.Provider registries,
                                                       CallbackInfo ci) {
        SignTextRepair.sanitizeSide(tag, "front_text");
        SignTextRepair.sanitizeSide(tag, "back_text");
    }
}
