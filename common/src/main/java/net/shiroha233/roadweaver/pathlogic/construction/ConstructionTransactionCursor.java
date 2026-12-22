/* 文件职责：持有完整区块施工阶段、计划证据和释放责任，暂停不得提前写完成台账。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/** 只在端口返回后协作让出；默认同步端口的一次铺设仍可能很慢，不承诺硬实时。 */
public final class ConstructionTransactionCursor<P> {
    public enum Stage { LOAD, PREPARE, PAINT, REPAIR, REFRESH, RESET, REPAINT, DECORATE, COMMIT,
        CLOSED, CANCELLED, FAILED }
    private final ConstructionChunkTransaction.Access<P> access;
    private final Thread owner = Thread.currentThread();
    private Stage stage = Stage.LOAD;
    private P checked, evidence;
    private boolean repaired, result, released;

    public ConstructionTransactionCursor(ConstructionChunkTransaction.Access<P> access) {
        this.access = Objects.requireNonNull(access);
    }
    public static <P> ConstructionTransactionCursor<P> observed(ConstructionChunkTransaction.Access<P> access,
                                                               String context) {
        return new ConstructionTransactionCursor<>(ConstructionPhaseTiming.wrap(access, context));
    }
    public Stage stage() { return stage; }
    public boolean terminal() { return stage == Stage.CLOSED || stage == Stage.CANCELLED || stage == Stage.FAILED; }

    /** 每次至少推进一个完整阶段或站点。自身修复发布后立即认领新计划，避免跨刻接纳外部改线。 */
    public boolean advanceUntil(BooleanSupplier expired) {
        return advance(Integer.MAX_VALUE, Objects.requireNonNull(expired));
    }

    /** 按实际阶段或切片尝试次数推进。 */
    public boolean advance(int budget) {
        return advance(budget, null);
    }

    private boolean advance(int budget, BooleanSupplier expired) {
        checkThread();
        if (budget <= 0) throw new IllegalArgumentException("施工阶段预算必须为正数");
        try {
            if (access instanceof ConstructionPhaseTiming<?> timing) timing.resume();
            for (int used = 0; used < budget && !terminal(); used++) {
                // REFRESH专门接纳本事务刚发布的修复版本；其他阶段都核验最近读取的计划。
                boolean ownRepair = stage == Stage.REPAIR && access.awaitingRefusalRepair();
                if (!access.ownerAlive() || (checked != null && stage != Stage.REFRESH
                        && !ownRepair && !access.isCurrent(checked))) {
                    cancel(); break;
                }
                Stage before = stage;
                step();
                // 后台提交尚未结束时立即让出，不能在同一刻轮询到预算用尽。
                if (before == Stage.REPAIR && stage == Stage.REPAIR) {
                    if (access instanceof ConstructionPhaseTiming<?> timing) timing.pause();
                    break;
                }
                if (expired != null && !terminal() && stage != Stage.REFRESH && expired.getAsBoolean()) {
                    if (access instanceof ConstructionPhaseTiming<?> timing) timing.pause();
                    break;
                }
            }
        } catch (RuntimeException | Error failure) {
            stage = Stage.FAILED;
            release();
            throw failure;
        }
        return terminal();
    }

    private void step() {
        switch (stage) {
            case LOAD -> {
                checked = evidence = access.loadInitial();
                if (access.isEmpty(checked)) { access.emptyPlan(); close(false); }
                else stage = Stage.PREPARE;
            }
            case PREPARE -> { if (access.prepareSlice(checked)) stage = Stage.PAINT; }
            case PAINT -> { if (access.processSlice(checked)) stage = Stage.REPAIR; }
            case REPAIR -> {
                var repair = access.repairRefusalsSlice();
                if (repair != ConstructionChunkTransaction.RepairStep.PENDING) {
                    repaired = repair == ConstructionChunkTransaction.RepairStep.APPLIED;
                    stage = repaired ? Stage.REFRESH : Stage.DECORATE;
                }
            }
            case REFRESH -> {
                checked = access.loadRefreshed();
                // 新鲜空计划仍保留旧证据和拒绝集合；checked独立记录当前版本供后续检查。
                if (access.isEmpty(checked)) stage = Stage.DECORATE;
                else { evidence = checked; stage = Stage.RESET; }
            }
            case RESET -> { access.resetRefusals(); stage = Stage.REPAINT; }
            case REPAINT -> { if (access.processSlice(checked)) stage = Stage.DECORATE; }
            case DECORATE -> { if (access.decorateSlice()) stage = Stage.COMMIT; }
            case COMMIT -> {
                // 不在台账与finish之间暂停，维持原结案顺序和一次性副作用。
                access.commitCompleted();
                close(access.finish(evidence, repaired));
            }
            default -> throw new IllegalStateException("已结案阶段不能执行: " + stage);
        }
    }

    private void close(boolean value) {
        result = value;
        stage = Stage.CLOSED;
        release();
    }
    public void cancel() {
        checkThread();
        if (terminal()) return;
        stage = Stage.CANCELLED;
        if (access instanceof ConstructionPhaseTiming<?> timing) timing.resume();
        release();
    }
    private void release() {
        if (released) return;
        released = true;
        try { access.release(); }
        catch (RuntimeException | Error failure) { stage = Stage.FAILED; throw failure; }
        finally { checked = evidence = null; }
    }
    public boolean runAll() {
        checkThread();
        while (!terminal()) advance(Integer.MAX_VALUE);
        if (stage == Stage.FAILED) throw new IllegalStateException("失败事务不能重放");
        return stage == Stage.CLOSED && result;
    }
    private void checkThread() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("施工事务只能由所属世界线程推进");
    }
}
