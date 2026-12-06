/* 文件职责：地表窗口无解时，先确认实际隧道足迹，再在施工许可范围内重新求解。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.CostModel;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSolver;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

/** 隧道分类仍由原物理判据提供；不启用联合模式回写，也不改变桥掩码来源。 */
final class TargetProfileRepair {
    private static final int MIN_STEEP_GRADE_DEFICIT = 12;

    private TargetProfileRepair() {}

    /** 拒绝类型由既有施工边界识别，诊断输入层只接收标量，避免增加反向层依赖。 */
    static ProfileFailureSnapshot.Conflict failureWitness(RuntimeException failure) {
        if(!(failure instanceof ProfileConflict.Rejected rejected))return null;
        var value=rejected.conflict();
        return new ProfileFailureSnapshot.Conflict(value.reason().name(),value.station(),value.limitingStation(),
                value.requiredMinY(),value.reachableMaxY());
    }

    /** 跨度两头是接地洞口；只有两侧仍属于隧道且已有足够埋深的站才锁为覆土洞身。 */
    static boolean[] coveredCore(int[] terrain, int[] reference, boolean[] excavation, int minCover) {
        var core = new boolean[terrain.length];
        for (int i = 1; i + 1 < core.length; i++) {
            core[i] = excavation[i - 1] && excavation[i] && excavation[i + 1]
                    && (long) terrain[i] - reference[i] >= minCover;
        }
        return core;
    }

    static Optional<int[]> solve(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, Function<List<Integer>, boolean[]> tunnels) {
        return solve(terrain, crossing, cut, fill, step, two, constraints, tunnels, ignored -> {}, null, null);
    }

    /** 真实道路保留拒绝见证，调度器才能区分约束冲突与缺粗路线等失败。 */
    static Optional<int[]> solveForRoad(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, Function<List<Integer>, boolean[]> tunnels) {
        return solveForRoad(terrain, crossing, cut, fill, step, two, constraints, null, null, tunnels);
    }

    static Optional<int[]> solveForRoad(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, LongConsumer windowTiming, LongConsumer dpTiming,
            Function<List<Integer>, boolean[]> tunnels) {
        return solveForRoad(terrain, crossing, cut, fill, step, two, constraints,
                windowTiming, dpTiming, tunnels, null);
    }

    static Optional<int[]> solveForRoad(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, LongConsumer windowTiming, LongConsumer dpTiming,
            Function<List<Integer>, boolean[]> tunnels, List<BlockPos> centers) {
        return solveForRoad(terrain, crossing, cut, fill, step, two, constraints,
                windowTiming, dpTiming, false, tunnels, centers);
    }

    static Optional<int[]> solveForRoad(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, LongConsumer windowTiming, LongConsumer dpTiming,
            boolean allowSteepApproach, Function<List<Integer>, boolean[]> tunnels, List<BlockPos> centers) {
        return solveForRoad(terrain, crossing, cut, fill, step, two, constraints, windowTiming, dpTiming,
                allowSteepApproach, null, crossing, tunnels, centers);
    }

    static Optional<int[]> solveForRoad(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, LongConsumer windowTiming, LongConsumer dpTiming,
            boolean allowSteepApproach, boolean[] plannedWholeStepPairs, boolean[] gradeCrossing,
            Function<List<Integer>, boolean[]> tunnels, List<BlockPos> centers) {
        return solveForRoad(terrain, crossing, cut, fill, step, two, constraints, windowTiming, dpTiming,
                allowSteepApproach, plannedWholeStepPairs, gradeCrossing, null, tunnels, centers);
    }

