/* 文件职责：手绘路线「提交施工」的服务端流程：校验 → 落数据 → 入队强制加载与铺装。 */
package net.shiroha233.roadweaver.route;

import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.route.RouteInjector.InjectionPlan;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 手绘路线的**施工调度**（玩家确认后才执行）。
 *
 * <h2>触发方式（与用户确认）</h2>
 * <pre>
 *   玩家画完 → 编辑器里点「确定」 → 进入 READY
 *        ↓
 *   本服务把路线拆成连接、写进 WorldDataProvider
 *        ↓
 *   现有 RoadGenerationService.tick 自动接管
 *        ↓
 *   PLANNED → GENERATING → COMPLETED（复用整套状态机）
 * </pre>
 *
 * <h2>为什么把连接写进 WorldDataProvider，而不是直接调 generateTask</h2>
 * {@code RoadGenerationService.refreshQueue} 的数据源就是
 * {@code WorldDataProvider.getStructureConnections(level)}。
 * 一旦写进去，我们**免费获得**：
 * <ul>
 *   <li>状态机（PLANNED/GENERATING/COMPLETED/FAILED）与进度追踪</li>
 *   <li>按玩家距离排队的施工顺序（{@code pollNearest}）</li>
 *   <li>持久化（进存档，重进游戏继续施工）</li>
 *   <li>Chunky 联动（{@code RoadPlanningReadinessIndex}）</li>
 *   <li>并发限流（{@code RuntimeLoadPolicy}）</li>
 * </ul>
 * 自己另起一套调度会把这些全部重写一遍，且必然会和现有节流机制打架。
 */
public final class RouteBuildService {

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver/route-build");

    private RouteBuildService() {
    }

    /**
     * 提交一条路线进入施工。
     *
     * <p>幂等：同一条路线重复提交不会产生重复连接（按 {@code PlannedPathKey} 去重）。</p>
     *
     * <h2>★ 审计 P1-6：非主世界直接拒绝</h2>
     * {@code RoadGenerationService.generateTaskInternal} 开头就检查
     * {@code Level.OVERWORLD.equals(level.dimension())}，非主世界一律返回失败。
     * 而 {@code RouteEditorSession.resolveServerLevel} 在下界/末地也能拿到 level
     * （不为 null），所以原先 {@code submitForBuild} 会**真的执行提交**：
     * 连接写进 {@code WorldDataProvider} 并落盘，但调度永远不会处理它 ——
     * 存档里留下永久 PLANNED 的僵尸连接，HUD 进度永远停在「施工中 0/N」。
     *
     * <p>所以在入口就拦掉，返回 0 让界面给出明确提示。</p>
     *
     * @return 实际加入的连接数；0 表示没有可施工分段或维度不支持
     */
    public static int submit(ServerLevel level, PlayerRoute route) {
        if (level == null || route == null || !route.isDrawable()) {
            return 0;
        }
        if (!net.minecraft.world.level.Level.OVERWORLD.equals(level.dimension())) {
            LOGGER.warn("手绘路线只支持主世界，已拒绝提交 route={} dimension={}",
                    route.id(), level.dimension().location());
            return 0;
        }

        // ── ① 拆成连接 + 平滑路径 ──
        TerrainSamplingCache cache = new TerrainSamplingCache();
        RouteSmoother.HeightProvider heightProvider = groundProvider(level, cache);
        InjectionPlan plan = RouteInjector.plan(level, route, heightProvider);
        if (plan.isEmpty()) {
            LOGGER.warn("手绘路线无可施工分段 route={} points={}", route.id(), route.pointCount());
            return 0;
        }

        // 只登记本次获准的新连接，零新增的草稿不能改写他人的桥高或预置路径。
        String submitted = PlayerRoute.CODEC.encodeStart(com.mojang.serialization.JsonOps.INSTANCE, route)
                .getOrThrow(IllegalArgumentException::new).toString();
        var saved = StructureFileStorage.addPlayerConnections(level, route.id(), plan.connections(), submitted);
        var keys = saved.stream().map(PlannedPathKey::of)
                .collect(java.util.stream.Collectors.toSet());
        var accepted = new InjectionPlan();
        for (var segment : plan.segments()) {
            if (keys.remove(PlannedPathKey.of(segment.connection())))
                accepted.segments().add(segment);
        }
        if (accepted.isEmpty()) return 0;
        // 持久化已接纳的连接后才向工作线程发布玩家意图。
        RouteBuildRegistry.registerPlan(level, route, accepted);
        primePlannedPaths(level, accepted);
        int added = accepted.size();

        LOGGER.info("手绘路线已提交施工 route={} 分段={} 新增连接={}", route.id(), plan.size(), added);

        // ★ 2026-09-25 修 R-2：**每次提交都重新武装预加载**。
        //
        // 背景：`reopenForEdit()` 只把状态改回 DRAFT，**UUID 不变**。
        // 玩家「施工 → 重新编辑 → 改路线 → 再提交」时，预加载去重标记
        // 还带着旧值 ⇒ 新一轮的区块被直接跳过，新改的区域不会被强制加载。
        //
        // 所以每次提交都清掉该路线的标记 —— 让下一轮预加载重新走一遍。
        // （预加载本身还会经过"就绪判定"，不会重复劳动。）
        RouteChunkPreloader.forgetPending(level, route.id());
        RouteChunkPreloader.forgetPreloaded(level, route.id());

        // ★ 0.8.400：**同时登记 tick 兜底**（关键修复）。
        //
        // 原先预加载只依赖 RoadGenerationService 里那条 4 跳异步链
        // （worker → 主线程取 routeFor → snap future → whenComplete），
        // 而最后一跳会在 epoch 失效时**静默丢弃**整个动作。
        // 真机取证（2026-09-26）：路建好了，但全日志 0 条「手绘路线预加载开始」
        // ⇒ 区块强制加载一次都没跑，玩家走过去仍是空地。
        //
        // 现在提交即登记意图；由 RouteChunkPreloader.drainPending（服务端 tick 驱动）
        // 观察「连接全部结算」后强制执行。不碰 future、不碰 epoch —— 那条链
        // 无论哪里断掉，兜底都照样生效。
        RouteChunkPreloader.enqueuePending(level, route.id());

        // ★ UX-11：同时清掉中止标志 —— 否则重新提交的路线一上来就被中止。
        RoutePreloadStatus.clearStop(level, route.id());

        // ★ 2026-09-26 修 I-10：原先这里还调 `forgetWaitFor`（清「等待轮数」）——
        //   但那套机制在 0.8.395 改用连接状态机判据后已成死代码，已整体删除。

        return added;
    }

