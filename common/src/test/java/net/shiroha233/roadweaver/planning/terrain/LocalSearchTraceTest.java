/* 文件职责：从实际局修入口核对诊断日志，覆盖缺列、禁止边、验收中断与窗口复用。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import net.shiroha233.roadweaver.config.ConfigService;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplerFixture;
import net.shiroha233.roadweaver.pathfinding.sampling.RecordedRoadTerrain;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LocalSearchTraceTest {
    private static final List<BlockPos> PATH = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0));
    private static final LocalRouteSearch.Window WINDOW = new LocalRouteSearch.Window(4, 2, null, null);
    private final String previous = System.getProperty(LocalSearchTrace.PROPERTY);
    private final Logger logger = (Logger) LogManager.getLogger("roadweaver");
    private final Level previousLevel = logger.getLevel();
    private final List<String> lines = new ArrayList<>();
    private final AbstractAppender appender = new AbstractAppender("local-trace-test", null, null, true, Property.EMPTY_ARRAY) {
        @Override public void append(LogEvent event) {
            String message = event.getMessage().getFormattedMessage();
            if (message.contains("[ROAD-LOCAL-TRACE]")) lines.add(message);
        }
    };
    private boolean omitGoal;
    private final AccurateHeightSampler sampler = AccurateSamplerFixture.create(new AccurateHeightBackend() {
        @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
            throw new AssertionError("局修只需按列采样");
        }

        @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
            var result = new HashMap<Long, AccurateHeightSample>();
            for (var pos : positions) {
                if (omitGoal && pos.getX() == 8 && pos.getZ() == 0) continue;
                result.put(AccurateHeightSample.key(pos.getX(), pos.getZ()), new AccurateHeightSample(64, 64, 64));
            }
            return result;
        }

        @Override public String backendName() { return "trace-test"; }
    });
    private final LocalRouteSearch search = new LocalRouteSearch(PATH, sampler, new PathfindingCostConfig(), WINDOW);

    @BeforeEach void capture() {
        System.setProperty(LocalSearchTrace.PROPERTY, "on");
        logger.setLevel(Level.INFO);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach void restore() {
        logger.removeAppender(appender);
        appender.stop();
        logger.setLevel(previousLevel);
        if (previous == null) System.clearProperty(LocalSearchTrace.PROPERTY);
        else System.setProperty(LocalSearchTrace.PROPERTY, previous);
        SearchBudgetPolicy.consumeLocalSearchDiag();
        AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
        sampler.clear();
    }

    @Test void eachPassReportsItsOwnObstaclesAndTerrainReuse() {
        var blocked = new LocalRouteSearch.Constraints((from, to) -> true, false, 0, Integer.MIN_VALUE, false, 3, 1);
        assertNull(search.findLocalRoute(blocked, null));
        assertEquals(1, lines.size());
        String stopped = lines.getFirst();
        assertTrue(stopped.contains("stop=no_path"), stopped);
        assertTrue(stopped.contains("requested=45 terrain=sampled"), stopped);
        assertTrue(stopped.contains("sampleRequests=43 sampleReuse=2"), stopped);
        assertTrue(stopped.contains("obstacle=8 "), stopped);
        assertTrue(stopped.contains("offered=0 "), stopped);
        var route = search.findLocalRoute(open(), candidate -> true);
        assertNotNull(route);
        assertEquals(2, lines.size());
        String found = lines.getLast();
        assertTrue(found.contains("stop=found"), found);
        assertTrue(found.contains("terrain=reused sampledY=64/64 sampleUs=0 "), found);
        assertTrue(found.contains("obstacle=0 "), found);
        assertTrue(found.contains("accepted=1 rejected=0"), found);
        System.clearProperty(LocalSearchTrace.PROPERTY);
        assertEquals(route, search.findLocalRoute(open(), candidate -> true));
        assertEquals(2, lines.size());
    }

    @Test void changingConstructionConstraintsReusesTerrainButRechecksTheRoute() {
        var settings = ConfigService.routeSettings().snapshot();
        settings.planning().setRiverProximityPenalty(0);
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var blocked = new LocalRouteSearch.Constraints((from, to) -> true, false, 0,
                    Integer.MIN_VALUE, false, 3, 1);
            assertNull(search.findLocalRoute(blocked, null));
            settings.planning().setRiverProximityPenalty(8);
            var wider = new LocalRouteSearch.Constraints((from, to) -> false, false, 4,
                    Integer.MIN_VALUE, true, 5, 2);
            assertNotNull(search.findLocalRoute(wider, candidate -> true));
            String found = lines.getLast();
            assertTrue(found.contains("terrain=reused"), found);
            assertTrue(found.contains("sampleRequests=0 sampleReuse=45"), found);
            assertTrue(found.contains("accepted=1 rejected=0"), found);
        }
    }

    @Test void missingPrecheckColumnCanBeFilledOnTheNextAttempt() {
        omitGoal = true;
        assertThrows(IllegalStateException.class, () -> search.findLocalRoute(open(), candidate -> true));
        omitGoal = false;
        assertNotNull(search.findLocalRoute(open(), candidate -> true));
        assertTrue(lines.getLast().contains("stop=found"), lines.toString());
    }

    @Test void missingSampleReportsTheBackendColumnAndPropagates() {
        omitGoal = true;
        var failure = assertThrows(IllegalStateException.class,
                () -> LocalRouteSearch.searchLocalRoute(PATH, sampler, new PathfindingCostConfig(), WINDOW, open(), false, null));
        assertEquals(1, lines.size());
        String message = lines.getFirst();
        assertTrue(message.contains("stop=exception stage=sample"), message);
        assertTrue(message.contains("8,0") && message.contains(failure.getMessage()), message);
    }

    @Test void replaysFullSearchWindowOutsideTheRecordedCenterline(@TempDir Path folder) throws Exception {
        List<BlockPos> expected;
        try (var recording = AccurateSamplerFixture.capture(folder, PATH, 3)) {
            expected = search.findLocalRoute(open(), route -> true);
        }
        assertNotNull(expected);
        try (var files = Files.list(folder)) {
            var replay = RecordedRoadTerrain.read(files.findFirst().orElseThrow());
            var source = replay.sampler(null);
            try {
                var local = new LocalRouteSearch(replay.choices().getFirst(), source, new PathfindingCostConfig(), WINDOW);
                assertEquals(expected, local.findLocalRoute(open(), route -> true));
                assertEquals(45, source.cachedColumnCount(), "窗口中实际查询的全部 45 列应能重放");
            } finally {
                source.clear();
            }
        }
    }

    @Test void cancelledValidationKeepsTheOriginalExceptionAndDoesNotReportNoPath() {
        var cancelled = new CancellationException("取消验收");
        assertSame(cancelled, assertThrows(CancellationException.class,
                () -> search.findLocalRoute(open(), candidate -> { throw cancelled; })));
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().contains("stop=cancelled stage=validation"), lines.getFirst());
        assertEquals("diag=none", SearchBudgetPolicy.consumeLocalSearchDiag());
    }

    private static LocalRouteSearch.Constraints open() {
        return new LocalRouteSearch.Constraints((from, to) -> false, false, 0, Integer.MIN_VALUE, false, 3, 1);
    }
}
