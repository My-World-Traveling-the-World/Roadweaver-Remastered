/* 文件职责：读取道路聚合根并按代次写入NBT、派生分片和最终提交索引。 */
package net.shiroha233.roadweaver.persistence.chunk;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.serialization.Dynamic;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.util.FileStorageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore.SCHEMA_VERSION;

/** 文件层保留既有格式和写入次序，世界写锁、施工台账及快照发布由RoadChunkStore持有。 */
final class RoadSnapshotFiles {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String ROOT_SCHEMA = "roadweaver.roads";
    private static final String INDEX_SCHEMA = "roadweaver.roads.index";
    private static final String CHUNK_SCHEMA = "roadweaver.roads.chunk";
    private static final String SCHEMA_FILE = "schema.json";
    private static final String INDEX_FILE = "index.json";
    private static final String ROAD_DIRECTORY = "roads";
    private static final String CHUNK_DIRECTORY = "chunks";
    private final Path root;

    RoadSnapshotFiles(Path root) {
        this.root = root;
    }

    Path chunkPath(int chunkX, int chunkZ) {
        return root.resolve(CHUNK_DIRECTORY).resolve(new RoadChunkKey(chunkX, chunkZ).fileName());
    }

    /** 完整读取聚合根后才验证派生分片，暂时读失败交给存储事务限制写入。 */
    LoadedSnapshot read() throws IOException {
        IndexDocument document = readIndex();
        if (document == null) return new LoadedSnapshot(RoadSnapshot.empty(), 0L, false, false, null);
        LoadedRoads roads = readRoads(document.roads);
        boolean currentIndex = INDEX_SCHEMA.equals(document.schema) && document.version == SCHEMA_VERSION;
        boolean currentRootSchema = hasCurrentRootSchema();
        RoadShardVerifier.Result shards = roads.readFailure() ? null : new RoadShardVerifier(root).verify(roads.snapshot());
        return new LoadedSnapshot(roads.snapshot(), Math.max(0L, document.generation),
                roads.skipped() || !currentIndex || !currentRootSchema || shards != null && !shards.matches(),
                roads.readFailure() || shards != null && shards.readFailure(), shards);
    }

    /** 读盘异常直接传播，只有取得完整文本后的解析失败才按损坏隔离。 */
    private IndexDocument readIndex() throws IOException {
        Path indexPath = root.resolve(INDEX_FILE);
        String contents;
        try {
            contents = Files.readString(indexPath, StandardCharsets.UTF_8);
        } catch (java.nio.charset.CharacterCodingException malformed) {
            quarantineRequired(indexPath, "道路聚合索引含损坏的 UTF-8 字节，已隔离");
            return null;
        } catch (NoSuchFileException newWorld) {
            return null;
        }
        IndexDocument document;
        try {
            document = GSON.fromJson(contents, IndexDocument.class);
        } catch (RuntimeException malformed) {
            quarantineRequired(indexPath, "道路聚合索引损坏，已隔离");
            return null;
        }
        if (document == null || document.roads == null) {
            quarantineRequired(indexPath, "道路聚合索引缺少 roads，已隔离");
            return null;
        }
        return document;
    }

    /** 不可用条目可触发元数据修复，暂时无法读取的条目则要求保留原索引。 */
    private LoadedRoads readRoads(List<IndexEntry> roads) {
        var entries = new LinkedHashMap<Long, RoadSnapshot.Entry>();
        boolean skipped = false;
        boolean readFailure = false;
        for (IndexEntry index : roads) {
            Path path = index == null ? null : safeRoadPath(index.file);
            if (path == null) {
                skipped = true;
                if (index != null && index.file != null) LOGGER.warn("忽略越界道路文件引用: {}", index.file);
                continue;
            }
            try {
                RoadSnapshot.Entry entry = readEntry(path, index.file);
                if (entry == null) {
                    skipped = true;
                    continue;
                }
                if (entry.fingerprint() != index.fingerprint || entries.containsKey(entry.fingerprint())) skipped = true;
                entries.put(entry.fingerprint(), entry);
            } catch (IOException failure) {
                skipped = true;
                readFailure = true;
                LOGGER.warn("读取道路聚合文件失败，保留原索引并禁止当前载入结果写回: {}", path, failure);
            }
        }
        return new LoadedRoads(RoadSnapshot.fromEntryMap(entries), skipped, readFailure);
    }

