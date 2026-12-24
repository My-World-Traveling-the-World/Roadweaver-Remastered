/* 文件职责：逐像素核对道路加载图案合批后的遮挡、边缘和颜色。 */
package net.shiroha233.roadweaver.client.loading;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LoadingRoadsideTest {
    @Test void mergedRoadsideMatchesTheOriginalOrderedPaintingAtEveryBoundary() {
        for (int length : new int[]{0, 1, 4, 5, 6, 7, 29, 41, 97, 280, 400, 800}) {
            for (boolean lit : new boolean[]{false, true}) {
                var original = new Canvas(length);
                LoadingRoadside.paintOriginal(original, 0, 0, length, lit);
                var optimized = new Canvas(length);
                new LoadingRoadside(length, lit).draw(optimized);
                assertArrayEquals(original.pixels, optimized.pixels, "length=" + length + " lit=" + lit);
                if (length >= 280) {
                    assertTrue(optimized.calls < original.calls,
                            "合批须减少绘制调用 " + original.calls + " -> " + optimized.calls);
                    System.out.printf("Roadside draw calls length=%d lit=%s original=%d merged=%d%n",
                            length, lit, original.calls, optimized.calls);
                }
            }
        }
    }

    private static final class Canvas implements LoadingRoadside.Painter {
        final int width;
        final int[] pixels;
        int calls;

        Canvas(int length) {
            width = length + 80;
            pixels = new int[width * 100];
        }

        public void fill(int x1, int y1, int x2, int y2, int color) {
            calls++;
            int left = Math.min(x1, x2) + 40, right = Math.max(x1, x2) + 40;
            for (int y = Math.min(y1, y2) + 40; y < Math.max(y1, y2) + 40; y++) {
                Arrays.fill(pixels, y * width + left, y * width + right, color);
            }
        }
    }
}