    /** 旧批次的结案回调也能唤醒整条路线，但已退出或删除的路线没有有效待办。 */
    public static void preloadRouteChunks(ServerLevel level, PlayerRoute route) {
        if (level != null && route != null
                && RouteBuildRegistry.getRoute(level, route.id()) != null) {
            RouteChunkPreloader.enqueuePending(level, route.id());
        }
    }
    /**
     * 世界退出 / 重置时清掉预加载去重标记。
     *
     * <p>与 {@code RouteBuildRegistry.onWorldLeave} 配套 —— 否则同一 level
     * 对象被复用时（理论上可能），上一轮"已预加载"的标记会让新一轮直接跳过。</p>
     */
    public static void clearPreloadState(ServerLevel level) {
        RouteChunkPreloader.clearRuntime(level);
    }

    /** 用户停止或任务结案后，下次登录无需再安排这条路线。 */
    static void clearSavedPreload(ServerLevel level, java.util.UUID routeId) {
        StructureFileStorage.setPlayerPreload(level, routeId, false);
    }

    /** 手动重试要真正登记新任务；只清标志不会唤醒已经出队的路线。 */
    public static int retryFailedPreloads(ServerLevel level) {
        if (level == null || level.getServer() == null) return 0;
        int queued = 0;
        for (RoutePreloadStatus.Snapshot snap : RoutePreloadStatus.retryable(level)) {
            var id = snap.routeId();
            if (id == null || RouteBuildRegistry.getRoute(level, id) == null) continue;
            RouteChunkPreloader.forgetPending(level, id);
            RouteChunkPreloader.forgetPreloaded(level, id);
            StructureFileStorage.setPlayerPreload(level, id, true);
            RouteChunkPreloader.enqueuePending(level, id);
            queued++;
        }
        return queued;
    }
    /**
     * 预置平滑路径到 {@code PlannedPathCache}，使 {@code Road.generateRoad}
     * 命中缓存、走 {@code calculateFromPlannedPath}（不跑 A*）。
     *
     * <h2>★ 为什么要循环注册多个 step 版本</h2>
     * {@code PlannedPathCache} 的命中依赖**指纹匹配**，而指纹里包含
     * {@code config.effectivePathGridStep()}（见 {@code PlannedPathFingerprintService} 行 48）。
     *
     * <p>问题是 {@code RoadGenerationService.generateTaskInternal} 在**精度重试**路径下会
     * 改写这一个字段：</p>
     * <pre>
     *   genCfg.pathfinding().setPathGridStep(precisionStep);   // 重试时 step 可能不是默认值
     * </pre>
     *
     * <p>如果只按默认 step 注册，重试时指纹就对不上 —— 缓存未命中，
     * 管线**静默退回 A\* 搜索**，玩家画的线被算法路径悄悄替换掉。
     * 这是最难发现的一类 bug（不报错、结果看起来"也能建成路"）。</p>
     *
     * <p>所以按「默认 step + 常见重试 step（1、2）」各注册一份。
     * 同一连接只是多几个缓存条目，开销可忽略，换来的是任何 step 下都能命中。
     * 这沿用了工程既有做法（{@code RoadPlanningService.rebindGeneratedRouteForRetry}
     * 也是用 {@code withPathGridStep(...)} 造匹配 config 再注册）。</p>
     */
    private static void primePlannedPaths(ServerLevel level, InjectionPlan plan) {
        try {
            var mode = net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions
                    .forLevel(level).effectiveMode();
            var base = net.shiroha233.roadweaver.config.ConfigService.get().pathfindingCost();
            if (base == null) {
                LOGGER.warn("无法取得 pathfinding 配置，跳过路径预置（将以 A* 搜索生成）");
                return;
            }
            // 默认 step + 重试可能用到的 step，全部注册，保证任何精度下都命中
            java.util.LinkedHashSet<Integer> steps = new java.util.LinkedHashSet<>();
            steps.add(base.effectivePathGridStep());
            steps.add(1);
            steps.add(2);
            for (int step : steps) {
                var cfg = base.withPathGridStep(step);
                RouteInjector.primeCache(level, plan, mode, cfg);
            }
            LOGGER.info("手绘路径已预置 steps={} 分段={}", steps, plan.size());
        } catch (Throwable t) {
            // 预置失败不致命：管线会退回 A* 搜索（路仍然会建，只是不完全按玩家画的）
            LOGGER.warn("预置手绘路径失败，将退回 A* 搜索", t);
        }
    }



