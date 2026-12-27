/* 文件职责：组装高程硬约束并编排 DP 与约束回落，世界采样经最小端口注入。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileAbObserver;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFallback;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.util.TaskFailures;
import java.util.List;
import java.util.Optional;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

/** 使用本轮冻结请求构建锁高、覆土及桥面下界，优化失败后仍以相同约束求解和记录拒绝原因。 */
final class TargetProfileSolver {
    private TargetProfileSolver() {}

    /** 只返回本次桥面下界；不在此层跨世界缓存水位。 */
    @FunctionalInterface
    interface DeckFloorSampler {
        int sample(int station, int clearance);
    }

    /** 测试可注入不可行或异常，生产仍直接调用同一个 DP 内核。 */
    @FunctionalInterface
    interface Solver {
        Optional<int[]> solve(int[] terrain, boolean[] crossing, int cut, int fill,
                              int step, int perTwo, ProfileDpSource.Constraints constraints);
    }

    /** 世界、冻结站位与坡限作为同一轮请求传递，数组在本轮求解中只读。 */
    record Request(ServerLevel level, List<BlockPos> centers, int[] smoothed, int[] terrainY,
                   boolean[] isCrossing, boolean[] tunnelMask, boolean[] pinnedMask,
                   int startBoundary, int endBoundary, RoadGenerationConfig cfg,
                   SurfaceGradeLimits gradeLimits, StructureConnection connection, boolean[] gradeCrossing,
                   int[] ceilingY) {
        Request(ServerLevel level, List<BlockPos> centers, int[] smoothed, int[] terrainY,
                boolean[] isCrossing, boolean[] tunnelMask, boolean[] pinnedMask,
                int startBoundary, int endBoundary, RoadGenerationConfig cfg,
                SurfaceGradeLimits gradeLimits, StructureConnection connection, boolean[] gradeCrossing) {
            this(level, centers, smoothed, terrainY, isCrossing, tunnelMask, pinnedMask, startBoundary,
                    endBoundary, cfg, gradeLimits, connection, gradeCrossing, null);
        }
        Request(ServerLevel level, List<BlockPos> centers, int[] smoothed, int[] terrainY,
                boolean[] isCrossing, boolean[] tunnelMask, boolean[] pinnedMask,
                int startBoundary, int endBoundary, RoadGenerationConfig cfg,
                SurfaceGradeLimits gradeLimits, StructureConnection connection) {
            this(level, centers, smoothed, terrainY, isCrossing, tunnelMask, pinnedMask, startBoundary,
                    endBoundary, cfg, gradeLimits, connection, null);
        }
    }

    private static final Solver DEFAULT_REPAIR = (terrain, crossing, cut, fill, step, two, constraints) ->
            Optional.of(ProfileFallback.terrainFollowing(terrain, cut, fill, step, two, constraints));

    static Optional<int[]> applyProfileSolver(Request request, Solver repair,
            DeckFloorSampler deckSampler, int[] shortDeckFloors) {
        return applyProfileSolver(request, repair, deckSampler, shortDeckFloors,
                request.level() == null ? null : snapshot -> ProfileFailureFiles.record(request.level(), snapshot, null));
    }

    static Optional<int[]> applyProfileSolver(Request request, Solver repair, DeckFloorSampler deckSampler,
            int[] shortDeckFloors, java.util.function.Consumer<ProfileFailureSnapshot> rejected) {
        return solve(request, deckSampler, optimizer(request), repair, rejected, shortDeckFloors);
    }

    /** 正式求坡与对照使用同一洞内参考线，避免比较时重新追随山顶地表。 */
    private static Solver optimizer(Request request) {
        return (heights, crossing, cut, fill, step, two, constraints) -> ProfileDpSource.solve(
                heights, crossing, cut, fill, step, two, constraints,
                tunnelReference(request.centers(), heights.length, constraints));
    }

    /** 旧式世界处理完成后，固定端点、水位、覆土与长坡共同进入正式施工窗口。 */
    static int[] closeLegacyProfile(Request request, Solver repair,
            DeckFloorSampler deckSampler, int[] shortDeckFloors) {
        return closeLegacyProfile(request, repair, deckSampler, shortDeckFloors,
                request.level() == null ? null : snapshot -> ProfileFailureFiles.record(request.level(), snapshot, null));
    }

