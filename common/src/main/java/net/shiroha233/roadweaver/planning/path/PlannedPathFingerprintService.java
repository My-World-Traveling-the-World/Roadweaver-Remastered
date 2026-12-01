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
    // 粗规划接坡和斜向站数变更；只隔离待施工草图，不改道路或瓦片磁盘格式。
    // 旧待施工草图没有爬升绕行预算，不能盖过新一次粗规划；已建道路格式不受影响。
    // 困难走廊的洞内搜索按格展开，旧粗稿不会包含新增的逐格候选。
    // 一格网格原来无法累积不足一格的升坡预算，相关待施工草图需要重新计算。
    // 恢复旧草图时不能把查询故障造出的水段当作已规划的实际跨越。
    // 无平面粗稿的连接也可能从三维搜索找到走廊，失效旧的待施工草图。
    // 待施工的草稿重新比较村口和共享引道，避免沿用已知接不上坡的旧草稿。
    private static final String DOMAIN = "roadweaver:planned_path:v23";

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
            // 0.9.062（②）：坡罚换了量纲 ⇒ 旧尺子下算出来的缓存路径不能复用。
            // 蜿蜒/群系走向：改变路径形态（按群系避让/偏好 + 等高线跟随强度），必须纳入指纹。
            putDouble(digest, config.biomeCostWater());
            putDouble(digest, config.biomeCostOther());
            putDouble(digest, config.deviationWeight());
            putInt(digest, config.effectivePathGridStep());
            // A path is also affected by road width, slope policy, bridge and
            // structure settings. Include the complete stable planning payload
            // so changing those settings cannot reuse an incompatible path.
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
