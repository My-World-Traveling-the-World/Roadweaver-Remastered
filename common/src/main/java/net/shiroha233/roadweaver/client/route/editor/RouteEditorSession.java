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
 * 世界会话号隔离迟到的施工与保存结果，路线修订号决定保存后是否清除脏标记或继续排队。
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

    /** 地图与世界编辑器共用的当前路线类型。 */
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

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean value) {
        this.active = value;
    }

    /** 缺少当前路线时，将空草稿放入会话以便跨界面沿用同一标识，首次编辑时再标记待保存。 */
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

    /** 按标识写入编辑后的路线并切换选中项，同时触发待保存标记和预览缓存失效。 */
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

    /** 返回会话中全部路线的列表副本，包含空草稿和已提交路线。 */
    public List<PlayerRoute> allRoutes() {
        return new ArrayList<>(routes.values());
    }

    /**
     * 预览只收集非空草稿，按创建时间升序排列。路线表修订号未变时复用不可变列表，
     * 让世界渲染和面板计数共享同一批草稿。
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
        List<PlayerRoute> snapshot = List.copyOf(out);
        pendingCache = snapshot;
        pendingCacheRevision = rev;
        return snapshot;
    }

    /** 预览缓存与异步保存共用的路线修订号，单纯切换选中项时保持原值。 */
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

    /** 仅从会话中丢弃当前路线并刷新预览，持久化删除使用 {@link #deleteRoute(Minecraft, UUID)}。 */
    public void discardCurrent() {
        if (editingId != null) {
            routes.remove(editingId);
            editingId = routes.isEmpty() ? null : routes.keySet().iterator().next();
        }
        bumpRevision();
    }

    /** 切换世界时作废旧施工和保存回调，服务端登记表由其生命周期入口清理。 */
    public void clearAll() {
        worldSession++;
        saving = false;
        queuedSaveRevision = -1L;
        routes.clear();
        editingId = null;
        active = false;
        selectedPointIndex = -1;
        // 防止撤销操作将旧世界的路线恢复到新会话。
        mapUndo.clear();
        submitCounts.clear();
        lastSubmitted = null;
        submissionSequence = 0;
        lastSuccessSequence = 0;
        submitFeedback = null;
        pendingSubmitResult = NOT_READY;
        lastMoveUndoAtMs = 0;
        dirty = false;
        saveFailed = false;
        lastAutoSaveAtMs = 0;
        bumpRevision();
    }

    /**
     * 服务端接纳分段后，客户端将当前编辑对象切到空草稿。
     * 已提交的路线保留在会话中，保存后可供重新进入世界时恢复施工登记与桥隧语义。
     */
    private void autoSwitchToNewRouteAfterSubmit() {
        PlayerRoute created = PlayerRoute.create("路线 " + (routes.size() + 1));
        routes.put(created.id(), created);
        editingId = created.id();
        selectedPointIndex = -1;
        // 新草稿的撤销操作不能恢复刚提交的路线。
        mapUndo.clear();
        markDirty();
        bumpRevision();
    }

    /** 测试入口只执行切换草稿的步骤，已提交路线的状态由提交回调设置。 */
    public void autoSwitchAfterSubmitForTest() {
        autoSwitchToNewRouteAfterSubmit();
    }

    /** 主动新建空草稿，切换编辑对象并标记待保存。 */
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
     * 从会话中移除指定路线并标记待保存。需要同步撤销待施工连接时调用
     * {@link #deleteRoute(Minecraft, UUID)}。
     * @return 路线存在且已从会话移除时为真
     */
    public boolean deleteRoute(UUID id) {
        if (id == null || routes.remove(id) == null) {
            return false;
        }
        if (id.equals(editingId)) {
            // 删除当前路线后，选中剩余路线中创建时间最新的一条。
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
     * 对已提交路线，向集成服务端投递撤销待施工连接和清理登记的任务。
     * 客户端随后删除本地记录，在有本地世界时排队保存。
     * @return 本地删除结果，返回时服务端任务和保存可能仍在排队
     */
    public boolean deleteRoute(Minecraft mc, UUID id) {
        PlayerRoute target = id == null ? null : routes.get(id);
        if (target == null) {
            return false;
        }
        ServerLevel level = resolveServerLevel(mc);
        if (level != null && target.status() != RouteStatus.DRAFT) {
            // 撤销与生成调度都会改写连接表，两者必须在服务端线程串行执行。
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
                        // 服务端清理失败时保留客户端的删除结果。
                    }
                });
            }
        }
        boolean ok = deleteRoute(id);
        if (ok && level != null) {
            // 保存删除后的完整快照即可覆盖原文件。
            saveToWorld(mc);
            net.shiroha233.roadweaver.route.RouteBuildProgress.invalidateCache();
        }
        return ok;
    }

    /**
     * 沿用路线标识，把当前路线退回草稿并清空选中点。已入队的施工连接由服务端继续管理。
     * @return 有当前路线且状态确实切换为草稿时为真
     */
    public boolean reopenForEdit() {
        PlayerRoute r = current();
        if (r == null || r.status() == RouteStatus.DRAFT) {
            return false;
        }
        update(r.withStatus(RouteStatus.DRAFT));
        selectedPointIndex = -1;
        return true;
    }

    /** 切换空草稿后供世界面板展示的最近提交摘要，段数取服务端实际接纳值。 */
    public record LastSubmitted(String name, int points, int segments, long atEpochMs) {
    }

    private volatile LastSubmitted lastSubmitted;

    /** 由客户端结算回调记录最近一次成功提交。 */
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

    /** 在本次世界会话内按路线标识累计成功提交次数，重新编辑沿用原计数。 */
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

    public int selectedPointIndex() {
        return selectedPointIndex;
    }

    public void setSelectedPointIndex(int index) {
        this.selectedPointIndex = index;
    }

    public void clearSelection() {
        this.selectedPointIndex = -1;
    }

    /** 在水平范围内移动控制点，保留高度。 */
    public void movePointXZ(int index, int x, int z) {
        PlayerRoute r = current();
        if (r == null || index < 0 || index >= r.pointCount()) {
            return;
        }
        update(r.replacePoint(index, r.point(index).withXZ(clampXZ(x), clampXZ(z))));
    }

    /** 持续按方向键移动时，每隔至少 600 毫秒向调用方提供的撤销栈记录一次移动前的路线。 */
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
        update(r.replacePoint(index, r.point(index).withXZ(clampXZ(x), clampXZ(z))));
    }

    private volatile long lastMoveUndoAtMs;

    /** 结束本次按键手势，让下一次移动单独记录撤销点。 */
    public void endMoveUndoWindow() {
        lastMoveUndoAtMs = 0L;
    }

    /** 按编辑器的固定输入范围调整控制点高度，实际可施工高度还需结合世界建造范围判断。 */
    public void setPointY(int index, int y) {
        PlayerRoute r = current();
        if (r == null || index < 0 || index >= r.pointCount()) {
            return;
        }
        update(r.replacePoint(index, r.point(index).withY(clampY(y))));
    }

    /** 编辑器允许输入的最低高度，含边界。 */
    private static final int Y_MIN = -64;
    /** 编辑器允许输入的最高高度，含边界。 */
    private static final int Y_MAX = 320;

    /** 编辑器水平坐标的绝对值上限，单位为格。 */
    public static final int XZ_LIMIT = 29_999_984;

    /** 限制单轴水平坐标。 */
    public static int clampXZ(int v) {
        return Math.max(-XZ_LIMIT, Math.min(XZ_LIMIT, v));
    }

    /** 将输入高度限制在编辑器允许的闭区间内。 */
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

    /** 施工回调按世界和点击顺序归属，路线快照保留提交时的控制点。 */
    record Submission(long world, long sequence, PlayerRoute route) {}

    /** 地图提示跨界面保留，等待回调和收到结果分别计时。 */
    record SubmitFeedback(int result, boolean unsupported, long startedAtNanos) {
        boolean pending() {
            return result == NOT_READY;
        }
    }

    private long submissionSequence;
    private long lastSuccessSequence;
    private SubmitFeedback submitFeedback;

    @Nullable
    SubmitFeedback submitFeedback() {
        if (submitFeedback == null || System.nanoTime() - submitFeedback.startedAtNanos() >= 6_000_000_000L) {
            return null;
        }
        return submitFeedback;
    }

    Submission beginSubmission(PlayerRoute route) {
        pendingSubmitResult = NOT_READY;
        submitFeedback = new SubmitFeedback(NOT_READY, false, System.nanoTime());
        return new Submission(worldSession, ++submissionSequence, route);
    }

    private int rejectSubmission(int result, boolean unsupported) {
        submitFeedback = new SubmitFeedback(result, unsupported, System.nanoTime());
        return result;
    }

    /**
     * 提交当前路线快照。服务端线程修改连接，回到客户端线程后只结算仍属于同一主世界的结果。
     * @return 缺少可绘制路线时为零，环境不支持或投递失败时为负一。
     *         投递成功时返回相邻点坐标不同的预估段数，实际接纳数可由 {@link #consumeSubmitResult()} 读取。
     */
    public int submitForBuild(Minecraft mc) {
        PlayerRoute route = current();
        Submission submission = beginSubmission(route);
        if (route == null || !route.isDrawable()) {
            return rejectSubmission(0, false);
        }
        ServerLevel level = resolveServerLevel(mc);
        if (level == null || level.getServer() == null) {
            return rejectSubmission(-1, true);
        }
        try {
            // 服务端只提交施工，编辑状态及撤销栈统一在客户端线程结算。
            level.getServer().execute(() -> {
                int added;
                try {
                    added = net.shiroha233.roadweaver.route.RouteBuildService.submit(level, route);
                    net.shiroha233.roadweaver.route.RouteBuildProgress.invalidateCache();
                } catch (RuntimeException failure) {
                    net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
                    org.slf4j.LoggerFactory.getLogger("roadweaver").warn("手绘路线提交失败 route={}", route.id(), failure);
                    added = -1;
                }
                int result = added;
                mc.execute(() -> {
                    if (resolveServerLevel(mc) == level) finishSubmission(mc, submission, result);
                });
            });
            return estimateSegmentCount(route);
        } catch (RuntimeException | LinkageError e) {
            return rejectSubmission(-1, false);
        }
    }

    /** 地图只显示最近一次点击的回执，较早提交成功的路线仍要逐条结算。 */
    void finishSubmission(Minecraft mc, Submission submission, int added) {
        if (submission.world() != worldSession) return;
        if (submission.sequence() == submissionSequence) {
            pendingSubmitResult = added;
            submitFeedback = new SubmitFeedback(added, false, System.nanoTime());
        }
        if (added <= 0) return;
        PlayerRoute target = submission.route();
        noteSubmit(target);
        if (submission.sequence() > lastSuccessSequence) {
            lastSuccessSequence = submission.sequence();
            noteSubmitted(target, added);
        }
        // 同一标识可以对应新草稿，迟到的回调只能更新提交时的原快照。
        if (routes.get(target.id()) != target) return;
        routes.put(target.id(), target.withStatus(RouteStatus.READY));
        if (target.id().equals(editingId)) autoSwitchToNewRouteAfterSubmit();
        markDirty();
        bumpRevision();
        saveToWorld(mc);
    }

    /** 相邻非重合段数只供同步调用者估算，地图等待服务端实际接纳数。 */
    private static int estimateSegmentCount(PlayerRoute route) {
        int n = 0;
        for (int i = 0; i + 1 < route.pointCount(); i++) {
            if (!route.point(i).pos().equals(route.point(i + 1).pos())) {
                n++;
            }
        }
        return n;
    }

    /** 供调用者一次性读取最近一次点击的服务端回执，读取时保留地图提示。 */
    private volatile int pendingSubmitResult = NOT_READY;

    /** 当前没有可读取的提交结果。 */
    private static final int NOT_READY = Integer.MIN_VALUE;

    /**
     * 由客户端读取并清空最近一次提交结果。
     * @return 无新结果时为 {@link Integer#MIN_VALUE}，服务端提交发生普通异常时为负一，
     *         其余值为服务端接纳的段数，可以为零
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
            // 读取失败时保留已清空的当前会话。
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
            lastAutoSaveAtMs = System.currentTimeMillis();
            if (!saveFailed) {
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

    /** 客户端每刻检查一次。存在待保存改动、无在途保存且距上次结算已满间隔时才排队。 */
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

    /** 获取集成服务端的主世界供施工进度统计使用，不可用时返回空引用。 */
    @Nullable
    public ServerLevel serverLevelOrNull() {
        return resolveServerLevel(Minecraft.getInstance());
    }

    /** 手绘路线没有维度字段，读写和施工固定使用集成服务端的主世界，避免切维度后写入其他存档目录。 */
    @Nullable
    private static ServerLevel resolveServerLevel(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return null;
        }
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