    static int[] closeLegacyProfile(Request request, Solver repair, DeckFloorSampler deckSampler,
            int[] shortDeckFloors, java.util.function.Consumer<ProfileFailureSnapshot> rejected) {
        var window = profileWindow(request, deckSampler, shortDeckFloors);
        int[] legacy = repair(request, window, repair, rejected);
        if (ProfileAbObserver.enabled()) {
            // 重建窗口会再采桥面并重新选择复用锁。这里直接沿用改桥为洞后的全部硬约束。
            var connection = request.connection();
            String tag = connection == null ? "?" : connection.from() + "->" + connection.to();
            ProfileAbObserver.observeWithSolver(legacy, request.terrainY(), request.gradeCrossing(),
                    window.cut(), window.fill(), window.step(), tag, () -> window.solve(request, optimizer(request)));
        }
        return legacy;
    }

    static int[] tunnelReference(List<BlockPos> centers, int size, ProfileDpSource.Constraints constraints) {
        // 精采后的中心 Y 携带洞内走向。只在已有物理洞身的线路上分配数组。
        if (centers == null || centers.size() != size) return null;
        for (int i = 0; i < size; i++) {
            if (constraints.covered(i)) return centers.stream().mapToInt(BlockPos::getY).toArray();
        }
        return null;
    }

    static int deckFloorFromWater(int waterY, int clearance) {
        // 无水的桥台不加水位下界，避免对哨兵做加法后误当成有效约束。
        return waterY == Integer.MIN_VALUE ? waterY : waterY + Math.max(1, clearance);
    }

    /** 按固定标记统计站数，包含零高度以下的锚点。 */
    private static int countPinned(boolean[] stations) {
        int c = 0;
        for (boolean pinned : stations) {
            if (pinned) c++;
        }
        return c;
    }

    /** 已给定桥面下界的站数（{@code deckFloor} 用 {@link Integer#MIN_VALUE} 表示「无」）。 */
    private static int countDeckFloors(int[] deckFloor) {
        if (deckFloor == null) return 0;
        int c = 0;
        for (int v : deckFloor) {
            if (v != Integer.MIN_VALUE) c++;
        }
        return c;
    }

    /** 诊断消费端可离线注入；成功路线不创建快照，不执行文件IO。 */
    static Optional<int[]> solve(Request request, DeckFloorSampler deckSampler, Solver solver, Solver repair,
            java.util.function.Consumer<ProfileFailureSnapshot> rejected, int[] shortDeckFloors) {
        var centers = request.centers();
        var cfg = request.cfg();
        var connection = request.connection();
        if (repair == null) repair = DEFAULT_REPAIR;
        if (deckSampler == null) deckSampler = (station, clearance) -> Integer.MIN_VALUE;

        if (ProfileSolverMode.fromProperty() != ProfileSolverMode.DP) {
            return java.util.Optional.empty();
        }
        // 坡限关闭时由调用方继续连续调坡，DP入口保持相同配置语义。
        if (!cfg.slopeLimitEnabled()) {
            return java.util.Optional.empty();
        }
        int n = request.smoothed().length;
        var window = profileWindow(request, deckSampler, shortDeckFloors);
        var constraints = window.constraints();
        int maxCut = window.cut(), maxFill = window.fill();
        int maxStep = window.step(), perTwo = window.two();
        int minCover = constraints.minCover();
        int[] deckFloor = constraints.deckFloor();
        Optional<int[]> solved;
        try {
            // 统一二阶坡限的DP不能表示旧整格段的局部许可，交给同约束的逐段可行性求解。
            solved = ProfileCandidateScope.requested(centers)
                    || perTwo == 1 && RoadProfileRecovery.retainedWholeStepPairs(centers) != null ? Optional.empty()
                    : window.solve(request, solver);
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 不捕获虚拟机错误；数学窗口修复放到 catch 外，真正无解不能再被当作求解器异常兜一遍。
            LOGGER.warn("【纵断面DP执行失败，转入施工窗口复核】 stations={} cause={}", n, failure.toString());
            solved = Optional.empty();
        }
        if (solved.isPresent()) {
            LOGGER.info("【纵断面DP求解完成】 RoadWeaver profile solver=dp stations={} perTwo={} maxStep={} cut={} fill={} minCover={} connection={}->{}",
                    n, perTwo, maxStep, maxCut, maxFill, minCover,
                    connection == null ? "?" : connection.from(), connection == null ? "?" : connection.to());
            return solved;
        }
        if (ProfileCandidateScope.requested(centers)) {
            LOGGER.info("【完整路幅恢复按候选剖面重新投影】 source={} stations={} cut={} fill={} perTwo={} pins={} decks={}",
                    ProfileCandidateScope.source(), n, maxCut, maxFill, perTwo,
                    countPinned(constraints.pinnedStations()), countDeckFloors(deckFloor));
        } else {
            LOGGER.warn("【纵断面地表窗口不可行，复核已选隧道与局部施工预算】 stations={} cut={} fill={} perTwo={} pins={} decks={} connection={}->{}",
                    n, maxCut, maxFill, perTwo, countPinned(constraints.pinnedStations()), countDeckFloors(deckFloor),
                    connection == null ? "?" : connection.from(), connection == null ? "?" : connection.to());
        }
        return Optional.of(repair(request, window, repair, rejected));
    }

