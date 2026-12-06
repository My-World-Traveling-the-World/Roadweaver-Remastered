package net.shiroha233.roadweaver.generation;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 周期汇总应识别修复、终验的独立进展，同时避免子项重复推动父项计时。 */
class DetailedRoadGenerationStatsTest {
    private final List<String> summaries = new ArrayList<>();
    private Logger logger;
    private Level previousLevel;
    private AbstractAppender appender;

    @BeforeEach
    void captureProductionSummary() {
        DetailedRoadGenerationStats.reset();
        logger = (Logger) LogManager.getLogger("roadweaver");
        previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender = new AbstractAppender("detailed-timing-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) {
                String message = event.getMessage().getFormattedMessage();
                if (message.contains("RoadWeaver detailed generation timing:")) summaries.add(message);
            }
        };
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void restoreSummaryState() {
        logger.removeAppender(appender);
        appender.stop();
        logger.setLevel(previousLevel);
        DetailedRoadGenerationStats.reset();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyRepairOrFinalValidationProgressTriggersTheRealSummary(boolean repair) throws Exception {
        String field = repair ? "planningRepairMs=" : "finalValidationMs=";
        if (repair) DetailedRoadGenerationStats.recordPlanningRepair(5_000_000L);
        else DetailedRoadGenerationStats.recordFinalValidation(5_000_000L);

        DetailedRoadGenerationStats.logSummaryIfDue();

        assertEquals(1, summaries.size(), "只有这一独立阶段进展也必须进入真实汇总日志");
        assertTrue(summaries.getFirst().contains(field + "5 "), summaries.getFirst());
        allowNextSummary();
        DetailedRoadGenerationStats.logSummaryIfDue();
        assertEquals(1, summaries.size(), "即使周期已到，没有新耗时也不重复报告");

        if (repair) DetailedRoadGenerationStats.recordPlanningRepair(7_000_000L);
        else DetailedRoadGenerationStats.recordFinalValidation(7_000_000L);
        DetailedRoadGenerationStats.logSummaryIfDue();

        assertEquals(2, summaries.size());
        assertTrue(summaries.getLast().contains(field + "12 "), summaries.getLast());
    }

    @Test
    void changeDetectionCountsParentStagesOnceWhileLogsKeepTheirChildren() throws Exception {
        DetailedRoadGenerationStats.recordExactHeight(4_000_000L);
        DetailedRoadGenerationStats.recordExactColumns(2_000_000L);
        DetailedRoadGenerationStats.recordExactGrade(1_000_000L);
        DetailedRoadGenerationStats.recordProfileWindow(1_000_000L);
        DetailedRoadGenerationStats.recordProfileDp(500_000L);
        DetailedRoadGenerationStats.recordPlanningRepair(5_000_000L);
        DetailedRoadGenerationStats.recordWaterValidation(2_000_000L);
        DetailedRoadGenerationStats.recordHeightStepRepair(1_000_000L);
        DetailedRoadGenerationStats.recordFinalValidation(3_000_000L);

        var total = DetailedRoadGenerationStats.class.getDeclaredMethod("totalStageNanos");
        total.setAccessible(true);
        assertEquals(12_000_000L, total.invoke(null), "父阶段已包含子项，变化检测不能再累加子项");
        DetailedRoadGenerationStats.logSummaryIfDue();
        assertEquals(1, summaries.size());
        assertTrue(summaries.getFirst().contains("planningRepairMs=5 finalValidationMs=3 waterValidationMs=2 heightStepRepairMs=1 "),
                summaries.getFirst());
    }

    private static void allowNextSummary() throws Exception {
        // 只推进测试中的既有周期状态，免去十分钟等待并保留真实汇总入口。
        Field lastSummary = DetailedRoadGenerationStats.class.getDeclaredField("lastSummaryAtNanos");
        lastSummary.setAccessible(true);
        lastSummary.setLong(null, System.nanoTime() - TimeUnit.MINUTES.toNanos(11));
    }
}
