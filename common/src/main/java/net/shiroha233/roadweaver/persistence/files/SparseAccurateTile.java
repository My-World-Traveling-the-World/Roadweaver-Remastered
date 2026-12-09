/* 文件职责：维护精确高度稀疏瓦片的覆盖列、区块合并及二进制正文布局。 */
package net.shiroha233.roadweaver.persistence.files;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** 共享瓦片由文件存储按坐标加锁后访问，网格暂存瓦片由单次调用独占。 */
final class SparseAccurateTile {
    private static final int TILE_SIZE_CHUNKS = 16;
    private static final int TILE_SIZE_BLOCKS = TILE_SIZE_CHUNKS * 16;
    static final int TILE_COLUMN_COUNT = TILE_SIZE_BLOCKS * TILE_SIZE_BLOCKS;
    private static final int COVERAGE_WORD_COUNT = TILE_COLUMN_COUNT / Long.SIZE;

    private final int tileX;
    private final int tileZ;
    private final long[] coverage = new long[COVERAGE_WORD_COUNT];
    private final Int2ObjectOpenHashMap<AccurateHeightSample> samples;
    private int presentCount;

    SparseAccurateTile(int tileX, int tileZ) {
        this(tileX, tileZ, 16);
    }

    private SparseAccurateTile(int tileX, int tileZ, int expectedSamples) {
        this.tileX = tileX;
        this.tileZ = tileZ;
        this.samples = new Int2ObjectOpenHashMap<>(Math.max(16, expectedSamples));
    }

    int tileX() {
        return tileX;
    }

    int tileZ() {
        return tileZ;
    }

    int presentCount() {
        return presentCount;
    }

    AccurateHeightSample loadSample(long sampleKey) {
        return samples.get(localIndex(sampleKey));
    }

    AccurateHeightChunk loadChunk(long chunkKey) {
        int chunkX = ChunkPos.getX(chunkKey);
        int chunkZ = ChunkPos.getZ(chunkKey);
        int[] worldSurface = new int[AccurateHeightChunk.COLUMN_COUNT];
        int[] oceanFloor = new int[AccurateHeightChunk.COLUMN_COUNT];
        int[] motionBlocking = new int[AccurateHeightChunk.COLUMN_COUNT];

        for (int localZ = 0; localZ < 16; localZ++) {
            for (int localX = 0; localX < 16; localX++) {
                int blockX = (chunkX << 4) + localX;
                int blockZ = (chunkZ << 4) + localZ;
                AccurateHeightSample sample = samples.get(localIndex(blockX, blockZ));
                if (sample == null) {
                    return null;
                }
                int index = localX + (localZ << 4);
                worldSurface[index] = sample.worldSurfaceWg();
                oceanFloor[index] = sample.oceanFloorWg();
                motionBlocking[index] = sample.motionBlockingNoLeaves();
            }
        }
        return new AccurateHeightChunk(chunkX, chunkZ, worldSurface, oceanFloor, motionBlocking);
    }

    void putSample(long sampleKey, AccurateHeightSample sample) {
        putSample(localIndex(sampleKey), sample);
    }

    void putChunk(AccurateHeightChunk chunk) {
        int baseX = chunk.chunkX() << 4;
        int baseZ = chunk.chunkZ() << 4;
        for (int localZ = 0; localZ < 16; localZ++) {
            for (int localX = 0; localX < 16; localX++) {
                int blockX = baseX + localX;
                int blockZ = baseZ + localZ;
                int column = localX + (localZ << 4);
                putSample(
                        localIndex(blockX, blockZ),
                        new AccurateHeightSample(
                                chunk.worldSurfaceWgAt(column),
                                chunk.oceanFloorWgAt(column),
                                chunk.motionBlockingNoLeavesAt(column)));
            }
        }
    }

    void mergeFrom(SparseAccurateTile other) {
        for (var entry : other.samples.int2ObjectEntrySet()) {
            putSample(entry.getIntKey(), entry.getValue());
        }
    }

