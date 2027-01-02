/* 文件职责：保存道路聚合根及其区块倒排索引的不可变、线程安全快照。 */
package net.shiroha233.roadweaver.persistence.chunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

/** 查询线程只读此对象；写入时构造全新实例并通过 AtomicReference 发布。 */
public final class RoadSnapshot {
    private static final RoadSnapshot EMPTY = new RoadSnapshot(new LinkedHashMap<>());

    private final Map<Long, Entry> entries;
    private final Long2ObjectLinkedOpenHashMap<long[]> chunkReferences;
    private final Map<Long, long[]> readOnlyReferences;
    private final long estimatedHeapBytes;

    private RoadSnapshot(LinkedHashMap<Long, Entry> source) {
        this(source, null, Set.of());
    }

    private RoadSnapshot(LinkedHashMap<Long, Entry> source, RoadSnapshot previous, Set<Long> affectedChunks) {
        LinkedHashMap<Long, Entry> copiedEntries = new LinkedHashMap<>(source);
        this.entries = Collections.unmodifiableMap(copiedEntries);
        long roadBytes = 0;

        if (previous != null) {
            var chunks = new Long2ObjectLinkedOpenHashMap<>(previous.chunkReferences);
            var updated = new ArrayList<Entry>();
            for (var entry : copiedEntries.entrySet()) {
                roadBytes += entry.getValue().estimatedHeapBytes();
                if (previous.entries.get(entry.getKey()) != entry.getValue()) updated.add(entry.getValue());
            }
            // 未受影响的倒排数组本身不可变，继续共享。更新道路位于新条目顺序的尾部。
            for (long chunk : affectedChunks) {
                var references = new LongArrayBuilder();
                long[] old = previous.chunkReferences.get(chunk);
                if (old != null) {
                    for (long fingerprint : old) {
                        if (copiedEntries.containsKey(fingerprint)
                                && copiedEntries.get(fingerprint) == previous.entries.get(fingerprint)) {
                            references.add(fingerprint);
                        }
                    }
                }
                for (var entry : updated) {
                    if (entry.footprint().chunkKeys().contains(chunk)) references.add(entry.fingerprint());
                }
                long[] frozen = references.toArray();
                if (frozen.length == 0) chunks.remove(chunk);
                else chunks.put(chunk, frozen);
            }
            this.chunkReferences = chunks;
            this.readOnlyReferences = Collections.unmodifiableMap(chunks);
            this.estimatedHeapBytes = roadBytes + 64L * chunks.size();
            return;
        }

        var mutableChunks = new Long2ObjectLinkedOpenHashMap<LongArrayBuilder>();
        for (Entry entry : copiedEntries.values()) {
            roadBytes += entry.estimatedHeapBytes();
            for (long chunkKey : entry.footprint().chunkKeys()) {
                var references = mutableChunks.get(chunkKey);
                if (references == null) {
                    references = new LongArrayBuilder();
                    mutableChunks.put(chunkKey, references);
                }
                references.add(entry.fingerprint());
            }
        }
        var frozenChunks = new Long2ObjectLinkedOpenHashMap<long[]>(mutableChunks.size());
        for (var entry : mutableChunks.long2ObjectEntrySet()) {
            frozenChunks.put(entry.getLongKey(), entry.getValue().toArray());
        }
        this.chunkReferences = frozenChunks;
        this.readOnlyReferences = Collections.unmodifiableMap(frozenChunks);
        this.estimatedHeapBytes = roadBytes + 64L * frozenChunks.size();
    }

    /** 随不可变快照一同发布，含每个倒排键的数组头和索引空间。 */
    public long estimatedHeapBytes() {
        return estimatedHeapBytes;
    }

    public static RoadSnapshot empty() {
        return EMPTY;
    }

