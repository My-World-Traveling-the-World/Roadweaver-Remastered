/* 文件职责：集中定义全局常量。 */
package net.shiroha233.roadweaver.core.constants;

public final class RoadConstants {

    private RoadConstants() {}

    /** 相邻两站中心点允许的最大水平切比雪夫间距，单位为格。 */
    public static final int MAX_CENTER_STEP = 2;
    /** 相邻两站允许的高度差（格）。注意：站距约 1.0 格/站，所以 1 实义是 100% 坡度。 */
    public static final int MAX_HEIGHT_STEP = 1;
    /** 单条路允许的超限步进次数上限。 */
    public static final int MAX_HEIGHT_STEP_EXCEPTIONS = 3;

    public static final int DEFAULT_PATH_GRID_STEP = 8;
    public static final int PATH_GRID_STEP_MAX = 128;
    /** 局部修复允许降至一格采样，避免粗格漏过狭小通路。 */
    public static final int PATH_GRID_STEP_MIN = 1;

    /** 保留既有两格的局部修复精度；一格留给需要更密网格的玩家。 */
    public static final int DEFAULT_LOCAL_REPAIR_GRID_STEP = 2;
    /** 冲突圆窗最小半径是16格，限制步长以免小窗口内只有一两个采样点。 */
    public static final int LOCAL_REPAIR_GRID_STEP_MAX = 8;

    public static final int DEFAULT_PLAN_MAX_EDGE_LEN_BLOCKS = 2048;
    public static final int DEFAULT_BRIDGE_JOIN_LEN_BLOCKS = 1536;
    public static final double DEFAULT_COMPONENT_MIN_ANGLE_DEG = 35.0;
    public static final int DEFAULT_COMPONENT_DEGREE_CAP = 3;
    public static final int DEFAULT_INITIAL_PLAN_RADIUS_CHUNKS = 128;
    // 开局可主动等待更大覆盖；单独设上限，避免连带放大游玩期规划窗口和地图 AOI。
    public static final int INITIAL_PLAN_MAX_RADIUS_CHUNKS = 4096;
    public static final int DEFAULT_DYNAMIC_PLAN_RADIUS_CHUNKS = 128;
    public static final int DEFAULT_DYNAMIC_PLAN_STRIDE_CHUNKS = 64;
    public static final int COARSE_REGION_MAX_RADIUS_CHUNKS = 2048;
    public static final int COARSE_REGION_MAX_TILES = 70_000;
    public static final int COARSE_REGION_MAX_SAMPLES = 1_100_000;
    public static final int MANUAL_MAP_SAMPLING_MAX_COARSE_TILES = 1_024;
    public static final int ACCURATE_REGION_MAX_SAMPLES = 1_100_000;
    public static final int COARSE_REGION_PARALLEL_MIN_SAMPLES = 16_384;
    public static final int COARSE_REGION_PARALLEL_MIN_ROWS_PER_WORKER = 64;
    public static final int COARSE_REGION_PARALLEL_MAX_THREADS = 24;
    public static final int COARSE_REGION_TILE_MAX_PIXELS = 256;
    public static final int COARSE_TERRAIN_TILE_SIZE_CHUNKS = 16;
    public static final int COARSE_TERRAIN_TILE_SCHEMA_VERSION = 2;
    public static final int COARSE_TERRAIN_TILE_CACHE_MAX_ENTRIES = 256;
    public static final int COARSE_TERRAIN_TILE_HALO_BLOCKS = 16;
    public static final int MAX_PLANNED_KEYS = 200_000;
    public static final int PLAN_TILE_MIN = 8;
    public static final int PLAN_TILE_MAX = 256;

    public static final long WORK_PERIOD_MS = 20;
    public static final long MAX_SLEEP_MS = 200;
    public static final int DEFAULT_DUTY_CYCLE = 50;
    public static final int DUTY_CYCLE_MIN = 1;
    public static final int DUTY_CYCLE_MAX = 100;
    public static final int DEFAULT_INITIAL_GENERATION_THREADS = 6;
    public static final int COMPUTE_THREADS_MAX = 128;

