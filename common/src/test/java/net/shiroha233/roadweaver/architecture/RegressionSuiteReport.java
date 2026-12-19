/* 文件职责：保存真实 JUnit 执行摘要，使零用例、失败和未执行项可由工具核对。 */
package net.shiroha233.roadweaver.architecture;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class RegressionSuiteReport {
    private RegressionSuiteReport() {}

    /** 结果写盘失败直接上抛，调用方据此使构建失败。计数来自本次真实执行监听器。 */
    public static boolean write(Path target, String version, TestExecutionSummary summary,
            List<String> skippedReasons) throws IOException {
        long aborted = summary.getTestsAbortedCount() + summary.getContainersAbortedCount();
        long skipped = summary.getTestsSkippedCount() + summary.getContainersSkippedCount();
        boolean passed = summary.getTestsFoundCount() > 0
                && summary.getTestsFoundCount() == summary.getTestsSucceededCount()
                && summary.getTotalFailureCount() == 0 && aborted == 0 && skipped == 0;
        var report = new JsonObject();
        report.addProperty("suite", "RoadJUnitRegressionSuite");
        report.addProperty("version", version);
        report.addProperty("javaVersion", System.getProperty("java.version"));
        report.addProperty("startedAtMillis", summary.getTimeStarted());
        report.addProperty("finishedAtMillis", summary.getTimeFinished());
        report.addProperty("passed", passed);
        report.addProperty("found", summary.getTestsFoundCount());
        report.addProperty("succeeded", summary.getTestsSucceededCount());
        report.addProperty("failed", summary.getTestsFailedCount());
        report.addProperty("containerFailures", summary.getContainersFailedCount());
        report.addProperty("aborted", aborted);
        report.addProperty("skipped", skipped);
        var failures = new JsonArray();
        for (var failure : summary.getFailures()) {
            var entry = new JsonObject();
            entry.addProperty("id", failure.getTestIdentifier().getUniqueId());
            entry.addProperty("name", failure.getTestIdentifier().getDisplayName());
            entry.addProperty("exception", failure.getException().toString());
            failures.add(entry);
        }
        report.add("failures", failures);
        var reasons = new JsonArray();
        skippedReasons.forEach(reasons::add);
        report.add("skippedReasons", reasons);
        Files.createDirectories(target.toAbsolutePath().getParent());
        Files.writeString(target, new GsonBuilder().setPrettyPrinting().create().toJson(report));
        return passed;
    }
}
