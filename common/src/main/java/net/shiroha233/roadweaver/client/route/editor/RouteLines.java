/* 文件职责：向当前世界渲染层提交手绘路线的线段和控制点线框。 */
package net.shiroha233.roadweaver.client.route.editor;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.shiroha233.roadweaver.route.RouteKind;
import org.joml.Matrix4f;

/** 每个渲染层绑定自己的顶点缓冲和已应用相机平移的矩阵。 */
record RouteLines(VertexConsumer vertices, Matrix4f matrix) {
    record Color(float red, float green, float blue, float alpha) {
        static Color of(RouteKind kind, float alpha) {
            int rgb = kind.editorColor();
            return new Color(((rgb >> 16) & 0xFF) / 255.0F, ((rgb >> 8) & 0xFF) / 255.0F,
                    (rgb & 0xFF) / 255.0F, alpha);
        }
    }

    /** 两端使用同一条单位方向作为法向。先在双精度下求差，再按渲染精度归一化。 */
    void line(double x1, double y1, double z1, double x2, double y2, double z2, Color color) {
        float nx = (float) (x2 - x1);
        float ny = (float) (y2 - y1);
        float nz = (float) (z2 - z1);
        float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (length < 1.0E-5F) return;
        nx /= length;
        ny /= length;
        nz /= length;
        vertices.addVertex(matrix, (float) x1, (float) y1, (float) z1)
                .setColor(color.red, color.green, color.blue, color.alpha).setNormal(nx, ny, nz);
        vertices.addVertex(matrix, (float) x2, (float) y2, (float) z2)
                .setColor(color.red, color.green, color.blue, color.alpha).setNormal(nx, ny, nz);
    }

    /** 控制框先取单精度角点，按底面、顶面、四条竖棱的顺序连线。 */
    void box(double cx, double cy, double cz, float half, Color color) {
        float x0 = (float) (cx - half), x1 = (float) (cx + half);
        float y0 = (float) (cy - half), y1 = (float) (cy + half);
        float z0 = (float) (cz - half), z1 = (float) (cz + half);
        face(x0, x1, y0, z0, z1, color);
        face(x0, x1, y1, z0, z1, color);
        line(x0, y0, z0, x0, y1, z0, color);
        line(x1, y0, z0, x1, y1, z0, color);
        line(x1, y0, z1, x1, y1, z1, color);
        line(x0, y0, z1, x0, y1, z1, color);
    }

    private void face(float x0, float x1, float y, float z0, float z1, Color color) {
        line(x0, y, z0, x1, y, z0, color);
        line(x1, y, z0, x1, y, z1, color);
        line(x1, y, z1, x0, y, z1, color);
        line(x0, y, z1, x0, y, z0, color);
    }
}