    public static final int DEFAULT_BRIDGE_DECK_CLEARANCE = 2;
    /** 短跨与涵洞的脚底高程高出首个空气水面两格，给路面本体下方保留一格过水空间。 */
    public static final int SHALLOW_WATER_DECK_CLEARANCE = 2;
    /** 窄河和干沟共用同一个水平宽度门槛，三段规划都按此配置。 */
    public static final int DEFAULT_SHORT_CROSSING_MAX_WIDTH = 12;
    public static final int SHORT_CROSSING_MIN_WIDTH_LIMIT = 2;
    public static final int SHORT_CROSSING_MAX_WIDTH_LIMIT = 32;
    public static final int BRIDGE_DECK_CLEARANCE_MIN = 1;
    public static final int BRIDGE_DECK_CLEARANCE_MAX = 8;
    /** 零表示不限制桥长，长海峡仍保留桥梁能力。 */
    public static final int DEFAULT_BRIDGE_MAX_LENGTH_BLOCKS = 0;
    public static final int BRIDGE_MAX_LENGTH_MAX = 10_000;
    public static final int DEFAULT_BUOY_INTERVAL_BLOCKS = 32;
    public static final int BUOY_INTERVAL_MIN = 4;
    public static final int BUOY_INTERVAL_MAX = 256;
    public static final int DEFAULT_BRIDGE_PIER_INTERVAL = 6;
    public static final int BRIDGE_PIER_INTERVAL_MIN = 3;
    public static final int BRIDGE_PIER_INTERVAL_MAX = 32;
    public static final int DEFAULT_BRIDGE_PIER_WIDTH = 1;
    public static final int BRIDGE_PIER_WIDTH_MIN = 1;
    public static final int BRIDGE_PIER_WIDTH_MAX = 3;
    public static final int DEFAULT_BRIDGE_PIER_MAX_HEIGHT = 0;
    public static final int BRIDGE_PIER_MAX_HEIGHT_MIN = 0;
    public static final int BRIDGE_PIER_MAX_HEIGHT_MAX = 64;
    public static final int DEFAULT_BRIDGE_RAMP_SEGMENTS = 4;
    public static final int BRIDGE_RAMP_SEGMENTS_MAX = 12;
    public static final int DEFAULT_BRIDGE_MIN_WATER_DEPTH = 1;
    public static final int BRIDGE_MIN_WATER_DEPTH_MIN = 1;
    public static final int BRIDGE_MIN_WATER_DEPTH_MAX = 10;
    public static final int DEFAULT_BRIDGE_MERGE_GAP = 8;
    public static final int BRIDGE_MERGE_GAP_MIN = 1;
    public static final int BRIDGE_MERGE_GAP_MAX = 32;
    /** 桥面中心灯按跨度里程布置，避免依赖区块生成顺序。 */
    public static final int DEFAULT_BRIDGE_LIGHT_INTERVAL_BLOCKS = 16;
    /** 仅长水桥施加平面正弦弯，短桥保持直接连接。 */
    public static final int BRIDGE_CURVE_MIN_LENGTH_BLOCKS = 96;
    /** 限制桥曲线偏离弦线的幅度，保留端点归零的长桥弯。 */
    public static final double BRIDGE_CURVE_MAX_OFFSET_BLOCKS = 5.0D;

    public static final int DEFAULT_ROAD_WIDTH = 3;
    public static final int ROAD_WIDTH_MAX = 15;
    /** 普通路灯按水平里程间隔选座，避免每站重复放置。 */
    public static final int DEFAULT_LAMP_INTERVAL = 32;
    public static final int LAMP_INTERVAL_MIN = 1;
    public static final int LAMP_INTERVAL_MAX = 2048;
    public static final int DEFAULT_ROAD_CLEAR_HEIGHT = 4;
    public static final int ROAD_CLEAR_HEIGHT_MIN = 1;
    public static final int ROAD_CLEAR_HEIGHT_MAX = 16;
    public static final int DEFAULT_TUNNEL_CLEAR_HEIGHT = 5;
    public static final int TUNNEL_CLEAR_HEIGHT_MIN = 2;
    public static final int TUNNEL_CLEAR_HEIGHT_MAX = 16;
    public static final int DEFAULT_AVERAGING_RADIUS = 8;
    public static final int AVERAGING_RADIUS_MIN = 0;
    public static final int AVERAGING_RADIUS_MAX = 64;
    public static final int DEFAULT_MAX_SLOPE_STEP = 1;
    public static final int MAX_SLOPE_STEP_MAX = 8;

