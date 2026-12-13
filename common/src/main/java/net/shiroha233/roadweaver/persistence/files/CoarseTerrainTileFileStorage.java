/* 文件职责：按版本和世界生成指纹持久化粗采样地形瓦片。 */
package net.shiroha233.roadweaver.persistence.files;

import net.shiroha233.roadweaver.util.FileStorageIO;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * 粗采样地形瓦片文件存储。
 */
public final class CoarseTerrainTileFileStorage {
    private CoarseTerrainTileFileStorage() {}

    private static final int LEGACY_PAYLOAD_MAGIC = 0x52575432;
    private static final int PAYLOAD_MAGIC = 0x52575433;
    private static final String CATEGORY = "terrain";
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    public static CoarseTerrainTile loadTile(ServerLevel level, CoarseTerrainTileKey key) {
        if (level == null || key == null) return null;
        Path file = tilePath(level, key);
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            CoarseTerrainTile tile = decode(key, Files.readAllBytes(file));
            if (tile == null) {
                FileStorageIO.quarantineCorrupt(file, LOGGER, "粗采样地形瓦片损坏，已隔离");
            }
            return tile;
        } catch (IOException e) {
            return null;
        }
    }

    public static void saveTile(ServerLevel level, CoarseTerrainTile tile) {
        if (level == null || tile == null) return;
        Path file = tilePath(level, tile.key());
        if (file == null) return;
        try {
            FileStorageIO.writeBytesAtomic(file, encode(tile));
        } catch (IOException e) {
            throw new IllegalStateException("failed to save terrain tile", e);
        }
    }

    /** 旧布局首段可能是版本或瓦片尺寸。只淘汰明确标记的较早版本，降级运行时保留高版本。 */
    public static void deleteBySchemaVersion(ServerLevel level, int currentSchemaVersion) {
        if (level == null || currentSchemaVersion <= 1) return;
        Path root = FileStoragePathResolver.categoryRoot(level, CATEGORY);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var versions = Files.newDirectoryStream(root, "v*")) {
            for (Path directory : versions) {
                String name = directory.getFileName().toString();
                if (name.matches("v[1-9][0-9]{0,9}") && Long.parseLong(name.substring(1)) < currentSchemaVersion
                        && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    FileStorageIO.deleteTree(directory, LOGGER, "清理旧版粗采样地形文件失败");
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException failure) {
            LOGGER.warn("枚举粗采样地形版本目录失败 {}", root, failure);
        }
    }

    public static void pruneOldTiles(ServerLevel level, long olderThanEpochSeconds) {
        if (level == null) return;
        // 文件型存储采用按需覆盖，这里保留接口，未来可接入 TTL 清理。
    }

    /** 两种旧目录均缺少世界生成信息，首次访问由调用方重新采样。 */
    private static Path tilePath(ServerLevel level, CoarseTerrainTileKey key) {
        if (!key.dimensionId().equals(level.dimension().location())) return null;
        var fingerprint = WorldgenFingerprintService.forCoarseTerrain(level);
        if (fingerprint.isEmpty()) return null;
        return FileStoragePathResolver.categoryRoot(level, CATEGORY)
                .resolve("v" + key.schemaVersion())
                .resolve(fingerprint.get().namespace())
                .resolve(Integer.toString(key.tileSizeChunks()))
                .resolve(Integer.toString(key.step()))
                .resolve(Integer.toString(key.tileX()))
                .resolve(key.tileZ() + ".bin");
    }

    static byte[] encode(CoarseTerrainTile tile) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(tile.sampleCount() * 5 + 32);
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(raw))) {
            out.writeInt(PAYLOAD_MAGIC);
            out.writeInt(tile.sampleWidth());
            out.writeInt(tile.sampleHeight());
            out.writeInt(tile.seaLevel());
            for (short value : tile.heights()) out.writeShort(value);
            for (short value : tile.oceanFloors()) out.writeShort(value);
            out.write(tile.flags());
        }
        return raw.toByteArray();
    }

    static CoarseTerrainTile decode(CoarseTerrainTileKey key, byte[] data) {
        try (DataInputStream in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))) {
            int magic = in.readInt();
            if (magic != PAYLOAD_MAGIC && magic != LEGACY_PAYLOAD_MAGIC) return null;
            int sampleWidth = in.readInt();
            int sampleHeight = in.readInt();
            int seaLevel = in.readInt();
            if (sampleWidth != key.sampleWidth() || sampleHeight != key.sampleHeight()) return null;
            int expected = Math.multiplyExact(sampleWidth, sampleHeight);
            if (expected <= 0) return null;
            short[] heights = new short[expected];
            short[] oceanFloors = new short[expected];
            byte[] flags = new byte[expected];
            for (int i = 0; i < expected; i++) heights[i] = in.readShort();
            for (int i = 0; i < expected; i++) oceanFloors[i] = in.readShort();
            in.readFully(flags);
            // 旧版尾部颜色无渲染消费方，完整跳过以继续检测截断损坏。
            if (magic == LEGACY_PAYLOAD_MAGIC) in.skipNBytes((long) expected * Integer.BYTES);
            return new CoarseTerrainTile(key, seaLevel, sampleWidth, sampleHeight, heights, oceanFloors, flags);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

}
