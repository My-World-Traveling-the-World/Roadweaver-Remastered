/* 文件职责：地表窗口无解时，先确认实际隧道足迹，再在施工许可范围内重新求解。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.CostModel;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSolver;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

/** 在固定走廊内先检验可行性，再依据真实隧道许可修复地形窗口，必要时使用已登记的接坡候选。 */
final class TargetProfileRepair implements TargetProfileSolver.Solver {
    private static final int MIN_STEEP_GRADE_DEFICIT = 12;

    static boolean mountainEndpoint(ProfileConflict conflict, int size) {
        return conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT
                && (conflict.station() == 0 || conflict.station() == size - 1)
                && conflict.limitingStation() >= 0 && conflict.limitingStation() < size
                && Math.abs(conflict.station() - conflict.limitingStation()) >= 2
                && (long) conflict.requiredMinY() - conflict.reachableMaxY() >= MIN_STEEP_GRADE_DEFICIT;
    }

    /** 短接坡仍走原有次数和缺额预算；长坡量实际可用站数，桥涵仍由 permitApproach 排除。 */
    static boolean longApproach(ProfileConflict conflict, int[] upper) {
        int entry = conflict.station(), limiter = conflict.limitingStation();
        if (limiter < 0 || limiter >= upper.length || entry != 0 && entry != upper.length - 1) return false;
        int length = Math.abs(entry - limiter);
        return length > 2 * GradeCap.riseStations(GradeCap.current())
                && (long) conflict.requiredMinY() - upper[limiter] <= length / 2;
    }

    /** 村口短折返的两条腿共用路面。在重合列两侧留出两个缓坡窗口，再把余下坡长均匀用到限制站。 */
    static int[] approachPreference(List<BlockPos> centers, int entry, int limiter, int pinY,
            int[] terrain, int fill, int[] seed) {
        if (centers == null || centers.size() != terrain.length) return seed;
        int direction = Integer.signum(limiter - entry);
        int length = Math.abs(limiter - entry);
        int shoulder = 2 * GradeCap.riseStations(GradeCap.current());
        int platform = 0;
        for (int i = 2; i <= shoulder && i + shoulder < length; i++) {
            var here = centers.get(entry + i * direction);
            for (int j = 0; j < i - 1; j++) {
                var earlier = centers.get(entry + j * direction);
                // 回头弯的两腿即使相隔一格，普通路幅也会重叠。排除相邻站及普通的直角转弯。
                int distance = Math.abs(here.getX() - earlier.getX()) + Math.abs(here.getZ() - earlier.getZ());
                if (distance == 0 || distance == 1 && i - j >= 3) {
                    platform = i + shoulder;
                    break;
                }
            }
        }
        int target = terrain[limiter] + fill / 2;
        if (target >= pinY || pinY - target > length - platform) return seed;
        if (platform == 0) {
            // 普通弯道也可能共用路肩。入口两个坡窗已比均匀下坡多降至少两格时，
            // 把落差分摊至实际限制站，避免相距数站的两块铺面互相占用净空。
            if (seed == null || seed[entry] != pinY || length <= shoulder) return seed;
            int expected = pinY + (int) Math.round((double) (target - pinY) * shoulder / length);
            if (expected - seed[entry + direction * shoulder] < 2) return seed;
        }
        int[] preferred = (seed == null ? terrain : seed).clone();
        for (int i = 0; i <= length; i++) {
            double fraction = (double) Math.max(0, i - platform) / (length - platform);
            preferred[entry + direction * i] = pinY + (int) Math.round((target - pinY) * fraction);
        }
        return preferred;
    }

    /** 仅两个目标坡窗内、缺少不超过两格高程的冲突，才在原施工上下界内试算短坡。 */
    static boolean minorGradeConflict(ProfileConflict conflict, int size) {
        int station = conflict.station(), limiter = conflict.limitingStation();
        long missing = (long) conflict.requiredMinY() - conflict.reachableMaxY();
        return (conflict.reason() == ProfileConflict.Reason.SLOPE_WINDOW
                || conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT
                || conflict.reason() == ProfileConflict.Reason.CUT_BUDGET)
                && station >= 0 && station < size && limiter >= 0 && limiter < size
                && Math.abs(station - limiter) >= 2
                && Math.abs((long) station - limiter) <= 2L * GradeCap.riseStations(GradeCap.current())
                && missing > 0 && missing <= 2;
    }