    public static RoadSnapshot from(Collection<RoadData> roads) {
        LinkedHashMap<Long, Entry> entries = new LinkedHashMap<>();
        if (roads != null) {
            for (RoadData road : roads) {
                if (road == null) continue;
                RoadData frozen = freezeForStorage(road);
                long fingerprint = RoadFingerprint.compute(frozen);
                entries.put(fingerprint, new Entry(fingerprint, frozen, RoadFootprint.forConstruction(frozen)));
            }
        }
        return entries.isEmpty() ? EMPTY : new RoadSnapshot(entries);
    }

    public static RoadSnapshot fromEntries(Map<Long, RoadData> roads) {
        if (roads == null || roads.isEmpty()) return EMPTY;
        LinkedHashMap<Long, Entry> entries = new LinkedHashMap<>();
        for (Map.Entry<Long, RoadData> source : roads.entrySet()) {
            RoadData road = source.getValue();
            if (road == null) continue;
            RoadData frozen = freezeForStorage(road);
            long fingerprint = source.getKey() == null ? RoadFingerprint.compute(frozen) : source.getKey();
            entries.put(fingerprint, new Entry(fingerprint, frozen, RoadFootprint.forConstruction(frozen)));
        }
        return entries.isEmpty() ? EMPTY : new RoadSnapshot(entries);
    }

    static RoadSnapshot fromEntryMap(LinkedHashMap<Long, Entry> entries) {
        return entries == null || entries.isEmpty() ? EMPTY : new RoadSnapshot(entries);
    }

