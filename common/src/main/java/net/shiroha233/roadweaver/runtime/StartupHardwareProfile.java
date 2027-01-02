/* 文件职责：按硬件缩放开局并发，并带堆内存护栏防止开局打爆内存。 */
package net.shiroha233.roadweaver.runtime;

/** 开局并发随硬件及堆预算缩放，仍不能替代真实工作集内存验收。 */
public record StartupHardwareProfile(
        int processors,
        long maxHeapMiB,
        int roadWorkers,
        int coarseWorkers,
        int structureWorkers,
        int nativeStructureWorkers) {

    private static final long MIB = 1024L * 1024L;

    /** 创建精确结构线程池时确定上限，后续按回收后的堆余量调整准入。 */
    int nativeCeiling() {
        if (maxHeapMiB < 8192) return nativeStructureWorkers;
        return Math.max(nativeStructureWorkers, Math.min(roadWorkers, 8));
    }

    int nativeLimit(int heapPressure) {
        return switch (heapPressure) {
            case 0 -> nativeCeiling();
            case 2 -> Math.max(1, nativeStructureWorkers / 2);
            case 3 -> 1;
            default -> nativeStructureWorkers;
        };
    }

    public static StartupHardwareProfile current(int configuredRoadLimit) {
        return resolve(
                Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory(),
                configuredRoadLimit);
    }

    static StartupHardwareProfile resolve(int availableProcessors,
                                          long maxHeapBytes,
                                          int configuredRoadLimit) {
        int processors = Math.max(1, availableProcessors);
        long heapMiB = Math.max(512L, maxHeapBytes / MIB);

        int reserved = processors >= 12 ? 2 : processors >= 6 ? 1 : 0;
        int cpuBudget = Math.max(1, processors - reserved);

        // 道路工作持有地形和结构快照，小于12GiB堆内存时按内存预算限制并发。

        long heapGiB = Math.max(1L, heapMiB / 1024L);
        int memoryBudget = heapGiB <= 4L
                ? Math.max(2, processors / 3)
                : (int) Math.min(128L, Math.max(4L, (heapGiB - 4L) * 2L));
        int configuredCap = configuredRoadLimit <= 0 ? 128 : configuredRoadLimit;
        int roadWorkers = Math.max(1, Math.min(cpuBudget, Math.min(memoryBudget, configuredCap)));

        int coarseWorkers = Math.max(1, Math.min(24, roadWorkers));
        int structureWorkers = Math.max(2,
                Math.min(12, Math.min(roadWorkers, Math.max(4, (processors + 2) / 3))));

        // 只读精确结构解析使用独立线程预算，开局预热按硬件扩展并受小堆内存下界约束。

        int nativeCpuBudget = processors >= 12
                ? Math.max(2, processors - 2)
                : Math.max(2, processors / 3);
        int nativeMemoryBudget = heapGiB <= 4L
                ? 2
                : heapGiB <= 8L
                ? 4
                : heapGiB <= 16L
                ? 8
                : heapGiB <= 24L
                ? 12
                : 16;
        int nativeWorkers = Math.max(2,
                Math.min(16, Math.min(nativeCpuBudget, nativeMemoryBudget)));
        return new StartupHardwareProfile(
                processors, heapMiB, roadWorkers, coarseWorkers, structureWorkers, nativeWorkers);
    }
}