    /**
     * 提供「(x,z) → 地面高度」的回调，供 {@link RouteSmoother} 让路段贴地。
     *
     * <p>取不到就退回海平面，绝不抛异常 —— 平滑是编辑器实时操作，
     * 不能因为采样失败让界面卡死。</p>
     */
    public static RouteSmoother.HeightProvider groundProvider(ServerLevel level,
                                                              TerrainSamplingCache cache) {
        return (x, z) -> {
            try {
                AccurateHeightSampler sampler = cache.getAccurateSampler(level);
                return sampler.surfaceHeight(x, z) + 1;
            } catch (Throwable t) {
                return 63;
            }
        };
    }

    /**
     * 取消一条已提交但还没建完的路线。
     *
     * @return 移除的连接数
     */
    public static int cancel(ServerLevel level, PlayerRoute route) {
        if (level == null || route == null) {
            return 0;
        }
        // 即使连接列表已清空，也要撤销这条路线尚在等待的票据和施工状态。
        RouteChunkPreloader.forgetPending(level, route.id());
        clearSavedPreload(level, route.id());
        List<StructureConnection> existing = StructureFileStorage.getStructureConnections(level);
        if (existing == null || existing.isEmpty()) {
            return 0;
        }

        // 只移除「还没开始施工」的连接 —— 已经建了一半的不能凭空撤掉
        List<StructureConnection> remaining = new ArrayList<>(existing.size());
        int removed = 0;
        for (StructureConnection c : existing) {
            // 查一次登记表就够：拿到 Entry 后比对 routeId
            RouteBuildRegistry.Entry entry = RouteBuildRegistry.lookup(level, c);
            boolean isOurs = entry != null && route.id().equals(entry.routeId());
            if (isOurs && c.status() == ConnectionStatus.PLANNED) {
                removed++;
                RouteBuildRegistry.clear(level, c);
                continue;
            }
            remaining.add(c);
        }
        if (removed > 0) {
            StructureFileStorage.setStructureConnections(level, remaining);
        }
        LOGGER.info("取消手绘路线 route={} 移除连接={}", route.id(), removed);
        return removed;
    }

