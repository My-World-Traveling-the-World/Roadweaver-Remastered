/* 文件职责：按需输出道路规划到区块施工的结构化阶段诊断。 */
package net.shiroha233.roadweaver.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 仅在显式开启时记录逐路、逐区块的完整处理节点。 */
public final class RoadFlowDiagnostics {
    public static final String PROPERTY = "roadweaver.roadFlowDiagnostics";

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean ENABLED =
            "on".equalsIgnoreCase(System.getProperty(PROPERTY, "off"));

    private RoadFlowDiagnostics() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    public static void log(String phase, String scope, String fields) {
        if (!ENABLED) return;
        LOGGER.info("【道路全链路诊断】 [ROAD-FLOW] phase={} scope={} thread={} {}",
                phase, scope, Thread.currentThread().getName(), fields);
    }
}
