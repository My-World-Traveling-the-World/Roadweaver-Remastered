/* 文件职责：PlanningKeys当前有效配置的元数据。 */
package net.shiroha233.roadweaver.config.meta;

import java.util.List;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;

import net.shiroha233.roadweaver.core.constants.RoadConstants;

/**
 * 当前PIPELINE路网规划的配置元数据。
 * 范围与PlanningConfig的夹取保持一致，动态步长还受半径约束。
 */
public final class PlanningKeys {

    private PlanningKeys() {}

    /** 与配置实例字段逐项对应，删除无效字段时同步删除元数据。 */
    public static final List<ConfigKey> ALL = List.of(
            ConfigCategory.PATHFIND.advanced().bool("dynamicPlanEnabled", true,
                    "启用动态规划", "Enable dynamic planning",
                    "开局预热之外，按玩家所在区块继续铺开新路网。关闭后只在开局规划一次"),

            // UI 必须使用开局专用上限，否则保存到配置的 4096 会在界面上被再次缩小。
            ConfigCategory.PATHFIND.basic().integer("initialPlanRadiusChunks", RoadConstants.DEFAULT_INITIAL_PLAN_RADIUS_CHUNKS, 1, RoadConstants.INITIAL_PLAN_MAX_RADIUS_CHUNKS,
                    "初始规划半径", "Initial plan radius",
                    "开局一次性规划的区块半径。调大能一次规划更远，但预热量与耗时按面积增长",
                    "区块"),

            ConfigCategory.PATHFIND.advanced().integer("dynamicPlanRadiusChunks", RoadConstants.DEFAULT_DYNAMIC_PLAN_RADIUS_CHUNKS, 1, RoadConstants.COARSE_REGION_MAX_RADIUS_CHUNKS,
                    "动态规划半径", "Dynamic plan radius",
                    "每次动态波次覆盖的区块半径。太小会切碎路网、多出断头路",
                    "区块"),

            ConfigCategory.PATHFIND.expert().integer("dynamicPlanStrideChunks", RoadConstants.DEFAULT_DYNAMIC_PLAN_STRIDE_CHUNKS, RoadConstants.PLAN_TILE_MIN, RoadConstants.PLAN_TILE_MAX,
                    "动态规划步进",
                    "Dynamic plan stride",
                    "仅启用动态规划时生效；1..256区块且不超过动态半径，保存时按半径收紧。",
                    "区块"),

            ConfigCategory.PERFORMANCE.advanced().enumeration("terrainSamplingMode", "COARSE_CORRIDOR",
                    "地形采样模式", "Terrain sampling mode",
                    "规划阶段怎么拿地形高度。COARSE_CORRIDOR 复用原版 preliminary surface，不重复构造 NoiseChunk")
                    .withNote("可选：LEGACY_DIRECT（不建区域地形、逐连接寻路）/ COARSE_CORRIDOR / FULL_REGION（不可用时自动降级）"),

            ConfigCategory.STRUCTURE.advanced().integer("localConflictRadiusBlocks", 100, 16, 512,
                    "局部冲突半径", "Local conflict radius",
                    "判定两条路冲突（过近/并行/交叉）的距离。调小会让并排路变多",
                    "格"),

            ConfigCategory.STRUCTURE.advanced().integer("structureDetourRadiusStartBlocks", 50, 16, 512,
                    "绕结构起始半径", "Structure detour start radius",
                    "遇到结构时第一圈绕行的半径。太小会贴着建筑走",
                    "格"),

            ConfigCategory.STRUCTURE.expert().integer("structureDetourRadiusStepBlocks", 50, 8, 128,
                    "绕结构半径步长", "Structure detour radius step",
                    "绕不过去时每轮把半径增加多少。步长太大容易一下绕太远",
                    "格"),

            ConfigCategory.STRUCTURE.advanced().integer("structureDetourRadiusMaxBlocks", 400, 16, 1024,
                    "绕结构最大半径", "Structure detour max radius",
                    "绕行半径的上限。到这个半径还绕不过就放弃该路线或改接既有路",
                    "格")
                    .withNote("sanitize 保证不小于起始半径"),

            ConfigCategory.CROSSING.expert().integer("lakeDetourRadiusMaxBlocks", 100, 16, 1024,
                    "绕湖最大半径", "Lake detour max radius",
                    "湖泊的绕行上限。超过就考虑架桥直穿",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("heightTunnelThresholdBlocks", 10, 2, 32,
                    "局部修坡高差阈值", "Local grade repair threshold",
                    "相邻站或约 12 格路段的高差超过此值时触发局部修坡。实际铺面挖深超过 10 格时规划隧道。",
                    "格"),

            ConfigCategory.PROFILE.expert().integer("heightRepairContextBlocks", 50, 16, 256,
                    "高度修复上下文", "Height repair context",
                    "做高度修复时前后各看多少格。范围越大越平滑，但更慢",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("tunnelDepthBlocks", 12, 4, 64,
                    "隧道埋深", "Tunnel depth",
                    "隧道洞身埋在地表以下的深度。太小会挖穿山顶",
                    "格"),

            ConfigCategory.PROFILE.advanced().bool("coarseHeightAwareEnabled", true,
                    "粗规划考虑高度", "Coarse planning height-aware",
                    "粗规划阶段就按坡度评估代价。关闭后在平坦区域更快，但山区选线明显变差"),

            ConfigCategory.PROFILE.advanced().enumeration("terrainProfileMode", "AUTO",
                    "地形倾向",
                    "Terrain profile policy",
                    "AUTO按地形选择倾向。少切方时切方最多3；少填方时正填方值减1且至少1，0仍为0。"),

            ConfigCategory.PROFILE.basic().integer("surfaceCutMaxBlocks", PlanningConfig.DEFAULT_SURFACE_CUT, 0, RoadConstants.MAX_OPEN_CUT_DEPTH,
                    "粗规划最大下挖",
                    "Coarse planning maximum cut",
                    "粗规划过渡检查的挖方预算；最终施工还受山地/平原挖方和地形倾向约束。",
                    "格"),

            ConfigCategory.PROFILE.basic().integer("surfaceFillMaxBlocks", 2, 0, 16,
                    "粗规划最大填方",
                    "Coarse planning maximum fill",
                    "粗规划过渡检查的填方预算；最终施工还受山地/平原填方和地形倾向约束。",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("dryDepressionBridgeDepth", 6, 2, 16,
                    "干洼地架桥深度", "Dry depression bridge depth",
                    "干燥洼地深于此值时用短桥跨越，避免先挖再填",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("shortCrossingMaxWidthBlocks", RoadConstants.DEFAULT_SHORT_CROSSING_MAX_WIDTH,
                    RoadConstants.SHORT_CROSSING_MIN_WIDTH_LIMIT, RoadConstants.SHORT_CROSSING_MAX_WIDTH_LIMIT,
                    "短跨最大宽度", "Maximum short crossing width",
                    "沿路线计算窄河和干沟的水平宽度。涵洞另外受水深限制。默认 12 格。",
                    "格"),

            ConfigCategory.STRUCTURE.basic().bool("passThroughVillageClipping", true,
                    "允许穿村裁切",
                    "Allow village clipping",
                    "按村庄包围盒裁切道路，保留村内既有连接；关闭后改为绕村。不会裁掉村庄房屋。"),

            ConfigCategory.CROSSING.expert().integer("mountainOverburdenBlocks", 8, 2, 32,
                    "山地最小覆土", "Mountain minimum overburden",
                    "山地隧道洞顶至少要保留的岩层厚度。太小会开路明天窗",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("tunnelMinRun", 3, 2, 16,
                    "隧道最短段长", "Tunnel minimum run",
                    "常规隧道候选的最短连续站数。铺面任一列需下挖超过 10 格时，短段也按隧道规划。",
                    "站"),

            ConfigCategory.PROFILE.advanced().integer("switchbackStrength", 40, 0, 100,
                    "之字弯强度", "Switchback strength",
                    "陡坡上允许之字弯的程度。0 表示完全不走之字弯（会直接硬爬）",
                    "0-100"),

            ConfigCategory.PERFORMANCE.expert().integer("heightAwareStateLimit", 260000, 50000, 1000000,
                    "高度感知状态上限", "Height-aware state limit",
                    "高度感知搜索的状态数上限，到上限就退化为普通搜索。调大更准但更慢",
                    "状态"),

            ConfigCategory.PERFORMANCE.expert().integer("samplingInFlightTimeoutMs", 3000, 100, 30000,
                    "采样等待超时", "Sampling in-flight timeout",
                    "等待其他线程正在采样同一格的上限。超时后自己重采，避免死等",
                    "毫秒"),

            ConfigCategory.PROFILE.expert().decimal("autoMountainThresholdFraction", 0.30D, 0.1D, 0.9D,
                    "AUTO山地阈值",
                    "AUTO mountain threshold",
                    "自动模式下，山地占比达到阈值时优先考虑隧道。山地和水域同时达标时取占比较高的一方，相等时优先山地。",
                    "0-1"),

            ConfigCategory.PROFILE.expert().decimal("autoWaterThresholdFraction", 0.25D, 0.1D, 0.9D,
                    "AUTO水域阈值",
                    "AUTO water threshold",
                    "自动模式下，水域占比达到阈值时优先考虑桥梁。山地也达标时，水域占比须高于山地占比。",
                    "0-1"),

            ConfigCategory.PERFORMANCE.expert().integer("gradeRepairWindowStateLimit", 60000, 20000, 500000,
                    "纵断面修复状态上限", "Grade repair window state limit",
                    "单次纵断面修复允许搜索的状态数。调小会放弃难修的剖面",
                    "状态"),

            ConfigCategory.PERFORMANCE.expert().integer("gradeRepairWindowBudgetMillis", 20000, 1000, 600000,
                    "纵断面修复预算", "Grade repair window budget",
                    "局修墙钟上限。同一整路候选的多窗口与嵌套恢复共享剩余时间；耗尽后停止新增搜索",
                    "毫秒"),

            ConfigCategory.PERFORMANCE.expert().bool("gradeRepairLengthBoundPrune", true,
                    "修坡长度界剪枝",
                    "Grade repair length-bound pruning",
                    "用剩余长度的下界排除超预算候选，减少无效展开；关闭用于对拍，不扩大约定长度预算。"),

            ConfigCategory.PERFORMANCE.expert().integer("gradeRepairParallelism", 0, 0, Runtime.getRuntime().availableProcessors(),
                    "纵断面修复并行度", "Grade repair parallelism",
                    "0 表示自动按可用核数决定。设成 1 可让结果跨机可复现",
                    "线程"),

            ConfigCategory.PERFORMANCE.expert().bool("pathfindingParallelWait", false,
                    "粗寻路取消时保留中断标记", "Keep the interrupt flag on coarse path cancellation",
                    "控制任务直接取消时等待线程的中断标记。两种设置的并行度和结果收集顺序相同。"),

            ConfigCategory.PERFORMANCE.expert().integer("coarsePathWaitTimeoutMs", 180000, 0, 1800000,
                    "粗路径等待超时",
                    "Coarse path wait timeout",
                    "有效值为0或10000到1800000毫秒。0表示无限时。排队和搜索分别限时，游玩让路不计时。开局复核单路超时可用同档初稿进入精采。",
                    "毫秒"),

            ConfigCategory.CROSSING.expert().decimal("baseWaterPenalty", 200.0D, 0.0, 100000.0D,
                    "过水基础代价", "Base water penalty",
                    "仅局部修复搜索计价，不是BAND主选线总开关。任何跨越水体的固定代价，防止路随便过水",
                    "代价")
                    .withNote("0 表示过水不额外收费"),

            ConfigCategory.CROSSING.expert().decimal("perStationWaterPenalty", 150.0D, 0.0, 100000.0D,
                    "每站过水代价", "Per-station water penalty",
                    "仅局部修复搜索计价，不是BAND主选线总开关。每多跨一站水增加的代价。与基础代价相加决定过水有多贵",
                    "代价/站"),

            ConfigCategory.CROSSING.expert().decimal("riverProximityPenalty", 8.0D, 0.0, 100000.0D,
                    "临河惩罚", "River proximity penalty",
                    "仅局部修复搜索计价，不是BAND主选线总开关。贴着河岸走的惩罚，只用于防止路死贴水边",
                    "代价")
                    .withNote("2026-11-05 由 300 降到 8；300 时会把路推离河岸很远"),

            ConfigCategory.CROSSING.expert().integer("riverProximityRadius", 5, 0, 32,
                    "临河半径", "River proximity radius",
                    "仅局部修复搜索计价，不是BAND主选线总开关。临河惩罚的作用半径。5 格意味着路会稳定在离水约 5 格处",
                    "格"),

            ConfigCategory.CROSSING.expert().decimal("culvertCostPerStation", 2.0D, 0.0, 100.0D,
                    "涵洞每站代价", "Culvert cost per station",
                    "仅局部修复搜索计价，不是BAND主选线总开关。浅水且窄时走涵洞的每站代价。远低于架桥，所以涵洞是首选",
                    "代价/站"),

            ConfigCategory.CROSSING.expert().decimal("landDetourFactor", 1.6D, 0.0, 10.0D,
                    "陆路绕行上限系数", "Land detour factor",
                    "仅局部修复搜索计价，不是BAND主选线总开关。陆路绕行不超过直连距离的这个倍数，就判定绕行合格、不架桥",
                    "倍")
                    .withNote("实际门限取 max(直连,8)×本值 与原走廊长×1.05 中较松的一支；低于 1.0 会让闸门永久不通过"),

            ConfigCategory.CROSSING.expert().integer("narrowWaterMaxWidth", 20, 0, 256,
                    "窄水最大宽度", "Narrow water max width",
                    "仅局部修复搜索计价，不是BAND主选线总开关。宽度不超过这个值的算窄水，按窄水价目计价",
                    "格")
                    .withNote("计价档与建造档存在错位带 (12, 本值]；实测 63 次过水仅 1 次落在带内"),

            ConfigCategory.CROSSING.expert().decimal("narrowWaterPerStation", 20.0D, 0.0, 100000.0D,
                    "窄水每站代价", "Narrow water per station",
                    "仅局部修复搜索计价，不是BAND主选线总开关。窄水区每站的代价。20 表示宽度 20 的窄水总代价约 400",
                    "代价/站"),

            ConfigCategory.CROSSING.expert().decimal("wideWaterBase", 600.0D, 0.0, 100000.0D,
                    "宽水基础代价", "Wide water base cost",
                    "仅局部修复搜索计价，不是BAND主选线总开关。宽水区的基础代价。与窄水价目形成断崖，用来阻止随便横渡大江",
                    "代价"),

            ConfigCategory.CROSSING.expert().decimal("wideWaterPerStation", 80.0D, 0.0, 100000.0D,
                    "宽水每站代价", "Wide water per station",
                    "仅局部修复搜索计价，不是BAND主选线总开关。宽水区每站的代价。20 格宽 → 400，21 格宽 → 2280（5.7 倍断崖）",
                    "代价/站"),

            ConfigCategory.PROFILE.advanced().decimal("maxGradeFraction", 0.5D, 0.1D, 0.9D,
                    "粗规划最大坡度比例",
                    "Coarse planning maximum grade",
                    "局部修复使用的坡度比例，范围0.1..0.9；与最终“每两段最大高差”分开。",
                    "比例"),

            ConfigCategory.PROFILE.expert().bool("localRepairOnlyOnUnavoidable", false,
                    "仅修复较大保护缺口", "Limit repairs to larger protected gaps",
                    "默认关闭，开局尝试修复自动道路的内部保护缺口。开启后仅修复多段内部缺口或长度达到路宽的单段内部缺口。仅端点接入的缺口保留。"),

            ConfigCategory.STRUCTURE.advanced().bool("filterUnknownEndpointInsideVillage", true,
                    "过滤村内未知端点", "Filter unknown endpoints inside villages",
                    "落在村庄内部但无法识别归属的结构起点会被丢弃，避免在村里乱开路"),

            ConfigCategory.STRUCTURE.advanced().bool("prefilterStructureStarts", true,
                    "预筛随机散布起点", "Prefilter random spread starts",
                    "预测避让结构时，跳过起点范围完全落在瓦片外的随机散布单元。所有候选仍按实际放置规则核验。"),

            ConfigCategory.PROFILE.expert().integer("localRepairWindowClusterRadiusBlocks", 50, 0, 128,
                    "局部修复聚类半径",
                    "Local repair cluster radius",
                    "合并附近修复窗口以复用采样；0关闭，否则8..128格。",
                    "格"),

            ConfigCategory.PROFILE.expert().bool("preferUnsmoothedOnProtectionGap", true,
                    "保护缺口时用未平滑路径", "Prefer unsmoothed on protection gap",
                    "当平滑会压到受保护方块时改用未平滑路径，优先保住建筑"),

            ConfigCategory.PROFILE.expert().integer("heightAnomalyDetourMaxBlocks", 96, 16, 512,
                    "高度异常绕行上限", "Height anomaly detour max",
                    "为躲开高度异常区最多绕多远。超过就接受异常",
                    "格"),

            ConfigCategory.PATHFIND.advanced().decimal("componentMinAngleDeg", RoadConstants.DEFAULT_COMPONENT_MIN_ANGLE_DEG, 0.0D, 89.0D,
                    "分量补连最小夹角",
                    "Component join minimum angle",
                    "合并不连通分量时的夹角约束，不是整张MST所有节点的统一夹角。",
                    "度"),

            ConfigCategory.PATHFIND.advanced().integer("componentDegreeCap", RoadConstants.DEFAULT_COMPONENT_DEGREE_CAP, 1, 8,
                    "分量补连单点边数上限",
                    "Component join degree limit",
                    "补连不连通分量时控制单点边数，不直接裁断已有主树。",
                    "条"),

            ConfigCategory.PATHFIND.advanced().integer("planMaxEdgeLenBlocks", RoadConstants.DEFAULT_PLAN_MAX_EDGE_LEN_BLOCKS, 128, 16384,
                    "主连边长度上限",
                    "Main connection length limit",
                    "候选进入Kruskal之前按端点三维直线距离筛选；不自动生成中间节点。",
                    "格"),

            ConfigCategory.PATHFIND.advanced().integer("attachToExistingRoadRadiusBlocks", 256, 0, 1024,
                    "挂接既有道路半径", "Attach to existing road radius",
                    "新路线在这个半径内能接到既有路就直接接上，不再独立成路",
                    "格"),

            ConfigCategory.PATHFIND.advanced().integer("bridgeJoinLenBlocks", RoadConstants.DEFAULT_BRIDGE_JOIN_LEN_BLOCKS, 64, 16384,
                    "跨接口上限",
                    "Component bridge length limit",
                    "跨分量补连的候选长度上限；不是桥头坡道长度。",
                    "格")
    );
}
