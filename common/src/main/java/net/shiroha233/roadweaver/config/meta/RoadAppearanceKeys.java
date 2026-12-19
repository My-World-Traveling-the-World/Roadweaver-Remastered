/* 文件职责：RoadAppearanceKeys当前配置的元数据。 */
package net.shiroha233.roadweaver.config.meta;

import java.util.List;

import net.shiroha233.roadweaver.core.constants.RoadConstants;

/** 当前生产读取项的元数据；删除未接线控件，避免把显示或日志读取误判为生效。 */
public final class RoadAppearanceKeys {

    private RoadAppearanceKeys() {}

    /** 字段与元数据的双向一致性由回归强制检查。 */
    public static final List<ConfigKey> ALL = List.of(
            ConfigCategory.BUILD.basic().bool("roadsEnabled", true,
                    "启用道路生成", "Roads enabled",
                    "总开关。关闭后不再生成任何新道路")
                    .withNote("字段类型是 Boolean（可为 null），GSON 缺键时会补默认值"),

            ConfigCategory.BUILD.basic().bool("allowArtificial", true,
                    "允许人工道路", "Allow artificial roads",
                    "允许生成带铺装/路灯的人工化道路"),

            ConfigCategory.BUILD.basic().bool("allowNatural", true,
                    "允许自然道路", "Allow natural roads",
                    "允许生成更贴近地形的自然土路"),

            ConfigCategory.BUILD.advanced().bool("spawnCabinEnabled", true,
                    "连接出生点道路",
                    "Connect spawn road",
                    "登记出生点结构及连接节点，使出生点加入新路网。"),

            ConfigCategory.PROFILE.advanced().integer("averagingRadius", RoadConstants.DEFAULT_AVERAGING_RADIUS, RoadConstants.AVERAGING_RADIUS_MIN, RoadConstants.AVERAGING_RADIUS_MAX,
                    "高度中位数窗口半径",
                    "Height median window radius",
                    "取相邻站索引窗口的高度中位数抑制离群值；单位为站，不是方块半径。",
                    "站"),

            ConfigCategory.BUILD.basic().integer("roadWidth", RoadConstants.DEFAULT_ROAD_WIDTH, 1, RoadConstants.ROAD_WIDTH_MAX,
                    "道路宽度",
                    "Road width",
                    "正奇数1..15格；偶数不能表示对称中心线占地，菜单会拒绝偶数。",
                    "格"),

            ConfigCategory.BUILD.advanced().bool("roadSignsEnabled", true,
                    "生成路标", "Road signs",
                    "在路口与岔路放置路标"),

            ConfigCategory.BUILD.basic().integer("lampInterval", RoadConstants.DEFAULT_LAMP_INTERVAL, RoadConstants.LAMP_INTERVAL_MIN, RoadConstants.LAMP_INTERVAL_MAX,
                    "陆路路灯间隔",
                    "Land lamp spacing",
                    "每隔指定站数放路灯，范围1..2048；与模板桥按格计的桥灯间隔独立。",
                    "站"),

            ConfigCategory.BUILD.advanced().integer("roadClearHeight", RoadConstants.DEFAULT_ROAD_CLEAR_HEIGHT, 1, 16,
                    "路面净空高度", "Road clear height",
                    "路面上方要清空多高，避免树/方块挡路",
                    "格"),

            ConfigCategory.CROSSING.advanced().bool("tunnelEnabled", false,
                    "允许水下隧道转换",
                    "Allow underwater tunnel conversion",
                    "允许水域跨越转换为隧道；陆上隧道入口由“陆上隧道”单独控制。"),

            ConfigCategory.CROSSING.advanced().integer("tunnelClearHeight", RoadConstants.DEFAULT_TUNNEL_CLEAR_HEIGHT, RoadConstants.TUNNEL_CLEAR_HEIGHT_MIN, RoadConstants.TUNNEL_CLEAR_HEIGHT_MAX,
                    "隧道净空高度", "Tunnel clear height",
                    "洞身的高度",
                    "格"),

            ConfigCategory.BUILD.basic().bool("preventTreesOnRoad", true,
                    "抑制路面树木", "Prevent trees on road",
                    "路面及其上方不长树，避免路口被树封死"),

            ConfigCategory.PROFILE.advanced().integer("maxSlopeStepPerTwoSegments", RoadConstants.DEFAULT_MAX_SLOPE_STEP, 1, RoadConstants.MAX_SLOPE_STEP_MAX,
                    "每两段最大高差",
                    "Maximum rise per two segments",
                    "范围1..8格/两段。数值0会校正为1；要取消限制请关闭“启用坡度限制”。",
                    "格/两段"),

            ConfigCategory.PROFILE.basic().bool("slopeLimitEnabled", true,
                    "启用坡度限制", "Slope limit",
                    "超过坡度限制的站会被纵断面规划修复。关闭后路会直接硬爬"),

            ConfigCategory.CROSSING.advanced().bool("tunnelDrySeal", true,
                    "隧道干封", "Tunnel dry seal",
                    "把隧道洞身与水隔离，避免洞内渗水"),

            ConfigCategory.CROSSING.basic().bool("culvertEnabled", true,
                    "启用涵洞", "Culvert enabled",
                    "浅水且窄时用涵洞跨越，而不是架桥"),

            // 站数与配置写入范围一致，停用涵洞由 culvertEnabled 控制。
            ConfigCategory.CROSSING.advanced().integer("culvertMaxStations", 6, 1, 16,
                    "涵洞最大站数", "Culvert max stations",
                    "超过这个站数的水体改走窄水桥或绕行",
                    "站"),

            ConfigCategory.CROSSING.advanced().integer("culvertMaxWaterDepth", 2, 1, 4,
                    "涵洞最大水深", "Culvert max water depth",
                    "水深超过这个值就不能用涵洞",
                    "格"),

            ConfigCategory.PROFILE.expert().bool("slopeByArcLength", false,
                    "坡度按弧长计", "Slope by arc length",
                    "开启后坡度按实际弧长而不是按站数计算")
                    .withNote("关闭时按站数，站距不均会让坡度被高估或低估"),

            ConfigCategory.CROSSING.expert().bool("forcedClearProtected", true,
                    "额外清障",
                    "Extra clearance",
                    "开启后按削平和桥侧范围配置清理额外地形，始终保留受保护方块。关闭后仍清理通行所需净空。"),

            ConfigCategory.CROSSING.advanced().bool("landTunnelEnabled", true,
                    "陆上隧道", "Land tunnel",
                    "在陆地上的高地也挖隧道穿过（关掉则只在过水处用隧道）"),

            ConfigCategory.PROFILE.advanced().bool("bumpCutEnabled", true,
                    "削平路面突起", "Bump cut",
                    "把路面上的单格突起削掉"),

            ConfigCategory.PROFILE.advanced().integer("bumpCutMaxBlocks", 5, 0, RoadConstants.MAX_OPEN_CUT_DEPTH,
                    "削平最大高度", "Bump cut max blocks",
                    "可选削平的单列高度，范围 0～10 格。更深地形由规划选择隧道或绕行。",
                    "格"),

            ConfigCategory.PROFILE.advanced().decimal("bumpCutMaxColumnRatio", 0.5D, 0.0, 1.0D,
                    "削平列占比上限", "Bump cut max column ratio",
                    "受影响列超过这个比例就判定为地形而不是突起，不削",
                    "比例")
    );
}
