/* 文件职责：维护开局原路线的编号和去重结果，为生成进度与耗时提示提供同一份记录。 */
package net.shiroha233.roadweaver.runtime.progress;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationProgressSnapshot.NetworkProgress;

/** 按原始连接统计整轮结果。换口、补边和跨批次重试沿用原编号，界面读取已发布的不可变快照。 */
final class InitialNetworkProgress {
    private record Route(int ordinal, ConnectionStatus status) {}
    private final HashMap<PlannedPathKey, Route> routes = new HashMap<>();
    private final HashSet<PlannedPathKey> firstProcessed = new HashSet<>();
    private final HashSet<PlannedPathKey> phaseProcessed = new HashSet<>();
    private int planned;
    private boolean spawnPriority;
    private int settled;
    private String postStep = "";
    private int mergeCandidates = -1;
    private int queuedChunks = -1;
    private volatile NetworkProgress progress = NetworkProgress.zero();

    synchronized void begin(List<StructureConnection> connections) {
        routes.clear();
        firstProcessed.clear();
        beginPhase();
        queuedChunks = -1;
        spawnPriority = false;
        for (var connection : connections) {
            routes.putIfAbsent(PlannedPathKey.of(connection), new Route(routes.size() + 1, ConnectionStatus.PLANNED));
        }
        planned = routes.size();
        progress = new NetworkProgress(routes.size(), 0, 0, 0, 0);
    }

    synchronized void preview(int count) {
        planned = Math.max(0, count);
    }

    synchronized void beginPhase() {
        phaseProcessed.clear();
        settled = 0;
        postStep = "";
        mergeCandidates = -1;
    }

    /** 以输入连接的完整端点去重。换口、补边、局修细化均不能重复增加全网首轮计数。 */
    synchronized void processed(StructureConnection task, SamplingTelemetry.RoutePhase phase) {
        if (task == null) return;
        var key = PlannedPathKey.of(task);
        phaseProcessed.add(key);
        if (phase == SamplingTelemetry.RoutePhase.ORIGINAL && routes.containsKey(key)) firstProcessed.add(key);
    }

    synchronized int firstProcessedCount() { return firstProcessed.size(); }

    synchronized void screenedOut(List<StructureConnection> filtered) {
        for (var road : filtered) {
            var key = PlannedPathKey.of(road);
            if (routes.containsKey(key)) firstProcessed.add(key);
        }
    }

    synchronized void settle(int count) {
        // 个别路线无需重算就能沿用原稿，结算时也属于本批已处理。
        settled = Math.max(settled, count);
    }

    synchronized void spawnPriority(boolean priority) { spawnPriority = priority; }
    synchronized void postStep(String step) { postStep = step; }
    synchronized void mergeCandidates(int count) { mergeCandidates = count; }
    synchronized void queuedChunks(int count) { queuedChunks = count; }

    synchronized InitialGenerationProgressSnapshot.RouteWork work(SamplingTelemetry.RoutePhase phase, boolean active) {
        return new InitialGenerationProgressSnapshot.RouteWork(planned, firstProcessed.size(), phase,
                Math.max(settled, phaseProcessed.size()), postStep, mergeCandidates, queuedChunks, spawnPriority,
                active ? longestRunningRoute(0) : null);
    }

    /** 成功发布连接表后再替换结果，同一原路线重复完成只计一次。 */
    synchronized void record(StructureConnection original, ConnectionStatus status) {
        if (original == null) return;
        var key = PlannedPathKey.of(original);
        var route = routes.get(key);
        if (route == null || route.status() == status) return;
        firstProcessed.add(key);
        var previous = route.status();
        routes.put(key, new Route(route.ordinal(), Objects.requireNonNull(status)));
        progress = progress.withOutcomeChanges(
                difference(previous, status, ConnectionStatus.COMPLETED),
                difference(previous, status, ConnectionStatus.PROTECTED_GAP),
                difference(previous, status, ConnectionStatus.FAILED),
                difference(previous, status, ConnectionStatus.FILTERED));
    }

    SamplingTelemetry.SlowRoute longestRunningRoute(long minMs) {
        var task = InitialRouteTaskDiagnostics.longestRunning(minMs);
        if (task == null) return null;
        synchronized (this) {
            var route = routes.get(PlannedPathKey.of(task.connection()));
            return route == null ? null : new SamplingTelemetry.SlowRoute(route.ordinal(), task.elapsedMs(), task.state());
        }
    }

    NetworkProgress snapshot() { return progress; }

    private static int difference(ConnectionStatus previous, ConnectionStatus current, ConnectionStatus target) {
        return (current == target ? 1 : 0) - (previous == target ? 1 : 0);
    }
}