    private RoadSnapshot.Entry readEntry(Path path, String fileName) throws IOException {
        RoadData road = readRoadFile(path);
        if (road == null) return null;
        try {
            RoadData normalized = RoadDataValidator.normalizeLegacyRoad(road);
            if (normalized == null) {
                LOGGER.warn("【旧道路数据结构不可用，忽略该项】 RoadWeaver ignored structurally unusable legacy road: {}", path);
                return null;
            }
            RoadData frozen = RoadSnapshot.freezeForStorage(normalized);
            long fingerprint = RoadFingerprint.compute(frozen);
            return fingerprint == 0L ? null : new RoadSnapshot.Entry(
                    fingerprint, frozen, RoadFootprint.forConstruction(frozen), fileName);
        } catch (RuntimeException malformed) {
            LOGGER.warn("道路聚合数据结构无效，已跳过: {}", path, malformed);
            return null;
        }
    }

    private record LoadedRoads(RoadSnapshot snapshot, boolean skipped, boolean readFailure) {}

    private boolean hasCurrentRootSchema() {
        Path schemaPath = root.resolve(SCHEMA_FILE);
        if (!Files.isRegularFile(schemaPath)) return false;
        try (Reader reader = Files.newBufferedReader(schemaPath, StandardCharsets.UTF_8)) {
            SchemaDocument schema = GSON.fromJson(reader, SchemaDocument.class);
            return schema != null && ROOT_SCHEMA.equals(schema.schema) && schema.version == SCHEMA_VERSION;
        } catch (RuntimeException | IOException e) {
            return false;
        }
    }

    /** 聚合NBT与派生分片先写好，index.json最后提交，成功后再清理旧代次道路。 */
    void persist(RoadSnapshot previous, RoadSnapshot next, long targetGeneration, boolean forceMetadata,
            Set<Long> affectedChunks, RoadShardVerifier.Result repair) throws IOException {
        Files.createDirectories(root);
        if (forceMetadata && repair != null) {
            for (Path corrupt : repair.corrupt()) FileStorageIO.quarantineCorrupt(corrupt, LOGGER, "道路派生分片解析损坏，按完整聚合根重建");
            for (Path unexpected : repair.unexpected()) Files.deleteIfExists(unexpected);
        }
        writeSchema();
        writeRoads(previous, next, forceMetadata);
        writeShards(previous, next, targetGeneration, forceMetadata, affectedChunks);
        writeIndex(next, targetGeneration);
        cleanupRoads(previous, next);
    }

    private void writeRoads(RoadSnapshot previous, RoadSnapshot next, boolean forceMetadata) throws IOException {
        for (RoadSnapshot.Entry entry : next.entries().values()) {
            RoadSnapshot.Entry old = previous.entries().get(entry.fingerprint());
            Path existingPath = safeRoadPath(entry.fileName());
            if (forceMetadata && old == null && existingPath != null && Files.isRegularFile(existingPath)) continue;
            if (old == null
                    || !old.road().equals(entry.road())
                    || !old.fileName().equals(entry.fileName())) {
                writeRoadFile(requireSafeRoadPath(entry.fileName()), entry.road());
            }
        }
    }

    private void writeShards(RoadSnapshot previous, RoadSnapshot next, long targetGeneration,
            boolean forceMetadata, Set<Long> affectedChunks) throws IOException {
        Set<Long> chunksToScan;
        if (forceMetadata || affectedChunks == null) {
            // 元数据修复或未提供变化范围时重查前后全部占地。
            chunksToScan = new LinkedHashSet<>(previous.chunkReferences().keySet());
            chunksToScan.addAll(next.chunkReferences().keySet());
        } else {
            // 正常提交只处理调用方给出的完整变化占地。
            chunksToScan = affectedChunks;
        }
        for (long packedChunk : chunksToScan) {
            long[] oldReferences = previous.chunkReferences().get(packedChunk);
            long[] newReferences = next.chunkReferences().get(packedChunk);
            if (!forceMetadata && Arrays.equals(oldReferences, newReferences)) continue;
            RoadChunkKey key = RoadChunkKey.fromPacked(packedChunk);
            Path shardPath = chunkPath(key.x(), key.z());
            if (newReferences == null || newReferences.length == 0) {
                Files.deleteIfExists(shardPath);
            } else {
                writeChunkShard(key, newReferences, targetGeneration);
            }
        }
    }

    private void cleanupRoads(RoadSnapshot previous, RoadSnapshot next) {
        for (RoadSnapshot.Entry old : previous.entries().values()) {
            RoadSnapshot.Entry current = next.entries().get(old.fingerprint());
            if (current != null && old.fileName().equals(current.fileName())) continue;
            Path oldPath = safeRoadPath(old.fileName());
            if (oldPath == null) continue;
            try {
                Files.deleteIfExists(oldPath);
            } catch (IOException e) {
                LOGGER.warn("清理旧道路聚合文件失败: {}", oldPath, e);
            }
        }
    }

    private void writeSchema() throws IOException {
        SchemaDocument document = new SchemaDocument();
        document.schema = ROOT_SCHEMA;
        document.version = SCHEMA_VERSION;
        document.index = INDEX_FILE;
        document.roadDirectory = ROAD_DIRECTORY;
        document.chunkDirectory = CHUNK_DIRECTORY;
        FileStorageIO.writeStringAtomic(root.resolve(SCHEMA_FILE), GSON.toJson(document));
    }

