/* 文件职责：手绘路线的施工进度。 */
package net.shiroha233.roadweaver.route;

import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import org.jetbrains.annotations.Nullable;

/**
 * 手绘路线的**施工进度统计**。
 *
 * <h2>为什么需要它</h2>
 * 提交施工时路线进入 {@link RouteStatus#READY}，但**之后没人再更新状态** ——
 * 玩家会看到「已提交 N 段」然后就没了，不知道建到哪、建完没有。
 *
 * <p>而施工的进度其实**已经存在**于每条 {@link StructureConnection} 的
 * {@link ConnectionStatus} 里（现有管线在维护它）。所以这里不新增状态存储，
 * 而是**实时从连接状态汇总**出来 —— 好处是不会与现有状态机不同步。</p>
 *
 * <h2>为什么不做成「写回路线状态」</h2>
 * 如果能实时汇总，就不需要把 DONE/BUILDING 写进存档。
 * 写回反而有两个坑：① 每次刷新都要写盘；② 汇总值与存档值可能不一致。
 * 汇总是无状态、无副作用的，更稳。
 */
public final class RouteBuildProgress {

    private RouteBuildProgress() {
    }

    /**
     * 一条路线的施工进度快照。
     *
     * @param total      提交的连接总数
     * @param planned    还在排队
     * @param generating 正在建
     * @param completed  已建成
     * @param failed     失败
     * @param removed    已被判为冗余而移除（两端已被别的路连通）
     */
    public record Snapshot(int total, int planned, int generating,
                           int completed, int failed, int removed) {

        public static final Snapshot EMPTY = new Snapshot(0, 0, 0, 0, 0, 0);

        /** 还在管线里的（含排队与施工中）。 */
        public int active() {
            return planned + generating;
        }

        /** 是否全部有结论（成功/失败/冗余移除）。 */
        public boolean isSettled() {
            return total > 0 && active() == 0;
        }

        /** 是否全部建成（其余被判冗余也算成功：路已经存在了）。 */
        public boolean isDone() {
            return isSettled() && failed == 0;
        }

        /** 进度文本，给 HUD / 界面显示。 */
        public String describe() {
            if (total == 0) {
                return "尚未提交施工";
            }
            if (!isSettled()) {
                return "施工中 " + (completed + removed) + "/" + total
                        + "（排队 " + planned + "，在建 " + generating + "）";
            }
            if (failed == 0) {
                return "✔ 已完成 " + total + " 段";
            }
            if (completed + removed == 0) {
                return "✘ 全部失败（" + failed + " 段）";
            }
            return "⚠ 完成 " + (completed + removed) + " 段，失败 " + failed + " 段";
        }

        /** 0.0 ~ 1.0 的完成比例（含冗余移除，因为那也是"不用建了"）。 */
        public float ratio() {
            if (total == 0) {
                return 0.0F;
            }
            return Math.min(1.0F, (completed + removed + failed) / (float) total);
        }
    }

    /** 暂停调度时队列可能为空，仍按已登记且在排队或施工的连接判断手绘优先级。 */
    public static int countActivePlayerRouteConnections(ServerLevel level) {
        if (level == null) {
            return 0;
        }
        try {
            if (!RouteBuildRegistry.hasRegisteredConnections(level)) return 0;
            var active = WorldDataProvider.getInstance().connectionSnapshot(level).active();
            if (active.isEmpty()) return 0;
            return countActivePlayerRouteConnections(active,
                    connection -> RouteBuildRegistry.isPlayerRoute(level, connection));
        } catch (RuntimeException | LinkageError failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            return 0;
        }
    }

    /** 与世界入口共用计数，登记来源由调用方提供，暂停和派发队列不参与判定。 */
    static int countActivePlayerRouteConnections(java.util.List<StructureConnection> connections,
            java.util.function.Predicate<StructureConnection> isPlayerRoute) {
        if (connections == null) return 0;
        int count = 0;
        for (StructureConnection connection : connections) {
            if (connection != null && (connection.status() == ConnectionStatus.PLANNED
                    || connection.status() == ConnectionStatus.GENERATING) && isPlayerRoute.test(connection)) count++;
        }
        return count;
    }

