/* 文件职责：在当前道路恢复期间交接完整走廊提案和局部高山资格，退出立即恢复父作用域。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.util.RouteFailureScope;

/** 候选偏好与真实硬约束分开传递，不能通过草稿高度隐式授予整格坡许可。 */
public final class ProfileCandidateScope {
    private record Request(List<BlockPos> centers, int[] reference, String source) {}
    private record Permission(List<BlockPos> candidate, boolean wholeSteps) {}
    private record Vertical(List<BlockPos> candidate, boolean wholeSteps) {}
    private record Recoverable(java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> action)
            implements java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> {
        @Override public RoadProfileRecovery.Profile apply(List<RoadSegmentPlacement> line) { return action.apply(line); }
    }
    private static final class Route {
        private final Set<List<BlockPos>> available = new HashSet<>();
        private final Set<List<BlockPos>> attempted = new HashSet<>();
        private final Set<Vertical> vertical = new HashSet<>();
        private final BooleanSupplier recoveryTrial;
        private final Map<List<BlockPos>, boolean[]> approvedGrades;
        private final Recovery recovery;
        private final long deadline;

        private Route(BooleanSupplier recoveryTrial, Map<List<BlockPos>, boolean[]> approvedGrades, Recovery recovery,
                      long deadline) {
            this.recoveryTrial = recoveryTrial;
            this.approvedGrades = approvedGrades;
            this.recovery = recovery;
            this.deadline = deadline;
        }
    }
    private static final class Recovery {
        private long firstDeadline = Long.MAX_VALUE;
        private long windowNanos;
        private int gradeExceptions;
        private FailedProfile failedProfile;
        private FailedProfile firstFailedProfile;
        private RoadProfileRecovery.Profile usableProfile;
        private List<RoadSegmentPlacement> original;
        private VerifiedPlatform platform;

        /** 采样、跨度提取和首稿求坡可能比整个恢复窗口还慢。只在首次局修检查时启动候选计时。 */
        private long deadline() {
            if (windowNanos == 0) return firstDeadline;
            if (firstDeadline == Long.MAX_VALUE) firstDeadline = RuntimeLoadPolicy.backgroundTimeNanos() + windowNanos;
            return RuntimeLoadPolicy.wallDeadlineNanos(firstDeadline);
        }
    }
    record FailedProfile(ProfileFailureSnapshot snapshot, List<RoadSpan> spans) {}
    record VerifiedPlatform(RoadProfileRecovery.Profile profile, GradeState grades, int station) {}
    private static final ThreadLocal<Route> ROUTE = new ThreadLocal<>();
    private static final ThreadLocal<Request> REQUEST = new ThreadLocal<>();
    private static final ThreadLocal<Permission> PERMISSION = new ThreadLocal<>();

    private ProfileCandidateScope() {}

    static void rememberProfileFailure(ProfileFailureSnapshot snapshot) {
        var route = ROUTE.get();
        if (route == null) return;
        var failure = new FailedProfile(snapshot, List.of());
        route.recovery.failedProfile = failure;
        if (route.recovery.firstFailedProfile == null) route.recovery.firstFailedProfile = failure;
    }

    static void rememberFailedSpans(List<BlockPos> centers, List<RoadSpan> spans) {
        var route = ROUTE.get();
        if (route == null) return;
        var recovery = route.recovery;
        if (matches(recovery.failedProfile, centers)) recovery.failedProfile = new FailedProfile(recovery.failedProfile.snapshot(), List.copyOf(spans));
        if (recovery.firstFailedProfile != null && recovery.failedProfile != null
                && recovery.firstFailedProfile.snapshot() == recovery.failedProfile.snapshot()) {
            recovery.firstFailedProfile = recovery.failedProfile;
        }
    }

    /** 无桥预览只比较上下层关系。其失败证据没有桥面下界，不能覆盖正式走廊的剖面。 */
    static <T> T previewCrossings(Supplier<T> action) {
        var route = ROUTE.get();
        if (route == null) return action.get();
        var recovery = route.recovery;
        var first = recovery.firstFailedProfile;
        var last = recovery.failedProfile;
        try {
            return gradeTrial(action, ignored -> false);
        } finally {
            recovery.firstFailedProfile = first;
            recovery.failedProfile = last;
        }
    }

    static void rememberUsableProfile(RoadProfileRecovery.Profile profile) {
        if (ROUTE.get() != null && profile != null) ROUTE.get().recovery.usableProfile = profile;
    }

    static RoadProfileRecovery.Profile usableProfile() { return ROUTE.get() == null ? null : ROUTE.get().recovery.usableProfile; }

    static void beginProfile(List<RoadSegmentPlacement> original) {
        if (ROUTE.get() == null) return;
        var recovery = ROUTE.get().recovery;
        recovery.firstFailedProfile = recovery.failedProfile = null;
        recovery.usableProfile = null;
        recovery.original = original;
        recovery.platform = null;
    }