    /** 替换事务已收集旧新占地并集，只重建这些区块的引用，其余数组沿用上一快照。 */
    static RoadSnapshot fromEntryChanges(RoadSnapshot previous, LinkedHashMap<Long, Entry> entries,
                                         Set<Long> affectedChunks) {
        return entries.isEmpty() ? EMPTY : new RoadSnapshot(entries, previous, affectedChunks);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public List<RoadData> all() {
        if (entries.isEmpty()) return List.of();
        ArrayList<RoadData> roads = new ArrayList<>(entries.size());
        for (Entry entry : entries.values()) roads.add(entry.road());
        return Collections.unmodifiableList(roads);
    }

    public RoadData byFingerprint(long fingerprint) {
        Entry entry = entries.get(fingerprint);
        return entry == null ? null : entry.road();
    }

    /** 加缺口只缩小剩余施工范围，仍可认领此前已经落好的同一版本。 */
    public boolean matchesConstruction(long fingerprint, Object version) {
        Entry current = entries.get(fingerprint);
        return current != null && current.constructionVersion() == version;
    }

    public List<RoadData> queryChunk(int chunkX, int chunkZ) {
        return queryChunk(RoadChunkKey.pack(chunkX, chunkZ));
    }

    public List<RoadData> queryChunk(long chunkKey) {
        long[] references = chunkReferences.get(chunkKey);
        if (references == null || references.length == 0) return List.of();
        ArrayList<RoadData> roads = new ArrayList<>(references.length);
        for (long fingerprint : references) {
            Entry entry = entries.get(fingerprint);
            if (entry != null) roads.add(entry.road());
        }
        return roads.isEmpty() ? List.of() : Collections.unmodifiableList(roads);
    }

    /** 台账只需要道路指纹；直接沿不可变索引遍历，避免为每个区块重新读整条路。 */
    public boolean allRoadFingerprintsMatch(int chunkX, int chunkZ, LongPredicate matches) {
        long[] references = chunkReferences.get(RoadChunkKey.pack(chunkX, chunkZ));
        if (references == null) return true;
        for (long fingerprint : references) {
            if (!matches.test(fingerprint)) return false;
        }
        return true;
    }

    public List<RoadData> queryRect(int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        if (entries.isEmpty()) return List.of();
        int minX = Math.min(minBlockX, maxBlockX);
        int maxX = Math.max(minBlockX, maxBlockX);
        int minZ = Math.min(minBlockZ, maxBlockZ);
        int maxZ = Math.max(minBlockZ, maxBlockZ);
        int firstChunkX = Math.floorDiv(minX, 16);
        int lastChunkX = Math.floorDiv(maxX, 16);
        int firstChunkZ = Math.floorDiv(minZ, 16);
        int lastChunkZ = Math.floorDiv(maxZ, 16);

        // 单块引用在创建快照时已按全网顺序写入。跨块只命中一条路时也无需再扫描整张表。
        if (firstChunkX == lastChunkX && firstChunkZ == lastChunkZ) return queryChunk(firstChunkX, firstChunkZ);
        LongSet candidateFingerprints = candidateFingerprints(
                firstChunkX, firstChunkZ, lastChunkX, lastChunkZ);
        if (candidateFingerprints.isEmpty()) return List.of();
        if (candidateFingerprints.size() == 1) {
            Entry only = entries.get(candidateFingerprints.iterator().nextLong());
            return only == null ? List.of() : List.of(only.road());
        }

        ArrayList<RoadData> roads = new ArrayList<>(candidateFingerprints.size());
        for (Map.Entry<Long, Entry> orderedEntry : entries.entrySet()) {
            if (!candidateFingerprints.contains(orderedEntry.getKey().longValue())) continue;
            Entry entry = orderedEntry.getValue();
            // 区块分片中的道路引用是查询依据；合并后旧宽包围盒可能尚未同步，仍须与逐块查询保持一致。

            roads.add(entry.road());
        }
        return roads.isEmpty() ? List.of() : Collections.unmodifiableList(roads);
    }

    public boolean hasRoadInRect(int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        if (entries.isEmpty()) return false;
        int minX = Math.min(minBlockX, maxBlockX);
        int maxX = Math.max(minBlockX, maxBlockX);
        int minZ = Math.min(minBlockZ, maxBlockZ);
        int maxZ = Math.max(minBlockZ, maxBlockZ);
        int firstChunkX = Math.floorDiv(minX, 16);
        int lastChunkX = Math.floorDiv(maxX, 16);
        int firstChunkZ = Math.floorDiv(minZ, 16);
        int lastChunkZ = Math.floorDiv(maxZ, 16);
        for (long fingerprint : candidateFingerprints(
                firstChunkX, firstChunkZ, lastChunkX, lastChunkZ)) {
            Entry entry = entries.get(fingerprint);
            if (entry != null && entry.footprint().intersectsRect(minX, minZ, maxX, maxZ)) {
                return true;
            }
        }
        return false;
    }

    private LongSet candidateFingerprints(int firstChunkX, int firstChunkZ, int lastChunkX, int lastChunkZ) {
        long width = (long) lastChunkX - firstChunkX + 1L;
        long height = (long) lastChunkZ - firstChunkZ + 1L;
        long indexedScanThreshold = Math.max(64L, (long) chunkReferences.size() * 4L);
        boolean scanIndex = width <= 0L || height <= 0L
                || width > Long.MAX_VALUE / height
                || width * height > indexedScanThreshold;
        if (scanIndex) {
            var candidates = new LongOpenHashSet();
            for (var chunk : chunkReferences.long2ObjectEntrySet()) {
                RoadChunkKey key = RoadChunkKey.fromPacked(chunk.getLongKey());
                if (key.x() < firstChunkX || key.x() > lastChunkX
                        || key.z() < firstChunkZ || key.z() > lastChunkZ) continue;
                for (long fingerprint : chunk.getValue()) candidates.add(fingerprint);
            }
            return candidates;
        }

        // 常规编译每次查 5×5 个区块，先记首条路，实际遇到第二条才建去重表。
        long[] first = null;
        LongSet candidates = null;
        for (long chunkX = firstChunkX; chunkX <= (long) lastChunkX; chunkX++) {
            for (long chunkZ = firstChunkZ; chunkZ <= (long) lastChunkZ; chunkZ++) {
                long[] references = chunkReferences.get(RoadChunkKey.pack((int) chunkX, (int) chunkZ));
                if (references == null) continue;
                if (first == null) first = references;
                for (long fingerprint : references) {
                    if (fingerprint == first[0]) continue;
                    if (candidates == null) {
                        candidates = new LongOpenHashSet(4);
                        candidates.add(first[0]);
                    }
                    candidates.add(fingerprint);
                }
            }
        }
        if (candidates != null) return candidates;
        return first == null ? LongSets.EMPTY_SET : LongSets.singleton(first[0]);
    }

    public Map<Long, Entry> entries() {
        return entries;
    }

    /** 倒排表已经按道路顺序合并桥隧派生列，只将去重后的键转为世界区块坐标。 */
    public Set<Long> constructionChunkKeys() {
        return RoadFootprint.toWorldKeys(chunkReferences.keySet());
    }

    Map<Long, long[]> chunkReferences() {
        return readOnlyReferences;
    }

    /** 失去路面支撑的站必与旧供体同列，先按其施工占地筛选可能借道或接替的道路。 */
    Set<Long> overlappingRoadFingerprints(RoadData road) {
        if (road == null) return Set.of();
        var entry = entries.get(RoadFingerprint.compute(road));
        var footprint = entry != null && entry.road() == road
                ? entry.footprint() : RoadFootprint.forConstruction(road);
        var result = new LinkedHashSet<Long>();
        for (long chunk : footprint.chunkKeys()) {
            long[] references = chunkReferences.get(chunk);
            if (references == null) continue;
            for (long fingerprint : references) result.add(fingerprint);
        }
        return result;
    }

    public static final class Entry {
        private final long fingerprint;
        private final RoadData road;
        private final RoadFootprint footprint;
        private final String fileName;
        private final Object constructionVersion;

        public Entry(long fingerprint, RoadData road, RoadFootprint footprint) {
            this(fingerprint, road, footprint, Long.toUnsignedString(fingerprint) + ".nbt");
        }

        public Entry(long fingerprint, RoadData road, RoadFootprint footprint, String fileName) {
            this(fingerprint, road, footprint, fileName, new Object());
        }

        Entry(long fingerprint, RoadData road, RoadFootprint footprint, String fileName, Object constructionVersion) {
            this.fingerprint = fingerprint;
            this.road = road;
            this.footprint = footprint;
            this.fileName = fileName == null || fileName.isBlank()
                    ? Long.toUnsignedString(fingerprint) + ".nbt"
                    : fileName;
            // 仅用于本次打开的存档，不能用磁盘代次或稳定道路编号替代实际施工版本。
            this.constructionVersion = constructionVersion;
        }

        public long fingerprint() {
            return fingerprint;
        }

        public RoadData road() {
            return road;
        }

        public RoadFootprint footprint() {
            return footprint;
        }

        public String fileName() {
            return fileName;
        }

        public Object constructionVersion() {
            return constructionVersion;
        }

        private long estimatedHeapBytes() {
            // 只计一次冻结道路。每站包括站位、中心坐标、路幅容器及高度引用。
            return 320L + 128L * road.roadSegmentList().size() + 64L * road.spans().size()
                    + footprint.estimatedHeapBytes();
        }
    }

    static RoadData freezeForStorage(RoadData source) {
        // RoadData 已冻结所有列表与坐标，只有旧站的空路幅还需要归一。
        var stations = source.roadSegmentList();
        ArrayList<RoadSegmentPlacement> normalized = null;
        for (int i = 0; i < stations.size(); i++) {
            var station = stations.get(i);
            if (station.positions() != null) continue;
            if (normalized == null) normalized = new ArrayList<>(stations);
            normalized.set(i, new RoadSegmentPlacement(station.middlePos(), List.of()));
        }
        if (normalized == null) return source;
        return new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                normalized, source.spans(), source.targetY(), source.ownerA2dKey(), source.ownerB2dKey());
    }

    private static final class LongArrayBuilder {
        private long[] values = new long[4];
        private int size;

        void add(long value) {
            if (size == values.length) values = Arrays.copyOf(values, values.length * 2);
            values[size++] = value;
        }

        long[] toArray() {
            return Arrays.copyOf(values, size);
        }
    }
}