    /**
     * 汇总一条路线的施工进度。
     *
     * <p>数据源是「当前所有连接 + 连接→路线登记表」。已完成的连接可能已被
     * 归档到别处而不再出现在 pending 列表里，所以 {@code removed} 里也统计
     * 「登记过但当前不在列表里」的那些（说明它们已结算或已归档）。</p>
     */
    public static Snapshot snapshot(ServerLevel level, @Nullable UUID routeId) {
        if (level == null || routeId == null) {
            return Snapshot.EMPTY;
        }
        int planned = 0, generating = 0, completed = 0, failed = 0;
        int registered = 0;

        for (var c : WorldDataProvider.getInstance().connectionSnapshot(level).all()) {
            RouteBuildRegistry.Entry e = RouteBuildRegistry.lookup(level, c);
            if (e == null || !routeId.equals(e.routeId())) continue;
            registered++;
            switch (c.status()) {
                case PLANNED -> planned++;
                case GENERATING -> generating++;
                case COMPLETED -> completed++;
                case FAILED -> failed++;
                case PROTECTED_GAP, FILTERED -> completed++;   // 有结论，不再重试
            }
        }

        // 登记过但已不在列表里的：说明被 reconcile 判为冗余（两端已连通）
        // 或已归档 —— 两种情况都算「不用再建」。
        int totalRegistered = RouteBuildRegistry.countForRoute(level, routeId);
        int removed = Math.max(0, totalRegistered - registered);

        return new Snapshot(totalRegistered, planned, generating, completed, failed, removed);
    }

    /**
     * 便捷：直接给会话里当前路线的进度。
     *
     * <h2>这个便捷方法**已删除**</h2>
     * 它原先 import 了客户端类 {@code RouteEditorSession}（内含 {@code Minecraft}）——
     * 而本类位于 {@code route} 包、被服务端路径引用。一旦有人从服务端调用它，
     * 就是 {@code NoClassDefFoundError}。
     *
     * <p>现在把「取当前路线」这一步交回**调用方**（它本来就在客户端侧，
     * 例如 {@code RouteMapRenderer}），本类只保留纯粹的
     * {@link #snapshot(ServerLevel, UUID)} / {@link #cachedSnapshot(ServerLevel, UUID)}
     * —— 服务端与客户端都能安全调，不再有任何客户端类依赖。</p>
     *
     * <p>调用方写法：</p>
     * <pre>
     *   var session = RouteEditorSession.get();
     *   var r = session.current();
     *   var level = session.serverLevelOrNull();
     *   var progress = (r == null || level == null)
     *       ? RouteBuildProgress.Snapshot.EMPTY
     *       : RouteBuildProgress.cachedSnapshot(level, r.id());
     * </pre>
     */

    // 逐帧绘制时复用半秒内的进度，避免反复汇总整张连接表。
    private static final long CACHE_TTL_MS = 500L;

    private static volatile Snapshot cache = Snapshot.EMPTY;
    private static volatile UUID cacheRouteId;
    /**
     * 缓存必须**按 level 键控**。
     *
     * <p>原先只按 routeId + 时间键控，而不同维度的 routeId 理论上是不同 UUID，
     * 所以实际很难撞上 —— 但「500ms 内切世界且 routeId 相同」（例如同一个
     * 存档在两个维度间来回切，而路线对象被复用）会让 HUD 显示错误进度。
     * 加上 level 引用比较是零成本的正确性保证。</p>
     */
    private static volatile ServerLevel cacheLevel;
    private static volatile long cacheAtMs;

    /** 带时间窗缓存的进度汇总（HUD 每帧调用走这里）。 */
    public static Snapshot cachedSnapshot(ServerLevel level, @Nullable UUID routeId) {
        long now = System.currentTimeMillis();
        if (routeId != null && routeId.equals(cacheRouteId) && cacheLevel == level
                && now - cacheAtMs < CACHE_TTL_MS) {
            return cache;
        }
        Snapshot fresh = snapshot(level, routeId);
        cache = fresh;
        cacheRouteId = routeId;
        cacheLevel = level;
        cacheAtMs = now;
        return fresh;
    }

    /** 手动失效缓存（提交施工后立刻刷新用）。 */
    public static void invalidateCache() {
        cacheAtMs = 0L;
        cacheRouteId = null;
        cacheLevel = null;
    }
}