    // ── 0.9.061 最大坡度三档（每 N 站抬 M 格）────────────────────────────────
    //
    // 实测站距：**1.0 格/站**（轴向）。依据是 PathPostProcessor.extractCenters：
    // 它沿样条累积弧长，`currentDist + 0.5 >= nextCenterDist` 就落一个中心站，
    // 落点后 `nextCenterDist = currentDist + 1.0` —— 也就是每 1.0 格弧长一站。
    // 斜向一步的整数距离是 sqrt(2) ≈ 1.414 格（同一个采样器四舍五入到整数格）。
    // 因为 stationSpacing 只在 slopeByArcLength=true 时才传给剖面约束（默认 false），
    // 所以「每两站 1 格」在轴向折算 **1/2.0 = 50%**、在纯斜向折算 **1/2.828 ≈ 35.4%**。
    // 下表按轴向 1.0 格/站折算；纯斜向的实际坡度会低约 29%。
    /** 每 10 站抬 1 格：轴向 ≈ 10%。 */
    public static final int GRADE_CAP_TIGHT_RISE_STATIONS = 10;
    /** 每 8 站抬 1 格：轴向 ≈ 12.5%。 */
    public static final int GRADE_CAP_NORMAL_RISE_STATIONS = 8;
    /** 每 7 站抬 1 格：轴向 ≈ 14.29%。 */
    public static final int GRADE_CAP_LOOSE_RISE_STATIONS = 7;
    /** 三档共用的「抬多少格」：恒为 1（12.5% 这种档位靠拉长窗口表达，不靠分数格）。 */
    public static final int GRADE_CAP_RISE_BLOCKS = 1;
    /**
     * 默认档 = loose（每 7 站抬 1 格 ≈ 14.29%，0.9.062 起）。
     *
     * <p>0.9.061 的默认是 normal(12.5%)。实测收紧剖面并不能逼出之字：它只会让每一站都更想
     * 「切深」去贴合地形，于是切深被施工端拒绝，冲突原样留着。所以先把默认放到 loose，
     * 等坡罚量纲稳定下来再谈是否收紧。</p>
     */
    public static final int DEFAULT_GRADE_CAP_RISE_STATIONS = GRADE_CAP_LOOSE_RISE_STATIONS;
    /** 实测轴向站距（格/站），见上方注释与 PathPostProcessor.extractCenters。 */
    public static final double MEASURED_STATION_SPACING_BLOCKS = 1.0D;
    /** 最大坡度调试属性，支持 tight、normal、loose，非法值回落默认档。 */
    public static final String GRADE_CAP_PROPERTY = "roadweaver.gradeCap";
    /** 局部修复返回空结果时是否保留调用前的候选，默认开启。 */
    public static final String KEEP_NULL_CANDIDATE_PROPERTY = "roadweaver.keepNullCandidate";

    public static final int DEFAULT_MAX_STRUCTURES_PER_ROAD = 3;
    public static final int MAX_STRUCTURES_PER_ROAD_MAX = 20;
    public static final int DEFAULT_SMALL_STRUCTURE_OFFSET = 8;
    public static final int DEFAULT_MEDIUM_STRUCTURE_OFFSET = 12;
    public static final int DEFAULT_LARGE_STRUCTURE_OFFSET = 16;
    public static final int STRUCTURE_OFFSET_MIN = 1;
    public static final int STRUCTURE_OFFSET_MAX = 64;

    public static final int DEFAULT_MAX_ROADSIDE_VILLAGES_PER_ROAD = 6;
    public static final int ROADSIDE_VILLAGE_MAX_PER_ROAD_MAX = 8;
    public static final int DEFAULT_ROADSIDE_VILLAGE_MIN_ROAD_SEGMENTS = 32;
    public static final int ROADSIDE_VILLAGE_MIN_ROAD_SEGMENTS_MIN = 32;
    public static final int ROADSIDE_VILLAGE_MIN_ROAD_SEGMENTS_MAX = 512;
    public static final int DEFAULT_ROADSIDE_VILLAGE_WINDOW_SEGMENTS = 24;
    public static final int ROADSIDE_VILLAGE_WINDOW_SEGMENTS_MIN = 24;
    public static final int ROADSIDE_VILLAGE_WINDOW_SEGMENTS_MAX = 256;
    public static final int DEFAULT_ROADSIDE_VILLAGE_NODE_COUNT_MIN = 6;
    public static final int DEFAULT_ROADSIDE_VILLAGE_NODE_COUNT_MAX = 14;
    public static final int ROADSIDE_VILLAGE_NODE_COUNT_MIN = 1;
    public static final int ROADSIDE_VILLAGE_NODE_COUNT_MAX = 24;
    public static final int DEFAULT_ROADSIDE_VILLAGE_MAX_HEIGHT_DIFF = 4;
    public static final int ROADSIDE_VILLAGE_MAX_HEIGHT_DIFF_MAX = 12;
    public static final int DEFAULT_ROADSIDE_VILLAGE_MAX_LOCAL_SLOPE = 4;
    public static final int ROADSIDE_VILLAGE_MAX_LOCAL_SLOPE_MAX = 8;
    public static final double DEFAULT_ROADSIDE_VILLAGE_MIN_CURVE_ANGLE = 0.0;
    public static final double DEFAULT_ROADSIDE_VILLAGE_MAX_CURVE_ANGLE = 70.0;
    public static final int DEFAULT_ROADSIDE_VILLAGE_ROAD_BUFFER_BLOCKS = 6;
    public static final int ROADSIDE_VILLAGE_ROAD_BUFFER_MIN = 4;
    public static final int ROADSIDE_VILLAGE_ROAD_BUFFER_MAX = 64;
    public static final int DEFAULT_ROADSIDE_VILLAGE_SLOT_SPACING_BLOCKS = 6;
    public static final double DEFAULT_ROADSIDE_VILLAGE_SPAWN_CHANCE = 0.3;
    public static final int ROADSIDE_VILLAGE_SLOT_SPACING_MIN = 4;
    public static final int ROADSIDE_VILLAGE_SLOT_SPACING_MAX = 64;
    public static final int DEFAULT_ROADSIDE_VILLAGE_BUILDING_GAP_INTERVAL = 3;
    public static final int ROADSIDE_VILLAGE_BUILDING_GAP_INTERVAL_MIN = 2;
    public static final int ROADSIDE_VILLAGE_BUILDING_GAP_INTERVAL_MAX = 8;
    public static final int DEFAULT_ROADSIDE_VILLAGE_MAX_STEP_HEIGHT = 3;
    public static final int ROADSIDE_VILLAGE_MAX_STEP_HEIGHT_MIN = 1;
    public static final int ROADSIDE_VILLAGE_MAX_STEP_HEIGHT_MAX = 6;

