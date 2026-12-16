/* 文件职责：装饰执行器。 */
package net.shiroha233.roadweaver.decoration.system;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.material.BiomeWoodAware;
import net.shiroha233.roadweaver.decoration.material.WoodSelector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 装饰执行器
 */
public final class DecorationExecutor {
    private DecorationExecutor() {}
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    public static void tryPlaceDecorations(Set<Decoration> positions, ChunkPos chunk, Predicate<BlockPos> occupied) {
        var pending = positions.iterator();
        while (pending.hasNext()) tryPlaceNext(pending, chunk, occupied);
    }

    /** 沿同一迭代器逐件消费，回填可在完整装饰之间按预算暂停。 */
    public static void tryPlaceNext(Iterator<Decoration> pending, ChunkPos chunk, Predicate<BlockPos> occupied) {
        Decoration dec = pending.next();
        pending.remove();
        if (dec == null) return;
        try {
            var pos = dec.getPos();
            if (pos != null && GreatWallRoadGuard.blocksWithinFor(GreatWallRoadGuard.Ch.DECO,
                    pos.getX(), pos.getY(), pos.getZ(), 3)) return;
            dec.restrictToChunk(chunk, occupied);
            if (dec instanceof BiomeWoodAware aware) {
                aware.setWoodType(WoodSelector.forBiome(dec.getWorld(), pos));
            }
            dec.place();
        } catch (Throwable t) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            LOGGER.warn("【道路装饰放置失败】 Decoration placement failed: {}", dec.getClass().getSimpleName(), t);
        }
    }
}
