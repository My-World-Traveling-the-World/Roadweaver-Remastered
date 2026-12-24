/* 文件职责：带归属信息的结构包围盒，逐块精确碰撞判定转发给 PieceOccupancy。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import java.util.Map;

public record OwnedStructureBox(StructureOwnerKey owner, BoundingBox box, PieceOccupancy occupancy) {
    OwnedStructureBox(StructureOwnerKey owner, BoundingBox box) {
        this(owner, box, (PieceOccupancy) null);
    }

    OwnedStructureBox(StructureOwnerKey owner, BoundingBox box, Map<BlockPos, BlockState> testBlocks) {
        this(owner, box, PieceOccupancy.forTest(testBlocks));
    }

    BoundingBox collisionBox() {
        if (occupancy == null) return box;
        BoundingBox resolved = occupancy.collisionBounds();
        return resolved == null ? box : resolved;
    }

    boolean intersects(int x, int z, int minY, int maxY, int horizontalRadius) {
        if (box == null || x < box.minX() - horizontalRadius || x > box.maxX() + horizontalRadius
                || z < box.minZ() - horizontalRadius || z > box.maxZ() + horizontalRadius
                || outsideRigidHeight(minY, maxY)) return false;
        // 回退包围盒仅用于元数据，规划与最终校验对它采用一致的非实物语义。

        if (occupancy == null) {
            // 返回值语义不变（仍 false），只是让「因为没有精确占用数据
            // 而放弃判定」这件事可计数 —— 它与「这里真的没撞上」同形，
            // 而后者是正常的、前者可能意味着模板解析失败。见
            // StructureAvoidanceDiagnostics#FALLBACK_BOX_ONLY_QUERIES 的 javadoc。
            StructureAvoidanceDiagnostics.FALLBACK_BOX_ONLY_QUERIES.incrementAndGet();
            return false;
        }
        Boolean exact = occupancy.intersects(x, z, minY, maxY, horizontalRadius);
        return Boolean.TRUE.equals(exact);
    }

    boolean intersectsSolid(int x, int z, int minY, int maxY) {
        if (box == null || x < box.minX() || x > box.maxX()
                || z < box.minZ() || z > box.maxZ() || outsideRigidHeight(minY, maxY)) return false;
        // 未知占用不能证明存在建筑实块。
        if (occupancy == null) {
            StructureAvoidanceDiagnostics.FALLBACK_BOX_ONLY_QUERIES.incrementAndGet();
            return false;
        }
        Boolean exact = occupancy.intersectsSolid(x, z, minY, maxY);
        return Boolean.TRUE.equals(exact);
    }

    FallingCapOccupancy fallingCapOccupancyAt(int x, int y, int z) {
        if (box == null || x < box.minX() || x > box.maxX()
                || z < box.minZ() || z > box.maxZ() || outsideRigidHeight(y, y)) return FallingCapOccupancy.AIR;
        return occupancy == null
                ? FallingCapOccupancy.UNKNOWN
                : occupancy.fallingCapOccupancyAt(x, y, z);
    }

    private boolean outsideRigidHeight(int minY, int maxY) {
        return (occupancy == null || !occupancy.hasTerrainProjection())
                && (maxY < box.minY() || minY > box.maxY());
    }

    String occupancyKind() {
        return occupancy == null ? "fallback-box" : occupancy.kind();
    }
}
