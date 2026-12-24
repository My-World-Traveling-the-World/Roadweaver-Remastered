/* 文件职责：缓存道路加载卡片的路旁像素，并合并最终同色横段以减少绘制调用。 */
package net.shiroha233.roadweaver.client.loading;

import java.util.ArrayList;
import java.util.List;

final class LoadingRoadside {
    @FunctionalInterface
    interface Painter { void fill(int left, int top, int right, int bottom, int color); }
    private record Rectangle(int left, int top, int right, int bottom, int color) {}
    private static final int GRASS_DIM = 0xFF2A3328;      // 路旁草丛（暗）
    private static final int GRASS_LIT = 0xFF5A7A4C;      // 路旁草丛（亮）
    private static final int BUSH_DIM = 0xFF242E22;       // 灌木（暗）
    private static final int BUSH_LIT = 0xFF4E7040;       // 灌木（亮）
    private static final int TREE_DIM = 0xFF242C22;       // 树影（暗）
    private static final int TREE_LIT = 0xFF4C6A40;       // 树影（亮）
    private static final int TREE_HI = 0xFF5E7F50;        // 树冠亮部
    private static final int TRUNK = 0xFF3A2E22;          // 树干
    private static final int POST = 0xFF6A6252;           // 路标

    private final int length;
    private final boolean lit;
    private final List<Rectangle> rectangles;

    LoadingRoadside(int length, boolean lit) {
        this.length = Math.max(0, length);
        this.lit = lit;
        int width = this.length + 10;
        int[] pixels = new int[width * 52];
        paintOriginal((x1, y1, x2, y2, color) -> {
            int left = Math.max(-4, Math.min(x1, x2)), right = Math.min(width - 4, Math.max(x1, x2));
            int top = Math.max(-26, Math.min(y1, y2)), bottom = Math.min(26, Math.max(y1, y2));
            for (int y = top; y < bottom; y++) {
                java.util.Arrays.fill(pixels, (y + 26) * width + left + 4,
                        (y + 26) * width + right + 4, color);
            }
        }, 0, 0, this.length, lit);
        var merged = new ArrayList<Rectangle>();
        for (int y = 0; y < 52; y++) {
            for (int start = 0; start < width;) {
                int color = pixels[y * width + start], end = start + 1;
                while (end < width && pixels[y * width + end] == color) end++;
                if (color != 0) merged.add(new Rectangle(start - 4, y - 26, end - 4, y - 25, color));
                start = end;
            }
        }
        rectangles = List.copyOf(merged);
    }

    boolean matches(int length, boolean lit) { return this.length == length && this.lit == lit; }

    void draw(Painter painter) {
        for (var rectangle : rectangles) painter.fill(rectangle.left(), rectangle.top(),
                rectangle.right(), rectangle.bottom(), rectangle.color());
    }

    /** 路两侧的灌木、草丛、树影与路标；{@code lit} 决定用亮色还是暗色，对应已铺/未铺段。 */
    static void paintOriginal(Painter graphics, int x, int roadY, int length, boolean lit) {
        int grass = lit ? GRASS_LIT : GRASS_DIM;
        int bush = lit ? BUSH_LIT : BUSH_DIM;
        int tree = lit ? TREE_LIT : TREE_DIM;
        int treeHi = lit ? TREE_HI : TREE_DIM;
        for (int i = 0; i < length; i++) {
            // 上侧草丛高度循环变化，下侧沿路缘画一格草带。
            int g = i % 6;
            graphics.fill(x + i, roadY - 11 - g, x + i + 1, roadY - 10, grass);
            graphics.fill(x + i, roadY + 10, x + i + 1, roadY + 11, grass);
            // 灌木：比草丛大的一团，错落分布。
            if ((i % 23) == 4) {
                drawBush(graphics, x + i, roadY - 12, bush, true);
            }
            if ((i % 29) == 12) {
                drawBush(graphics, x + i, roadY + 12, bush, false);
            }
            // 稀疏的分层树：每隔一段一棵，上侧一棵下侧错开一棵。
            if ((i % 41) == 0) {
                drawTree(graphics, x + i, roadY - 14, tree, treeHi, true);
            }
            if ((i % 59) == 24) {
                drawTree(graphics, x + i, roadY + 14, tree, treeHi, false);
            }
            // 路标：偶尔一根，立在路缘上方。
            if ((i % 97) == 30) {
                drawPost(graphics, x + i, roadY - 10);
            }
        }
    }

    /** 一团灌木：底部宽、顶部窄的圆头。{@code up} 为 true 长在路上方，false 倒挂下方。 */
    private static void drawBush(Painter graphics, int cx, int edge, int color, boolean up) {
        int dir = up ? -1 : 1;
        graphics.fill(cx - 4, edge, cx + 5, edge + dir * 2, color);
        graphics.fill(cx - 3, edge + dir * 2, cx + 4, edge + dir * 3, color);
        graphics.fill(cx - 1, edge + dir * 3, cx + 2, edge + dir * 4, color);
    }

    /** 一棵分层树：一根树干加三层三角树冠，顶层带一点亮部。{@code up} 为 true 长在路上方。 */
    private static void drawTree(Painter graphics, int cx, int edge, int color, int hi, boolean up) {
        int dir = up ? -1 : 1;
        // 树干
        graphics.fill(cx, edge, cx + 2, edge + dir * 7, TRUNK);
        // 树冠：三层三角，顶层一点亮部
        int ty = edge + dir * 7;
        graphics.fill(cx - 4, ty, cx + 6, ty + dir * 2, color);
        graphics.fill(cx - 3, ty + dir * 2, cx + 5, ty + dir * 3, color);
        graphics.fill(cx - 1, ty + dir * 3, cx + 3, ty + dir * 5, hi);
    }

    /** 一根路标：一根立柱加一个小横牌。 */
    private static void drawPost(Painter graphics, int cx, int edge) {
        graphics.fill(cx, edge - 8, cx + 2, edge, POST);
        graphics.fill(cx, edge - 8, cx + 5, edge - 6, POST);
    }

}