    private final Function<ProfileDpSource.Constraints, Options> prepare;
    private ProfileFailureSnapshot.Projection failureProjection;
    private boolean[] selected;

    /** 每次正式修复独占一个求解器，取得实际锁高后再准备旧式候选。 */
    TargetProfileRepair(Function<ProfileDpSource.Constraints, Options> prepare) {
        this.prepare = prepare;
    }

    ProfileFailureSnapshot.Projection failureProjection() { return failureProjection; }

    /** 拒绝类型由既有施工边界识别，诊断输入层只接收标量，避免增加反向层依赖。 */
    static ProfileFailureSnapshot.Conflict failureWitness(RuntimeException failure) {
        if (!(failure instanceof ProfileConflict.Rejected rejected)) return null;
        var value = rejected.conflict();
        return new ProfileFailureSnapshot.Conflict(value.reason().name(), value.station(), value.limitingStation(),
                value.requiredMinY(), value.reachableMaxY());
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
        return new RepairWindow(terrain, crossing, cut, fill, step, two, constraints, null, null)
                .solve(tunnels, ignored -> {}, null, null, null, true);
    }

    /** 直接重放被拒的那次投影，不读取当前线程的候选、路网或游戏世界。 */
    static Optional<int[]> replay(ProfileFailureSnapshot snapshot) {
        var projection = snapshot.projection();
        var pairs = projection == null ? new boolean[0] : projection.wholeStepPairs();
        var preferred = projection == null ? new int[0] : projection.preferredY();
        var crossings = projection == null ? snapshot.crossing() : projection.gradeCrossing();
        var excavation = projection == null ? new boolean[0] : projection.excavation();
        var options = new Options(null, null, false, null, crossings.length == 0 ? null : crossings,
                null, null, null);
        var window = new RepairWindow(snapshot.terrain(), snapshot.crossing(), snapshot.cut(), snapshot.fill(),
                snapshot.step(), snapshot.perTwo(), snapshot.constraints(), options, null);
        return window.solve(preview -> {
            if (excavation.length == 0) throw new IllegalStateException("快照缺少本轮选洞结果");
            return excavation;
        }, conflict -> { throw new ProfileConflict.Rejected(conflict); }, null,
                pairs.length == 0 ? null : pairs, preferred.length == 0 ? null : preferred, true);
    }

    /** 本次求解的可选策略整体传递，避免重载隐式修改隧道与接坡默认值。 */
    record Options(LongConsumer windowTiming, LongConsumer dpTiming, boolean allowSteepApproach,
                   boolean[] plannedWholeStepPairs, boolean[] gradeCrossing, Supplier<int[]> fixedCorridor,
                   Function<List<Integer>, boolean[]> tunnels, List<BlockPos> centers, int[] preferredProfile) {
        Options(LongConsumer windowTiming, LongConsumer dpTiming, boolean allowSteepApproach,
                boolean[] plannedWholeStepPairs, boolean[] gradeCrossing, Supplier<int[]> fixedCorridor,
                Function<List<Integer>, boolean[]> tunnels, List<BlockPos> centers) {
            this(windowTiming, dpTiming, allowSteepApproach, plannedWholeStepPairs, gradeCrossing,
                    fixedCorridor, tunnels, centers, null);
        }
    }

    static Optional<int[]> solveForRoad(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints, Options options) {
        return new TargetProfileRepair(ignored -> options).solve(terrain, crossing, cut, fill, step, two, constraints);
    }

