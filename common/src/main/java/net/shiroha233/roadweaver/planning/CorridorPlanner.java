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
import java.util.HashSet;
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

    /** 只对本次走廊中最近的孤村补接，已就绪区域也参与复查。 */
    public static CompletableFuture<Void> connect(ServerLevel level, long[] chunks, boolean wall, BooleanSupplier current) {
        long epoch = ThreadPoolManager.currentEpoch();
        var guard = SanctuaryRoadGuard.forLevel(level);
        var snapshot = WorldDataProvider.getInstance().connectionSnapshot(level).all();
        return ComputeService.supplyAsync(ThreadPoolManager.TaskRole.COORDINATOR, () -> {
            var edges = new ArrayList<>(snapshot);
            var attached = connectedEndpoints(snapshot);
            var sections = CorridorSurvey.sections(chunks);
            var examined = new HashSet<Long>();
            int isolated = 0;
            for (var section : sections) {
                check(epoch, current);
                int x = section.x(), z = section.z();
                var villages = new LinkedHashSet<BlockPos>();
                for (var info : StructureFileStorage.queryRect(level, x - LOOKUP_RADIUS, z - LOOKUP_RADIUS,
                        x + LOOKUP_RADIUS, z + LOOKUP_RADIUS)) {
                    if (info.pos() == null || !StructureInfo.isVillageId(info.structureId())) continue;
                    var point = info.pos().atY(0);
                    if (!guard.contains(point.getX(), point.getZ())
                            && !GreatWallRoadGuard.biomeExcludesRoad(point.getX(), point.getZ())) villages.add(point);
                }
                var sites = List.copyOf(villages);
                for (int side = 0; side < 2; side++) {
                    var village = section.nearest(sites, side == 0);
                    if (village == null) continue;
                    long key = PlanningUtils.pos2dKey(village);
                    if (attached.contains(key) || !examined.add(key)) continue;
                    isolated++;
                    var link = chooseLink(section, village, sites, edges, attached, wall,
                            edge -> !StructureFileStorage.isConnectionSuppressed(level, edge.from(), edge.to())
                                    && clearOfWall(edge));
                    if (link != null) {
                        edges.add(link);
                        attached.add(PlanningUtils.pos2dKey(link.from()));
                        attached.add(PlanningUtils.pos2dKey(link.to()));
                    }
                }
            }
            var links = List.copyOf(edges.subList(snapshot.size(), edges.size()));
            RoadPlanningService.LOGGER.info("【走廊两侧村庄复核】 wall={} sections={} isolated={} candidates={}",
                    wall, sections.size(), isolated, links.size());
            return links;
        }).thenCompose(links -> {
            var chain = CompletableFuture.<Void>completedFuture(null);
            // 沿线两端可能相距数万格。逐连接解地形，不能把整条走廊当成一个采样矩形。
            for (int i = 0; i < links.size(); i++) {
                int index = i;
                chain = chain.thenCompose(ignored -> planLink(level, epoch, links.get(index), current))
                        .thenRun(() -> reportProgress(current, index + 1, links.size()));
            }
            if (links.isEmpty()) return chain;
            return chain.thenRunAsync(() -> {
                check(epoch, current);
                RoadQueueOps.refreshQueue(level);
            }, level.getServer());
        });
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

    /** 先找通向现有路网的连接，再考虑相邻孤村。角度、度数、距离、同边占用沿用生产补边规则。 */
    static StructureConnection chooseLink(CorridorSurvey.Section section, BlockPos village, List<BlockPos> sites,
            List<StructureConnection> edges, Set<Long> attached, boolean wall, Predicate<StructureConnection> allowed) {
        var config = ConfigService.routeSettings().planning();
        var points = new ArrayList<BlockPos>();
        points.add(village);
        for (var other : sites) {
            if (village.equals(other)) continue;
            if (wall && (section.side(other) >= 0) != (section.side(village) >= 0)) continue;
            points.add(other);
        }
        if (points.size() < 2) return null;
        var siteKeys = new HashSet<Long>();
        for (var point : points) siteKeys.add(PlanningUtils.pos2dKey(point));
        var local = edges.stream().filter(edge -> siteKeys.contains(PlanningUtils.pos2dKey(edge.from()))
                || siteKeys.contains(PlanningUtils.pos2dKey(edge.to()))).toList();
        var all = PlanningBoundsOps.collectComponentPoints(points, local, List.of());
        for (int pass = 0; pass < 2; pass++) {
            boolean linked = pass == 0;
            var candidates = ComponentConnector.connectComponents(all, local, config.bridgeJoinLenBlocks(),
                    config.componentMinAngleDeg(), config.componentDegreeCap(),
                    edge -> edge.from().equals(village) && siteKeys.contains(PlanningUtils.pos2dKey(edge.to()))
                            && attached.contains(PlanningUtils.pos2dKey(edge.to())) == linked, allowed);
            if (!candidates.isEmpty()) return candidates.getFirst();
        }
        return null;
    }

    private static boolean clearOfWall(StructureConnection edge) {
        var a = edge.from();
        var b = edge.to();
        int steps = Math.max(1, (int) Math.ceil(Math.sqrt(a.distSqr(b)) / 8));
        for (int i = 0; i <= steps; i++) {
            int x = a.getX() + (b.getX() - a.getX()) * i / steps;
            int z = a.getZ() + (b.getZ() - a.getZ()) * i / steps;
            if (GreatWallRoadGuard.biomeExcludesRoad(x, z)) return false;
        }
        return true;
    }

    private static CompletableFuture<Void> planLink(ServerLevel level, long epoch, StructureConnection edge,
                                                    BooleanSupplier current) {
        check(epoch, current);
        var a = edge.from();
        var b = edge.to();
        var bounds = PlanningBoundsOps.normalizedBounds(a.getX(), a.getZ(), b.getX(), b.getZ());
        var area = AdaptiveCandidateBounds.boundsWithMargin(bounds, 512);
        var session = new AdaptivePlanningSession(level, epoch, area.toArray(), ThreadPoolManager.TaskRole.COORDINATOR,
                true, List.of());
        var region = new AdaptivePlanningSession.PlannedRegionResult(List.of(edge));
        return session.planTerrain(region).thenCompose(planned -> {
            check(epoch, current);
            var path = planned.terrain() == null ? null : planned.terrain().paths().get(edge);
            if (path == null || path.size() < 2) {
                RoadPlanningService.LOGGER.info("【走廊孤村补接未取得草稿】 from={} to={}", a, b);
                return CompletableFuture.completedFuture(null);
            }
            return session.prepareCorridor(planned)
                    .thenCompose(ignored -> {
                        check(epoch, current);
                        return StreamsReflowingCompat.prewarmRoutesAsync(level, path, "chunky-village");
                    }).thenComposeAsync(ignored -> {
                        check(epoch, current);
                        return PlanningBoundsOps.publishIncomingConnectionsAsync(level, epoch, List.of(edge));
                    }, level.getServer());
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