    /** 整幅检查按站序向前推进。只记原走廊已经通过局部净空的最远平台，回退时不能覆盖它。 */
    static void rememberVerifiedPlatform(RoadProfileRecovery.Profile profile, int station) {
        var route = ROUTE.get();
        if (route == null || route.recovery.original == null) return;
        var recovery = route.recovery;
        if (recovery.platform != null && recovery.platform.station() >= station) return;
        if (!ProfileCandidateGeometry.sameGeometry(recovery.original, profile.segments())) return;
        recovery.platform = new VerifiedPlatform(profile, gradeState(), station);
    }

    static VerifiedPlatform verifiedPlatform() {
        return ROUTE.get() == null ? null : ROUTE.get().recovery.platform;
    }

    /** 原稿只能使用同一正式站序的失败窗口，其他改线的下标不能回贴。 */
    static FailedProfile failedProfile(List<BlockPos> centers) {
        var route = ROUTE.get();
        if (route == null) return null;
        if (matches(route.recovery.firstFailedProfile, centers)) return route.recovery.firstFailedProfile;
        return matches(route.recovery.failedProfile, centers) ? route.recovery.failedProfile : null;
    }

    private static boolean matches(FailedProfile failure, List<BlockPos> centers) {
        if (failure == null || failure.snapshot().stationXZ().length != centers.size()) return false;
        var coordinates = failure.snapshot().stationXZ();
        for (int i = 0; i < centers.size(); i++) {
            var center = centers.get(i);
            if (coordinates[i] != ((long) center.getX() << 32 | center.getZ() & 0xffffffffL)) return false;
        }
        return true;
    }

    static <T> T inRoute(Supplier<T> action) {
        return inRoute(() -> false, action);
    }

    static <T> T inRoute(BooleanSupplier recoveryTrial, Supplier<T> action) {
        long millis = Math.clamp(ConfigService.routeSettings().planning().gradeRepairWindowBudgetMillis(), 1_000L, 600_000L);
        return inRoute(recoveryTrial, Long.MAX_VALUE, millis * 1_000_000L, action);
    }

    /** 多窗口、断面枚举和嵌套验收共用本条候选首次恢复的截止时间。 */
    static <T> T inRoute(BooleanSupplier recoveryTrial, long deadline, Supplier<T> action) {
        return inRoute(recoveryTrial, deadline, 0L, action);
    }

    private static <T> T inRoute(BooleanSupplier recoveryTrial, long deadline, long windowNanos, Supplier<T> action) {
        var enclosing = ROUTE.get();
        var recovery = enclosing == null ? new Recovery() : enclosing.recovery;
        long inherited = enclosing == null ? Long.MAX_VALUE : enclosing.deadline;
        long limit = Math.min(inherited, deadline);
        // 显式截止时间立即生效。内部窗口只缩短本作用域，退出后继续使用外层余额。
        if (recovery.firstDeadline == Long.MAX_VALUE && recovery.windowNanos == 0) {
            recovery.firstDeadline = limit;
            recovery.windowNanos = windowNanos;
        }
        return withRoute(new Route(recoveryTrial,
                enclosing == null ? new LinkedHashMap<>() : enclosing.approvedGrades, recovery, limit), action);
    }

    public static long recoveryDeadlineNanos() {
        var route = ROUTE.get();
        long candidateDeadline = route == null ? Long.MAX_VALUE
                : Math.min(route.deadline, route.recovery.deadline());
        return Math.min(candidateDeadline, ConnectionRecoveryBudget.deadlineNanos());
    }

    public static boolean hasRecoveryTime() {
        boolean available = System.nanoTime() < recoveryDeadlineNanos();
        if (!available) RouteFailureScope.note(RouteFailureScope.Reason.DEADLINE);
        return available;
    }

    /** 沿用一条路三处例外的数量，每处仅允许短坡放宽，实际相邻落脚高差仍由施工求解限制。 */
    static boolean canUseMinorGradeException() {
        return remainingMinorGradeExceptions() > 0;
    }

    static int remainingMinorGradeExceptions() {
        var route = ROUTE.get();
        return route == null ? 0 : RoadConstants.MAX_HEIGHT_STEP_EXCEPTIONS - route.recovery.gradeExceptions;
    }

    static void rememberMinorGradeExceptions(int count) {
        var route = ROUTE.get();
        if (route != null) route.recovery.gradeExceptions += count;
    }

    /** 求坡成功后仍可能被全幅或跨度验收拒绝，只有最终接纳才保留本次新增许可。 */
    static <T> T gradeTrial(Supplier<T> action, Predicate<T> accepted) {
        var before = gradeState();
        boolean committed = false;
        try {
            T result = action.get();
            committed = accepted.test(result);
            return result;
        } finally {
            if (!committed) restoreGrades(before);
        }
    }