    public static final int DEFAULT_ROADSIDE_VILLAGE_MAX_DISTANCE_FROM_CENTER = 96;
    public static final int ROADSIDE_VILLAGE_MAX_DISTANCE_MIN = 16;
    public static final int ROADSIDE_VILLAGE_MAX_DISTANCE_MAX = 128;

    public static final int DEFAULT_VILLAGE_ROAD_OFFSET = 60;
    public static final int DEFAULT_OTHER_STRUCTURE_ROAD_OFFSET = 15;
    public static final int ROAD_OFFSET_MAX = 256;

    public static final int DEFAULT_PREDICT_RADIUS_CHUNKS = 1024;

    public static final double DEFAULT_ORTHO_STEP_COST = 1.0;
    public static final double DEFAULT_DIAG_STEP_COST = 1.414;
    public static final int DEFAULT_ELEVATION_WEIGHT = 80;
    public static final int DEFAULT_BIOME_WEIGHT = 2;
    // 保留局部修复现行默认值；旧势场原型的调参成绩不能当作BAND质量证明。
    public static final int DEFAULT_STABILITY_WEIGHT = 30;
    public static final int DEFAULT_WATER_DEPTH_WEIGHT = 160;
    public static final int DEFAULT_NEAR_WATER_COST = 0;
    public static final double DEFAULT_HEURISTIC_WEIGHT = 2.0;
    public static final double DEFAULT_DEVIATION_WEIGHT = 0.0;

    // ── 0.8.409 麻花/重叠判定（禁麻花 + 允许丁字/十字）────────────────────────
    // 两条路方向点积 ≥ 此值视为「平行可合并」（麻花危险区）；< 此值则视为「相交」（丁字/十字，允许）。
    public static final double DEFAULT_BRAID_MIN_DIRECTION_DOT = 0.75;
    // 方向点积落在此值之上仍视为「接近平行」，即便未合并成功也禁止并排重叠（禁麻花）。
    // 与 minDirectionDot 构成危险区间 (minDirectionDot, nearParallelDot]。
    public static final double DEFAULT_BRAID_NEAR_PARALLEL_DOT = 0.90;
    // 禁止并排重叠（麻花）：方向接近平行但未合并的两条路，强制拉开或拒绝重叠。
    public static final boolean DEFAULT_BRAID_ALLOW_PARALLEL_OVERLAP = false;

    // ── 0.9.018 D2 平行双桥「方案 C：后者整体改道」───────────────────────────
    // 全批次两两预检到并排重叠时，是否让后一条路整体重算以绕开前一条路的走廊。
    public static final boolean DEFAULT_BRAID_REROUTE_ON_OVERLAP = true;
    // 改道时走廊两侧各留多少格净空（实测 12 格站距上限 + 路面半宽，取 18）。
    public static final int DEFAULT_BRAID_REROUTE_RADIUS = 18;
    // 改道结果的最大可接受长度比：超过原路这么多倍就认为「绕太远」，放弃改道保留原路。
    public static final double DEFAULT_BRAID_REROUTE_MAX_LENGTH_RATIO = 1.5;
    // 一次重叠最多尝试改道几次（每次对仍未消除的重叠段重新下禁令）。
    public static final int DEFAULT_BRAID_REROUTE_ATTEMPTS = 2;

