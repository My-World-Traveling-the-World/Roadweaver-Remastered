/* 文件职责：唯一直接引用长城 api 的类 —— 目的是把"没装长城"时的类加载风险关在这一个文件里。 */
package net.shiroha233.roadweaver.compat;

/**
 * 唯一直接引用长城 api 的类 —— 目的是把"没装长城"时的类加载风险关在这一个文件里。
 *
 * <p>调用方（{@link GreatWallRoadGuard}）必须先问 {@link #present()}，只有 true 才调用下面的方法。
 * 若长城不在，本类的这些方法永远不会被执行，JVM 也就不会去解析 {@code WallRoadApi}。
 */
final class WallRoadAdapter {
    private static final TemplateQueries LIVE_TEMPLATE_QUERIES = new TemplateQueries() {
        @Override public boolean biomeExcludesRoad(int x, int z) { return WallRoadAdapter.biomeExcludesRoad(x, z); }
        @Override public boolean coarseMayAffect(int x, int z) { return WallRoadAdapter.coarseMayAffect(x, z); }
        @Override public boolean blocks(int x, int y, int z) { return WallRoadAdapter.blocks(x, y, z); }
    };
    private static volatile boolean resolved;
    private static volatile boolean present;
    private static volatile boolean templateQueriesResolved;
    private static volatile boolean templateQueriesAvailable;

    private WallRoadAdapter() {
    }

    /** 长城是否带 api（用 Class.forName 探一次，之后缓存）。 */
    static boolean present() {
        if (resolved) return present;
        synchronized (WallRoadAdapter.class) {
            if (resolved) return present;
            try {
                Class.forName("local.plaincraft.greatwall.api.WallRoadApi", false,
                        WallRoadAdapter.class.getClassLoader());
                present = true;
            } catch (ClassNotFoundException | LinkageError absent) {
                present = false;
            }
            resolved = true;
            return present;
        }
    }

    static boolean blocks(int x, int y, int z) {
        return local.plaincraft.greatwall.api.WallRoadApi.blocks(x, y, z);
    }

    static boolean blocksWithin(int x, int y, int z, int radius) {
        return local.plaincraft.greatwall.api.WallRoadApi.blocksWithin(x, y, z, radius);
    }

    static boolean biomeExcludesRoad(int x, int z) {
        return local.plaincraft.greatwall.api.WallRoadApi.biomeExcludesRoad(x, z);
    }

    static boolean biomeExcludesRoad(int x, int z, int radius) {
        return local.plaincraft.greatwall.api.WallRoadApi.biomeExcludesRoad(x, z, radius);
    }

    static boolean coarseMayAffect(int x, int z) {
        return local.plaincraft.greatwall.api.WallRoadApi.coarseMayAffect(x, z);
    }

    static boolean blocksVolume(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return local.plaincraft.greatwall.api.WallRoadApi.blocksVolume(
                minX, minY, minZ, maxX, maxY, maxZ);
    }

    static boolean biomeExcludesRoadBox(int minX, int minZ, int maxX, int maxZ) {
        return local.plaincraft.greatwall.api.WallRoadApi.biomeExcludesRoadBox(
                minX, minZ, maxX, maxZ);
    }

    static boolean templateOverlaps(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (hasTemplateQueries()) {
            return biomeExcludesRoadBox(minX, minZ, maxX, maxZ)
                    || blocksVolume(minX, minY, minZ, maxX, maxY, maxZ);
        }
        return legacyTemplateOverlaps(minX, minY, minZ, maxX, maxY, maxZ);
    }

    static boolean legacyTemplateOverlaps(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return legacyTemplateOverlaps(minX, minY, minZ, maxX, maxY, maxZ, LIVE_TEMPLATE_QUERIES);
    }

    private static boolean hasTemplateQueries() {
        if (templateQueriesResolved) return templateQueriesAvailable;
        synchronized (WallRoadAdapter.class) {
            if (templateQueriesResolved) return templateQueriesAvailable;
            try {
                Class<?> api = Class.forName("local.plaincraft.greatwall.api.WallRoadApi", false,
                        WallRoadAdapter.class.getClassLoader());
                api.getMethod("blocksVolume", int.class, int.class, int.class,
                        int.class, int.class, int.class);
                api.getMethod("biomeExcludesRoadBox", int.class, int.class, int.class, int.class);
                templateQueriesAvailable = true;
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                templateQueriesAvailable = false;
            }
            templateQueriesResolved = true;
            return templateQueriesAvailable;
        }
    }

    static boolean legacyTemplateOverlaps(int minX, int minY, int minZ,
                                         int maxX, int maxY, int maxZ, TemplateQueries queries) {
        if (minX > maxX || minY > maxY || minZ > maxZ) return false;
        for (long x = minX; x <= maxX; x++) {
            for (long z = minZ; z <= maxZ; z++) {
                int columnX = (int) x;
                int columnZ = (int) z;
                if (queries.biomeExcludesRoad(columnX, columnZ)) return true;
                boolean precise;
                try {
                    precise = queries.coarseMayAffect(columnX, columnZ);
                } catch (Throwable failure) {
                    precise = GreatWallRoadGuard.coarseOnFailure(failure, "template_coarse " + columnX + "," + columnZ);
                }
                if (!precise) continue;
                for (long y = minY; y <= maxY; y++) {
                    if (queries.blocks(columnX, (int) y, columnZ)) return true;
                }
            }
        }
        return false;
    }

    interface TemplateQueries {
        boolean biomeExcludesRoad(int x, int z);
        boolean coarseMayAffect(int x, int z);
        boolean blocks(int x, int y, int z);
    }

}
