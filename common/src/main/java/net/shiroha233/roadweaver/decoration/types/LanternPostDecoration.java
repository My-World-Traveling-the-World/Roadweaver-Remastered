/* 文件职责：灯笼柱装饰。 */
package net.shiroha233.roadweaver.decoration.types;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.core.model.WoodAssets;
import net.shiroha233.roadweaver.decoration.base.OrientedDecoration;
import net.shiroha233.roadweaver.decoration.material.BiomeWoodAware;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 灯笼柱装饰
 */
public class LanternPostDecoration extends OrientedDecoration implements BiomeWoodAware {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final WoodAssets DEFAULT_WOOD = new WoodAssets(Blocks.OAK_FENCE, Blocks.OAK_HANGING_SIGN,
            Blocks.OAK_PLANKS);

    private WoodAssets wood;

    public LanternPostDecoration(BlockPos pos, Vec3i direction, WorldGenLevel world) {
        super(pos, direction, world);
    }

    @Override
    public void place() {
        WorldGenLevel world = this.getWorld();
        try {
            if (wood == null) wood = DEFAULT_WOOD;
            // 使用规划器已确认的道路同高支撑基座，避免placeAllowed重新按地表移动灯位。
            // 沿用道路高度，避免按WORLD_SURFACE_WG重算。
            if (!isPlaceAllowedAt(this.getPos())) {
                return;
            }
            BlockPos base = this.getPos();
            if (!canPlaceVolume(base, base.above(), base.above(2), base.above(3))) return;
            world.setBlock(base, wood.fence().defaultBlockState(), 3);
            world.setBlock(base.above(1), wood.fence().defaultBlockState(), 3);
            world.setBlock(base.above(2), wood.fence().defaultBlockState(), 3);
            world.setBlock(base.above(3), Blocks.LANTERN.defaultBlockState(), 3);
        } catch (RuntimeException t) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            LOGGER.warn("【灯笼柱放置失败】 " + "Lantern post placement failed at {}", this.getPos(), t);
        }
    }

    @Override
    public void setWoodType(WoodAssets assets) {
        this.wood = assets;
    }
}