    /** 优化回落和末次旧式投影共用拒绝见证及诊断交付。 */
    private static int[] repair(Request request, ProfileWindow window, Solver repair,
            java.util.function.Consumer<ProfileFailureSnapshot> rejected) {
        Optional<int[]> repaired;
        try {
            repaired = window.solve(request, repair);
        } catch (RuntimeException failure) {
            var witness = TargetProfileRepair.failureWitness(failure);
            if (witness != null) recordFailure(request, window, witness, rejected, repair);
            throw failure;
        }
        if (repaired.isEmpty()) {
            recordFailure(request, window,
                    new ProfileFailureSnapshot.Conflict("NO_FEASIBLE_PROFILE", -1, -1, 0, 0), rejected, repair);
            throw new ProfileConflict.Rejected(new ProfileConflict(
                    ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
        }
        return repaired.get();
    }

    /** 求解、修复和失败快照共用本轮固定高度、覆土、水位与挖填坡限。 */
    private record ProfileWindow(ProfileDpSource.Constraints constraints, int cut, int fill, int step, int two) {
        Optional<int[]> solve(Request request, Solver solver) {
            return solver.solve(request.terrainY(), request.isCrossing(), cut, fill, step, two, constraints);
        }
    }

    /** 在优化前形成完整施工窗口，优化异常和无解回落均沿用同一份约束。 */
    private static ProfileWindow profileWindow(Request request, DeckFloorSampler deckSampler, int[] shortDeckFloors) {
        var centers = request.centers();
        var smoothed = request.smoothed();
        var isCrossing = request.isCrossing();
        var tunnelMask = request.tunnelMask();
        var pinnedMask = request.pinnedMask();
        int startBoundary = request.startBoundary(), endBoundary = request.endBoundary();
        var cfg = request.cfg();
        var gradeLimits = request.gradeLimits();
        int n = smoothed.length;
        int[] pin = new int[n];
        boolean[] fixed = new boolean[n];
        java.util.Arrays.fill(pin, -1);
        if (pinnedMask != null) {
            // 共用接近段逐站锁高，端点另用调用方约定的交接高度。
            for (int i = 0; i < Math.min(n, pinnedMask.length); i++) {
                if (pinnedMask[i]) {
                    pin[i] = smoothed[i];
                    fixed[i] = true;
                }
            }
            if (pinnedMask.length > 0 && pinnedMask[0]) {
                pin[0] = startBoundary;
                fixed[0] = true;
            }
            if (pinnedMask.length > n - 1 && pinnedMask[n - 1]) {
                pin[n - 1] = endBoundary;
                fixed[n - 1] = true;
            }
        }
        int minCover = Math.max(1, gradeLimits.tunnelCoreOverburden());
        // 覆土上界只约束洞身，甲板下界由桥面水位和短跨计算共同提供。
        // 长桥取其铺装范围内的最高采样水位，再加净空；无水用最小整数表示没有水位下界。
        int[] deckFloor = new int[n];
        java.util.Arrays.fill(deckFloor, Integer.MIN_VALUE);
        if (shortDeckFloors != null) System.arraycopy(shortDeckFloors, 0, deckFloor, 0, n);
        // 采样异常只撤销本轮长桥水位下界，短跨已给定的窗口继续保留。
        try {
            if (isCrossing != null && centers != null && centers.size() == n) {
                int clearance = Math.max(1, cfg.bridgeDeckClearance());
                for (int i = 0; i < n; i++) {
                    if (!isCrossing[i]) continue;
                    deckFloor[i] = deckSampler.sample(i, clearance);
                }
            }
        } catch (RuntimeException deckFailure) {
            TaskFailures.rethrowIfCancelledOrFatal(deckFailure);
            for (int i = 0; i < Math.min(n, isCrossing == null ? 0 : isCrossing.length); i++) {
                if (isCrossing[i]) deckFloor[i] = Integer.MIN_VALUE;
            }
            LOGGER.warn("【桥面下界采样失败，本次不施加该下界】 " + "RoadWeaver profile deckFloor sampling failed, using no lower bound: {}",
                    deckFailure.toString());
        }
        // 只有经路幅精采判定的干谷桥可以保留折返坡面。原有接入锁和实测水位优先。
        var viaduct = ProfileCandidateScope.viaductReference(centers);
        if (isCrossing != null && viaduct != null) {
            for (int i = 0; i < n; i++) {
                if (isCrossing[i] && !fixed[i] && deckFloor[i] == Integer.MIN_VALUE) {
                    pin[i] = viaduct[i];
                    fixed[i] = true;
                }
            }
        }
        int perTwo = Math.max(1, cfg.maxSlopeStepPerTwoSegments());
        int maxStep = Math.max(1, (perTwo + 1) / 2);
        // 山腰干谷桥只负责支撑，不承担抬高避水的任务。桥头和短跨同样要守整段缓坡。
        var gradeWindow = request.gradeCrossing() == null ? null
                : ProfileGradeWindow.from(centers, viaduct == null ? request.gradeCrossing() : null,
                        deckFloor, GradeCap.current());
        var constraints = RoadProfileRecovery.retainHeightConstraints(centers,
                new ProfileDpSource.Constraints(pin, tunnelMask, minCover, deckFloor, fixed, gradeWindow,
                        request.ceilingY()), maxStep, perTwo);
        // 折返线的末次投影沿用山地挖填预算，避免抬高弯心或压低已接好的路肩。
        boolean mountain = ProfileCandidateScope.isMountainDetour(centers);
        int maxCut = Math.max(0, gradeLimits.cut(mountain));
        int maxFill = Math.max(0, gradeLimits.fill(mountain));
        // 干谷桥边缘留在桥下界以内的短接坡允许使用路肩填筑额度，零填方设置仍生效。
        if (viaduct != null && maxFill > 0) maxFill = Math.max(maxFill, RoadConstructionSafety.crossSectionFillLimit(0, 0));
        return new ProfileWindow(constraints, maxCut, maxFill, maxStep, perTwo);
    }

    /** 快照只在拒绝时创建，观察端异常不会覆盖原始拒绝见证。 */
    private static void recordFailure(Request request, ProfileWindow window, ProfileFailureSnapshot.Conflict conflict,
            java.util.function.Consumer<ProfileFailureSnapshot> output, Solver repair) {
        try {
            var centers = request.centers();
            var terrain = request.terrainY();
            var crossing = request.isCrossing();
            var constraints = window.constraints();
            var level = request.level();
            var connection = request.connection();
            var coordinates = new long[centers.size()];
            for (int i = 0; i < coordinates.length; i++) {
                coordinates[i] = (long) centers.get(i).getX() << 32 | centers.get(i).getZ() & 0xffffffffL;
            }
            var projection = repair instanceof TargetProfileRepair actual ? actual.failureProjection() : null;
            var snapshot = new ProfileFailureSnapshot(projection == null ? 1 : 2,
                    level == null ? "offline" : level.dimension().location().toString(),
                    connection == null ? "unidentified" : connection.from() + "->" + connection.to(), coordinates, terrain,
                    crossing == null ? new boolean[terrain.length] : crossing, constraints.pin(), constraints.pinnedStations(),
                    constraints.mustBeCovered() == null ? new boolean[terrain.length] : constraints.mustBeCovered(),
                    constraints.minCover(), constraints.deckFloor(), window.cut(), window.fill(), window.step(), window.two(),
                    conflict, constraints.gradeWindow(), constraints.ceilingY(), projection);
            ProfileCandidateScope.rememberProfileFailure(snapshot);
            if (output != null) output.accept(snapshot);
        } catch (RuntimeException diagnosticFailure) {
            TaskFailures.rethrowIfCancelledOrFatal(diagnosticFailure);
            // 目录解析、序列化和测试端口的异常均按诊断失败记录，继续抛出原始施工拒绝。
            LOGGER.warn("【纵断面失败快照组装或交付失败】 conflict={} cause={}", conflict, diagnosticFailure.toString());
        }
    }
}