    /** 按覆盖位图、升序列索引写出三种高度，保持既有瓦片正文格式。 */
    byte[] encodeBody() throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(COVERAGE_WORD_COUNT * Long.BYTES + presentCount * 12);
        try (DataOutputStream out = new DataOutputStream(raw)) {
            for (long word : coverage) {
                out.writeLong(word);
            }
            for (int index = 0; index < TILE_COLUMN_COUNT; index++) {
                if (!contains(index)) {
                    continue;
                }
                AccurateHeightSample sample = samples.get(index);
                if (sample == null) {
                    throw new IllegalStateException("coverage/sample mismatch at index " + index);
                }
                out.writeInt(sample.worldSurfaceWg());
                out.writeInt(sample.oceanFloorWg());
                out.writeInt(sample.motionBlockingNoLeaves());
            }
        }
        return raw.toByteArray();
    }

    /** 正文的覆盖列数和字节数必须与文件头一致，否则交回损坏结果。 */
    static SparseAccurateTile decodeBody(int tileX, int tileZ, int sampleCount, byte[] body) throws IOException {
        SparseAccurateTile tile = new SparseAccurateTile(tileX, tileZ, sampleCount);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            for (int wordIndex = 0; wordIndex < COVERAGE_WORD_COUNT; wordIndex++) {
                tile.coverage[wordIndex] = in.readLong();
            }
            int coverageCount = 0;
            for (long word : tile.coverage) {
                coverageCount += Long.bitCount(word);
            }
            if (coverageCount != sampleCount) {
                return null;
            }
            tile.presentCount = sampleCount;
            for (int index = 0; index < TILE_COLUMN_COUNT; index++) {
                if (!tile.contains(index)) {
                    continue;
                }
                tile.samples.put(index, new AccurateHeightSample(
                        in.readInt(),
                        in.readInt(),
                        in.readInt()));
            }
            if (in.read() != -1) {
                return null;
            }
        }
        return tile;
    }

    private void putSample(int localIndex, AccurateHeightSample sample) {
        if (sample == null) {
            return;
        }
        if (!contains(localIndex)) {
            coverage[localIndex >>> 6] |= 1L << (localIndex & 63);
            presentCount++;
        }
        samples.put(localIndex, sample);
    }

    private boolean contains(int localIndex) {
        return (coverage[localIndex >>> 6] & (1L << (localIndex & 63))) != 0L;
    }

    private int localIndex(int blockX, int blockZ) {
        return localIndex(blockX, blockZ, tileX, tileZ);
    }

    private int localIndex(long sampleKey) {
        return localIndex(blockX(sampleKey), blockZ(sampleKey));
    }

    private static int localIndex(int blockX, int blockZ, int tileX, int tileZ) {
        int localX = blockX - tileX * TILE_SIZE_BLOCKS;
        int localZ = blockZ - tileZ * TILE_SIZE_BLOCKS;
        if (localX < 0 || localX >= TILE_SIZE_BLOCKS || localZ < 0 || localZ >= TILE_SIZE_BLOCKS) {
            throw new IllegalArgumentException("column is outside tile bounds");
        }
        return localX + localZ * TILE_SIZE_BLOCKS;
    }

    record Coordinate(int tileX, int tileZ) {
        static Coordinate fromChunkKey(long chunkKey) {
            return new Coordinate(
                    Math.floorDiv(ChunkPos.getX(chunkKey), TILE_SIZE_CHUNKS),
                    Math.floorDiv(ChunkPos.getZ(chunkKey), TILE_SIZE_CHUNKS));
        }

        static Coordinate fromSampleKey(long sampleKey) {
            return new Coordinate(
                    Math.floorDiv(blockX(sampleKey), TILE_SIZE_BLOCKS),
                    Math.floorDiv(blockZ(sampleKey), TILE_SIZE_BLOCKS));
        }
    }

    private static int blockX(long sampleKey) {
        return (int) (sampleKey >> 32);
    }

    private static int blockZ(long sampleKey) {
        return (int) sampleKey;
    }
}
