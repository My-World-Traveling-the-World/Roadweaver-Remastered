/* 文件职责：按存储与路径串行化文件操作，临时锁随最后一个使用者退出而释放。 */
package net.shiroha233.roadweaver.planning.path;

import net.shiroha233.roadweaver.core.model.PlannedPathKey;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

final class PlannedPathIo {
    private record Key(PlannedPathStore store, PlannedPathKey path) {}
    private static final class Gate { int users; }
    private static final ConcurrentHashMap<Key, Gate> GATES = new ConcurrentHashMap<>();

    @FunctionalInterface
    interface Operation<T> { T run() throws IOException; }

    private PlannedPathIo() {}

    /** 映射锁只管理使用计数，等待与实际IO均在独立的路径锁上完成。 */
    static <T> T locked(PlannedPathStore store, PlannedPathKey path, Operation<T> operation) throws IOException {
        var key = new Key(store, path);
        var gate = GATES.compute(key, (ignored, current) -> {
            var selected = current == null ? new Gate() : current;
            selected.users++;
            return selected;
        });
        try {
            synchronized (gate) { return operation.run(); }
        } finally {
            GATES.computeIfPresent(key, (ignored, current) -> --current.users == 0 ? null : current);
        }
    }
}
