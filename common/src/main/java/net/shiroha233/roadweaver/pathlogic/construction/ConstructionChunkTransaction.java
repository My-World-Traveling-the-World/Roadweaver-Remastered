/* 文件职责：拥有同步区块施工的事务次序，拒绝半写重放，最终释放与成功结案分别守卫。 */
package net.shiroha233.roadweaver.pathlogic.construction;

/** 同步生产门面保留；阶段游标可离线暂停，运行期跨tick租约仍由后续调度器接入。 */
public final class ConstructionChunkTransaction<P> {
    /** CLOSED表示本次调用结束，包含正常空计划或既定终态放弃，不代表道路完整落成。 */
    public enum State { NEW, RUNNING, CLOSED, CANCELLED, FAILED }
    /** 增量施工等待后台提交时保留修复阶段，提交完成后才允许刷新或结案。 */
    public enum RepairStep { PENDING, UNCHANGED, APPLIED }
    public interface Access<P> {
        /** 只对开局入队且可能成为首个铺装回执的区块启用阶段计时。 */
        default String initialTimingContext() { return null; }
        P loadInitial();
        boolean isEmpty(P plan);
        void emptyPlan();
        void prepare(P plan);
        void process(P plan);
        boolean repairRefusals();
        P loadRefreshed();
        void resetRefusals();
        void decorate();
        void commitCompleted();
        boolean finish(P evidencePlan, boolean gapRepairApplied);
        void release();
        /** 默认保持原同步能力；回填端口可在完整邻块、站点或装饰之间返回未结束。 */
        default boolean prepareSlice(P plan) { prepare(plan); return true; }
        default boolean processSlice(P plan) { process(plan); return true; }
        default boolean decorateSlice() { decorate(); return true; }
        default RepairStep repairRefusalsSlice() {
            return repairRefusals() ? RepairStep.APPLIED : RepairStep.UNCHANGED;
        }
        /** 自身提交可能已经换掉旧计划，等待期间由提交结果和刷新入口复核新版本。 */
        default boolean awaitingRefusalRepair() { return false; }
        /** 调度端分别验证世界/区块租约与不可变计划版本，禁止半写旧版继续结案。 */
        default boolean ownerAlive() { return true; }
        default boolean isCurrent(P plan) { return true; }
    }
    private final Access<P> access;
    private State state=State.NEW;
    public ConstructionChunkTransaction(Access<P> access) { this.access=java.util.Objects.requireNonNull(access); }
    /** 同一对象只执行一次，异常后不能重放已有落块；原调用方是否创建新事务重试仍按既有政策。 */
    public boolean run() {
        return run(null);
    }
    public static boolean timingsEnabled() { return ConstructionPhaseTiming.ENABLED; }

    /** 开局首块候选和显式诊断共用同一套阶段计时。 */
    public boolean run(String context) {
        return execute(ConstructionPhaseTiming.wrap(access,context));
    }
    private boolean execute(Access<P> access) {
        if(state!=State.NEW)throw new IllegalStateException("区块施工事务不能重复执行: "+state);
        state=State.RUNNING;
        var cursor=new ConstructionTransactionCursor<>(access);
        try {
            boolean result=cursor.runAll();
            state=cursor.stage()==ConstructionTransactionCursor.Stage.CANCELLED?State.CANCELLED:State.CLOSED;
            return result;
        } catch(RuntimeException|Error failure) {
            state=State.FAILED;throw failure;
        }
    }
    public State state() { return state; }
}

