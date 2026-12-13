/* 文件职责：计算可复用的世界生成持久化指纹。 */
package net.shiroha233.roadweaver.persistence;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.mojang.serialization.JsonOps;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.GsonHelper;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import org.slf4j.LoggerFactory;

/**
 * 世界生成指纹计算服务。
 */
public final class WorldgenFingerprintService {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    private static final String DOMAIN = "roadweaver:worldgen_fingerprint";

    /**
     * 一个世界会话内的生成器、种子和维度固定。按世界实例缓存，避免每刻查询草稿或每块瓦片
     * 读写时递归编码整份噪声设置。不同世界的首次计算独立进行，卸载后释放对应会话。
     */
    private static final Map<ServerLevel, LevelFingerprints> CACHE =
            Collections.synchronizedMap(new IdentityHashMap<>());

    private static final class LevelFingerprints {
        final ConcurrentHashMap<Integer, WorldgenFingerprint> bySchema = new ConcurrentHashMap<>();
        Optional<WorldgenFingerprint> coarseTerrain;
    }

    private WorldgenFingerprintService() {}

    private static LevelFingerprints cache(ServerLevel level) {
        return CACHE.computeIfAbsent(Objects.requireNonNull(level, "level"), ignored -> new LevelFingerprints());
    }

    public static WorldgenFingerprint forLevel(ServerLevel level, int schemaVersion) {
        return cache(level).bySchema.computeIfAbsent(schemaVersion, v -> doCompute(level, v));
    }

    /** 粗采样还消费群系源、超平坦分层等生成器参数，独立缓存其指纹，沿用世界卸载清理。 */
    public static Optional<WorldgenFingerprint> forCoarseTerrain(ServerLevel level) {
        var fingerprints = cache(level);
        synchronized (fingerprints) {
            if (fingerprints.coarseTerrain != null) return fingerprints.coarseTerrain;
            try {
                fingerprints.coarseTerrain = Optional.of(coarseTerrainFingerprint(level));
            } catch (CancellationException | CompletionException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                if (Thread.currentThread().isInterrupted()) throw failure;
                // 模组生成器缺少有效编码时只用内存，避免逐瓦片重复编码或共享错误的磁盘目录。
                LoggerFactory.getLogger("roadweaver").warn("生成器指纹计算失败，粗地形瓦片仅使用内存缓存", failure);
                fingerprints.coarseTerrain = Optional.empty();
            }
            return fingerprints.coarseTerrain;
        }
    }

    private static WorldgenFingerprint coarseTerrainFingerprint(ServerLevel level) {
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        var ops = level.registryAccess().createSerializationContext(JsonOps.INSTANCE);
        var parameters = ChunkGenerator.CODEC.encodeStart(ops, generator).getOrThrow();
        // 生成器编码可只包含噪声设置的注册名，同名数据包覆盖还需要比较实际设置。对象键排序，数组保留原序。
        byte[] settings = new byte[0];
        if (generator instanceof NoiseBasedChunkGenerator noise) {
            var payload = NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(ops, noise.generatorSettings().value()).getOrThrow();
            settings = GsonHelper.toStableString(payload).getBytes(StandardCharsets.UTF_8);
        }
        return fingerprint(level.dimension().location(), level.getSeed(), generatorIdentity(generator),
                GsonHelper.toStableString(parameters).getBytes(StandardCharsets.UTF_8), settings,
                SharedConstants.getCurrentVersion().getDataVersion().getVersion(), CURRENT_SCHEMA_VERSION);
    }

    private static WorldgenFingerprint doCompute(ServerLevel level, int schemaVersion) {
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        Holder<NoiseGeneratorSettings> settingsHolder = generator instanceof NoiseBasedChunkGenerator noiseGenerator
                ? noiseGenerator.generatorSettings()
                : null;
        return create(
                level.dimension().location(),
                level.getSeed(),
                generatorIdentity(generator),
                level.registryAccess(),
                settingsHolder,
                SharedConstants.getCurrentVersion().getDataVersion().getVersion(),
                schemaVersion);
    }

    /** 维度卸载时清掉对应会话。 */
    public static void clear(ServerLevel level) {
        if (level != null) CACHE.remove(level);
    }

    /** 服务端停止时清空全部缓存。 */
    public static void clearAll() {
        CACHE.clear();
    }

    public static WorldgenFingerprint forLevel(ServerLevel level) {
        return forLevel(level, CURRENT_SCHEMA_VERSION);
    }

    public static WorldgenFingerprint create(ResourceLocation dimension,
                                             long seed,
                                             String generatorIdentity,
                                             HolderLookup.Provider registries,
                                             Holder<NoiseGeneratorSettings> settingsHolder,
                                             int dataVersion,
                                             int schemaVersion) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(generatorIdentity, "generatorIdentity");
        Objects.requireNonNull(registries, "registries");

        var registryNbtOps = registries.createSerializationContext(NbtOps.INSTANCE);
        byte[] settingsIdentityBytes = settingsHolder == null
                ? new byte[0]
                : serialize(NoiseGeneratorSettings.CODEC.encodeStart(registryNbtOps, settingsHolder)
                .result()
                .orElseThrow(() -> new IllegalStateException("failed to encode noise settings identity")));
        byte[] settingsPayloadBytes = settingsHolder == null
                ? new byte[0]
                : serialize(NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(registryNbtOps, settingsHolder.value())
                .result()
                .orElseThrow(() -> new IllegalStateException("failed to encode noise settings payload")));

        return fingerprint(dimension, seed, generatorIdentity, settingsIdentityBytes, settingsPayloadBytes,
                dataVersion, schemaVersion);
    }

    private static WorldgenFingerprint fingerprint(ResourceLocation dimension, long seed, String generatorIdentity,
                                                    byte[] settingsIdentityBytes, byte[] settingsPayloadBytes,
                                                    int dataVersion, int schemaVersion) {
        Hasher hasher = Hashing.sha256().newHasher();
        putString(hasher, DOMAIN);
        hasher.putInt(schemaVersion);
        hasher.putInt(dataVersion);
        putString(hasher, dimension.toString());
        hasher.putLong(seed);
        putString(hasher, generatorIdentity);
        putBytes(hasher, settingsIdentityBytes);
        putBytes(hasher, settingsPayloadBytes);
        return new WorldgenFingerprint(hasher.hash().toString(), schemaVersion, dataVersion);
    }

    public static String generatorIdentity(ChunkGenerator generator) {
        Objects.requireNonNull(generator, "generator");
        String typeKey = generator.getTypeNameForDataFixer()
                .map(key -> key.location().toString())
                .orElse("unregistered");
        return typeKey + "|" + generator.getClass().getName();
    }

    private static void putString(Hasher hasher, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        hasher.putInt(bytes.length);
        hasher.putBytes(bytes);
    }

    private static void putBytes(Hasher hasher, byte[] bytes) {
        hasher.putInt(bytes.length);
        hasher.putBytes(bytes);
    }

    private static byte[] serialize(Tag tag) {
        try {
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(raw)) {
                NbtIo.writeAnyTag(tag, out);
            }
            return raw.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("failed to serialize worldgen fingerprint payload", failure);
        }
    }
}
