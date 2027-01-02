/* 文件职责：描述单条道路在一个区块内需要处理的局部段。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;

import java.util.Arrays;

/**
 * 区块局部道路切片。segmentIndices 使用 RoadData 原始索引，避免复制整条道路。
 */
public final class RoadChunkSlice {
    private final RoadData road;
    private final Source source;
    private final long fingerprint;
    private final int[] segmentIndices;
    private final int[] tunnelJunctionIndices;
    private final ChunkPos chunkPos;

    RoadChunkSlice(RoadData road, ChunkPos chunkPos, int[] segmentIndices, int[] tunnelJunctionIndices) {
        this(road, chunkPos, segmentIndices, tunnelJunctionIndices, null, RoadFingerprint.compute(road));
    }

    RoadChunkSlice(RoadData road, ChunkPos chunkPos, int[] segmentIndices, int[] tunnelJunctionIndices,
                   Source source, long fingerprint) {
        this.road = road;
        // 归一化后的跨度含临时让路，结案和持久化拒建仍需要归一化前的施工版本。
        this.source = source;
        this.fingerprint = fingerprint;
        this.chunkPos = chunkPos;
        this.segmentIndices = segmentIndices.clone();
        this.tunnelJunctionIndices = tunnelJunctionIndices == null ? new int[0] : tunnelJunctionIndices.clone();
    }

    public RoadData road() {
        return road;
    }

    /** 区块只持有原施工输入与版本，不需要访问磁盘分片条目。 */
    public record Source(RoadData road, Object version) {}

    public Source source() {
        return source;
    }

    public long fingerprint() {
        return fingerprint;
    }

    public ChunkPos chunkPos() {
        return chunkPos;
    }

    public int segmentCount() {
        return segmentIndices.length;
    }

    /** 切片、来源凭据和两组局部下标。整条道路由已发布的施工快照统一计量。 */
    long estimatedHeapBytes() {
        return 104L + Integer.BYTES * ((long) segmentIndices.length + tunnelJunctionIndices.length);
    }

    public int segmentIndexAt(int offset) {
        return segmentIndices[offset];
    }

    public boolean isEmpty() {
        return segmentIndices.length == 0;
    }

    public boolean isTunnelJunction(int segmentIndex) {
        return Arrays.binarySearch(tunnelJunctionIndices, segmentIndex) >= 0;
    }

    @Override
    public String toString() {
        return "RoadChunkSlice{" + chunkPos + ", segments=" + Arrays.toString(segmentIndices) + '}';
    }
}