    /**
     * 重进世界时**从持久化数据重建登记表**（★ 审计 R3-P1-4 的核心修复）。
     *
     * <h2>要解决什么问题</h2>
     * 这是本轮审计里唯一的**架构级**缺陷：玩家意图与路径**分居两处、
     * 生命周期不同**。
     * <pre>
     *   路径      → PlannedPathCache → FilePlannedPathStore   【持久化】
     *   kind/高度 → RouteBuildRegistry                          【纯内存，从不清理】
     * </pre>
     * 于是「提交后没建完就退出/重进世界」时：
     * <ul>
     *   <li>{@code PlannedPathCache.find} 命中（磁盘有）⇒ **路的位置是对的**</li>
     *   <li>{@code RouteBuildRegistry.routeFor} = null ⇒ 不加 patcher ⇒
     *       **桥隧退化成贴地路**</li>
     * </ul>
     * 「位置还对」让问题看起来只是「高度不对」，这是最难发现的一类。
     *
     * <h2>为什么这样修（而不是新增一个持久化旁路表）</h2>
     * 新提交会冻结控制点的坐标、高度和类型。旧提交沿用
     * {@code routes.json} 中仍处于已提交状态的控制点。
     * 内存登记表只是「连接 → 路线」的索引 —— 一个**可重建的派生结构**。
     *
     * <p>所以正确做法不是「把标脏的数据也存一份」，而是
     * <b>在进入世界时用权威副本重建索引</b>：</p>
     * <ol>
     *   <li>按路线 UUID 读同一存档里的已提交控制点</li>
     *   <li>对每条路线调 {@link RouteInjector#plan} 重新算出连接与 kind</li>
     *   <li>{@code registerPlan} 把「连接 → kind/高度」写回登记表</li>
     * </ol>
     * 这样消除了「两份数据必须手动保持同步」这个根本问题 ——
     * 无论何时重进世界，索引都能从权威副本重新长出来。
     *
     * <p>优先重读提交时的控制点，编辑中的草稿不能改写已经接纳的施工意图。</p>
     *
     * @return 重建的连接条数
     */
    public static int rebuildRegistryFromStorage(ServerLevel level,
                                                 java.util.Collection<PlayerRoute> routes) {
        if (level == null || routes == null) {
            return 0;
        }
        var editedRoutes = new java.util.LinkedHashMap<java.util.UUID, PlayerRoute>();
        for (PlayerRoute edited : routes) {
            if (edited != null) editedRoutes.put(edited.id(), edited);
        }
        var routeIds = new java.util.LinkedHashSet<>(editedRoutes.keySet());
        routeIds.addAll(StructureFileStorage.playerRouteSubmissionIds(level));
        if (routeIds.isEmpty()) return 0;
        var persistedEdges = StructureFileStorage.getStructureConnections(level).stream()
                .map(StructureFileStorage::playerEdge).collect(java.util.stream.Collectors.toSet());
        var submissionsByRoute = new java.util.HashMap<java.util.UUID, List<StructureFileStorage.PlayerRouteSubmission>>();
        var edgeOwners = new java.util.HashMap<String, java.util.Set<java.util.UUID>>();
        for (var routeId : routeIds) {
            try {
                var submissions = StructureFileStorage.playerRouteSubmissions(level, routeId);
                submissionsByRoute.put(routeId, submissions);
                if (submissions == null) continue;
                for (var submission : submissions) {
                    for (String edge : submission.edges()) {
                        edgeOwners.computeIfAbsent(edge, ignored -> new java.util.HashSet<>()).add(routeId);
                    }
                }
            } catch (RuntimeException invalid) {
                submissionsByRoute.remove(routeId);
                LOGGER.warn("重建手绘路线的接纳清单失败，保留原记录 route={}", routeId, invalid);
            }
        }
        for (var entry : edgeOwners.entrySet()) {
            if (entry.getValue().size() > 1) LOGGER.warn("手绘接纳边归属不唯一，跳过争议边而保留其余分段 edge={} routes={}",
                    entry.getKey(), entry.getValue());
        }
        int total = 0;
        TerrainSamplingCache cache = new TerrainSamplingCache();
        RouteSmoother.HeightProvider heightProvider = groundProvider(level, cache);
        for (var routeId : routeIds) {
            if (!submissionsByRoute.containsKey(routeId)) continue;
            try {
                var edited = editedRoutes.get(routeId);
                var submissions = submissionsByRoute.get(routeId);
                // 旧档可能已有相互矛盾的所有权，不能靠 UUID 枚举先后替玩家选定桥隧意图。
                var existingEdges = new java.util.HashSet<>(persistedEdges);
                existingEdges.removeIf(edge -> {
                    var owners = edgeOwners.get(edge);
                    return owners != null && (owners.size() != 1 || !owners.contains(routeId));
                });
                if (submissions == null) {
                    // 早期存档没有接纳记录，只能从已提交状态的编辑路线恢复。
                    total += restoreSubmission(level, routeId, edited, null, existingEdges, heightProvider);
                } else {
                    int batch = 0;
                    for (var submission : submissions) {
                        batch++;
                        try {
                            total += restoreSubmission(level, routeId, edited, submission, existingEdges, heightProvider);
                        } catch (RuntimeException invalid) {
                            LOGGER.warn("重建手绘路线的单批接纳记录失败，继续恢复其余批次 route={} batch={}",
                                    routeId, batch, invalid);
                        }
                    }
                }
                if (StructureFileStorage.hasPlayerPreload(level, routeId)
                        && RouteBuildRegistry.getRoute(level, routeId) != null) {
                    // 恢复时等连接结算后再按施工台账筛区块，避免重新请求完工块。
                    RouteChunkPreloader.enqueuePending(level, routeId);
                }
            } catch (Throwable t) {
                LOGGER.warn("重建手绘路线登记失败 route={}", routeId, t);
            }
        }
        if (total > 0) {
            LOGGER.info("RoadWeaver 重进世界：从存档重建手绘路线登记 routes={} 无编辑条目的已提交路线={} 连接={}",
                    routeIds.size(), routeIds.size() - editedRoutes.size(), total);
        }
        return total;
    }