    private void writeIndex(RoadSnapshot next, long targetGeneration) throws IOException {
        IndexDocument document = new IndexDocument();
        document.schema = INDEX_SCHEMA;
        document.version = SCHEMA_VERSION;
        document.generation = targetGeneration;
        document.roads = new ArrayList<>(next.entries().size());
        for (RoadSnapshot.Entry entry : next.entries().values()) {
            RoadFootprint footprint = entry.footprint();
            IndexEntry indexEntry = new IndexEntry();
            indexEntry.fingerprint = entry.fingerprint();
            indexEntry.width = entry.road().width();
            indexEntry.roadType = entry.road().roadType();
            indexEntry.minX = footprint.isEmpty() ? 0 : footprint.minX();
            indexEntry.minZ = footprint.isEmpty() ? 0 : footprint.minZ();
            indexEntry.maxX = footprint.isEmpty() ? 0 : footprint.maxX();
            indexEntry.maxZ = footprint.isEmpty() ? 0 : footprint.maxZ();
            indexEntry.file = entry.fileName();
            document.roads.add(indexEntry);
        }
        FileStorageIO.writeStringAtomic(root.resolve(INDEX_FILE), GSON.toJson(document));
    }

    private void writeChunkShard(RoadChunkKey key, long[] references, long targetGeneration) throws IOException {
        RoadShardVerifier.ChunkDocument document = new RoadShardVerifier.ChunkDocument();
        document.schema = CHUNK_SCHEMA;
        document.version = SCHEMA_VERSION;
        document.generation = targetGeneration;
        document.chunkX = key.x();
        document.chunkZ = key.z();
        document.roads = new ArrayList<>(references.length);
        for (long fingerprint : references) document.roads.add(fingerprint);
        FileStorageIO.writeStringAtomic(chunkPath(key.x(), key.z()), GSON.toJson(document));
    }

    private Path safeRoadPath(String fileName) {
        if (fileName == null || fileName.isBlank()) return null;
        Path roadDirectory = root.resolve(ROAD_DIRECTORY).normalize();
        Path candidate = roadDirectory.resolve(fileName).normalize();
        if (!candidate.getParent().equals(roadDirectory)
                || !candidate.getFileName().toString().equals(fileName)
                || !fileName.endsWith(".nbt")) {
            return null;
        }
        return candidate;
    }

    private Path requireSafeRoadPath(String fileName) {
        Path path = safeRoadPath(fileName);
        if (path == null) throw new IllegalArgumentException("invalid road file name: " + fileName);
        return path;
    }

    private static void writeRoadFile(Path file, RoadData road) throws IOException {
        CompoundTag compound = new CompoundTag();
        Tag encoded = RoadData.CODEC.encodeStart(NbtOps.INSTANCE, road)
                .result()
                .orElseThrow(() -> new IllegalStateException("road codec encode failed"));
        compound.put("road", encoded);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (DataOutputStream data = new DataOutputStream(output)) {
            NbtIo.write(compound, data);
        }
        FileStorageIO.writeBytesAtomic(file, output.toByteArray());
    }

    /** 隔离失败按读盘失败传播，存储事务继续保留原索引与原文件。 */
    private static void quarantineRequired(Path file, String message) throws IOException {
        FileStorageIO.quarantineCorrupt(file, LOGGER, message);
        if (!Files.notExists(file)) throw new IOException("无法隔离损坏的道路文件: " + file);
    }

    private static RoadData readRoadFile(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        RoadData road = null;
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            CompoundTag compound = NbtIo.read(input);
            if (compound != null && compound.contains("road")) {
                road = RoadData.CODEC.parse(new Dynamic<>(NbtOps.INSTANCE, compound.get("road"))).result().orElse(null);
            }
        } catch (RuntimeException | IOException malformed) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(malformed);
        }
        if (road == null) quarantineRequired(file, "道路 NBT 损坏或缺少聚合根，已隔离");
        return road;
    }

    /** 读取结果分别携带修复需要与暂时读失败，后者限制整个存储事务写入。 */
    record LoadedSnapshot(RoadSnapshot snapshot, long generation,
                                  boolean rewriteMetadata, boolean readFailure, RoadShardVerifier.Result shards) {}

    private static final class SchemaDocument {
        String schema;
        int version;
        String index;
        String roadDirectory;
        String chunkDirectory;
    }

    private static final class IndexDocument {
        String schema;
        int version;
        long generation;
        List<IndexEntry> roads = new ArrayList<>();
    }

    private static final class IndexEntry {
        long fingerprint;
        int width;
        int roadType;
        int minX;
        int minZ;
        int maxX;
        int maxZ;
        String file;
    }

}
