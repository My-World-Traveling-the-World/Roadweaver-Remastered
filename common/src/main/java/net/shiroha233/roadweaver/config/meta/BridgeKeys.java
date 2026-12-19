/* 文件职责：BridgeKeys当前配置的元数据。 */
package net.shiroha233.roadweaver.config.meta;

import java.util.List;

import net.shiroha233.roadweaver.core.constants.RoadConstants;

/** 当前生产读取项的元数据；删除未接线控件，避免把显示或日志读取误判为生效。 */
public final class BridgeKeys {

    private BridgeKeys() {}

    /** 字段与元数据的双向一致性由回归强制检查。 */
    public static final List<ConfigKey> ALL = List.of(
            ConfigCategory.CROSSING.basic().integer("lightIntervalBlocks", RoadConstants.DEFAULT_BRIDGE_LIGHT_INTERVAL_BLOCKS, 0, 2048,
                    "模板桥灯间隔", "Template bridge light spacing",
                    "沿桥自身跨度里程布置新增海晶灯；0关闭新增灯，不删除模板保存的灯",
                    "格")
                    .withNote("陆路路灯间隔按站计数，与本项独立"),

            ConfigCategory.CROSSING.basic().bool("enabled", true,
                    "启用桥梁", "Enable bridges",
                    "关闭后所有过水改由涵洞或路基处理，不再架桥"),

            ConfigCategory.CROSSING.advanced().integer("deckClearance", RoadConstants.DEFAULT_BRIDGE_DECK_CLEARANCE,
                    RoadConstants.BRIDGE_DECK_CLEARANCE_MIN, RoadConstants.BRIDGE_DECK_CLEARANCE_MAX,
                    "桥面净空", "Deck clearance",
                    "桥面高出水面的格数，决定桥下能否通行",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("maxLengthBlocks", RoadConstants.DEFAULT_BRIDGE_MAX_LENGTH_BLOCKS,
                    0, RoadConstants.BRIDGE_MAX_LENGTH_MAX,
                    "单桥最大长度", "Max bridge length",
                    "0 表示不限制。超长桥不会施工，规划需另选可接坡的跨越或绕行路线",
                    "格"),

            ConfigCategory.CROSSING.expert().bool("useBuoysInstead", false,
                    "用浮标代替桥墩", "Use buoys instead of piers",
                    "深水区不建桥墩，改用浮标标记桥位")
                    .withNote("深水区建桥墩成本高时开启"),

            ConfigCategory.CROSSING.expert().bool("useBuoysWhenSkipped", false,
                    "跳过建桥时用浮标", "Buoys when bridge skipped",
                    "某处水域放弃架桥时，用浮标标出原本的过河点"),

            ConfigCategory.CROSSING.expert().integer("buoyIntervalBlocks", RoadConstants.DEFAULT_BUOY_INTERVAL_BLOCKS,
                    RoadConstants.BUOY_INTERVAL_MIN, RoadConstants.BUOY_INTERVAL_MAX,
                    "浮标间隔", "Buoy interval",
                    "每隔多少格放一个浮标",
                    "格"),

            ConfigCategory.CROSSING.advanced().integer("pierInterval", RoadConstants.DEFAULT_BRIDGE_PIER_INTERVAL,
                    RoadConstants.BRIDGE_PIER_INTERVAL_MIN, RoadConstants.BRIDGE_PIER_INTERVAL_MAX,
                    "桥墩间隔", "Pier interval",
                    "程序桥按接段索引的站数布墩，模板桥按实际曲线里程的格数布墩；最小间隔为3",
                    "站/格"),

            ConfigCategory.CROSSING.advanced().integer("pierWidth", RoadConstants.DEFAULT_BRIDGE_PIER_WIDTH,
                    RoadConstants.BRIDGE_PIER_WIDTH_MIN, RoadConstants.BRIDGE_PIER_WIDTH_MAX,
                    "程序桥桥墩宽度",
                    "Procedural bridge pier width",
                    "取值1、2、3分别为1×1、3×3、5×5格；水道固定单列，模板桥不缩放体素。",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("pierMaxHeight", RoadConstants.DEFAULT_BRIDGE_PIER_MAX_HEIGHT,
                    RoadConstants.BRIDGE_PIER_MAX_HEIGHT_MIN, RoadConstants.BRIDGE_PIER_MAX_HEIGHT_MAX,
                    "桥墩最大高度", "Pier max height",
                    "桥墩向下延伸的最大高度。0 表示关闭桥墩。",
                    "格"),

            ConfigCategory.CROSSING.advanced().integer("rampSegments", RoadConstants.DEFAULT_BRIDGE_RAMP_SEGMENTS,
                    0, RoadConstants.BRIDGE_RAMP_SEGMENTS_MAX,
                    "桥头引桥段数", "Ramp segments",
                    "桥两端各用多少站做坡度过渡，越大越平缓也越占地方",
                    "站"),

            ConfigCategory.CROSSING.advanced().integer("minWaterDepth", RoadConstants.DEFAULT_BRIDGE_MIN_WATER_DEPTH,
                    RoadConstants.BRIDGE_MIN_WATER_DEPTH_MIN, RoadConstants.BRIDGE_MIN_WATER_DEPTH_MAX,
                    "最小水深", "Min water depth",
                    "水浅于这个值就不架桥（改成浅滩/涵洞）。桥优先地形档下固定按 1 处理",
                    "格"),

            ConfigCategory.CROSSING.expert().integer("mergeGap", RoadConstants.DEFAULT_BRIDGE_MERGE_GAP,
                    RoadConstants.BRIDGE_MERGE_GAP_MIN, RoadConstants.BRIDGE_MERGE_GAP_MAX,
                    "相邻桥合并间距", "Bridge merge gap",
                    "两段水相隔小于此值时合并成一座桥，避免桥连桥出现台阶",
                    "格"),

            ConfigCategory.CROSSING.expert().experimental().integer("shareRadius", 24, 0, 96,
                    "共享跨越搜索半径", "Shared crossing radius",
                    "粗规划共享过河点的搜索距离。0 关闭过河协商。施工仍核对实际桥面之后再复用。",
                    "格"),

            ConfigCategory.CROSSING.advanced().integer("clearHeight", 0, 0, 16,
                    "桥面上方净空",
                    "Clearance above bridge deck",
                    "桥面上方清理高度，0跟随隧道净空；不向下挖，不是桥下通航高度。",
                    "格"),

            ConfigCategory.CROSSING.advanced().integer("sideClear", 2, 0, 4,
                    "程序桥侧向净空",
                    "Procedural bridge side clearance",
                    "程序桥上方净空带两侧各清几格；模板桥不以本项扩挖模板周围。",
                    "格")
    );
}
