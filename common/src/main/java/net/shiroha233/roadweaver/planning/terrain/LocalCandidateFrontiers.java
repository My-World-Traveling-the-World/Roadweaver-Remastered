/* 文件职责：在同一局部搜索额度内暂停造价队列，预留一次独立长度目标候选，再恢复原队列。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.Node;
import static net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.StateKey;

final class LocalCandidateFrontiers {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final double LENGTH_EPSILON = 1.0E-9D;
    private record Rank(double primary, double cost) { }

    private static final class Frontier {
        final boolean length;
        final PriorityQueue<Node> open;
        final Map<StateKey, Rank> best = new HashMap<>();

        Frontier(boolean length, Comparator<Node> order) {
            this.length = length;
            open = new PriorityQueue<>(order);
        }
    }

    private final Frontier cost = new Frontier(false, Comparator.comparingDouble(Node::score));
    private final Node first;
    private final int goalX;
    private final int goalZ;
    private final boolean enabled;
    private final int stateLimit;
    private final long deadline;
    private Frontier active = cost;
    private boolean lengthTried;
    private int lengthLimit;
    private long lengthDeadline;
    private int costExpanded;
    private int lengthExpanded;

    LocalCandidateFrontiers(Node first, int goalX, int goalZ, boolean enabled, int stateLimit, long deadline) {
        this.first = first;
        this.goalX = goalX;
        this.goalZ = goalZ;
        this.enabled = enabled;
        this.stateLimit = stateLimit;
        this.deadline = deadline;
        offer(first);
    }

    boolean prepare(int expanded, long now) {
        if (active.length) {
            if (active.open.isEmpty()) resumeCost("queue_empty", expanded);
            else if (expanded >= lengthLimit) resumeCost("state_slice", expanded);
            else if (now >= lengthDeadline) resumeCost("wall_slice", expanded);
        }
        return !active.open.isEmpty();
    }

    Node poll() { return active.open.poll(); }

    boolean current(Node node) {
        var known = active.best.get(node.key());
        if (known == null) return false;
        if (!active.length) return node.cost() <= known.primary() + 0.0001D;
        return node.length() <= known.primary() + LENGTH_EPSILON
                && (node.length() < known.primary() - LENGTH_EPSILON || node.cost() <= known.cost() + 0.0001D);
    }

    boolean improves(StateKey state, double engineeringCost, double length) {
        var old = active.best.get(state);
        if (old == null) return true;
        if (!active.length) return engineeringCost < old.primary();
        return length < old.primary() - LENGTH_EPSILON
                || Math.abs(length - old.primary()) <= LENGTH_EPSILON && engineeringCost < old.cost();
    }

    void offer(Node node) {
        active.best.put(node.key(), new Rank(active.length ? node.length() : node.cost(), node.cost()));
        active.open.add(node);
    }

    void expanded() {
        if (active.length) lengthExpanded++;
        else costExpanded++;
    }

    String objective() { return active.length ? "horizontal_length" : "engineering_cost"; }

    void rejected(int expanded, long now) {
        if (active.length) {
            resumeCost("candidate_rejected", expanded);
            return;
        }
        if (!enabled || lengthTried) return;
        lengthTried = true;
        int states = (stateLimit - expanded) / 2;
        long nanos = (deadline - now) / 2L;
        if (states < 1 || nanos < 1L) return;
        lengthLimit = expanded + states;
        lengthDeadline = now + nanos;
        // 独立best保留“较短但较贵”的父链，不能让造价更低的V形先占住同一终点状态。
        active = new Frontier(true, Comparator.comparingDouble((Node node) -> node.length()
                + Math.hypot(node.x() - (double) goalX, node.z() - (double) goalZ)).thenComparingDouble(Node::cost));
        offer(first);
        LOGGER.info("【局部候选转入独立长度目标】 [ROAD-LOCAL-OBJECTIVE] objective=horizontal_length expanded={} sliceStates={} sliceMs={} totalLimit={} budget=shared",
                expanded, states, nanos / 1_000_000L, stateLimit);
    }

    boolean hasWork() { return !active.open.isEmpty() || !cost.open.isEmpty(); }

    void finish(String stop, int expanded) {
        if (enabled) LOGGER.info("【局部候选双目标额度汇总】 [ROAD-LOCAL-OBJECTIVE] stop={} objective={} costExpanded={} lengthExpanded={} expanded={} limit={} lengthTried={} budget=shared",
                stop, objective(), costExpanded, lengthExpanded, expanded, stateLimit, lengthTried);
    }

    private void resumeCost(String stop, int expanded) {
        active = cost;
        LOGGER.info("【局部候选恢复原造价队列】 [ROAD-LOCAL-OBJECTIVE] objective=engineering_cost lengthStop={} expanded={} lengthExpanded={} pending={} budget=shared",
                stop, expanded, lengthExpanded, cost.open.size());
    }
}
