/* 文件职责：在共享的测试世界中独立重读道路文件，并让下次施工重新加载台账。 */
package net.shiroha233.roadweaver.gametest;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;

public final class RoadDiskReplay {
    private RoadDiskReplay() {}

    /** 关闭世界会永久封存其分片入口。各用例只关闭自己的读盘实例。 */
    public static RoadData reload(ServerLevel level, long fingerprint) {
        RoadShardStorage.flushAll(level);
        RoadConstructionLedger.close(level);
        RoadWorldgenPlanCache.clear(level);
        try (var store = new RoadChunkStore(FileStoragePathResolver.categoryRoot(level, "roads"))) {
            return store.loadByFingerprint(fingerprint);
        }
    }
}