    // ── 0.9.056 规划期走廊吸引（CorridorAttract，真机 (236,-170) 平行双桥）────────
    // 同一批里后算的路被先算完的路中心线吸过去的半径（格）。0 = 关闭本机制。
    // 取 10：A* 步长为 8，路宽半幅约 3~5 格，10 格足以让后一条路并进同一条桥面走廊，
    // 又不会把「两条路本来就该分开」的走向也吸在一起。
    public static final int DEFAULT_CORRIDOR_ATTRACT_RADIUS = 10;
    // 命中优惠带时步进代价的乘数。0.35 = 沿着已有走廊走比另开新路便宜约 65%；
    // 1.0 = 关闭本机制（逐位退回没有吸引的旧行为）。
    public static final double DEFAULT_CORRIDOR_ATTRACT_FACTOR = 0.35;

    // ── 0.9.057 规划期「并行 → 协商 → 并行」三段式 ───────────────────────────
    /**
     * 过河点聚簇半径（格）：XZ 距离 ≤ 这个值的过河点算「同一条河上的同一个跨越」。
     *
     * <p>取 24 与生成后处理 {@code BridgeShareDetector.DEFAULT_RADIUS} 同口径 ——
     * 规划期要认成「同一跨越」的距离，和事后判定「这两座桥该不该合并」的距离必须是同一个数，
     * 否则规划期协商出来的共享点，事后仍会被判成两座桥。</p>
     *
     * <p>这是<b>编译期常量而不是配置项</b>：本次只要求把串行改回并行 + 协商，
     * 没有要求暴露新旋钮；{@code corridorAttractRadius} / {@code corridorAttractFactor}
     * 仍然是这道机制的总开关。</p>
     */
    public static final int DEFAULT_CROSSING_CLUSTER_RADIUS = 24;

    /** 方块更新同时通知邻居与客户端。 */

    public static final int BLOCK_UPDATE_FLAG = 3;
    public static final int BELOW_DEPTH_1 = 1;
    public static final int BELOW_DEPTH_2 = 2;

    /** 柔坡与陡坡的默认坡度阈值，按竖向变化除以水平弧长计算。 */
    public static final double DEFAULT_SOFT_GRADE_LIMIT = 0.08;
    public static final double DEFAULT_HARD_GRADE_LIMIT = 0.10;
    /** 柔坡额外爬升的单位代价，默认与陡坡保持一比十。 */
    public static final double DEFAULT_SOFT_GRADE_PENALTY = 30.0;
    /** 超过硬坡阈值的单位代价，实际配置可覆盖。 */
    public static final double DEFAULT_HARD_GRADE_PENALTY = 300.0;

    // ── 蜿蜒 / 群系走向────────────────────────────────────────
    // BAND只使用水陆差价，细分陆地群系没有采样读口，不能保留看似有效的旋钮。
    public static final double DEFAULT_BIOME_COST_WATER = 36.0;
    public static final double DEFAULT_BIOME_COST_OTHER = 0.0;

    public static final int SPATIAL_INDEX_GRID_SIZE = 8;
    public static final int SPATIAL_INDEX_GRID_SHIFT = 3;
    public static final int SPATIAL_INDEX_MAX_CACHED_CHUNKS = 512;
    public static final int SPATIAL_INDEX_LRU_INITIAL_CAPACITY = 64;
    public static final float SPATIAL_INDEX_LRU_LOAD_FACTOR = 0.75f;
    public static final int SPATIAL_INDEX_SEARCH_MARGIN = 4;
    public static final int SPATIAL_INDEX_MAX_MARGIN = 127;

    public static final int MIN_ROAD_SEGMENTS_FOR_STRUCTURE = 10;
    public static final int STRUCTURE_PLACEMENT_WINDOW_SIZE = 10;
    public static final int MAX_STRUCTURE_SLOPE = 3;

    public static final int CHUNK_SIZE_BLOCKS = 16;

    // 道路吸附后处理
    public static final int ROAD_SNAP_THRESHOLD = 12;
    public static final int ROAD_SNAP_SPLIT_THRESHOLD = 24;
    public static final int ROAD_SNAP_MIN_RUN_LENGTH = 3;
    public static final int ROAD_SNAP_GRID_SIZE = 8;
    public static final int ROAD_SNAP_GRID_SHIFT = 3;
    public static final int ROAD_SNAP_TRANSITION_SEGMENTS = 3;
}