    static Optional<int[]> solveForRoad(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, LongConsumer windowTiming, LongConsumer dpTiming,
            boolean allowSteepApproach, boolean[] plannedWholeStepPairs, boolean[] gradeCrossing,
            Supplier<int[]> fixedCorridor, Function<List<Integer>, boolean[]> tunnels, List<BlockPos> centers) {
        long started = windowTiming == null ? 0L : System.nanoTime();
        try {
            Function<List<Integer>, boolean[]> physicalTunnels = preview -> {
                var selected = tunnels.apply(preview).clone();
                if (gradeCrossing != null) {
                    for (int i = 0; i < selected.length; i++) {
                        if (gradeCrossing[i]) selected[i] = false;
                    }
                }
                return selected;
            };
            boolean[] retainedPairs = step == 1 && two == 1 ? RoadProfileRecovery.retainedWholeStepPairs(centers) : null;
            boolean hasPlannedGrade = allowSteepApproach && plannedWholeStepPairs != null;
            boolean[] plannedPairs = step == 1 && two == 1
                    ? plannedWholeStepPairs(allowSteepApproach ? plannedWholeStepPairs : null,
                            gradeCrossing, constraints, retainedPairs) : null;
            if (plannedPairs != null || hasPlannedGrade) {
                // 新高山候选与已定稿旧路一样，按明确标记的三站范围重算，不能把整路普通坡一起放宽。
                int permitted = 0;
                if (plannedPairs != null) {
                    for (boolean pair : plannedPairs) {
                        if (pair) permitted++;
                    }
                }
                if (hasPlannedGrade) LOGGER.info("【高山候选按定稿标记重算】 [ROAD-STEEP-PLANNED] stations={} allowedPairs={}",
                        terrain.length, permitted);
                return solveWithFixedCorridor(terrain, crossing, cut, fill, step, two, constraints, physicalTunnels,
                        dpTiming, centers, plannedPairs, fixedCorridor);
            }
            if (allowSteepApproach && step == 1 && two == 1) {
                try {
                    return solveWithFixedCorridor(terrain, crossing, cut, fill, step, two, constraints, physicalTunnels,
                            dpTiming, centers, plannedPairs, fixedCorridor);
                } catch (ProfileConflict.Rejected failure) {
                    return solveSteepApproach(terrain, crossing, gradeCrossing, cut, fill, constraints, physicalTunnels, failure, centers);
                }
            }
            return solveWithFixedCorridor(terrain, crossing, cut, fill, step, two, constraints, physicalTunnels,
                    dpTiming, centers, plannedPairs, fixedCorridor);
        } finally {
            // 早退和冲突也占用纵断面预算，仍需计入总窗口。
            if (windowTiming != null) windowTiming.accept(System.nanoTime() - started);
        }
    }

    private static Optional<int[]> solveWithFixedCorridor(int[] terrain, boolean[] crossing, int cut, int fill,
            int step, int two, ProfileDpSource.Constraints constraints, Function<List<Integer>, boolean[]> tunnels,
            LongConsumer dpTiming, List<BlockPos> centers, boolean[] wholeStepPairs, Supplier<int[]> proposal) {
        if (ProfileCandidateScope.requested(centers)) {
            int[] reference = ProfileCandidateScope.reference(centers, proposal);
            if (reference == null || reference.length != terrain.length) {
                throw new IllegalArgumentException("完整走廊候选缺少对应站序的高程提案");
            }
            LOGGER.info("【完整走廊提案进入真实约束投影】 [ROAD-FIXED-CORRIDOR] source={} stations={} reference=proposal constraints=retained",
                    ProfileCandidateScope.source(), terrain.length);
            return solve(terrain, crossing, cut, fill, step, two, constraints, tunnels,
                    conflict -> { throw new ProfileConflict.Rejected(conflict); }, dpTiming, centers, wholeStepPairs, reference);
        }
        try {
            return solve(terrain, crossing, cut, fill, step, two, constraints, tunnels,
                    conflict -> { throw new ProfileConflict.Rejected(conflict); }, dpTiming, centers, wholeStepPairs);
        } catch (ProfileConflict.Rejected original) {
            if (proposal == null) throw original;
            long started = System.nanoTime();
            int changed = 0;
            try {
                int[] seed = proposal.get();
                if (seed == null || seed.length != terrain.length) throw new IllegalArgumentException("固定走廊候选与站数不一致");
                for (int i = 0; i < seed.length; i++) {
                    if (seed[i] != terrain[i]) changed++;
                }
                // 旧式走法既帮助物理选洞，也作为投影与优化偏好；真实地形上下界和全部硬锚仍独立限定。
                var result = solve(terrain, crossing, cut, fill, step, two, constraints, tunnels,
                        conflict -> { throw new ProfileConflict.Rejected(conflict); }, dpTiming, centers, wholeStepPairs, seed);
                LOGGER.info("【固定走廊调坡候选复核结果】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy stations={} changedStations={} result={} elapsedMs={} originalConflict={}",
                        terrain.length, changed, result.isPresent() ? "profile_ready" : "profile_rejected",
                        (System.nanoTime() - started) / 1_000_000L, original.conflict());
                if (result.isPresent()) return result;
            } catch (java.util.concurrent.CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                LOGGER.info("【固定走廊调坡候选未通过】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy stations={} changedStations={} result=profile_rejected elapsedMs={} conflict={}",
                        terrain.length, changed, (System.nanoTime() - started) / 1_000_000L, failure.toString());
            }
            // 局部改线仍围绕原始失败见证展开，候选提案不能掩盖原约束矛盾。
            throw original;
        }
    }

