/* 文件职责：用真实 JUnit 通过、失败、跳过和空发现验证机器可读回归结果。 */
package net.shiroha233.roadweaver.architecture;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class RegressionSuiteReportTest {
    @TempDir Path directory;

    @Test void successfulExecutionRecordsItsActualCountAndVersion() throws Exception {
        var result = run(PassingFixture.class);
        assertTrue(result.get("passed").getAsBoolean());
        assertEquals(1, result.get("found").getAsLong());
        assertEquals(1, result.get("succeeded").getAsLong());
        assertEquals("probe-version", result.get("version").getAsString());
        assertEquals(0, result.getAsJsonArray("failures").size());
    }

    @Test void anEmptyDiscoveryCannotPass() throws Exception {
        var result = run(EmptyFixture.class);
        assertFalse(result.get("passed").getAsBoolean());
        assertEquals(0, result.get("found").getAsLong());
    }

    @Test void anAssertionFailureNamesItsFailingTest() throws Exception {
        var result = run(FailingFixture.class);
        assertFalse(result.get("passed").getAsBoolean());
        assertEquals(1, result.get("failed").getAsLong());
        assertEquals(1, result.getAsJsonArray("failures").size());
        assertTrue(result.getAsJsonArray("failures").get(0).getAsJsonObject()
                .get("exception").getAsString().contains("intentional-report-failure"));
    }

    @Test void aContainerFailureIsVisibleEvenWithoutAFailedTest() throws Exception {
        var result = run(ContainerFailureFixture.class);
        assertFalse(result.get("passed").getAsBoolean());
        assertEquals(0, result.get("failed").getAsLong());
        assertEquals(1, result.get("containerFailures").getAsLong());
        assertEquals(1, result.getAsJsonArray("failures").size());
    }

    @Test void skippedTestsCannotPass() throws Exception {
        var result = run(SkippedFixture.class);
        assertFalse(result.get("passed").getAsBoolean());
        assertEquals(1, result.get("skipped").getAsLong());
    }

    @Test void abortedTestsCannotPass() throws Exception {
        var result = run(AbortedFixture.class);
        assertFalse(result.get("passed").getAsBoolean());
        assertEquals(1, result.get("aborted").getAsLong());
    }

    private JsonObject run(Class<?> fixture) throws Exception {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(fixture)).build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        Path output = directory.resolve("nested/summary.json");
        boolean passed = RegressionSuiteReport.write(output, "probe-version", listener.getSummary(), List.of());
        var report = JsonParser.parseString(Files.readString(output)).getAsJsonObject();
        assertEquals(passed, report.get("passed").getAsBoolean());
        return report;
    }

    static final class PassingFixture { @Test void passes() {} }
    static final class EmptyFixture {}
    static final class FailingFixture { @Test void fails() { fail("intentional-report-failure"); } }
    static final class ContainerFailureFixture {
        @BeforeAll static void failsBeforeTests() { fail("intentional-container-failure"); }
        @Test void doesNotRun() {}
    }
    static final class SkippedFixture { @Test @Disabled("report probe") void skips() {} }
    static final class AbortedFixture {
        @Test void aborts() { org.junit.jupiter.api.Assumptions.assumeTrue(false, "report probe"); }
    }
}