    private static int restoreSubmission(ServerLevel level, java.util.UUID routeId, @Nullable PlayerRoute edited,
            StructureFileStorage.PlayerRouteSubmission submission, java.util.Set<String> existingEdges,
            RouteSmoother.HeightProvider heightProvider) {
        PlayerRoute route = submission == null || submission.snapshot() == null ? edited : PlayerRoute.CODEC.parse(
                com.mojang.serialization.JsonOps.INSTANCE, com.google.gson.JsonParser.parseString(submission.snapshot()))
                .getOrThrow(IllegalArgumentException::new).withStatus(RouteStatus.READY);
        if (route == null || !routeId.equals(route.id())) {
            LOGGER.warn("手绘路线接纳记录缺少有效控制点，保留原记录并跳过恢复 route={}", routeId);
            return 0;
        }
        if (!route.isDrawable() || route.status() != RouteStatus.READY && route.status() != RouteStatus.BUILDING) return 0;
        InjectionPlan plan = RouteInjector.plan(level, route, heightProvider);
        // 接纳快照只能恢复仍存在的持久连接，旧编辑状态不能复活已经取消的边。
        var remaining = new java.util.HashSet<>(existingEdges);
        if (submission != null) {
            remaining.retainAll(submission.edges());
        }
        // 先用完整控制点复原曲线，再筛本批实际接纳的边。重复边只消费一次。
        plan.segments().removeIf(seg -> !remaining.remove(StructureFileStorage.playerEdge(seg.connection())));
        if (plan.isEmpty()) return 0;
        int restored = RouteBuildRegistry.registerPlan(level, route, plan);
        // 重启时需按原批次补回路径缓存，保证施工仍沿着玩家画的走线。
        primePlannedPaths(level, plan);
        return restored;
    }

    /**
     * 查询某条路线当前登记了多少待施工连接。
     *
     * <p>用于 HUD 显示「待施工 N 段」。注意它数的是**当前登记表**里的项，
     * 完工项会被 {@code RouteBuildRegistry.clearCompleted} 移走 ——
     * 要「历史提交总数」请用 {@code RouteBuildRegistry.countForRoute}。</p>
     */
    public static int pendingCount(ServerLevel level, PlayerRoute route) {
        if (level == null || route == null) {
            return 0;
        }
        int n = 0;
        var ids = RouteBuildRegistry.registeredRouteIds(level);
        if (!ids.contains(route.id())) {
            return 0;
        }
        List<StructureConnection> all = WorldDataProvider.getInstance().getStructureConnections(level);
        if (all == null) {
            return 0;
        }
        for (StructureConnection c : all) {
            var e = RouteBuildRegistry.lookup(level, c);
            if (e != null && route.id().equals(e.routeId())) {
                n++;
            }
        }
        return n;
    }
}
