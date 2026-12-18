/* 文件职责：集中定义全局常量。 */
package net.shiroha233.roadweaver.core.constants;

public final class RoadConstants {
    /** 超过此深度的路堑改走隧道，洞口也受明挖上限约束。 */
    public static final int MAX_OPEN_CUT_DEPTH = 10;

    private RoadConstants() {}

    /** 注册资源和存档附件共用的命名空间。 */
    public static final String MOD_ID = "roadweaver";

    /** 相邻两站中心点允许的最大水平切比雪夫间距，单位为格。 */
    public static final int MAX_CENTER_STEP = 2;
    /** 相邻两站的高差阈值（格）。实际坡度还取决于两站的水平距离。 */
    public static final int MAX_HEIGHT_STEP = 1;
    /** 两格间距的稀疏站可在中间插一步，逐格站没有这个余量。 */
    public static final int MAX_HEIGHT_STEP_EXCEPTIONS = 3;

    public static final int DEFAULT_PATH_GRID_STEP = 8;
    public static final int PATH_GRID_STEP_MAX = 128;
    /** 局部修复允许降至一格采样，避免粗格漏过狭小通路。 */
    public static final int PATH_GRID_STEP_MIN = 1;

    /** 局部修复的默认采样间隔（格）。 */
    public static final int DEFAULT_LOCAL_REPAIR_GRID_STEP = 2;
    /** 冲突圆窗最小半径是16格，限制步长以免小窗口内只有一两个采样点。 */
    public static final int LOCAL_REPAIR_GRID_STEP_MAX = 8;

    public static final int DEFAULT_PLAN_MAX_EDGE_LEN_BLOCKS = 2048;
    public static final int DEFAULT_BRIDGE_JOIN_LEN_BLOCKS = 1536;
    public static final double DEFAULT_COMPONENT_MIN_ANGLE_DEG = 35.0;
    public static final int DEFAULT_COMPONENT_DEGREE_CAP = 3;
    public static final int DEFAULT_INITIAL_PLAN_RADIUS_CHUNKS = 128;
    // 开局、动态规划和地图可见范围各用独立的覆盖上限。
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

    // GradeCap 将档位站数乘以基准站距，得到连续坡度窗口的水平长度。
    // 斜向和稀疏站点之间的距离按实际水平里程累计，站点数可能少于窗口格数。
    /** 紧档，水平 10 格允许升降 1 格（10%）。 */
    public static final int GRADE_CAP_TIGHT_RISE_STATIONS = 10;
    /** 标准档，水平 8 格允许升降 1 格（12.5%）。 */
    public static final int GRADE_CAP_NORMAL_RISE_STATIONS = 8;
    /** 宽松档，水平 7 格允许升降 1 格（约 14.29%）。 */
    public static final int GRADE_CAP_LOOSE_RISE_STATIONS = 7;
    /** 三档共用的窗口净高差上限（格）。 */
    public static final int GRADE_CAP_RISE_BLOCKS = 1;
    /** 未指定档位时使用宽松档。 */
    public static final int DEFAULT_GRADE_CAP_RISE_STATIONS = GRADE_CAP_LOOSE_RISE_STATIONS;
    /** 坡度档位折算水平距离时使用的基准站距（格/站）。 */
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
    // 山地折返候选使用的稳定性权重。
    public static final int DEFAULT_STABILITY_WEIGHT = 30;
    public static final int DEFAULT_WATER_DEPTH_WEIGHT = 160;
    public static final int DEFAULT_NEAR_WATER_COST = 0;
    public static final double DEFAULT_HEURISTIC_WEIGHT = 2.0;
    public static final double DEFAULT_DEVIATION_WEIGHT = 0.0;

    // 路网复用统计平行票时，方向点积达到该下限即计一票。
    public static final double DEFAULT_BRAID_MIN_DIRECTION_DOT = 0.75;
    // 路网复用检查缠绕时，以最差方向点积落入两阈值的闭区间为判据。
    public static final double DEFAULT_BRAID_NEAR_PARALLEL_DOT = 0.90;
    // 默认限制未合并的平行重叠。
    public static final boolean DEFAULT_BRAID_ALLOW_PARALLEL_OVERLAP = false;

    // 批次预检发现并排重叠时，允许次路绕开主路走廊重新生成。
    public static final boolean DEFAULT_BRAID_REROUTE_ON_OVERLAP = true;
    // 沿主路重叠段设置的禁行半径（格）。
    public static final int DEFAULT_BRAID_REROUTE_RADIUS = 18;
    // 改道候选与原路线的最大站数比。
    public static final double DEFAULT_BRAID_REROUTE_MAX_LENGTH_RATIO = 1.5;
    // 每条次路的改道轮数上限，接纳后按更新的路线重新检查重叠。
    public static final int DEFAULT_BRAID_REROUTE_ATTEMPTS = 2;

    // 规划期走廊吸引半径（格），设为零关闭吸引。
    public static final int DEFAULT_CORRIDOR_ATTRACT_RADIUS = 10;
    // 走廊内的步进代价乘数，设为 1 时取消优惠。
    public static final double DEFAULT_CORRIDOR_ATTRACT_FACTOR = 0.35;

    /** 过河点聚簇参考半径（格）。规划协商实际读取桥梁配置中的共享半径。 */
    public static final int DEFAULT_CROSSING_CLUSTER_RADIUS = 24;

    /** 方块更新同时通知邻居与客户端。 */
    public static final int BLOCK_UPDATE_FLAG = 3;
    public static final int BELOW_DEPTH_1 = 1;
    public static final int BELOW_DEPTH_2 = 2;

    /** 隧道引道的软、硬坡罚阈值，按高差与水平距离之比计，默认 8% 和 10%。 */
    public static final double DEFAULT_SOFT_GRADE_LIMIT = 0.08;
    public static final double DEFAULT_HARD_GRADE_LIMIT = 0.10;
    /** 每格超出软阈值的爬升计 30 单位代价。 */
    public static final double DEFAULT_SOFT_GRADE_PENALTY = 30.0;
    /** 每格超出硬阈值的爬升再加 300 单位代价，两项罚值分别可配。 */
    public static final double DEFAULT_HARD_GRADE_PENALTY = 300.0;

    // 平面寻路按水域和其余地形两类计算群系代价。
    public static final double DEFAULT_BIOME_COST_WATER = 36.0;
    public static final double DEFAULT_BIOME_COST_OTHER = 0.0;

    public static final int SPATIAL_INDEX_GRID_SIZE = 8;
    public static final int SPATIAL_INDEX_GRID_SHIFT = 3;
    public static final int SPATIAL_INDEX_MAX_CACHED_CHUNKS = 512;
    public static final int SPATIAL_INDEX_LRU_INITIAL_CAPACITY = 64;
    public static final float SPATIAL_INDEX_LRU_LOAD_FACTOR = 0.75f;
    public static final int SPATIAL_INDEX_SEARCH_MARGIN = 4;
    public static final int SPATIAL_INDEX_MAX_MARGIN = 127;

    /** 道路发布所需的最少单位施工站，包含两端。 */
    public static final int MIN_ROAD_STATIONS = 5;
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
