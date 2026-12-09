/* 文件职责：持有客户端跨界面的手绘草稿、撤销栈与异步保存状态。 */
package net.shiroha233.roadweaver.client.route.editor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.RouteStatus;
import net.shiroha233.roadweaver.route.RouteStorage;
import net.shiroha233.roadweaver.route.RouteUndoStack;
import org.jetbrains.annotations.Nullable;

/**
 * 客户端会话持有草稿、当前选择和地图撤销栈，界面重建后继续使用同一份编辑状态。
 * 服务端施工接收不可变快照，保存任务只写文件，完成回调返回客户端线程更新状态。
 * 世界会话号隔离迟到保存结果，路线修订号决定保存后是否清除脏标记或继续排队。
 */
public final class RouteEditorSession {

    private static final RouteEditorSession INSTANCE = new RouteEditorSession();

    /** 客户端持有路线与编辑状态，服务端只接收不可变的提交快照。 */
    private final Map<UUID, PlayerRoute> routes = new java.util.concurrent.ConcurrentHashMap<>();

    /** 跨地图界面保留的撤销栈，与世界内编辑器的撤销记录分别管理。 */
    private final RouteUndoStack mapUndo = new RouteUndoStack();

    public RouteUndoStack mapUndoStack() {
        return mapUndo;
    }

    /** 当前编辑的路线标识，空值表示未选择。 */
    @Nullable
    private volatile UUID editingId;

    /** 当前工具条选中的类型（跨界面保留，符合「上次选的」直觉）。 */
    private net.shiroha233.roadweaver.route.RouteKind currentKind =
            net.shiroha233.roadweaver.route.RouteKind.ROAD;

    private volatile boolean active;

    /** 跨界面保留的控制点下标，-1表示未选择。 */
    private volatile int selectedPointIndex = -1;

    private RouteEditorSession() {
    }

    public static RouteEditorSession get() {
        return INSTANCE;
    }

