/* 文件职责：按实际走廊准备河网，复查附近村庄，为孤立村庄提交通过地形求解的补接路线。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;
import net.shiroha233.roadweaver.compat.SanctuaryRoadGuard;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.generation.RoadQueueOps;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.ComputeService;

import java.util.ArrayList;
import java.util.stream.Collectors;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

public final class CorridorPlanner {
    private static final int RIVER_SLICE = 1024;
    private static final int LOOKUP_RADIUS = 1152;

    private CorridorPlanner() {}

    /** 拓扑已知后沿候选连接提前提交河网。建板完成再取结构快照，实际路径仍单独核验。 */
    static CompletableFuture<Void> prewarmConnections(ServerLevel level, List<StructureConnection> incoming,
                                                        long epoch) {
        if (!RuntimeLoadPolicy.isChunkyPreflightActive() || !StreamsReflowingCompat.requiresPrewarm()) {
            return CompletableFuture.completedFuture(null);
        }
        return ComputeService.supplyAsync(ThreadPoolManager.TaskRole.COORDINATOR, () -> {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            if (!RuntimeLoadPolicy.isChunkyPreflightActive()) return CompletableFuture.<Void>completedFuture(null);
            var points = CorridorSurvey.connectionSamples(incoming);
            return StreamsReflowingCompat.openSession(level).schedulePrewarm(points, "chunky-connections");
        }).thenCompose(completion -> completion);
    }

    /** 村口可能跨过开局河网边界。提前合并端点需求，避免首次建板占用锁高查询的期限。 */
    static CompletableFuture<Void> prewarmInitialEndpoints(ServerLevel level, List<StructureConnection> incoming) {
        if (level == null || !StreamsReflowingCompat.requiresPrewarm()) return CompletableFuture.completedFuture(null);
        var endpoints = new java.util.LinkedHashSet<BlockPos>();
        for (var edge : incoming) {
            endpoints.add(edge.from().atY(0));
            endpoints.add(edge.to().atY(0));
        }
        return StreamsReflowingCompat.openSession(level).schedulePrewarm(List.copyOf(endpoints), "initial-endpoints");
    }

    /** 按清单分批提交，取消后不再追加下一批。 */
    public static CompletableFuture<Void> prewarm(ServerLevel level, long[] chunks, BooleanSupplier current) {
        if (!StreamsReflowingCompat.requiresPrewarm()) return CompletableFuture.completedFuture(null);
        long epoch = ThreadPoolManager.currentEpoch();
        return ComputeService.supplyAsync(ThreadPoolManager.TaskRole.COORDINATOR, () -> {
            check(epoch, current);
            return CorridorSurvey.riverSamples(chunks);
        }).thenCompose(points -> {
            int batches = Math.ceilDiv(points.size(), RIVER_SLICE);
            RoadPlanningService.LOGGER.info("【走廊河流预检】 chunks={} samples={} batches={}", chunks.length, points.size(), batches);
            var chain = CompletableFuture.<Void>completedFuture(null);
            for (int i = 0; i < points.size(); i += RIVER_SLICE) {
                var slice = points.subList(i, Math.min(points.size(), i + RIVER_SLICE));
                int batch = i / RIVER_SLICE + 1;
                chain = chain.thenCompose(ignored -> {
                    check(epoch, current);
                    return StreamsReflowingCompat.prewarmRoutesAsync(level, slice, "chunky-corridor",
                            percent -> reportProgress(current, (batch - 1) * 100 + percent, batches * 100));
                }).thenRun(() -> {
                    check(epoch, current);
                    reportProgress(current, batch, batches);
                    RoadPlanningService.LOGGER.info("【走廊河流预检完成批次】 {}/{}", batch, batches);
                });
            }
            return chain;
        });
    }

    /** 复查每个窗口两侧的孤村。候选以村庄为圆心查询，不受第一个命中窗口的边界限制。 */
    public static CompletableFuture<Void> connect(ServerLevel level, long[] chunks, boolean wall, BooleanSupplier current) {
        long epoch = ThreadPoolManager.currentEpoch();
        var guard = SanctuaryRoadGuard.forLevel(level);
        var attempted = new ConnectionTopologyReconciler.CorridorAttempts();
        return ComputeService.supplyAsync(ThreadPoolManager.TaskRole.COORDINATOR, () -> {
            var attached = connectedEndpoints(WorldDataProvider.getInstance().connectionSnapshot(level).all());
            var sections = CorridorSurvey.sections(chunks);
            var targets = new LinkedHashMap<BlockPos, List<CorridorSurvey.Section>>();
            for (var section : sections) {
                check(epoch, current);
                for (var village : villages(level, guard, section.x(), section.z(), LOOKUP_RADIUS)) {
                    if (attached.contains(PlanningUtils.pos2dKey(village)) || !section.covers(village)) continue;
                    targets.computeIfAbsent(village, ignored -> new ArrayList<>()).add(section);
                }
            }
            RoadPlanningService.LOGGER.info("【走廊两侧村庄复核】 wall={} sections={} isolated={}",
                    wall, sections.size(), targets.size());
            return targets;
        }).thenCompose(targets -> {
            var chain = CompletableFuture.completedFuture(0);
            int index = 0;
            // 逐村求解，前一条真正发布后才占用接入点。求解失败的候选不会使另一端被误判为已接入。
            for (var entry : targets.entrySet()) {
                int done = ++index;
                chain = chain.thenCompose(count -> connectVillage(level, guard, wall, entry.getKey(), entry.getValue(),
                        attempted, epoch, current).thenApply(accepted -> {
                    reportProgress(current, done, targets.size());
                    return accepted ? count + 1 : count;
                }));
            }
            return chain.thenAcceptAsync(accepted -> {
                check(epoch, current);
                RoadPlanningService.LOGGER.info("【走廊村庄补接结果】 isolated={} candidates={} accepted={}",
                        targets.size(), attempted.size(), accepted);
                if (accepted > 0) RoadQueueOps.refreshQueue(level);
            }, level.getServer());
        });
    }

    private static CompletableFuture<Boolean> connectVillage(ServerLevel level, SanctuaryRoadGuard guard, boolean wall,
            BlockPos village, List<CorridorSurvey.Section> windows, ConnectionTopologyReconciler.CorridorAttempts attempted,
            long epoch, BooleanSupplier current) {
        return ComputeService.supplyAsync(ThreadPoolManager.TaskRole.COORDINATOR, () -> {
            check(epoch, current);
            var edges = WorldDataProvider.getInstance().connectionSnapshot(level).all();
            var attached = connectedEndpoints(edges);
            if (attached.contains(PlanningUtils.pos2dKey(village))) return null;
            int radius = ConfigService.routeSettings().planning().bridgeJoinLenBlocks();
            var sites = villages(level, guard, village.getX(), village.getZ(), radius);
            var submitted = StructureFileStorage.submittedPlayerEdgeFilter(level);
            Predicate<StructureConnection> allowed = edge -> attempted.allowed(level, edge)
                    && !submitted.test(edge);
            var candidate = chooseLink(windows, village, sites, edges, attached, wall, allowed);
            if (candidate == null) {
                RoadPlanningService.LOGGER.info("【走廊孤村无可用连接】 village={} nearby={} windows={} radius={} reason={}",
                        village, sites.size() - 1, windows.size(), radius, sites.size() < 2 ? "no_neighbor" : "topology_or_protection");
            }
            return candidate;
        }).thenCompose(candidate -> {
            if (candidate == null) return CompletableFuture.completedFuture(false);
            attempted.record(candidate);
            return planLink(level, epoch, candidate, current).thenApply(accepted -> {
                RoadPlanningService.LOGGER.info("【走廊村庄补接】 from={} to={} repair={} accepted={}",
                        candidate.from(), candidate.to(), candidate.status() == ConnectionStatus.PROTECTED_GAP, accepted);
                return accepted;
            }).thenCompose(accepted -> accepted ? CompletableFuture.completedFuture(true)
                    : connectVillage(level, guard, wall, village, windows, attempted, epoch, current));
        });
    }

    private static List<BlockPos> villages(ServerLevel level, SanctuaryRoadGuard guard, int x, int z, int radius) {
        var villages = new LinkedHashSet<BlockPos>();
        for (var info : StructureFileStorage.queryRect(level, x - radius, z - radius, x + radius, z + radius,
                StructureFileStorage.SOURCE_PREDICTED)) {
            if (info.pos() == null || !StructureInfo.isVillageId(info.structureId())) continue;
            var point = info.pos().atY(0);
            if (!guard.contains(point.getX(), point.getZ())
                    && !GreatWallRoadGuard.biomeExcludesRoad(point.getX(), point.getZ())) villages.add(point);
        }
        return List.copyOf(villages);
    }

    static Set<Long> connectedEndpoints(List<StructureConnection> edges) {
        var result = new HashSet<Long>();
        for (var edge : edges) {
            if (edge.status() != ConnectionStatus.COMPLETED && edge.status() != null
                    && !edge.status().requiresPlannedPath()) continue;
            result.add(PlanningUtils.pos2dKey(edge.from()));
            result.add(PlanningUtils.pos2dKey(edge.to()));
        }
        return result;
    }

    /** 新边优先。没有新端点时只将原有保护缺口交给专用修复，不重复发布为 PLANNED。 */
    static StructureConnection chooseLink(List<CorridorSurvey.Section> sections, BlockPos village, List<BlockPos> sites,
            List<StructureConnection> edges, Set<Long> attached, boolean wall, Predicate<StructureConnection> allowed) {
        var config = ConfigService.routeSettings().planning();
        long maxDistance = config.bridgeJoinLenBlocks();
        var points = new ArrayList<BlockPos>();
        points.add(village);
        for (var other : sites) {
            if (village.equals(other) || village.distSqr(other) > maxDistance * maxDistance) continue;
            if (wall && sections.stream().noneMatch(section -> (section.side(other) >= 0) == (section.side(village) >= 0))) continue;
            points.add(other);
        }
        if (points.size() < 2) return null;
        var siteKeys = new HashSet<Long>();
        for (var point : points) siteKeys.add(PlanningUtils.pos2dKey(point));
        var local = edges.stream().filter(edge -> siteKeys.contains(PlanningUtils.pos2dKey(edge.from()))
                || siteKeys.contains(PlanningUtils.pos2dKey(edge.to()))).toList();
        var all = PlanningBoundsOps.collectComponentPoints(points, local, List.of());
        var repairs = local.stream().filter(edge -> edge.status() == ConnectionStatus.PROTECTED_GAP)
                .collect(Collectors.toMap(PlanningUtils::topologyKey, edge -> edge, (first, ignored) -> first));
        for (boolean repair : List.of(false, true)) {
            if (repair && repairs.isEmpty()) break;
            var base = repair ? local.stream().filter(edge -> edge.status() != ConnectionStatus.PROTECTED_GAP).toList() : local;
            for (boolean linked : List.of(true, false)) {
                var candidates = ComponentConnector.connectComponents(all, base, config.bridgeJoinLenBlocks(),
                        config.componentMinAngleDeg(), config.componentDegreeCap(),
                        edge -> edge.from().equals(village) && siteKeys.contains(PlanningUtils.pos2dKey(edge.to()))
                                && attached.contains(PlanningUtils.pos2dKey(edge.to())) == linked
                                && (!repair || repairs.containsKey(PlanningUtils.topologyKey(edge))), allowed);
                if (!candidates.isEmpty()) {
                    var first = candidates.getFirst();
                    return repair ? repairs.get(PlanningUtils.topologyKey(first)) : first;
                }
            }
        }
        return null;
    }

    private static boolean clearOfWall(BlockPos a, BlockPos b) {
        int steps = Math.max(1, (int) Math.ceil(Math.sqrt(a.distSqr(b)) / 8));
        for (int i = 0; i <= steps; i++) {
            int x = a.getX() + (b.getX() - a.getX()) * i / steps;
            int z = a.getZ() + (b.getZ() - a.getZ()) * i / steps;
            if (GreatWallRoadGuard.biomeExcludesRoad(x, z)) return false;
        }
        return true;
    }

    private static CompletableFuture<Boolean> planLink(ServerLevel level, long epoch, StructureConnection edge,
                                                    BooleanSupplier current) {
        check(epoch, current);
        var a = edge.from();
        var b = edge.to();
        var bounds = PlanningBoundsOps.normalizedBounds(a.getX(), a.getZ(), b.getX(), b.getZ());
        var area = AdaptiveCandidateBounds.boundsWithMargin(bounds, 512);
        var session = new AdaptivePlanningSession(level, epoch, area.toArray(), ThreadPoolManager.TaskRole.COORDINATOR,
                true, List.of());
        boolean repair = edge.status() == ConnectionStatus.PROTECTED_GAP;
        var request = new StructureConnection(a, b);
        var region = new AdaptivePlanningSession.PlannedRegionResult(List.of(request));
        return session.planTerrain(region).thenCompose(planned -> {
            check(epoch, current);
            var path = planned.terrain() == null ? null : planned.terrain().paths().get(request);
            if (path == null || path.size() < 2) {
                RoadPlanningService.LOGGER.info("【走廊孤村补接未取得草稿】 from={} to={}", a, b);
                return CompletableFuture.completedFuture(false);
            }
            // 两端同侧时直线仍可能擦过弯墙。只按实际草稿拒绝穿墙路径，再尝试其它端点。
            for (int i = 1; i < path.size(); i++) {
                if (!clearOfWall(path.get(i - 1), path.get(i))) return CompletableFuture.completedFuture(false);
            }
            return session.prepareCorridor(planned)
                    .thenCompose(ignored -> {
                        check(epoch, current);
                        return StreamsReflowingCompat.prewarmRoutesAsync(level, path, "chunky-village");
                    }).thenCompose(ignored -> {
                        check(epoch, current);
                        if (repair) return RoadQueueOps.repairCorridorGap(level, edge, epoch, current);
                        return PlanningBoundsOps.publishIncomingConnectionsAsync(level, epoch, List.of(edge))
                                .thenApply(done -> WorldDataProvider.getInstance().connectionSnapshot(level).all().stream()
                                        .anyMatch(actual -> PlanningUtils.sameEdge(edge, actual)
                                                && (actual.status() == ConnectionStatus.COMPLETED
                                                || actual.status().requiresPlannedPath())));
                    });
        });
    }

    // 保持 CorridorPlanning 1.4 签名。支持进度的调用方同时接收本阶段已完成的百分比。
    private static void reportProgress(BooleanSupplier current, int done, int total) {
        if (current instanceof IntConsumer progress) progress.accept((int) (done * 100L / total));
    }

    private static void check(long epoch, BooleanSupplier current) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        if (!current.getAsBoolean()) throw new CancellationException("走廊预检已取消");
    }
}
