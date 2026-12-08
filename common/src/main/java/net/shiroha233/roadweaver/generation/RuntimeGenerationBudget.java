/* 文件职责：为普通和闲时道路任务共同核算在途额度，每次取得的许可只归还一次。 */
package net.shiroha233.roadweaver.generation;

/** 生命周期重置时替换预算实例，迟到任务继续向其原预算归还许可。 */
final class RuntimeGenerationBudget {
    private int inFlight;

    /** 配额按本次调度传入，调高或调低上限均保留真实在途数。 */
    synchronized Permit tryAcquire(int limit) {
        if (inFlight >= limit) return null;
        inFlight++;
        return new Permit();
    }

    final class Permit implements AutoCloseable {
        private boolean released;

        /** 取消和工作线程收尾可以并发，只有首次归还影响原预算。 */
        @Override
        public void close() {
            synchronized (RuntimeGenerationBudget.this) {
                if (released) return;
                released = true;
                inFlight--;
            }
        }
    }
}