    private static boolean[] plannedWholeStepPairs(boolean[] planned, boolean[] crossing,
            ProfileDpSource.Constraints constraints, boolean[] retained) {
        if (planned == null && retained == null) return null;
        boolean[] pairs = retained == null ? new boolean[planned.length] : retained.clone();
        boolean any = false;
        for (int i = 0; i < pairs.length; i++) {
            // 跨越本体与桥头的净空下界仍按原规则验收，不能从高山许可取得水工陡坡。
            boolean deck = crossing != null && (crossing[i] || crossing[i + 1] || crossing[i + 2])
                    || constraints.deckFloor() != null && (constraints.deckFloor()[i] != Integer.MIN_VALUE
                    || constraints.deckFloor()[i + 1] != Integer.MIN_VALUE
                    || constraints.deckFloor()[i + 2] != Integer.MIN_VALUE);
            pairs[i] = !deck && (pairs[i] || planned != null && planned[i]);
            any |= pairs[i];
        }
        return any ? pairs : null;
    }

    private static Optional<int[]> solve(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, Function<List<Integer>, boolean[]> tunnels,
            Consumer<ProfileConflict> rejected, LongConsumer dpTiming, List<BlockPos> centers) {
        return solve(terrain, crossing, cut, fill, step, two, constraints, tunnels, rejected, dpTiming, centers, null);
    }

    private static Optional<int[]> solveSteepApproach(int[] terrain, boolean[] crossing, boolean[] gradeCrossing, int cut, int fill,
            ProfileDpSource.Constraints constraints, Function<List<Integer>, boolean[]> tunnels,
            ProfileConflict.Rejected failure, List<BlockPos> centers) {
        var conflict = failure.conflict();
        int entry = conflict.station(), limiter = conflict.limitingStation();
        if (conflict.reason() != ProfileConflict.Reason.LOCKED_HEIGHT
                || (entry != 0 && entry != terrain.length - 1) || !constraints.pinned(entry)
                || limiter < 0 || limiter >= terrain.length
                || (long) conflict.requiredMinY() - conflict.reachableMaxY() < MIN_STEEP_GRADE_DEFICIT) throw failure;
        int first = Math.min(entry, limiter), last = Math.max(entry, limiter);
        boolean[] wholeStepPairs = plannedWholeStepPairs(null, gradeCrossing, constraints,
                RoadProfileRecovery.retainedWholeStepPairs(centers));
        if (wholeStepPairs == null) wholeStepPairs = new boolean[Math.max(0, terrain.length - 2)];
        int eligible = 0;
        for (int i = first; i + 2 <= last; i++) {
            // 跨越和村口相邻的干地仍共用原窗口。水工站所在三站不能走陡坡豁免。
            if (gradeCrossing != null && (gradeCrossing[i] || gradeCrossing[i + 1] || gradeCrossing[i + 2])
                    || constraints.deckFloor() != null && (constraints.deckFloor()[i] != Integer.MIN_VALUE
                    || constraints.deckFloor()[i + 1] != Integer.MIN_VALUE
                    || constraints.deckFloor()[i + 2] != Integer.MIN_VALUE)) continue;
            wholeStepPairs[i] = true;
            eligible++;
        }
        if (eligible == 0) throw failure;
        var rejected = new ProfileConflict[1];
        var result = solve(terrain, crossing, cut, fill, 1, 1, constraints, tunnels,
                reason -> rejected[0] = reason, null, centers, wholeStepPairs);
        LOGGER.info("【高山整格接坡试算】 [ROAD-STEEP-APPROACH] entry={} fromStation={} toStation={} missingY={} allowedPairs={} result={} conflict={}",
                centers == null ? entry : centers.get(entry), first, last,
                conflict.requiredMinY() - conflict.reachableMaxY(), eligible,
                result.isPresent() ? "profile_ready" : "profile_rejected", rejected[0]);
        if (result.isEmpty()) throw failure;
        return result;
    }

    private static Optional<int[]> solve(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, Function<List<Integer>, boolean[]> tunnels,
            Consumer<ProfileConflict> rejected, LongConsumer dpTiming, List<BlockPos> centers, boolean[] wholeStepPairs) {
        return solve(terrain, crossing, cut, fill, step, two, constraints, tunnels, rejected, dpTiming, centers, wholeStepPairs, null);
    }

