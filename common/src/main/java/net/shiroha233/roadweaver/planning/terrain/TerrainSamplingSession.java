/* 文件职责：保存单个世界会话的地形采样模式与降级状态。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;

import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathlogic.bridge.OriginalColumnReadScope;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 世界级地形采样会话。
 */
public final class TerrainSamplingSession {
    private final TerrainSamplingMode configuredMode;
    private final AtomicReference<TerrainSamplingSessionSnapshot> snapshot;
    // 初次规划与初次精修只在同一个世界会话交接，防止命中更早存档或游玩期的路径。
    private final AtomicReference<InitialBandSolveReuse> initialBand = new AtomicReference<>();
    private final AtomicReference<DeferredRouteBatch> deferred = new AtomicReference<>();
    private final AtomicReference<DeferredRouteBatch.Capture> captured = new AtomicReference<>();
    private final Set<StructureConnection> pendingReview = ConcurrentHashMap.newKeySet();
    private final ConnectionRecoveryBudget.Ledger recoveryBudgets = new ConnectionRecoveryBudget.Ledger();

    private final AtomicReference<OriginalColumnReadScope.Batch> columns = new AtomicReference<>();

    /** 前台和后台分批交接。异常或取消同样解绑定，晚结束的旧批次不能清掉新批次。 */
    public AutoCloseable beginColumnBatch(int worldHeight) {
        var batch = new OriginalColumnReadScope.Batch(worldHeight);
        columns.set(batch);
        return () -> columns.compareAndSet(batch, null);
    }

    public OriginalColumnReadScope.Batch columnBatch() {
        return columns.get();
    }

    /** 粗稿、重放和精修使用同一世界会话台账，停服后随采样会话释放。 */
    public ConnectionRecoveryBudget.Ledger recoveryBudgets() {
        return recoveryBudgets;
    }

    public TerrainSamplingSession(TerrainSamplingMode configuredMode) {
        this.configuredMode = Objects.requireNonNullElse(configuredMode, TerrainSamplingMode.LEGACY_DIRECT);
        this.snapshot = new AtomicReference<>(new TerrainSamplingSessionSnapshot(
                this.configuredMode,
                this.configuredMode,
                "",
                "",
                ""));
    }

    public TerrainSamplingMode configuredMode() {
        return snapshot.get().configuredMode();
    }

    public TerrainSamplingMode effectiveMode() {
        return snapshot.get().effectiveMode();
    }

    public String backend() {
        return snapshot.get().backend();
    }

    public String device() {
        return snapshot.get().device();
    }

    public String fallbackReason() {
        return snapshot.get().fallbackReason();
    }

    public TerrainSamplingSessionSnapshot snapshot() {
        return snapshot.get();
    }

    InitialBandSolveReuse initialBand(RoadTerrainPlanningPort.InitialSolvePass pass) {
        if (pass == RoadTerrainPlanningPort.InitialSolvePass.CAPTURE) captured.set(null);
        return switch (pass) {
            case NONE, SUPPLEMENT -> null;
            case CAPTURE -> initialBand.updateAndGet(previous ->
                    previous == null ? new InitialBandSolveReuse() : previous);
            case REPLAY -> initialBand.get();
        };
    }

    /** 超时检查点、待扩搜走廊和未比完的村口仍要参加下一次粗搜。 */
    void requireReview(StructureConnection edge) { pendingReview.add(edge); }

    boolean needsReview(StructureConnection edge, PlanningSnapshot snapshot, long trees,
                        StreamsReflowingCompat.SamplingSession rivers) {
        return needsReview(edge, snapshot, trees, rivers, null);
    }

    boolean needsReview(StructureConnection edge, PlanningSnapshot snapshot, long trees,
                        StreamsReflowingCompat.SamplingSession rivers, CoarseTerrainRegion.SolveTerrain requiredTerrain) {
        if (pendingReview.contains(edge)) return true;
        var startup = initialBand.get();
        if (startup == null) return requiredTerrain != null;
        return !startup.retainedInputsMatch(edge.from(), edge.to(), snapshot, trees,
                water -> water instanceof StreamsReflowingCompat.SamplingSession.PlanningEvidence evidence
                        && evidence.matches(rivers), requiredTerrain);
    }

    /** 开局、候补和后台续建按世界串行推进，每轮补稿只交接一次。 */
    DeferredRouteBatch exchangeDeferred(DeferredRouteBatch batch) {
        return deferred.getAndSet(batch);
    }

    DeferredRouteBatch deferred() { return deferred.get(); }

    DeferredRouteBatch.Capture exchangeCapture(DeferredRouteBatch.Capture batch) {
        return captured.getAndSet(batch);
    }

    void capture(RoadTerrainPlanningPort.Request request, CoarseTerrainRegion.SolveTerrain terrain, String inputs) {
        if (terrain != null && inputs != null && request.connections().stream().noneMatch(pendingReview::contains)) {
            captured.set(new DeferredRouteBatch.Capture(request, terrain, inputs, Map.of()));
        }
    }

    public void clearInitialBand() {
        pendingReview.clear();
        deferred.set(null);
        captured.set(null);
        initialBand.set(null);
    }

    public void recordBackend(String backend, String device) {
        while (true) {
            TerrainSamplingSessionSnapshot current = snapshot.get();
            TerrainSamplingSessionSnapshot updated = new TerrainSamplingSessionSnapshot(
                    current.configuredMode(),
                    current.effectiveMode(),
                    preferNewText(backend, current.backend()),
                    preferNewText(device, current.device()),
                    current.fallbackReason());
            if (updated.equals(current)) {
                return;
            }
            if (snapshot.compareAndSet(current, updated)) {
                return;
            }
        }
    }

    public boolean downgrade(String reason, String backend, String device) {
        if (configuredMode != TerrainSamplingMode.FULL_REGION) {
            return false;
        }
        while (true) {
            TerrainSamplingSessionSnapshot current = snapshot.get();
            if (current.effectiveMode() == TerrainSamplingMode.COARSE_CORRIDOR) {
                return false;
            }
            TerrainSamplingSessionSnapshot downgraded = new TerrainSamplingSessionSnapshot(
                    configuredMode,
                    TerrainSamplingMode.COARSE_CORRIDOR,
                    backend,
                    device,
                    reason);
            if (snapshot.compareAndSet(current, downgraded)) {
                return true;
            }
        }
    }

    private static String preferNewText(String preferred, String existing) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred;
        }
        return existing == null ? "" : existing;
    }
}