    record GradeState(int exceptions, Map<List<BlockPos>, boolean[]> permissions) {}

    /** 断面候选可暂存待比较结果，最终选中时再恢复它实际使用的短坡许可。 */
    static GradeState gradeState() {
        var route = ROUTE.get();
        if (route == null) return null;
        var permissions = new LinkedHashMap<List<BlockPos>, boolean[]>();
        route.approvedGrades.forEach((centers, pairs) -> permissions.put(centers, pairs.clone()));
        return new GradeState(route.recovery.gradeExceptions, permissions);
    }

    static void restoreGrades(GradeState state) {
        var route = ROUTE.get();
        if (route == null || state == null) return;
        route.recovery.gradeExceptions = state.exceptions();
        route.approvedGrades.clear();
        state.permissions().forEach((centers, pairs) -> route.approvedGrades.put(centers, pairs.clone()));
    }

    /** 单条候选的后处理沿用已求解许可；另一条道路和取消退出都不能继承本次资格。 */
    static <T> T inRoadCandidate(Supplier<T> action) {
        return withRoute(new Route(() -> false, new LinkedHashMap<>(), new Recovery(), Long.MAX_VALUE), action);
    }

    private static <T> T withRoute(Route route, Supplier<T> action) {
        var enclosing = ROUTE.get();
        ROUTE.set(route);
        try { return action.get(); }
        finally {
            if (enclosing == null) ROUTE.remove();
            else ROUTE.set(enclosing);
        }
    }

    /** 只登记真实求坡成功使用的三站许可。中心保留原三维身份，目标路面高度另由剖面承担。 */
    static void rememberGradePermissions(List<BlockPos> centers, boolean[] pairs) {
        var route = ROUTE.get();
        if (route == null || centers == null || pairs == null) return;
        var saved = route.approvedGrades.computeIfAbsent(List.copyOf(centers),
                ignored -> new boolean[Math.max(0, centers.size() - 2)]);
        for (int i = 0; i < saved.length; i++) saved[i] |= pairs[i];
    }

    /** 改线仅继承有序首尾的完整旧路腿，不能凭同列或最近点把其他路层的资格贴到新腿。 */
    static boolean[] approvedGradePairs(List<BlockPos> centers) {
        var route = ROUTE.get();
        if (route == null || route.approvedGrades.isEmpty() || centers == null) return null;
        boolean[] pairs = new boolean[Math.max(0, centers.size() - 2)];
        boolean any = false;
        for (var entry : route.approvedGrades.entrySet()) {
            var original = entry.getKey();
            int prefix = 0, suffix = 0;
            while (prefix < Math.min(original.size(), centers.size())
                    && original.get(prefix).equals(centers.get(prefix))) prefix++;
            while (suffix < Math.min(original.size() - prefix, centers.size() - prefix)
                    && original.get(original.size() - suffix - 1).equals(centers.get(centers.size() - suffix - 1))) suffix++;
            for (int i = 0; i + 2 < prefix; i++) {
                pairs[i] |= entry.getValue()[i];
                any |= pairs[i];
            }
            for (int i = centers.size() - suffix; i < pairs.length; i++) {
                pairs[i] |= entry.getValue()[original.size() - centers.size() + i];
                any |= pairs[i];
            }
        }
        return any ? pairs : null;
    }

    /** 原站序显式重绑路层或垂直提案时按索引交接，避免把原地形Y和定稿Y当作不同路腿。 */
    static void rebindGradePermissions(List<RoadSegmentPlacement> before, List<RoadSegmentPlacement> after) {
        var original = before.stream().map(RoadSegmentPlacement::middlePos).toList();
        var candidate = after.stream().map(RoadSegmentPlacement::middlePos).toList();
        if (!sameColumns(original, candidate)) return;
        rememberGradePermissions(candidate, approvedGradePairs(original));
    }

    /** 施工重栅格以路面Y替换地形Y。先按原站序交接真实旧剖面，再匹配改线后的有序旧路腿。 */
    public static void rebindGradePermissions(RoadData before, RoadData after) {
        var centers = before.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var pairs = approvedGradePairs(centers);
        if (pairs == null) return;
        var profile = java.util.stream.IntStream.range(0, centers.size()).mapToObj(i ->
                i < before.targetY().size() ? centers.get(i).atY(before.targetY().get(i)) : centers.get(i)).toList();
        rememberGradePermissions(profile, pairs);
        rebindGradePermissions(before.roadSegmentList(), after.roadSegmentList());
    }

    /** 断面变体与平台、几何恢复共用本条路的试案额度，嵌套求坡不能重置预算。 */
    static boolean takeRecoveryTrial() {
        var route = ROUTE.get();
        return route != null && route.recoveryTrial.getAsBoolean();
    }