    private static Optional<int[]> solve(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, Function<List<Integer>, boolean[]> tunnels,
            Consumer<ProfileConflict> rejected, LongConsumer dpTiming, List<BlockPos> centers,
            boolean[] wholeStepPairs, int[] seed) {
        if (rejectCoveredPin(terrain, constraints, rejected)) return Optional.empty();
        if (constraints.deckFloor() != null) {
            for (int i = 0; i < terrain.length; i++) {
                if (constraints.pinned(i) && constraints.pin()[i] < constraints.deckFloor()[i]) {
                    // 固定入口低于通水净空时必须改线，不能把固定入口抬高或让甲板沉下去。
                    rejected.accept(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, i, i,
                            constraints.deckFloor()[i], constraints.pin()[i]));
                    return Optional.empty();
                }
            }
        }
        // 两次窗口检查只读边界；通过可行性证明后才为实际DP分配一次代价矩阵。
        var initial = ProfileDpSource.prepareBounds(terrain, crossing, cut, fill, step, two, constraints);
        // 最高合规包络只是用于找山体与洞口的预览，未通过下界证明前绝不作为成品返回。
        var preview = ProfileFeasibility.upperEnvelope(initial.hi(), step, two, wholeStepPairs);
        for (int i = 0; i < terrain.length; i++) {
            // 检查的是锁高存在性，洞口在零点以下也不许移动。
            if (initial.pinned(i) && preview[i] != initial.pin()[i]) {
                rejected.accept(conflictAt(ProfileConflict.Reason.LOCKED_HEIGHT, i, initial.pin()[i],
                        initial.hi(), preview[i], step, two, wholeStepPairs));
                return Optional.empty();
            }
        }
        int[] tunnelPreview = seed == null ? preview : seed;
        var excavation = tunnels.apply(Arrays.stream(tunnelPreview).boxed().toList());
        if (excavation.length != terrain.length) throw new IllegalArgumentException("隧道权限与站数不一致");
        var covered = new boolean[terrain.length];
        for (int i = 0; i < terrain.length; i++) {
            // 跨度包含地表洞口；只有真正埋入山体的洞身要求覆土，不能把洞口也压低八格。
            // 候选已标为短跨的站不能再用临时隧道放宽下界。
            boolean deck = constraints.deckFloor() != null && constraints.deckFloor()[i] != Integer.MIN_VALUE;
            // 桥内干列也属于桥面，不能用临时隧道绕过其高度下界。
            if (deck || crossing != null && crossing[i]) excavation[i] = false;
            covered[i] = constraints.covered(i)
                    || excavation[i] && (long) terrain[i] - tunnelPreview[i] >= constraints.minCover();
        }
        var adjusted = new ProfileDpSource.Constraints(constraints.pin(), covered, constraints.minCover(),
                constraints.deckFloor(), constraints.pinnedStations());
        if (rejectCoveredPin(terrain, adjusted, rejected)) return Optional.empty();
        var prepared = ProfileDpSource.prepareBounds(terrain, crossing, cut, fill, step, two, adjusted);
        var lower = prepared.lo().clone();
        var upper = prepared.hi();
        int floor = Math.min(Arrays.stream(lower).min().orElseThrow(), Arrays.stream(preview).min().orElseThrow());
        if (seed != null) {
            for (int i = 0; i < terrain.length; i++) {
                if (excavation[i]) floor = Math.min(floor, seed[i]);
            }
        }
        int openRepairs = 0, tunnelStations = 0;
        for (int i = 0; i < terrain.length; i++) {
            if (prepared.pinned(i)) continue;
            if (excavation[i]) {
                // 已选隧道的挖深不属于地表路预算；有限高度域仍由本路已采地形限定。
                lower[i] = floor;
                tunnelStations++;
            } else if (preview[i] < lower[i] && !(crossing != null && (wholeStepPairs != null || lower[i] > terrain[i]) && crossing[i])
                    && (constraints.deckFloor() == null || constraints.deckFloor()[i] == Integer.MIN_VALUE)) {
                // 施工端本来接纳有界局部路堑；只补到可行包络所必需的高度，不整体放大玩家设置。
                if (cut == 0 || (long) terrain[i] - preview[i] > RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH) {
                    LOGGER.warn("【纵断面复核仍超出地表施工预算】 station={} terrain={} requiredY={} cutLimit={}",
                            i, terrain[i], preview[i], RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH);
                    int allowedCut = cut == 0 ? 0 : RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH;
                    rejected.accept(conflictAt(ProfileConflict.Reason.CUT_BUDGET, i, terrain[i] - allowedCut,
                            initial.hi(), preview[i], step, two, wholeStepPairs));
                    return Optional.empty();
                }
                lower[i] = preview[i];
                openRepairs++;
            }
        }
        // 先以线性包络证明窗口有解，再付出 DP 成本；无解不调用旧平滑或提高填方。
        int[] reference = seed == null ? terrain : seed;
        var feasible = ProfileFeasibility.project(reference, lower, upper, step, two, wholeStepPairs);
        if (feasible.isEmpty()) {
            var roof = ProfileFeasibility.upperEnvelope(upper, step, two, wholeStepPairs);
            for (int i = 0; i < lower.length; i++) {
                if (lower[i] <= roof[i]) continue;
                rejected.accept(conflictAt(ProfileConflict.Reason.SLOPE_WINDOW, i, lower[i],
                        upper, roof[i], step, two, wholeStepPairs));
                return Optional.empty();
            }
            // 理论上包络应给出见证；若实现异常，保留独立分类，不捏造站号。
            rejected.accept(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
            return Optional.empty();
        }
        // 局部坡限已经在上下界投影中逐站验证。统一坡限的优化器无法表示这份窗口。
        if (wholeStepPairs != null) return feasible;
        var problem = new ProfileDpSolver.Problem(lower, upper,
                CostModel.fromTerrain(reference, lower, upper, CostModel.Settings.defaults(),
                        seed == null ? adjusted : null,
                        seed == null ? TargetProfileSolver.tunnelReference(centers, terrain.length, adjusted) : null), step,
                prepared.pin(), two, prepared.pinnedStations());
        long solveStarted = dpTiming == null ? 0L : System.nanoTime();
        Optional<int[]> optimized;
        try {
            optimized = ProfileDpSolver.solve(problem).map(ProfileDpSolver.Solution::profile);
        } finally {
            if (dpTiming != null) dpTiming.accept(System.nanoTime() - solveStarted);
        }
        LOGGER.info("【纵断面施工窗口复核通过】 stations={} tunnelStations={} localOpenRepairs={} optimized={}",
                terrain.length, tunnelStations, openRepairs, optimized.isPresent());
        // 数学投影已经逐站证明上下界和两种坡限；优化器未返回时可采用同一新版可行解。
        return optimized.isPresent() ? optimized : feasible;
    }

