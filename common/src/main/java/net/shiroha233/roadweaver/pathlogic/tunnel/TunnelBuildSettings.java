/* 文件职责：冻结一次隧道预检和施工共用的尺寸、封水及道路衔接参数。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;

/** 随隧道计划传递，配置热更新后仍按预检时的体积落块。 */
public record TunnelBuildSettings(int clearHeight, boolean drySeal, int rampSegments,
        int roadClearHeight, BridgeRangeCalculator.Settings bridgeSettings) {
    /** 仅供未携带施工计划的入口使用，已有计划沿用原设置。 */
    static TunnelBuildSettings current() {
        return from(ConfigService.routeSettings());
    }

    public static TunnelBuildSettings from(ModConfig config) {
        return new TunnelBuildSettings(Math.max(1, config.tunnelClearHeight()), config.tunnelDrySeal(),
                config.bridgeRampSegments(), Math.max(1, config.roadClearHeight()),
                BridgeRangeCalculator.Settings.from(config));
    }

    public int roofOffset() { return clearHeight + 1; }

    int domeSpring() { return roofOffset() + 2 - RoadTunnelBuilder.DOME_RADIUS; }
}
