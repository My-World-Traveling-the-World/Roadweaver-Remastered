/* 文件职责：加载界面的进度/文字注入（显示道路规划阶段）。 */
package net.shiroha233.roadweaver.mixin.fabric;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.client.loading.LoadingGenerationOverlayRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelLoadingScreen.class)
public abstract class LevelLoadingScreenMixin {
    /** 道路卡片开启时只显示自身预热百分比，原版区块进度的播报保持可用。 */
    @WrapOperation(method = "render", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/gui/GuiGraphics;drawCenteredString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/network/chat/Component;III)V"))
    private void roadweaver$renderVanillaPercent(GuiGraphics graphics, Font font, Component progress,
            int x, int y, int color, Operation<Void> draw) {
        if (!LoadingGenerationOverlayRenderer.isOverlayActive()) {
            draw.call(graphics, font, progress, x, y, color);
        }
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void roadweaver$renderProgress(GuiGraphics graphics, int mouseX, int mouseY, float partialTick,
            CallbackInfo ci) {
        LoadingGenerationOverlayRenderer.render(graphics);
    }
}