    // ─────────────────── 编辑模式 ───────────────────

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean value) {
        this.active = value;
    }

    // ─────────────────── 当前路线 ───────────────────

    /**
     * 取当前正在编辑的路线；没有则新建一条草稿。
     *
     * <p>新建后**立即进 routes 表**，这样即使玩家马上关界面，
     * 这条空路线也在会话里，不会每次进地图都换一个 UUID。</p>
     */
    public PlayerRoute currentOrCreate() {
        if (editingId != null) {
            PlayerRoute r = routes.get(editingId);
            if (r != null) {
                return r;
            }
        }
        PlayerRoute created = PlayerRoute.create("路线 " + (routes.size() + 1));
        routes.put(created.id(), created);
        editingId = created.id();
        return created;
    }

    @Nullable
    public PlayerRoute current() {
        return editingId == null ? null : routes.get(editingId);
    }

    /**
     * 替换当前路线（编辑操作后用）。
     *
     * <p>这是**所有编辑操作的唯一汇聚点**（放点/删点/挪位/改高/改类型都走它），
     * 所以自动保存的脏标记也在这里打 —— 保证任何编辑都会被自动保存覆盖。</p>
     */
    public void update(PlayerRoute route) {
        if (route == null) {
            return;
        }
        routes.put(route.id(), route);
        editingId = route.id();
        markDirty();
        bumpRevision();
    }

    public void setEditing(UUID id) {
        this.editingId = id;
    }

    @Nullable
    public UUID editingId() {
        return editingId;
    }

    // ─────────────────── 全部路线 ───────────────────

    public List<PlayerRoute> allRoutes() {
        return new ArrayList<>(routes.values());
    }

    /**
     * **未施工**的路线（{@link net.shiroha233.roadweaver.route.RouteStatus#DRAFT}）。
     *
     * <p>用户要求：施工完成的路线不再预览显示，只保留还没施工的；
     * 多条未施工的要同时显示（各用不同颜色）。渲染侧只画这些。</p>
     *
     * <p>按创建时间升序 —— 保证配色分配稳定（不会每帧换色）。</p>
     *
     * <h2>★ 审计 R3-P3-6：结果按「路线表版本号」缓存</h2>
     * 本方法由渲染线程**每帧**调用，而原实现每帧都 new ArrayList +
     * new Comparator + 排序。路线数量是个位数、且绝大多数帧内没有变化，
     * 所以缓存到「有编辑发生时」即可 —— 用一个单调递增的 revision 判断，
     * 比逐条比较路线对象更便宜。</p>
     */
    public List<PlayerRoute> pendingRoutes() {
        long rev = routesRevision.get();
        List<PlayerRoute> cached = pendingCache;
        if (cached != null && pendingCacheRevision == rev) {
            return cached;
        }
        List<PlayerRoute> out = new ArrayList<>();
        for (PlayerRoute r : routes.values()) {
            if (r != null
                    && r.status() == net.shiroha233.roadweaver.route.RouteStatus.DRAFT
                    && !r.isEmpty()) {
                out.add(r);
            }
        }
        out.sort(java.util.Comparator.comparingLong(PlayerRoute::createdAtEpochMs));
        // 不可变快照：渲染线程拿到后不会被后续编辑改动
        List<PlayerRoute> snapshot = List.copyOf(out);
        pendingCache = snapshot;
        pendingCacheRevision = rev;
        return snapshot;
    }

    /** 路线表版本号：任何编辑操作都会 +1（见 {@link #bumpRevision()}）。 */
    private final java.util.concurrent.atomic.AtomicLong routesRevision = new java.util.concurrent.atomic.AtomicLong();
    private long worldSession;
    private boolean saving;
    private long queuedSaveRevision = -1L;
    private volatile List<PlayerRoute> pendingCache;
    private volatile long pendingCacheRevision = -1L;

    /** 标记路线表已变化，使缓存失效。 */
    private void bumpRevision() {
        routesRevision.incrementAndGet();
    }

    public int routeCount() {
        return routes.size();
    }

    public PlayerRoute byId(UUID id) {
        return routes.get(id);
    }

    /** 丢弃当前路线（重新画）。 */
    public void discardCurrent() {
        if (editingId != null) {
            routes.remove(editingId);
            editingId = routes.isEmpty() ? null : routes.keySet().iterator().next();
        }
        bumpRevision();
    }

    public void clearAll() {
        worldSession++;
        saving = false;
        queuedSaveRevision = -1L;
        routes.clear();
        editingId = null;
        active = false;
        selectedPointIndex = -1;
        // ★ 审计 R3-P3-8：跨世界切换必须连撤销栈一起清。
        // 否则「编辑模式中退出世界 → 进另一世界」后按 Z，
        // 旧世界的快照会被 pop 出来，把旧世界的路线复活到新世界。
        mapUndo.clear();
        submitCounts.clear();
        lastSubmitted = null;
        pendingSubmitResult = NOT_READY;
        lastMoveUndoAtMs = 0;
        dirty = false;
        saveFailed = false;
        lastAutoSaveAtMs = 0;
        bumpRevision();
    }

    // 路线生命周期由工具栏、地图和提交回调调用。

    /**
     * 施工成功后：把编辑对象切到一条**新的空路线**（用户 2026-09-25 要求）。
     *
     * <h2>为什么不是「删掉刚提交的那条」</h2>
     * 已提交（READY）的路线必须**留在 {@code routes} 表里** —— 重进世界时
     * {@code ClientInit} 会调 {@code RouteBuildService.rebuildRegistryFromStorage}
     * 从它重建「连接 → 路线」登记表与 {@code PlannedPathCache}（桥隧语义、覆盖高度
     * 都依赖它）。真删掉的话，重进世界后就找不回来了。
     *
     * <h2>那"清除"体现在哪</h2>
     * <ul>
     *   <li>编辑对象换成新建的空路线 ⇒ 画布上立刻没有线了，可以直接画下一条</li>
     *   <li>READY 路线本来就不参与世界内渲染（{@code pendingRoutes} 只收 DRAFT）</li>
     *   <li>施工进度仍能在 HUD 上看到（按 routeId 汇总连接状态）</li>
     * </ul>
     *
     * <p>由客户端提交结算回调调用，撤销栈与界面输入共用客户端线程。</p>
     */
    private void autoSwitchToNewRouteAfterSubmit() {
        PlayerRoute created = PlayerRoute.create("路线 " + (routes.size() + 1));
        routes.put(created.id(), created);
        editingId = created.id();
        selectedPointIndex = -1;
        // 撤销栈必须清 —— 否则在新空路线上按 Ctrl+Z，会把刚提交那条的快照
        // pop 出来（它的 id 与新路线不同，update() 会把它塞回表并改回编辑对象），
        // 表现为"刚施工完的线又冒出来了"。
        mapUndo.clear();
        markDirty();
        bumpRevision();
    }

    /**
     * **仅测试用**：从测试代码驱动「施工成功后自动切换编辑对象」这一行为。
     *
     * <p>真实的触发点是 {@code submitForBuild} 投递到服务端线程的 lambda，
     * 而那个 lambda 需要 {@code ServerLevel}（跑不了单元测试）。
     * 这里把同一段逻辑暴露出来，让回归测试能钉住「READY 留下、编辑对象换新」。</p>
     */
    public void autoSwitchAfterSubmitForTest() {
        autoSwitchToNewRouteAfterSubmit();
    }

    /**
     * 新建一条空路线并切换为编辑对象（★ R3-P2-8）。
     *
     * @return 新路线
     */
    public PlayerRoute createNew() {
        PlayerRoute created = PlayerRoute.create("路线 " + (routes.size() + 1));
        routes.put(created.id(), created);
        editingId = created.id();
        selectedPointIndex = -1;
        markDirty();
        bumpRevision();
        return created;
    }

    /**
     * 删除指定路线（★ R3-P2-8）。
     *
     * <p>若这条路线已经提交过施工，调用方应同时调
     * {@code RouteBuildService.cancel(level, route)} 撤掉还没开工的连接 ——
     * 那需要 ServerLevel，所以放在 {@link #deleteRoute(Minecraft, UUID)} 里统一做。</p>
     *
     * @return 是否确实删掉了一条
     */
    public boolean deleteRoute(UUID id) {
        if (id == null || routes.remove(id) == null) {
            return false;
        }
        if (id.equals(editingId)) {
            // ★ R3-P3-7：不再用迭代器取「随便一条」，取创建时间最新的
            editingId = null;
            long newest = Long.MIN_VALUE;
            for (PlayerRoute r : routes.values()) {
                if (r != null && r.createdAtEpochMs() > newest) {
                    newest = r.createdAtEpochMs();
                    editingId = r.id();
                }
            }
        }
        selectedPointIndex = -1;
        markDirty();
        bumpRevision();
        return true;
    }

    /**
     * 删除路线并**连带撤掉尚未开工的施工连接**（★ R3-P2-8）。
     *
     * <p>只移除还没开始施工的连接 —— 已经建了一半的不能凭空撤掉
     * （{@code RouteBuildService.cancel} 内部就是这么做的）。</p>
     *
     * @return 是否确实删掉了路线
     */
    public boolean deleteRoute(Minecraft mc, UUID id) {
        PlayerRoute target = id == null ? null : routes.get(id);
        if (target == null) {
            return false;
        }
        // 先撤施工（需要服务端 level），再删本地
        ServerLevel level = resolveServerLevel(mc);
        if (level != null && target.status() != RouteStatus.DRAFT) {
            // ★ 2026-09-26 修 WorkBuddy R-3：**必须投递到服务端线程**。
            //
            // 原先直接在**客户端渲染线程**调 RouteBuildService.cancel() ——
            // 它内部对 WorldDataProvider 的连接表做「读 → 改 → 写」，
            // 而服务端线程同时在 RoadGenerationService.tick 里改同一份表。
            // 这是典型的丢更新竞争（与 submitForBuild 已修复的那类完全同类，
            // 当时漏了这条路径）。
            //
            // 修法与 submitForBuild 一致：拿到 level 后 server.execute，
            // 在服务端线程里做服务端状态变更。
            final ServerLevel levelRef = level;
            final PlayerRoute targetRef = target;
            var server = level.getServer();
            if (server != null) {
                server.execute(() -> {
                    try {
                        net.shiroha233.roadweaver.route.RouteBuildService
                                .cancel(levelRef, targetRef);
                        net.shiroha233.roadweaver.route.RouteBuildRegistry
                                .removeRoute(levelRef, targetRef.id());
                    } catch (RuntimeException | LinkageError e) {
                        // 撤销失败不阻止本地删除（玩家意图是删掉它，残留连接由 reconcile 处理）
                    }
                });
            }
        }
        boolean ok = deleteRoute(id);
        if (ok && level != null) {
            // saveAll 写的就是「删掉之后」的完整集合，不需要再单独 remove
            // （RouteStorage.remove 会再 loadAll 一次，是多余的往返）。
            saveToWorld(mc);
            net.shiroha233.roadweaver.route.RouteBuildProgress.invalidateCache();
        }
        return ok;
    }

    /**
     * 把当前路线退回 DRAFT 重新编辑（★ R3-P2-8 / R3-P1-2 配套）。
     *
     * <p>提交施工后路线进入 READY，原先**没有任何退回入口** ——
     * 玩家改不了也删不掉。现在工具栏 / HUD 可以调这个把它放回编辑态。
     * （已入队的施工连接不受影响，仍由现有管线按原路径施工。）</p>
     *
     * @return 是否确实改成了 DRAFT
     */
    public boolean reopenForEdit() {
        PlayerRoute r = current();
        if (r == null || r.status() == RouteStatus.DRAFT) {
            return false;
        }
        update(r.withStatus(RouteStatus.DRAFT));
        // ★ R3-P2-9：退回编辑后选中项清掉，避免指向已不存在的点
        selectedPointIndex = -1;
        return true;
    }

    // ─────────────────── ★ UX-6 / UX-10：提交追踪 ───────────────────

    /**
     * **最近提交的路线摘要**（★ UX-10，用户 2026-09-25）。
     *
     * <h2>为什么需要</h2>
     * 0.8.388 起「施工成功后画布自动清空」（切到新空路线）——
     * 这解决"还得手动点删除"，但带来新问题：**画布空了，玩家找不到刚提交的那条路**。
     * 所以这里记住最近一次提交的信息，在 HUD 上显示，让
     * 「画布清空」不等于「路线消失」。
     */
    public record LastSubmitted(String name, int points, int segments, long atEpochMs) {
    }

    private volatile LastSubmitted lastSubmitted;

    /** 记录最近一次成功提交（由 submitForBuild 的 lambda 调用）。 */
    public void noteSubmitted(PlayerRoute route, int added) {
        if (route == null) {
            return;
        }
        lastSubmitted = new LastSubmitted(
                route.name() == null ? "" : route.name(),
                route.pointCount(),
                added,
                System.currentTimeMillis());
    }

    /** 最近提交的摘要（没有则返回 null）。 */
    @Nullable
    public LastSubmitted lastSubmitted() {
        return lastSubmitted;
    }

    /**
     * 某条路线的**提交次数**（★ UX-6：重新编辑后显示"第几次提交"）。
     *
     * <p>背景：{@code reopenForEdit()} 只改状态、**UUID 不变**，
     * 玩家反复「施工 → 重新编辑 → 改 → 再提交」时 UI 看不出这是第几轮。
     * 这里按 routeId 累计（进程内，不持久化）。</p>
     */
    private final Map<UUID, Integer> submitCounts = new java.util.concurrent.ConcurrentHashMap<>();

    /** 记一次提交并返回累计次数（从 1 开始）。 */
    public int noteSubmit(PlayerRoute route) {
        if (route == null || route.id() == null) {
            return 0;
        }
        return submitCounts.merge(route.id(), 1, Integer::sum);
    }

    /** 该路线已提交过几次（0 = 还没提交过）。 */
    public int submitCount(PlayerRoute route) {
        if (route == null || route.id() == null) {
            return 0;
        }
        Integer n = submitCounts.get(route.id());
        return n == null ? 0 : n;
    }

    // ─────────────────── 选中（跨界面共享）───────────────────

    public int selectedPointIndex() {
        return selectedPointIndex;
    }

    public void setSelectedPointIndex(int index) {
        this.selectedPointIndex = index;
    }

    public void clearSelection() {
        this.selectedPointIndex = -1;
    }

    // ─────────────────── 路线变更（两个界面共用）───────────────────
    //
    // 这些操作放在会话层而不是各界面里，因为地图界面和世界内编辑器
    // 都要改同一条路线。放两处会出现「改完不同步」的 bug。

    /** 拖动挪点（只改 XZ，保持 Y）。 */
    public void movePointXZ(int index, int x, int z) {
        PlayerRoute r = current();
        if (r == null || index < 0 || index >= r.pointCount()) {
            return;
        }
        // ★ 审计 R3-P2-12：x/z 必须钳到世界边界（原先只钳 Y）
        update(r.replacePoint(index, r.point(index).withXZ(clampXZ(x), clampXZ(z))));
    }

    /**
     * 挪点 —— 带撤销记录（时间窗分组）。
     *
     * <p>世界内按住方向键挪位是**没有结束事件的连续操作**，
     * 用时间窗把连按归为一次撤销点，避免一次挪位塞满撤销栈。</p>
     */
    public void movePointXZUndoable(int index, int x, int z, RouteUndoStack undo) {
        PlayerRoute r = current();
        if (r == null || index < 0 || index >= r.pointCount()) {
            return;
        }
        if (undo != null) {
            long now = System.currentTimeMillis();
            if (now - lastMoveUndoAtMs >= 600L) {
                undo.record(r);
                lastMoveUndoAtMs = now;
            }
        }
        // ★ 审计 R3-P2-12：x/z 钳到世界边界
        update(r.replacePoint(index, r.point(index).withXZ(clampXZ(x), clampXZ(z))));
    }

    private volatile long lastMoveUndoAtMs;

    /**
     * 结束当前的挪位撤销时间窗（松开 Ctrl 时调用）。
     *
     * <p>把时间窗推到「很久以前」，使下一次挪点必然重新记录撤销点 ——
     * 这样「按住 Ctrl 调一次 → 松开 → 再按住 Ctrl 调一次」是**两个**
     * 可独立撤销的手势，而不是被合并成一个。</p>
     */
    public void endMoveUndoWindow() {
        lastMoveUndoAtMs = 0L;
    }

    /**
     * 改高度。
     *
     * <h2>★ 审计 P2-11：必须钳制到世界高度范围</h2>
     * 滚轮是**每帧可触发**的（按住/连滚），加 Shift 还有 ×8 加速 ——
     * 不钳制的话能把 Y 滚到 ±2000+。注入后 {@code targetY} 越界，
     * 施工时要么静默失败，要么在世界上下限附近做无意义的大工程。
     *
     * <p>范围取主世界的建造高度限制（手绘路线本来就只支持主世界，
     * 见 {@code RouteBuildService.submit} 的维度检查）。</p>
     */
    public void setPointY(int index, int y) {
        PlayerRoute r = current();
        if (r == null || index < 0 || index >= r.pointCount()) {
            return;
        }
        update(r.replacePoint(index, r.point(index).withY(clampY(y))));
    }

    /** 世界高度下限（主世界）。 */
    private static final int Y_MIN = -64;
    /** 世界高度上限（主世界）。 */
    private static final int Y_MAX = 320;

    /**
     * 水平坐标的绝对值上限（★ 审计 R3-P2-12）。
     *
     * <p>原实现**只钳 Y**，x/z 没有任何边界检查。玩家用方向键把点推出
     * 世界边界（±30,000,000）后，地形采样与施工都会按越界坐标走 ——
     * 轻则采样失败、重则让区块生成器做无意义的巨大工程。
     * 取原版的世界边界值。</p>
     */
    public static final int XZ_LIMIT = 29_999_984;

    /** 把坐标钳制到世界边界内（★ 审计 R3-P2-12）。 */
    public static int clampXZ(int v) {
        return Math.max(-XZ_LIMIT, Math.min(XZ_LIMIT, v));
    }

    /** 把高度钳制到合法范围。 */
    public static int clampY(int y) {
        return Math.max(Y_MIN, Math.min(Y_MAX, y));
    }

    /** 改某一段的类型。 */
    public void setSegmentKind(int index, net.shiroha233.roadweaver.route.RouteKind kind) {
        PlayerRoute r = current();
        if (r == null || index < 0 || index >= r.pointCount()) {
            return;
        }
        update(r.withSegmentKind(index, kind));
    }

    /** 删除某个控制点。 */
    public void removePoint(int index) {
        PlayerRoute r = current();
        if (r == null || index < 0 || index >= r.pointCount()) {
            return;
        }
        update(r.removePoint(index));
    }

    /** 在第 index 个点之后插入一个点。 */
    public int insertPointAfter(int index, net.minecraft.core.BlockPos pos) {
        PlayerRoute r = current();
        if (r == null) {
            return -1;
        }
        PlayerRoute next = r.insertAfter(index, pos);
        update(next);
        return Math.min(index + 1, next.pointCount() - 1);
    }

    // ─────────────────── 工具条 ───────────────────

    public net.shiroha233.roadweaver.route.RouteKind currentKind() {
        return currentKind;
    }

    public void setCurrentKind(net.shiroha233.roadweaver.route.RouteKind kind) {
        if (kind != null) {
            this.currentKind = kind;
        }
    }

    public void cycleKind() {
        this.currentKind = this.currentKind.next();
    }

    // ─────────────────── 落盘 / 读盘 ───────────────────

    /**
     * 提交当前路线进入施工（玩家点「确定」）。
     *
     * <h2>★ 线程安全：必须切到服务端线程执行</h2>
     * 本方法由**客户端渲染/输入线程**调用（点按钮、按 Enter 都在那一侧），
     * 但它要改的是服务端数据（{@code WorldDataProvider.setStructureConnections}
     * 会写文件）。虽然那个方法带 {@code synchronized}，但
     * {@code RoadGenerationService.tick()} 也在服务端线程读写同一份状态，
     * 跨线程直接改会与 tick 的「读-改-写」序列竞争（可能丢掉刚加进的连接）。
     *
     * <p>所以这里用 {@code server.execute(...)} 把真正的工作投递到服务端主线程，
     * 与 {@code tick} 串行执行。单人游戏下这是同一个进程内的集成服务器，
     * 延迟只有 1 tick，玩家感知不到。</p>
     *
     * @return 实际加入施工的连接数；-1 表示当前环境不支持（多人或投递失败）
     */
    public int submitForBuild(Minecraft mc) {
        PlayerRoute route = current();
        if (route == null || !route.isDrawable()) {
            return 0;
        }
        ServerLevel level = resolveServerLevel(mc);
        if (level == null) {
            return -1;
        }
        var server = level.getServer();
        if (server == null) {
            return -1;
        }
        try {
            final PlayerRoute target = route;
            final ServerLevel resolvedLevel = level;
            // 服务端只提交施工，编辑状态及撤销栈统一在客户端线程结算。
            server.execute(() -> {
                int added;
                try {
                    added = net.shiroha233.roadweaver.route.RouteBuildService.submit(resolvedLevel, target);
                    net.shiroha233.roadweaver.route.RouteBuildProgress.invalidateCache();
                } catch (RuntimeException failure) {
                    net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
                    org.slf4j.LoggerFactory.getLogger("roadweaver").warn("手绘路线提交失败 route={}", target.id(), failure);
                    added = -1;
                }
                int result = added;
                mc.execute(() -> {
                    if (resolveServerLevel(mc) != resolvedLevel) return;
                    finishSubmission(resolvedLevel, target, result);
                });
            });
            // 乐观返回预估段数（真实值稍后由 consumeSubmitResult 取）
            return estimateSegmentCount(target);
        } catch (RuntimeException | LinkageError e) {
            return -1;
        }
    }

    /** 在原世界的客户端线程结算施工结果，成功后保留READY路线并清空新路线的撤销栈。 */
    private void finishSubmission(ServerLevel level, PlayerRoute target, int added) {
        if (added > 0) {
            noteSubmit(target);
            noteSubmitted(target, added);
            routes.put(target.id(), target.withStatus(RouteStatus.READY));
            if (target.id().equals(editingId)) autoSwitchToNewRouteAfterSubmit();
            markDirty();
            bumpRevision();
            saveToWorld(Minecraft.getInstance());
        }
        pendingSubmitResult = added;
    }
    /** 预估能拆出几段（仅用于即时反馈；真实值以服务端结果为准）。 */
    private static int estimateSegmentCount(PlayerRoute route) {
        int n = 0;
        for (int i = 0; i + 1 < route.pointCount(); i++) {
            if (!route.point(i).pos().equals(route.point(i + 1).pos())) {
                n++;
            }
        }
        return n;
    }

    /**
     * 服务端线程算完的真实结果。
     *
     * <p>★ 2026-09-26 修 WorkBuddy R-9：原先用 {@code -1} 同时表示
     * 「还没算完」与「提交抛异常」，两者不可区分 ⇒ 消费者拿到 -1 时
     * 无法判断该"继续等"还是"报失败"，异常会被静默。
     * 现在用 {@link #NOT_READY}（{@code Integer.MIN_VALUE}）表示"还没算完"，
     * 与业务值彻底分开 —— 与 {@code RouteWorldEditor.lastSubmitResult()}
     * 的约定一致。</p>
     *
     * <p>volatile：跨线程读取。</p>
     */
    private volatile int pendingSubmitResult = NOT_READY;

    /** "服务端还没算完"哨兵值（与业务结果 -1/0/N 区分开）。 */
    private static final int NOT_READY = Integer.MIN_VALUE;

    /**
     * 服务端线程算完后的真实结果；**没有新结果时返回 {@link #NOT_READY}**。
     *
     * <p>读取即消费（清空），避免同一条结果被界面反复显示。</p>
     *
     * <p>返回值区分等待、失败、空提交和成功提交段数。</p>
     * <pre>
     *   NOT_READY (Integer.MIN_VALUE)  还没算完 → 继续等，别当成失败
     *   -1                             提交时抛异常 → 明确的失败
     *   0                              没有可施工的分段
     *   N &gt; 0                          成功提交了 N 段
     * </pre>
     */
    public int consumeSubmitResult() {
        int v = pendingSubmitResult;
        pendingSubmitResult = NOT_READY;
        return v;
    }

    /** 进入单人世界时先清理旧会话，再载入当前存档，缺少本地世界时保留空会话。 */
    public void loadFromWorld(Minecraft mc) {
        ServerLevel level = resolveServerLevel(mc);
        // 进入任何世界都先清理上一会话，避免跨档显示草稿。
        clearAll();
        if (level == null) {
            // 多人：手绘路线需要走网络同步，属于后续工作。
            // 明确禁用编辑（而不是让玩家对着"能画但不保存"发呆）。
            return;
        }
        try {
            Map<UUID, PlayerRoute> loaded = RouteStorage.loadAll(level);
            // 客户端线程载入清空后的会话，默认选择创建时间最新的路线。
            PlayerRoute newest = null;
            for (PlayerRoute r : loaded.values()) {
                if (r != null && r.id() != null) {
                    routes.put(r.id(), r);
                    if (newest == null || r.createdAtEpochMs() > newest.createdAtEpochMs()) {
                        newest = r;
                    }
                }
            }
            editingId = newest == null ? null : newest.id();
            bumpRevision();
        } catch (RuntimeException e) {
            // 读失败不影响当前编辑
        }
    }

    /** 没有单人服务端时禁用本地草稿编辑，由界面提示当前支持范围。 */
    public boolean isMultiplayerDisabled() {
        return resolveServerLevel(Minecraft.getInstance()) == null;
    }

    /** 排队保存最新快照，仅由当前世界会话及对应修订的成功回调清除脏标记。 */
    public void saveToWorld(Minecraft mc) {
        ServerLevel level = resolveServerLevel(mc);
        if (level == null) {
            return;
        }
        long revision = routesRevision.get();
        if (saving && queuedSaveRevision == revision) return;
        saving = true;
        queuedSaveRevision = revision;
        long session = worldSession;
        // 显式保存会把最新编辑排进写队列，退出世界无需等待旧快照的客户端回调。
        RouteStorage.saveAllAsync(level, routes).whenComplete((saved, failure) -> mc.execute(() -> {
            if (session != worldSession || queuedSaveRevision != revision) return;
            saving = false;
            saveFailed = failure != null || !Boolean.TRUE.equals(saved);
            if (!saveFailed) {
                lastAutoSaveAtMs = System.currentTimeMillis();
                if (routesRevision.get() == revision) dirty = false;
                else saveToWorld(mc);
            }
        }));
    }

    /** 最近一次异步保存失败时供界面提示，自动保存成功后清除。 */
    public boolean isSaveFailed() {
        return saveFailed;
    }

    private volatile boolean saveFailed;

    // 编辑动作置脏，按固定间隔保存，失败后继续保留待保存状态。

    /** 自动保存间隔。 */
    private static final long AUTOSAVE_INTERVAL_MS = 15_000L;

    private volatile boolean dirty;
    private volatile long lastAutoSaveAtMs;

    /** 标记有未保存改动（每次编辑后调用）。 */
    public void markDirty() {
        dirty = true;
    }

    public boolean isDirty() {
        return dirty;
    }

    /**
     * 每 tick 调用：到点了且确实有改动才自动落盘。
     *
     * <p>落盘走 {@code RouteStorage} 的原子写（先写 .tmp 再 ATOMIC_MOVE），
     * 所以中途崩也不会写出半个文件。</p>
     */
    public void tickAutoSave(Minecraft mc) {
        if (!dirty || saving) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastAutoSaveAtMs < AUTOSAVE_INTERVAL_MS) {
            return;
        }
        saveToWorld(mc);
    }

    /** 取当前服务端 level（拿不到返回 null）——供施工进度统计等使用。 */
    @Nullable
    public ServerLevel serverLevelOrNull() {
        return resolveServerLevel(Minecraft.getInstance());
    }

    /**
     * 取用于手绘路线的服务端 level。
     *
     * <h2>★ 审计 P1-5：固定取主世界，不跟随当前维度</h2>
     * 原实现返回 {@code server.getLevel(mc.level.dimension())}（**当前**维度），
     * 而 {@code saveToWorld} 会把**整个 session 的 routes** 写进那个维度的
     * {@code routes.json}。但 {@code PlayerRoute} 没有维度字段 —— 于是：
     * <pre>
     *   在主世界画线 → 进下界 → 触发一次 autosave
     *     ⇒ 主世界路线的副本被写进 the_nether/routes.json（维度文件互相污染）
     * </pre>
     * 而且 RoadWeaver 的施工本来就**只处理主世界**（见 P1-6），
     * 所以手绘路线只可能在主世界有意义。这里固定返回 overworld 即可：
     * 既修掉跨维度污染，也顺带去掉了 P1-6 的僵尸连接来源。
     */
    @Nullable
    private static ServerLevel resolveServerLevel(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return null;
        }
        // 单人：直接用集成服务器的主世界 level（内置服务器由客户端进程托管）。
        // 多人：getSingleplayerServer() 返回 null，这里就跳过 ——
        // 手绘路线在多人下需要走网络同步，属于后续工作。
        try {
            var server = mc.getSingleplayerServer();
            if (server == null) {
                return null;
            }
            return server.overworld();
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }
}
