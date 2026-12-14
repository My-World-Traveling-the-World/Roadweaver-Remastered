/* 文件职责：统一配置列表的行绘制、复选框与背景。 */
package net.shiroha233.roadweaver.client.config;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;

public abstract class RoadWeaverSelectionList<E extends ContainerObjectSelectionList.Entry<E>> extends ContainerObjectSelectionList<E> {
    private static final int DEFAULT_BACKGROUND = 0xAA101216;

    /** 三类列表均由整行响应点击，原版行号和帧插值只在这里接收。 */
    public abstract static class Row<T extends Row<T>> extends ContainerObjectSelectionList.Entry<T> {
        @Override
        public void render(GuiGraphics graphics, int index, int top, int left, int width, int height,
                           int mouseX, int mouseY, boolean hovering, float partialTick) {
            drawRow(graphics, top, left, width, height, mouseX, mouseY, hovering);
        }

        protected abstract void drawRow(GuiGraphics graphics, int top, int left, int width, int height,
                                        int mouseX, int mouseY, boolean hovering);

        @Override
        public List<? extends GuiEventListener> children() {
            return List.of();
        }

        @Override
        public List<? extends NarratableEntry> narratables() {
            return List.of();
        }

        /** 模组、标签、目录和单个结构共用同一套选中、部分选中与空白样式。 */
        protected static void drawCheckbox(GuiGraphics graphics, int x, int y, boolean selected, boolean partial) {
            graphics.fill(x, y, x + 10, y + 10, 0xFF000000);
            graphics.fill(x + 1, y + 1, x + 9, y + 9, 0xFF888888);
            if (selected) {
                graphics.fill(x + 2, y + 2, x + 8, y + 8, 0xFF55FF55);
            } else if (partial) {
                graphics.fill(x + 3, y + 3, x + 7, y + 7, 0xFFFFFF55);
            }
        }
    }

    private final int rowWidthPadding;
    private boolean renderBackground = true;
    private boolean renderTopAndBottom = true;
    private int backgroundColor = DEFAULT_BACKGROUND;

    protected RoadWeaverSelectionList(Minecraft minecraft, int width, int height, int top, int rowHeight, int rowWidthPadding) {
        super(minecraft, width, height, top, rowHeight);
        this.rowWidthPadding = rowWidthPadding;
    }

    public void setLeftPos(int left) {
        setX(left);
    }

    public void setRenderBackground(boolean renderBackground) {
        this.renderBackground = renderBackground;
    }

    public void setRenderTopAndBottom(boolean renderTopAndBottom) {
        this.renderTopAndBottom = renderTopAndBottom;
    }

    public void setBackgroundColor(int backgroundColor) {
        this.backgroundColor = backgroundColor;
    }

    @Override
    public int getRowWidth() {
        return width - rowWidthPadding;
    }

    @Override
    protected int getScrollbarPosition() {
        return getRowLeft() + getRowWidth() + 6;
    }

    @Override
    protected void renderListBackground(GuiGraphics graphics) {
        if (!renderBackground) {
            return;
        }
        graphics.fill(getX(), getY(), getRight(), getBottom(), backgroundColor);
    }

    @Override
    protected void renderListSeparators(GuiGraphics graphics) {
        if (renderTopAndBottom) {
            super.renderListSeparators(graphics);
        }
    }
}
