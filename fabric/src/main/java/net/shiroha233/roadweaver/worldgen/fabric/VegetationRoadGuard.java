/* 文件职责：统一植被入口的道路占地查询，普通查询失败沿用原特征，取消与致命错误继续传播。 */
package net.shiroha233.roadweaver.worldgen.fabric;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.persistence.RoadPositionQuery;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.LoggerFactory;

public final class VegetationRoadGuard {
    private VegetationRoadGuard() {}

    public static boolean isOnRoad(WorldGenLevel level, BlockPos origin) {
        try {
            return RoadPositionQuery.isOnRoad(level, origin);
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LoggerFactory.getLogger("roadweaver").debug("植被入口未能查询道路占地，继续原特征 pos={}", origin, failure);
            return false;
        }
    }
}