    static void registerLegacy(List<BlockPos> centers) {
        var route = ROUTE.get();
        if (route != null) route.available.add(columns(centers));
    }

    static java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> recoverable(
            java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> action) {
        return new Recoverable(action);
    }

    static boolean supportsLegacy(java.util.function.Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> action) {
        return action instanceof Recoverable;
    }

    static boolean takeLegacy(List<BlockPos> centers) {
        var route = ROUTE.get();
        var key = columns(centers);
        // 每份XY走廊只试一次，后续平台或同形返回不能重复展开整段旧式调坡。
        return route != null && route.available.contains(key) && route.attempted.add(key);
    }

    static boolean takeVertical(List<BlockPos> candidate) {
        var route = ROUTE.get();
        return route != null && route.vertical.add(new Vertical(List.copyOf(candidate), permitsWholeSteps(candidate)));
    }

    static <T> T legacy(List<BlockPos> centers, Supplier<T> action) {
        return requested(new Request(List.copyOf(centers), null, "fixed_corridor_legacy"), action);
    }

    static <T> T vertical(List<BlockPos> centers, int[] reference, Supplier<T> action) {
        return requested(new Request(List.copyOf(centers), reference.clone(),
                "local_vertical"), action);
    }

    /** 折返提案只服务于本次完整站序。重新改线后不得把旧坡高套到新列。 */
    public static boolean testMountainDetour(List<BlockPos> centers, Predicate<List<BlockPos>> accept) {
        return testMountainDetour(centers, false, accept);
    }

    public static boolean testMountainDetour(List<BlockPos> centers, boolean elevated, Predicate<List<BlockPos>> accept) {
        var request = new Request(centers, centers.stream().mapToInt(BlockPos::getY).toArray(),
                elevated ? "mountain_viaduct" : "mountain_detour");
        return requested(request, () -> accept.test(centers));
    }

    static int[] mountainReference(List<BlockPos> centers) {
        return isMountainDetour(centers) ? REQUEST.get().reference().clone() : null;
    }

    static boolean isMountainDetour(List<BlockPos> centers) {
        var request = REQUEST.get();
        return request != null && (request.source().equals("mountain_detour") || request.source().equals("mountain_viaduct"))
                && sameColumns(request.centers(), centers);
    }

    static List<Integer> viaductProfile(List<RoadSegmentPlacement> segments) {
        if (!"mountain_viaduct".equals(source())) return null;
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var heights = viaductReference(centers);
        return heights == null ? null : java.util.Arrays.stream(heights).boxed().toList();
    }

    static int[] viaductReference(List<BlockPos> centers) {
        var request = REQUEST.get();
        return request != null && request.source().equals("mountain_viaduct") && sameColumns(request.centers(), centers)
                ? request.reference().clone() : null;
    }

    private static <T> T requested(Request request, Supplier<T> action) {
        var enclosing = REQUEST.get();
        REQUEST.set(request);
        try { return action.get(); }
        finally {
            if (enclosing == null) REQUEST.remove();
            else REQUEST.set(enclosing);
        }
    }

    static boolean requested(List<BlockPos> centers) {
        var request = REQUEST.get();
        return request != null && request.centers().equals(centers);
    }

    static int[] reference(List<BlockPos> centers, Supplier<int[]> legacy) {
        var request = REQUEST.get();
        if (request == null || !request.centers().equals(centers)) return null;
        return request.reference() == null ? legacy == null ? null : legacy.get() : request.reference().clone();
    }

    static String source() {
        var request = REQUEST.get();
        return request == null ? "fixed_corridor_legacy" : request.source();
    }

    /** 仅正式局部搜索已选择的坡度档可授予本次候选，普通调用保持普通坡限。 */
    public static boolean testLocalCandidate(List<BlockPos> candidate, boolean wholeSteps,
            Predicate<List<BlockPos>> accept) {
        var enclosing = PERMISSION.get();
        var frozen = List.copyOf(candidate);
        PERMISSION.set(new Permission(frozen, wholeSteps));
        try { return gradeTrial(() -> accept.test(frozen), Boolean.TRUE::equals); }
        finally {
            if (enclosing == null) PERMISSION.remove();
            else PERMISSION.set(enclosing);
        }
    }

    static boolean permitsWholeSteps(List<BlockPos> candidate) {
        var permission = PERMISSION.get();
        return permission != null && permission.wholeSteps() && permission.candidate().equals(candidate);
    }

    static boolean sameColumns(List<BlockPos> a, List<BlockPos> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i).getX() != b.get(i).getX() || a.get(i).getZ() != b.get(i).getZ()) return false;
        }
        return true;
    }

    private static List<BlockPos> columns(List<BlockPos> centers) {
        return centers.stream().map(point -> point.atY(0)).toList();
    }
}
