/* 文件职责：计算绑定世界生成、采样策略和寻路配置的路径指纹。 */
package net.shiroha233.roadweaver.planning.path;

import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprint;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 待生成路径的配置身份计算服务。
 */
public final class PlannedPathFingerprintService {
    // 旧草稿可能以菜单新配置登记已按旧配置求出的路径，仅让待施工的草稿重新计算。
    private static final String DOMAIN = "roadweaver:planned_path:v24";

    private PlannedPathFingerprintService() {}

    public static String create(WorldgenFingerprint worldgen,
                                TerrainSamplingMode effectiveMode,
                                PathfindingCostConfig config) {
        Objects.requireNonNull(worldgen, "worldgen");
        Objects.requireNonNull(effectiveMode, "effectiveMode");
        Objects.requireNonNull(config, "config");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            putString(digest, DOMAIN);
            putString(digest, worldgen.namespace());
            putInt(digest, worldgen.schemaVersion());
            putInt(digest, worldgen.dataVersion());
            putString(digest, effectiveMode.name());
            putString(digest, config.pathfindingAlgorithm().name());
            putDouble(digest, config.orthoStepCost());
            putDouble(digest, config.diagStepCost());
            putInt(digest, config.elevationWeight());
            putInt(digest, config.biomeWeight());
            putInt(digest, config.stabilityWeight());
            putInt(digest, config.waterDepthWeight());
            putInt(digest, config.nearWaterCost());
            putDouble(digest, config.heuristicWeight());
            // 桥隧经济判据仍读取坡度阈值与费用，必须纳入指纹。
            putDouble(digest, config.softGradeLimit());
            putDouble(digest, config.hardGradeLimit());
            putDouble(digest, config.softGradePenalty());
            putDouble(digest, config.hardGradePenalty());
            // 坡罚换了量纲 ⇒ 旧尺子下算出来的缓存路径不能复用。
            // 蜿蜒/群系走向：改变路径形态（按群系避让/偏好 + 等高线跟随强度），必须纳入指纹。
            putDouble(digest, config.biomeCostWater());
            putDouble(digest, config.biomeCostOther());
            putDouble(digest, config.deviationWeight());
            putInt(digest, config.effectivePathGridStep());
            // 路径指纹包含宽度、坡度、桥梁和结构配置，配置变化后不能命中旧规划。

            putString(digest, ConfigService.planningFingerprintPayload());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static void putString(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        putInt(digest, bytes.length);
        digest.update(bytes);
    }

    private static void putInt(MessageDigest digest, int value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    private static void putDouble(MessageDigest digest, double value) {
        digest.update(ByteBuffer.allocate(Double.BYTES).putDouble(value).array());
    }
}