    private static boolean rejectCoveredPin(int[] terrain, ProfileDpSource.Constraints constraints,
                                            Consumer<ProfileConflict> rejected) {
        for (int i = 0; i < terrain.length; i++) {
            if (!constraints.pinned(i) || !constraints.covered(i)) continue;
            int limit = terrain[i] - constraints.minCover();
            if (constraints.pin()[i] <= limit) continue;
            // 同站锁高与覆土互斥，扩大寻路采样不会改变这两个输入。
            rejected.accept(new ProfileConflict(ProfileConflict.Reason.COVER, i, i, constraints.pin()[i], limit));
            return true;
        }
        return false;
    }

    /**
     * 从已传播的上界反查限制站；只在失败后做一趟线性扫描。
     * 每两步可走一条隔站边，或走两条相邻边，取较严格的高差约束。
     */
    private static ProfileConflict conflictAt(ProfileConflict.Reason reason, int station, int minY,
                                              int[] upper, int maxY, int step, int perTwo, boolean[] wholeStepPairs) {
        int adjacent = perTwo < 0 ? step : Math.min(step, perTwo);
        // 优先站点本身；窗口自身冲突时，不应误称由远处同值上界导致。
        int limiting = station;
        if (upper[station] != maxY) {
            // 整格许可只放宽部分隔站边，须沿同一带权链反查，统一坡限公式会虚报附近旧站。
            long[] distance = new long[upper.length];
            for (int i = station - 1; i >= 0; i--) {
                distance[i] = distance[i + 1] + adjacent;
                if (perTwo >= 0 && i + 2 <= station) {
                    int pair = wholeStepPairs != null && wholeStepPairs[i] ? 2 : perTwo;
                    distance[i] = Math.min(distance[i], distance[i + 2] + pair);
                }
            }
            for (int i = station + 1; i < upper.length; i++) {
                distance[i] = distance[i - 1] + adjacent;
                if (perTwo >= 0 && i - 2 >= station) {
                    int pair = wholeStepPairs != null && wholeStepPairs[i - 2] ? 2 : perTwo;
                    distance[i] = Math.min(distance[i], distance[i - 2] + pair);
                }
            }
            for (int i = 0; i < upper.length; i++) {
                if ((long) upper[i] + distance[i] == maxY) {
                    limiting = i;
                    break;
                }
            }
        }
        return new ProfileConflict(reason, station, limiting, minY, maxY);
    }
}