    @Override public Optional<int[]> solve(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
            ProfileDpSource.Constraints constraints) {
        failureProjection = null;
        selected = null;
        var options = prepare.apply(constraints);
        var windowTiming = options.windowTiming();
        var dpTiming = options.dpTiming();
        boolean allowSteepApproach = options.allowSteepApproach();
        var plannedWholeStepPairs = options.plannedWholeStepPairs();
        var gradeCrossing = options.gradeCrossing();
        var fixedCorridor = options.fixedCorridor();
        var tunnels = options.tunnels();
        var centers = options.centers();
        var window = new RepairWindow(terrain, crossing, cut, fill, step, two, constraints, options, this);
        long started = windowTiming == null ? 0L : System.nanoTime();
        try {
            Function<List<Integer>, boolean[]> physicalTunnels = preview -> {
                var selected = tunnels.apply(preview).clone();
                net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
                if (gradeCrossing != null) {
                    for (int i = 0; i < selected.length; i++) {
                        if (gradeCrossing[i]) selected[i] = false;
                    }
                }
                this.selected = selected;
                return selected;
            };
            boolean[] retainedPairs = step == 1 && two == 1 ? RoadProfileRecovery.retainedWholeStepPairs(centers) : null;
            boolean hasPlannedGrade = allowSteepApproach && plannedWholeStepPairs != null;
            boolean[] plannedPairs = step == 1 && two == 1
                    ? plannedWholeStepPairs(allowSteepApproach ? plannedWholeStepPairs : null,
                            gradeCrossing, constraints, retainedPairs) : null;
            // 末次旧式剖面直接投影到同一施工窗口，沿用候选偏好且省去再次分配DP代价矩阵。
            Supplier<Optional<int[]>> solve = () -> options.preferredProfile() == null
                    ? window.solveWithFixedCorridor(physicalTunnels, dpTiming, plannedPairs, fixedCorridor)
                    : window.solve(physicalTunnels, window.rejecting(plannedPairs, options.preferredProfile()),
                            null, plannedPairs, options.preferredProfile(), false);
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
            }
            try {
                var result = solve.get();
                if (result.isPresent()) ProfileCandidateScope.rememberGradePermissions(centers, plannedPairs);
                return result;
            } catch (ProfileConflict.Rejected failure) {
                if (!allowSteepApproach || step != 1 || two != 1) throw failure;
                return window.solveSteepApproach(physicalTunnels, failure, options.preferredProfile());
            }
        } catch (ProfileConflict.Rejected failure) {
            // 旧式末次投影没有外层改线会话，须在单位站序仍可用时交接精确冲突列。
            var conflict = failure.conflict();
            if (options.preferredProfile() == null || centers == null || conflict.repairCenter() != null) throw failure;
            int index = RoadProfileRecovery.repairStation(conflict, centers.size());
            if (index < 0) throw failure;
            throw new ProfileConflict.Rejected(conflict.atRepairCenter(centers.get(index)));
        } finally {
            // 早退和冲突也占用纵断面预算，仍需计入总窗口。
            if (windowTiming != null) windowTiming.accept(System.nanoTime() - started);
        }
    }

    private static boolean[] plannedWholeStepPairs(boolean[] planned, boolean[] crossing,
            ProfileDpSource.Constraints constraints, boolean[] retained) {
        if (planned == null && retained == null) return null;
        boolean[] pairs = retained == null ? new boolean[planned.length] : retained.clone();
        boolean any = false;
        for (int i = 0; i < pairs.length; i++) {
            pairs[i] = (pairs[i] || planned != null && planned[i]) && !crossesDeck(i, crossing, constraints);
            any |= pairs[i];
        }
        return any ? pairs : null;
    }

    /** 两段共用三站，只要其中一站需要过水净空，就保留普通坡限。 */
    private static boolean crossesDeck(int start, boolean[] crossing, ProfileDpSource.Constraints constraints) {
        int[] deck = constraints.deckFloor();
        for (int i = start; i <= start + 2; i++) {
            if (crossing != null && crossing[i] || deck != null && deck[i] != Integer.MIN_VALUE) return true;
        }
        return false;
    }

    static int permitApproach(boolean[] pairs, int first, int last, boolean[] crossing,
            ProfileDpSource.Constraints constraints) {
        int eligible = 0;
        for (int i = first; i + 2 <= last; i++) {
            if (pairs[i] || crossesDeck(i, crossing, constraints)) continue;
            pairs[i] = true;
            eligible++;
        }
        return eligible;
    }

    /** 本次修复共享的地形、施工预算和固定约束，走廊回退与接坡只交接变化的策略。 */
    private record RepairWindow(int[] terrain, boolean[] crossing, int cut, int fill, int step, int two,
                                ProfileDpSource.Constraints constraints, Options options, TargetProfileRepair owner) {
        private List<BlockPos> centers() {
            return options == null ? null : options.centers();
        }

        /** 备用走廊和接坡试算失败时仍上抛首个冲突，快照也必须与该次冲突一一对应。 */
        private Consumer<ProfileConflict> rejecting(boolean[] pairs, int[] preferred) {
            return conflict -> {
                if (owner.failureProjection == null) {
                    String source = ProfileCandidateScope.requested(centers()) ? ProfileCandidateScope.source()
                            : options.preferredProfile() != null ? "legacy_final" : "terrain";
                    owner.failureProjection = new ProfileFailureSnapshot.Projection(source,
                            preferred == null ? new int[0] : preferred, pairs == null ? new boolean[0] : pairs,
                            options.gradeCrossing() == null ? new boolean[0] : options.gradeCrossing(),
                            owner.selected == null ? new boolean[0] : owner.selected);
                }
                throw new ProfileConflict.Rejected(conflict);
            };
        }

        private Optional<int[]> solveWithFixedCorridor(Function<List<Integer>, boolean[]> tunnels,
                LongConsumer dpTiming, boolean[] wholeStepPairs, Supplier<int[]> proposal) {
            var centers = centers();
            if (ProfileCandidateScope.requested(centers)) {
                int[] reference = ProfileCandidateScope.reference(centers, proposal);
                if (reference == null || reference.length != terrain.length) {
                    throw new IllegalArgumentException("完整走廊候选缺少对应站序的高程提案");
                }
                LOGGER.info("【完整走廊提案进入真实约束投影】 [ROAD-FIXED-CORRIDOR] source={} stations={} reference=proposal constraints=retained",
                        ProfileCandidateScope.source(), terrain.length);
                return solve(tunnels, rejecting(wholeStepPairs, reference), dpTiming, wholeStepPairs, reference, true);
            }
            // 备用走廊只改变选洞和土方偏好，锁高、坡限和接坡预检由两次试算共用。
            var reject = rejecting(wholeStepPairs, null);
            var initial = preview(wholeStepPairs, reject);
            try {
                return project(initial, tunnels, reject, dpTiming, null, true);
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
                    var result = project(initial, tunnels,
                            conflict -> { throw new ProfileConflict.Rejected(conflict); }, dpTiming, seed, true);
                    LOGGER.info("【固定走廊调坡候选复核结果】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy stations={} changedStations={} result={} elapsedMs={} originalConflict={}",
                            terrain.length, changed, result.isPresent() ? "profile_ready" : "profile_rejected",
                            (System.nanoTime() - started) / 1_000_000L, original.conflict());
                    if (result.isPresent()) return result;
                } catch (java.util.concurrent.CancellationException cancelled) {
                    throw cancelled;
                } catch (RuntimeException failure) {
                    net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
                    LOGGER.info("【固定走廊调坡候选未通过】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_legacy stations={} changedStations={} result=profile_rejected elapsedMs={} conflict={}",
                            terrain.length, changed, (System.nanoTime() - started) / 1_000_000L, failure.toString());
                }
                // 局部改线仍围绕原始失败见证展开，候选提案不能掩盖原约束矛盾。
                throw original;
            }
        }

        private Optional<int[]> solveSteepApproach(Function<List<Integer>, boolean[]> tunnels, ProfileConflict.Rejected failure,
                int[] seed) {
            var centers = centers();
            var gradeCrossing = options.gradeCrossing();
            var conflict = failure.conflict();
            boolean[] wholeStepPairs = plannedWholeStepPairs(options.plannedWholeStepPairs(), gradeCrossing, constraints,
                    RoadProfileRecovery.retainedWholeStepPairs(centers));
            if (wholeStepPairs == null) wholeStepPairs = new boolean[Math.max(0, terrain.length - 2)];
            int minorCount = 0;
            while (true) {
                int entry = conflict.station(), limiter = conflict.limitingStation();
                boolean minor = minorGradeConflict(conflict, terrain.length);
                boolean mountainEnd = minorCount == 0 && mountainEndpoint(conflict, terrain.length)
                        && constraints.pinned(entry);
                if (!ProfileCandidateScope.hasRecoveryTime() || !minor && !mountainEnd) throw failure;
                if (minor && ++minorCount > ProfileCandidateScope.remainingMinorGradeExceptions()) throw failure;
                int first = Math.min(entry, limiter), last = Math.max(entry, limiter);
                int eligible = permitApproach(wholeStepPairs, first, last, gradeCrossing, constraints);
                if (eligible == 0) throw failure;
                var rejected = new ProfileConflict[1];
                var preferred = mountainEnd ? approachPreference(centers, entry, limiter,
                        constraints.pin()[entry], terrain, fill, seed) : seed;
                Consumer<ProfileConflict> recordFailure = reason -> rejected[0] = reason;
                var initial = preview(wholeStepPairs, recordFailure);
                var result = project(initial, tunnels, recordFailure, null, preferred, preferred == null);
                // 平台只是偏好。真实洞壳或桥面不容纳时，仍允许原剖面在同一预算内竞争。
                if (initial != null && result.isEmpty() && preferred != seed && ProfileCandidateScope.hasRecoveryTime()) {
                    rejected[0] = null;
                    result = project(initial, tunnels, recordFailure, null, seed, seed == null);
                }
                LOGGER.info("【局部整格接坡试算】 [ROAD-STEEP-APPROACH] entry={} fromStation={} toStation={} missingY={} allowedPairs={} result={} conflict={}",
                        centers == null ? entry : centers.get(entry), first, last,
                        (long) conflict.requiredMinY() - conflict.reachableMaxY(), eligible,
                        result.isPresent() ? "profile_ready" : "profile_rejected", rejected[0]);
                if (result.isPresent()) {
                    ProfileCandidateScope.rememberMinorGradeExceptions(minorCount);
                    ProfileCandidateScope.rememberGradePermissions(centers, wholeStepPairs);
                    if (minorCount > 0) LOGGER.info("【短坡例外已通过原施工上下界，保持相邻落脚可通行】 [ROAD-PROFILE-GRADE-EXCEPTION] windows={} remaining={}",
                            minorCount, ProfileCandidateScope.remainingMinorGradeExceptions());
                    return result;
                }
                // 只继续处理下一处短坡。全部通过后才消费例外数量，失败试算不占用后续额度。
                if (!minor || rejected[0] == null) throw failure;
                conflict = rejected[0];
            }
        }

        /** 先证明施工窗口可行，再优化土方，沿用同一地形、固定高度和坡限。 */
        private Optional<int[]> solve(Function<List<Integer>, boolean[]> tunnels, Consumer<ProfileConflict> rejected,
                LongConsumer dpTiming, boolean[] wholeStepPairs, int[] seed, boolean optimize) {
            return project(preview(wholeStepPairs, rejected), tunnels, rejected, dpTiming, seed, optimize);
        }

        /** 高度按位取反后沿同一坡限图传播上界，再取反即为能接回指定锁高站的最低路面。 */
        private int[] approachEnvelope(ProfileSlopeLimits slopes, IntUnaryOperator minimum) {
            int[] inverse = new int[terrain.length];
            for (int i = 0; i < inverse.length; i++) {
                inverse[i] = ~minimum.applyAsInt(i);
            }
            int[] floor = slopes.upperEnvelope(inverse);
            for (int i = 0; i < floor.length; i++) floor[i] = ~floor[i];
            return floor;
        }

        /** 仅为固定路口接坡补足必需的路堤高度。低于普通填方标准的预算继续按原值执行。 */
        private int[] approachFloor(ProfileSlopeLimits slopes, ProfileDpSolver.Problem initial, int[] preview) {
            if (fill < RoadConstructionSafety.MAX_FILL_DEPTH || fill >= RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH
                    || constraints.gradeWindow() == null) return null;
            int last = terrain.length - 1;
            boolean startBlocked = constraints.pinned(0) && preview[0] < initial.pin()[0];
            boolean endBlocked = constraints.pinned(last) && preview[last] < initial.pin()[last];
            if (!startBlocked && !endBlocked) return null;
            var floor = approachEnvelope(slopes, i -> startBlocked && i == 0 || endBlocked && i == last
                    ? constraints.pin()[i] : Integer.MIN_VALUE);
            int[] ceiling = constraints.ceilingY();
            boolean[] gradeCrossing = options == null ? null : options.gradeCrossing();
            for (int i = 0; i <= last; i++) {
                if (floor[i] <= initial.hi()[i]) continue;
                if (initial.pinned(i) || constraints.covered(i) || crossing != null && crossing[i]
                        || gradeCrossing != null && gradeCrossing[i]
                        || constraints.deckFloor() != null && constraints.deckFloor()[i] != Integer.MIN_VALUE
                        || ceiling != null && floor[i] > ceiling[i]
                        || (long) floor[i] - terrain[i] > RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH) return null;
            }
            return floor;
        }

        private record Preview(ProfileSlopeLimits slopes, boolean[] wholeStepPairs, int[] roof, int[] approach) {}

        /** 先校验原有锁高。低洼地只在端点确实无法接回时试算路堤，失败时保留原限制站。 */
        private Preview preview(boolean[] wholeStepPairs, Consumer<ProfileConflict> rejected) {
            if (rejectPinnedRoof(terrain, constraints, rejected)) return null;
            if (constraints.deckFloor() != null) {
                for (int i = 0; i < terrain.length; i++) {
                    if (constraints.pinned(i) && constraints.pin()[i] < constraints.deckFloor()[i]) {
                        // 固定入口低于通水净空时必须改线，不能把固定入口抬高或让甲板沉下去。
                        rejected.accept(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, i, i,
                                constraints.deckFloor()[i], constraints.pin()[i]));
                        return null;
                    }
                }
            }
            var slopes = new ProfileSlopeLimits(terrain.length, step, two, wholeStepPairs, constraints.gradeWindow());
            var initial = ProfileDpSource.prepareBounds(terrain, crossing, cut, fill, step, two, constraints);
            var preview = slopes.upperEnvelope(initial.hi());
            var approach = approachFloor(slopes, initial, preview);
            if (approach != null) {
                for (int i = 0; i < terrain.length; i++) initial.hi()[i] = Math.max(initial.hi()[i], approach[i]);
                preview = slopes.upperEnvelope(initial.hi());
            }
            for (int i = 0; i < terrain.length; i++) {
                // 检查的是锁高存在性，洞口在零点以下也不许移动。
                if (initial.pinned(i) && preview[i] != initial.pin()[i]) {
                    rejected.accept(conflictAt(ProfileConflict.Reason.LOCKED_HEIGHT, i, initial.pin()[i],
                            initial.hi(), preview[i], slopes));
                    return null;
                }
            }
            return new Preview(slopes, wholeStepPairs, preview, approach);
        }

        /** 只修正选洞的试算高度。原剖面仍用作投影偏好，已有洞身和岩层上界由施工窗口独立约束。 */
        private int[] tunnelPreview(int[] seed, int[] roof, ProfileSlopeLimits slopes) {
            if (seed == null) return roof;
            int[] trial = seed.clone();
            boolean checkApproach = false;
            for (int i = 0; i < terrain.length; i++) {
                if ((long) terrain[i] - roof[i] > RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH) {
                    trial[i] = Math.min(seed[i], roof[i]);
                }
                // 初稿低于可行上界时可能凭空锁出一段深洞，迫使邻近的固定路口一起下沉。
                if (!constraints.covered(i) && trial[i] < roof[i]
                        && (long) terrain[i] - trial[i] >= constraints.minCover()) checkApproach = true;
            }
            int[] deck = constraints.deckFloor();
            if (checkApproach && (constraints.pin() != null || deck != null)) {
                // 即使桥面没有锁死，洞身也得有足够的爬升距离接回过水净空下界。
                int[] floor = approachEnvelope(deck == null ? slopes : slopes.withCrossingApproaches(),
                        i -> constraints.pinned(i) ? constraints.pin()[i]
                        : deck == null ? Integer.MIN_VALUE : deck[i]);
                for (int i = 0; i < trial.length; i++) {
                    trial[i] = Math.max(trial[i], Math.min(roof[i], floor[i]));
                }
            }
            return trial;
        }

        private Optional<int[]> project(Preview initial, Function<List<Integer>, boolean[]> tunnels,
                Consumer<ProfileConflict> rejected, LongConsumer dpTiming, int[] seed, boolean optimize) {
            if (initial == null) return Optional.empty();
            var slopes = initial.slopes();
            var wholeStepPairs = initial.wholeStepPairs();
            var preview = initial.roof();
            int[] tunnelPreview = tunnelPreview(seed, preview, slopes);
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
                    constraints.deckFloor(), constraints.pinnedStations(), constraints.gradeWindow(), constraints.ceilingY());
            if (rejectPinnedRoof(terrain, adjusted, rejected)) return Optional.empty();
            var prepared = ProfileDpSource.prepareBounds(terrain, crossing, cut, fill, step, two, adjusted);
            var lower = prepared.lo().clone();
            var upper = prepared.hi();
            if (initial.approach() != null) {
                for (int i = 0; i < terrain.length; i++) {
                    if (!covered[i]) upper[i] = Math.max(upper[i], initial.approach()[i]);
                }
            }
            // 选洞只能收紧上界。覆土压到原可达包络以下时，须先重算洞口两侧必需的明挖深度。
            for (int i = 0; i < terrain.length; i++) {
                if (upper[i] < preview[i]) {
                    preview = slopes.upperEnvelope(upper);
                    break;
                }
            }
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
                                upper, preview[i], slopes));
                        return Optional.empty();
                    }
                    lower[i] = preview[i];
                    openRepairs++;
                }
            }
            // 先联合传播全部坡限证明窗口有解，再优化土方偏好。
            int[] reference = seed == null ? terrain : seed;
            var feasible = slopes.project(reference, lower, upper);
            if (feasible.isEmpty()) {
                for (int i = 0; i < lower.length; i++) {
                    if (lower[i] <= preview[i]) continue;
                    rejected.accept(conflictAt(ProfileConflict.Reason.SLOPE_WINDOW, i, lower[i],
                            upper, preview[i], slopes));
                    return Optional.empty();
                }
                // 理论上包络应给出见证；若实现异常，保留独立分类，不捏造站号。
                rejected.accept(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
                return Optional.empty();
            }
            if (wholeStepPairs != null && options != null && options.allowSteepApproach()
                    && options.plannedWholeStepPairs() == null && !ProfileCandidateScope.requested(centers())) {
                feasible = Optional.of(slopes.smoothApproach(feasible.orElseThrow(), lower, upper,
                        wholeStepPairs, GradeCap.riseStations(GradeCap.current())));
            }
            // 短反坡逐段复用投影的坡限图，局部整格接坡许可只作用于标记的路段。
            if (!optimize) {
                int[] profile = feasible.orElseThrow();
                // 连续反坡有两种削平顺序。洞内先削峰，减少临空路肩填方并多留一层覆土。
                if (tunnelStations > 0) profile = levelShortBumps(profile, slopes, lower, upper, excavation, true);
                return Optional.of(levelShortBumps(profile, slopes, lower, upper, excavation, false));
            }
            // 统一坡限的优化器无法表示局部整格接坡窗口。
            if (wholeStepPairs != null) return feasible;
            var problem = new ProfileDpSolver.Problem(lower, upper,
                    CostModel.fromTerrain(reference, lower, upper, CostModel.Settings.defaults(),
                            seed == null ? adjusted : null,
                            seed == null ? TargetProfileSolver.tunnelReference(centers(), terrain.length, adjusted) : null), step,
                    prepared.pin(), two, prepared.pinnedStations());
            long solveStarted = dpTiming == null ? 0L : System.nanoTime();
            Optional<int[]> optimized;
            try {
                optimized = ProfileDpSolver.solve(problem).map(ProfileDpSolver.Solution::profile)
                        .flatMap(profile -> slopes.project(profile, lower, upper));
            } finally {
                if (dpTiming != null) dpTiming.accept(System.nanoTime() - solveStarted);
            }
            LOGGER.info("【纵断面施工窗口复核通过】 stations={} tunnelStations={} localOpenRepairs={} optimized={}",
                    terrain.length, tunnelStations, openRepairs, optimized.isPresent());
            // 投影已证明全部上下界与坡限；优化器未返回时采用已求出的可行剖面。
            return optimized.isPresent() ? optimized : feasible;
        }

        /** 短于一段正常坡长的单格峰谷按各自的施工窗口消除，保留洞口和过水段原高。 */
        private int[] levelShortBumps(int[] profile, ProfileSlopeLimits slopes, int[] lower, int[] upper,
                                     boolean[] excavation, boolean tunnelPeaksOnly) {
            int run = GradeCap.riseStations(GradeCap.current());
            int[] candidate = profile;
            for (int start = 1; start + 1 < profile.length;) {
                int end = start + 1;
                while (end < profile.length && profile[end] == profile[start]) end++;
                int target = profile[start - 1];
                // 连两侧接点都贴地时沿用天然坡形。其他短反坡允许在本段预算内多挖填一层。
                if ((!tunnelPeaksOnly || excavation[start] && profile[start] > target)
                        && end < profile.length && end - start < run && target == profile[end]
                        && Math.abs(target - profile[start]) == 1 && candidate[start - 1] == target
                        && !Arrays.equals(profile, start - 1, end + 1, terrain, start - 1, end + 1)
                        && canLevel(start, end, target, lower, upper, excavation)
                        && slopes.allowsPlateau(candidate, start, end, target)) {
                    if (candidate == profile) candidate = profile.clone();
                    Arrays.fill(candidate, start, end, target);
                }
                start = end;
            }
            return candidate;
        }

        private boolean canLevel(int start, int end, int target, int[] lower, int[] upper, boolean[] excavation) {
            for (int i = start; i < end; i++) {
                // 洞内的覆土和锁高已计入上下界，只有接地洞口需要保留原来的接坡位置。
                if (target < lower[i] || target > upper[i]
                        || excavation[i] && (!excavation[i - 1] || !excavation[i + 1])
                        || constraints.covered(i) && !excavation[i]
                        || crossing != null && crossing[i]
                        || options.gradeCrossing() != null && options.gradeCrossing()[i]) return false;
            }
            return true;
        }
    }

    private static boolean rejectPinnedRoof(int[] terrain, ProfileDpSource.Constraints constraints,
                                            Consumer<ProfileConflict> rejected) {
        int[] ceiling = constraints.ceilingY();
        for (int i = 0; i < terrain.length; i++) {
            if (constraints.pinned(i) && ceiling != null && constraints.pin()[i] > ceiling[i]) {
                rejected.accept(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT,
                        i, i, constraints.pin()[i], ceiling[i]));
                return true;
            }
            if (!constraints.pinned(i) || !constraints.covered(i)) continue;
            int limit = terrain[i] - constraints.minCover();
            if (constraints.pin()[i] <= limit) continue;
            // 同站锁高与覆土互斥，扩大寻路采样不会改变这两个输入。
            rejected.accept(new ProfileConflict(ProfileConflict.Reason.COVER, i, i, constraints.pin()[i], limit));
            return true;
        }
        return false;
    }

    /** 从本次实际使用的坡限图反查限制站，供局部改线定位矛盾区间。 */
    private static ProfileConflict conflictAt(ProfileConflict.Reason reason, int station, int minY,
                                              int[] upper, int maxY, ProfileSlopeLimits slopes) {
        return new ProfileConflict(reason, station, slopes.limitingStation(station, upper, maxY), minY, maxY);
    }
}
