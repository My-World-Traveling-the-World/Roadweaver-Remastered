/* 文件职责：读取主世界已生效的黄金树和圣名之城范围，为选线和施工提供同一套整列保护。 */
package net.shiroha233.roadweaver.compat;

import com.google.common.collect.MapMaker;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.util.RoadInputUnavailableException;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 可选模组按各自的采样器发布真实布局。只冻结已就绪的坐标，换档后按世界实例重新取值。 */
public final class SanctuaryRoadGuard {
    private static final String TREE = "plaincraft_erdtree_sanctuary";
    private static final String CITY = "ac_nailong_1";
    private static final SanctuaryRoadGuard NONE = new SanctuaryRoadGuard(null, null, false, false);
    private static final ConcurrentMap<ServerLevel, SanctuaryRoadGuard> WORLDS = new MapMaker().weakKeys().makeMap();

    private final Area tree;
    private final Area city;
    private final boolean legacyTree;
    private final boolean legacyCity;

    private SanctuaryRoadGuard(Area tree, Area city, boolean legacyTree, boolean legacyCity) {
        this.tree = tree;
        this.city = city;
        this.legacyTree = legacyTree;
        this.legacyCity = legacyCity;
    }

    public static SanctuaryRoadGuard forLevel(ServerLevel level) {
        if (level == null) return NONE;
        var cached = WORLDS.get(level);
        if (cached != null) return cached;
        var loader = FabricLoader.getInstance();
        Object treeProvider = loader.getObjectShare().get(TREE + ":bounds_v1");
        Object cityProvider = loader.getObjectShare().get(CITY + ":bounds_v1");
        boolean treeInstalled = treeProvider != null || loader.isModLoaded(TREE);
        boolean cityInstalled = cityProvider != null || loader.isModLoaded(CITY);
        if ((!treeInstalled && !cityInstalled) || level.dimension() != Level.OVERWORLD) {
            WORLDS.put(level, NONE);
            return NONE;
        }
        Area tree = read(treeProvider, level, TREE);
        Area city = read(cityProvider, level, CITY);
        var guard = new SanctuaryRoadGuard(tree, city,
                treeInstalled && treeProvider == null, cityInstalled && cityProvider == null);
        // 新接口返回 null 表示该巨构尚未生效。本次不推测位置，后续查询再读取。
        if ((treeProvider == null || tree != null) && (cityProvider == null || city != null)) {
            WORLDS.put(level, guard);
        }
        return guard;
    }

    @SuppressWarnings("unchecked")
    private static Area read(Object provider, ServerLevel level, String modId) {
        if (provider == null) return null;
        if (provider instanceof Function<?, ?> function) {
            Object result;
            try {
                result = ((Function<ServerLevel, ?>) function).apply(level);
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                var unavailable = new RoadInputUnavailableException("巨构范围读取失败，等待重新获取 " + modId + ":bounds_v1");
                unavailable.initCause(failure);
                throw unavailable;
            }
            if (result == null) return null;
            if (result instanceof int[] bounds && bounds.length >= 3 && bounds[2] > 0) {
                boolean injectedChunks = bounds.length >= 4 && bounds[3] == 16;
                return new Area(bounds[0], bounds[1], bounds[2], injectedChunks);
            }
        }
        throw new RoadInputUnavailableException("巨构范围格式不符，等待重新获取 " + modId + ":bounds_v1");
    }

    public boolean hasBounds() {
        return tree != null || city != null;
    }

    public boolean needsBiomes() {
        return legacyTree || legacyCity;
    }

    /** 旧版只提供群系。已有精确圆的巨构按实际方块列判断，避免模糊群系取样越过圆边。 */
    public boolean protectsBiome(Holder<Biome> biome) {
        return biome.unwrapKey().map(key -> switch (key.location().getNamespace()) {
            case TREE -> this == NONE || legacyTree;
            case CITY -> this == NONE || legacyCity;
            default -> false;
        }).orElse(false);
    }

    public static boolean protects(WorldGenLevel world, BlockPos position) {
        var guard = forLevel(world.getLevel());
        return guard.contains(position.getX(), position.getZ())
                || (guard.needsBiomes() || guard == NONE) && guard.protectsBiome(world.getBiome(position));
    }

    public boolean contains(int x, int z) {
        return intersects(x, z, x, z);
    }

    /** 取闭矩形内离圆心最近的方块，同时适用于路幅、桥体投影和旋转模板。 */
    public boolean intersects(long minX, long minZ, long maxX, long maxZ) {
        return tree != null && tree.intersects(minX, minZ, maxX, maxZ)
                || city != null && city.intersects(minX, minZ, maxX, maxZ);
    }

    private record Area(int centerX, int centerZ, int radius, boolean injectedChunks) {
        boolean intersects(long minX, long minZ, long maxX, long maxZ) {
            // 快照区块的列最多偏离中心 8 格。远离巨构的路幅直接排除，近处仍精查圆和区块。
            long reach = (long) radius + (injectedChunks ? 8 : 0);
            if (minX > centerX + reach || maxX < centerX - reach
                    || minZ > centerZ + reach || maxZ < centerZ - reach) return false;
            long x = Math.clamp((long) centerX, minX, maxX);
            long z = Math.clamp((long) centerZ, minZ, maxZ);
            // 每轴上最近列所在区块的中心，也是矩形碰到的所有区块中心里最近的一个。
            // 快照按中心选择整块写入，圆外只补这些区块，不能沿整圈扩宽。
            return inside(x, z) || injectedChunks && inside(chunkCenter(x), chunkCenter(z));
        }

        private static long chunkCenter(long coordinate) {
            return (coordinate >> 4) * 16 + 8;
        }

        private boolean inside(long x, long z) {
            long dx = x - centerX;
            long dz = z - centerZ;
            return Math.abs(dx) <= radius && Math.abs(dz) <= radius
                    && dx * dx + dz * dz <= (long) radius * radius;
        }
    }
}
