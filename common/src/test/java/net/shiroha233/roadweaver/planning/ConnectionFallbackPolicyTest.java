package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.util.List;
import java.util.Set;

/** 验证有界且保持目标方向的候补连接选择。 */
public final class ConnectionFallbackPolicyTest {
    private ConnectionFallbackPolicyTest() {
    }

    public static void main(String[] args) {
        testBoundedAlternativesAreReturnedInStableOrder();
        testSameSideCandidateWinsAndOppositeSideIsRejected();
        testRearDetourRemainsRuntimeGuarded();
        testGeneratingEndpointIsReserved();
        System.out.println("ConnectionFallbackPolicyTest: PASS");
    }

    private static void testBoundedAlternativesAreReturnedInStableOrder() {
        StructureConnection failed = connection(0, 0, 100, 0, ConnectionStatus.FAILED);
        List<StructureConnection> ranked = ConnectionFallbackService.rankCandidates(
                failed,
                List.of(pos(80, 0), pos(80, 20), pos(80, -20)),
                Set.of(),
                List.of(support(0, 0, 80, 0), support(0, 0, 80, 20), support(0, 0, 80, -20)),
                List.of(), true, 200);
        require(ranked.size() == ConnectionFallbackService.MAX_CANDIDATES,
                "fallback did not retain bounded alternatives");
        require(sameXZ(ranked.get(0).to(), 80, 0), "nearest forward candidate was not first");
        require(!sameXZ(ranked.get(0).to(), ranked.get(1).to())
                        && !sameXZ(ranked.get(1).to(), ranked.get(2).to()),
                "fallback alternatives repeated an endpoint");
    }

    private static void testSameSideCandidateWinsAndOppositeSideIsRejected() {
        StructureConnection failed = connection(0, 0, 100, 0, ConnectionStatus.FAILED);
        List<StructureConnection> ranked = ConnectionFallbackService.rankCandidates(
                failed,
                // 候选(80,20)仍朝向原失败目标。
                // 候选(200,100)背离目标，应被排除。
                List.of(pos(80, 0), pos(200, 100)),
                Set.of(PlanningUtils.pos2dKey(pos(-100, 0))),
                List.of(support(0, 0, -100, 0)),
                List.of());
        require(ranked.size() == 1, "same-side candidate was not selected");
        BlockPos selected = ranked.getFirst().to();
        require(selected.getX() == 80 && selected.getZ() == 0,
                "opposite-side candidate outranked same-side continuation");
    }

    private static void testRearDetourRemainsRuntimeGuarded() {
        StructureConnection failed = connection(0, 0, 100, 0, ConnectionStatus.FAILED);
        List<StructureConnection> ranked = ConnectionFallbackService.rankCandidates(
                failed,
                List.of(pos(200, 0)),
                Set.of(PlanningUtils.pos2dKey(pos(-100, 0))),
                List.of(support(0, 0, -100, 0)),
                List.of());
        require(ranked.isEmpty(), "runtime fallback admitted an unbounded rear detour");
    }

    private static void testGeneratingEndpointIsReserved() {
        StructureConnection failed = connection(0, 0, 100, 0, ConnectionStatus.FAILED);
        StructureConnection inFlight = connection(80, 0, 70, 0, ConnectionStatus.GENERATING);
        List<StructureConnection> ranked = ConnectionFallbackService.rankCandidates(
                failed,
                List.of(pos(80, 0), pos(60, 0)),
                Set.of(PlanningUtils.pos2dKey(pos(-100, 0))),
                List.of(support(0, 0, -100, 0), inFlight),
                List.of());
        require(ranked.size() == 1, "reserved endpoint left no deterministic fallback");
        BlockPos selected = ranked.getFirst().to();
        require(selected.getX() == 60 && selected.getZ() == 0,
                "fallback targeted an endpoint already being generated");
    }

    private static StructureConnection support(int fromX, int fromZ, int toX, int toZ) {
        return connection(fromX, fromZ, toX, toZ, ConnectionStatus.COMPLETED);
    }

    private static StructureConnection connection(int fromX, int fromZ, int toX, int toZ,
                                                   ConnectionStatus status) {
        return new StructureConnection(pos(fromX, fromZ), pos(toX, toZ), status);
    }

    private static BlockPos pos(int x, int z) {
        return new BlockPos(x, 64, z);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static boolean sameXZ(BlockPos position, int x, int z) {
        return position.getX() == x && position.getZ() == z;
    }

    private static boolean sameXZ(BlockPos position, BlockPos other) {
        return position.getX() == other.getX() && position.getZ() == other.getZ();
    }
}
