/* 文件职责：在当前道路恢复期间交接完整走廊提案和局部高山资格，退出立即恢复父作用域。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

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

        private Route(BooleanSupplier recoveryTrial) { this.recoveryTrial = recoveryTrial; }
    }
    private static final ThreadLocal<Route> ROUTE = new ThreadLocal<>();
    private static final ThreadLocal<Request> REQUEST = new ThreadLocal<>();
    private static final ThreadLocal<Permission> PERMISSION = new ThreadLocal<>();

    private ProfileCandidateScope() {}

    static <T> T inRoute(Supplier<T> action) {
        return inRoute(() -> false, action);
    }

    static <T> T inRoute(BooleanSupplier recoveryTrial, Supplier<T> action) {
        var enclosing = ROUTE.get();
        ROUTE.set(new Route(recoveryTrial));
        try { return action.get(); }
        finally {
            if (enclosing == null) ROUTE.remove();
            else ROUTE.set(enclosing);
        }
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
        var request = new Request(centers, centers.stream().mapToInt(BlockPos::getY).toArray(), "mountain_detour");
        return requested(request, () -> accept.test(centers));
    }

    static int[] mountainReference(List<BlockPos> centers) {
        return isMountainDetour(centers) ? REQUEST.get().reference().clone() : null;
    }

    static boolean isMountainDetour(List<BlockPos> centers) {
        var request = REQUEST.get();
        return request != null && request.source().equals("mountain_detour") && sameColumns(request.centers(), centers);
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
        try { return accept.test(frozen); }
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
