/* 文件职责：配置的加载 / 保存 / 缓存与默认值合并 —— 配置键名即 Java 字段名（GSON 直存），改名等于迁移。 */
package net.shiroha233.roadweaver.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.architectury.platform.Platform;
import net.shiroha233.roadweaver.util.FileStorageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 配置文件加载、保存、校验服务
 */
public final class ConfigService {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String BASE_DIR = "roadweaver";
    private static final String FILE_NAME = "roadweaver.json";

    /** 热循环通过volatile读取配置引用，避免每次取配置都竞争类锁；这不构成字段深度不可变快照。 */
    private static volatile ModConfig INSTANCE = new ModConfig();
    private static final ThreadLocal<ModConfig> ROUTE = new ThreadLocal<>();

    private ConfigService() {}

    public static synchronized void load() {
        Path baseDir = Platform.getConfigFolder().resolve(BASE_DIR);
        Path file = baseDir.resolve(FILE_NAME);
        ensureDirectory(baseDir);

        // 新版只按当前字段加载；旧键由GSON忽略，不再通过历史迁移重写玩家的新预算。
        ModConfig loaded = new ModConfig();
        boolean missing = !Files.exists(file);
        if (!missing) {
            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                loaded = decodeCurrent(JsonParser.parseReader(reader).getAsJsonObject());
            } catch (Exception e) {
                LOGGER.warn("配置文件读取失败，使用默认值: {}", file, e);
            }
        }
        loaded.sanitize();
        INSTANCE = loaded;
        if (missing) save();
        LOGGER.info("配置已加载 (predictRadius={}, predictionEnabled={})",
                INSTANCE.structurePrediction().predictRadiusChunks(),
                INSTANCE.structurePrediction().enabled());
    }

    /** 加载与离线回归共用当前版本解码入口；成功校验之前不发布半成品。 */
    static ModConfig decodeCurrent(JsonObject root) {
        ModConfig loaded = GSON.fromJson(root, ModConfig.class);
        if (loaded == null) loaded = new ModConfig();
        loaded.sanitize();
        return loaded;
    }

    public static synchronized void save() {
        try {
            INSTANCE.sanitize();
            persist(INSTANCE);
        } catch (Exception e) {
            LOGGER.warn("配置文件写入失败: {}", FILE_NAME, e);
        }
    }

    private static void persist(ModConfig config) throws IOException {
        Path baseDir = Platform.getConfigFolder().resolve(BASE_DIR);
        Files.createDirectories(baseDir);
        FileStorageIO.writeStringAtomic(baseDir.resolve(FILE_NAME), GSON.toJson(config));
    }

    public static ModConfig get() {
        return INSTANCE;
    }

    /** 优先读取当前线程绑定的任务快照，独立调用读取最新配置。 */
    public static ModConfig routeSettings() {
        ModConfig current = ROUTE.get();
        return current == null ? get() : current;
    }

    /** 独立任务在入口复制一次，嵌套重搜及并行修坡共用这份只读副本。 */
    public static ModConfig captureRouteSettings() {
        ModConfig current = ROUTE.get();
        return current == null ? get().snapshot() : current;
    }

    /** 合路或重修沿用该路的实际宽度，嵌套局修和并行窗口共用副本，退出后恢复外层配置。 */
    public static RouteScope useRouteWidth(int width) {
        ModConfig current = ROUTE.get();
        if (width <= 0 || current != null && current.roadAppearance().roadWidth() == width) return () -> {};
        ModConfig settings = routeSettings().snapshot();
        settings.roadAppearance().setRoadWidth(width);
        return useRouteSettings(settings);
    }

    /** 工作线程会复用，取消和异常退出也必须恢复调用方的配置。 */
    public static RouteScope useRouteSettings(ModConfig snapshot) {
        ModConfig previous = ROUTE.get();
        ROUTE.set(snapshot);
        return () -> {
            if (previous == null) ROUTE.remove();
            else ROUTE.set(previous);
        };
    }

    public interface RouteScope extends AutoCloseable {
        @Override void close();
    }

    /** 菜单编辑独立快照，点击取消不能提前污染后台任务；保存时一次发布完整配置。 */
    public static synchronized void applyAndSave(ModConfig edited) {
        var next = edited.snapshot();
        next.sanitize();
        try {
            persist(next);
        } catch (IOException failure) {
            throw new UncheckedIOException("道路配置写入失败", failure);
        }
        INSTANCE = next;
    }

    /** 已在计算的草稿沿用本轮配置生成指纹，新提交的任务按最新配置查找。 */
    public static synchronized String planningFingerprintPayload() {
        ModConfig settings = routeSettings();
        JsonObject root = new JsonObject();
        root.add("structurePrediction", GSON.toJsonTree(settings.structurePrediction()));
        root.add("planning", GSON.toJsonTree(settings.planning()));
        // 绕行倍率改变候选路径，挖填与海底策略改变最终剖面；两类缓存均不能复用旧身份。
        root.add("terrainProfile", GSON.toJsonTree(settings.terrainProfile()));
        root.add("pathfindingCost", pathfindingInputs(settings));
        root.add("roadAppearance", GSON.toJsonTree(settings.roadAppearance()));
        root.add("bridge", GSON.toJsonTree(settings.bridge()));
        root.add("roadsideStructure", GSON.toJsonTree(settings.roadsideStructure()));
        root.add("roadsideVillage", GSON.toJsonTree(settings.roadsideVillage()));
        return GSON.toJson(root);
    }

    /** 草稿和就绪覆盖共用选线、盘山及合路参数。局修重试按实际步长另建缓存键。 */
    private static JsonObject pathfindingInputs(ModConfig settings) {
        JsonObject inputs = GSON.toJsonTree(settings.pathfindingCost()).getAsJsonObject();
        inputs.remove("localRepairGridStep");
        return inputs;
    }

    /** 仅用于开局两轮粗稿交接，也比较调用方覆盖的采样步长和成本。 */
    public static synchronized String coarseReplayInputs(
            net.shiroha233.roadweaver.config.sub.PathfindingCostConfig pathfinding) {
        return planningFingerprintPayload() + GSON.toJson(pathfinding);
    }

    /** 汇总参与预热复用的算法、地形策略和寻路代价；世界生成器与种子由世界指纹单独记录。 */
    public static synchronized String planningAlgorithmFingerprintPayload() {
        JsonObject root = new JsonObject();
        root.addProperty("planningAlgorithm", INSTANCE.planning().planningAlgorithm().name());
        root.addProperty("terrainSamplingMode", INSTANCE.planning().terrainSamplingMode().name());
        root.addProperty("terrainProfileMode", INSTANCE.planning().terrainProfileMode().name());
        // 就绪文件跨会话复用，路幅、接坡或共桥条件变化后要按新走廊重新预热。
        var appearance = INSTANCE.roadAppearance();
        var planning = INSTANCE.planning();
        root.addProperty("roadWidth", appearance.roadWidth());
        root.addProperty("roadClearHeight", appearance.roadClearHeight());
        root.addProperty("tunnelClearHeight", appearance.tunnelClearHeight());
        root.addProperty("landTunnelEnabled", appearance.landTunnelEnabled());
        root.addProperty("tunnelEnabled", appearance.tunnelEnabled());
        root.addProperty("slopeLimitEnabled", appearance.slopeLimitEnabled());
        root.addProperty("slopeByArcLength", appearance.slopeByArcLength());
        root.addProperty("maxSlopeStepPerTwoSegments", appearance.maxSlopeStepPerTwoSegments());
        root.addProperty("surfaceCutMaxBlocks", planning.surfaceCutMaxBlocks());
        root.addProperty("surfaceFillMaxBlocks", planning.surfaceFillMaxBlocks());
        root.addProperty("mountainOverburdenBlocks", planning.mountainOverburdenBlocks());
        root.addProperty("dryDepressionBridgeDepth", planning.dryDepressionBridgeDepth());
        root.addProperty("shortCrossingMaxWidthBlocks", planning.shortCrossingMaxWidthBlocks());
        root.addProperty("culvertEnabled", appearance.culvertEnabled());
        root.addProperty("culvertMaxStations", appearance.culvertMaxStations());
        root.addProperty("culvertMaxWaterDepth", appearance.culvertMaxWaterDepth());
        root.addProperty("bridgeEnabled", INSTANCE.bridgeEnabled());
        root.addProperty("bridgeMaxLengthBlocks", INSTANCE.bridgeMaxLengthBlocks());
        root.addProperty("bridgeRampSegments", INSTANCE.bridgeRampSegments());
        root.addProperty("bridgeMergeGap", INSTANCE.bridgeMergeGap());
        root.addProperty("bridgeDeckClearance", INSTANCE.bridgeDeckClearance());
        root.addProperty("bridgeMinWaterDepth", INSTANCE.bridgeMinWaterDepth());
        root.addProperty("bridgeShareRadius", INSTANCE.bridgeShareRadius());
        // 已完成覆盖也依赖地形策略；性能和界面配置仍不参与，避免无关调参重跑预热。
        root.add("terrainProfile", GSON.toJsonTree(INSTANCE.terrainProfile()));
        root.addProperty("pathfindingAlgorithm", INSTANCE.pathfindingCost().pathfindingAlgorithm().name());
        root.add("pathfindingCost", pathfindingInputs(INSTANCE));
        return GSON.toJson(root);
    }

    /**
     * 修改配置后自动保存
     */
    public static synchronized void markDirty() {
        save();
    }

    private static void ensureDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOGGER.warn("创建配置目录失败: {}", dir, e);
        }
    }

}
