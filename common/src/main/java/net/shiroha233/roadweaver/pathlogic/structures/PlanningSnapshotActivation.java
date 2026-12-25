/* 文件职责：隔离当前线程快照的临时扩宽与嵌套恢复，不决定快照是否可用。 */
package net.shiroha233.roadweaver.pathlogic.structures;

final class PlanningSnapshotActivation {
    private PlanningSnapshotActivation() {}
    static StructureAvoidanceService.PlanningScope activate(PlanningSnapshot selected, int additionalRoadRadius) {
        return activate(selected, additionalRoadRadius, SanctuaryPlanningMask.ACTIVE.get());
    }

    static StructureAvoidanceService.PlanningScope activate(PlanningSnapshot selected, int additionalRoadRadius,
                                                            SanctuaryPlanningMask sanctuary) {
        // 恢复原对象而非重建，确保嵌套搜索退出后仍使用外层的保护口径。
        PlanningSnapshot previous = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        var previousSanctuary = SanctuaryPlanningMask.ACTIVE.get();

        var active = additionalRoadRadius > 0 ? selected.withAdditionalRoadRadius(additionalRoadRadius) : selected;
        bind(active, sanctuary);
        return new StructureAvoidanceService.PlanningScope() {
            @Override
            public boolean testInParent(java.util.function.BooleanSupplier test) {
                bind(previous, previousSanctuary);
                try {
                    return test.getAsBoolean();
                } finally {
                    // 回调拒绝候选或抛异常时，剩余的搜索仍要用本层保护半径。
                    bind(active, sanctuary);
                }
            }

            @Override
            public void close() {
                bind(previous, previousSanctuary);
            }
        };
    }

    private static void bind(PlanningSnapshot snapshot, SanctuaryPlanningMask sanctuary) {
        if (snapshot == null) StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.remove();
        else StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.set(snapshot);
        if (sanctuary == null) SanctuaryPlanningMask.ACTIVE.remove();
        else SanctuaryPlanningMask.ACTIVE.set(sanctuary);
    }
}
