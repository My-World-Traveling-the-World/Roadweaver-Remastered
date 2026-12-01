/* 文件职责：区分本批交付、缓存失效和已结案但需要重新施工的区块。 */
package net.shiroha233.roadweaver.persistence.chunk;

import java.util.Set;

public record RoadChunkChanges(Set<Long> delivered, Set<Long> changed, Set<Long> reopened) {
    public static final RoadChunkChanges EMPTY = new RoadChunkChanges(Set.of(), Set.of(), Set.of());

    /** 存储索引与世界的 X/Z 位序相反；只在提交返回时换算，不动存档。 */
    static RoadChunkChanges committed(Set<Long> delivered, Set<Long> changed, Set<Long> reopened) {
        // 台账使用世界键，reopened 已经完成换算。
        return new RoadChunkChanges(RoadFootprint.toWorldKeys(delivered), RoadFootprint.toWorldKeys(changed),
                Set.copyOf(reopened));
    }
}
