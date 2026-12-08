package net.shiroha233.roadweaver.pathlogic.structures;

import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.*;
import static net.shiroha233.roadweaver.pathlogic.structures.EndpointOwnerResolver.*;
import static net.shiroha233.roadweaver.pathlogic.structures.PreparedStartResolver.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 以确定性小模型验证端点所有者和保护缺口。 */
public final class StructureAvoidanceServiceTest {
    private StructureAvoidanceServiceTest() {
    }

    public static void main(String[] args) {
        testEndpointOwnerInference();
        testEndpointOwnerDistanceAndAmbiguity();
        testEndpointExitRemapAcrossWorldgenIds();
        testProtectedGapPolicy();
        testEndpointOnlyGapDoesNotRequireCandidate();
        System.out.println("StructureAvoidanceServiceTest: PASS");
    }

    private static void testEndpointOwnerInference() {
        BlockPos endpoint = new BlockPos(0, 64, 0);
        StructureOwnerKey owner =
                new StructureOwnerKey(11L, "test:village_terminal");
        OwnedStructureBox box = box(owner, 2, -1, 4, 1);
        StructureConnection connection = new StructureConnection(endpoint, new BlockPos(100, 64, 0));

        Set<StructureOwnerKey> inferred =
                resolveEndpointOwnersForTest(connection, List.of(), List.of(box));
        require(inferred.contains(owner), "nearby verified endpoint building was not inferred");

        Set<StructureOwnerKey> exact =
                resolveEndpointOwnersForTest(
                        connection, List.of(new StructureInfo(endpoint, "test:terminal")), List.of(box));
        require(exact.contains(owner), "known endpoint owner was not retained");
    }

    private static void testEndpointOwnerDistanceAndAmbiguity() {
        BlockPos endpoint = new BlockPos(0, 64, 0);
        StructureConnection connection = new StructureConnection(endpoint, new BlockPos(100, 64, 0));
        StructureOwnerKey farOwner =
                new StructureOwnerKey(12L, "test:far");
        Set<StructureOwnerKey> far =
                resolveEndpointOwnersForTest(
                        connection, List.of(), List.of(box(farOwner, 20, 0, 24, 1)));
        require(far.isEmpty(), "far building was incorrectly inferred as endpoint");

        StructureOwnerKey left =
                new StructureOwnerKey(13L, "test:left");
        StructureOwnerKey right =
                new StructureOwnerKey(14L, "test:right");
        Set<StructureOwnerKey> ambiguous =
                resolveEndpointOwnersForTest(
                        connection, List.of(), List.of(box(left, -4, 0, -4, 0), box(right, 4, 0, 4, 0)));
        require(ambiguous.isEmpty(), "equidistant endpoint buildings were incorrectly selected");
    }

    private static void testEndpointExitRemapAcrossWorldgenIds() {
        BlockPos endpoint = new BlockPos(256, 300, -2160);
        StructureConnection connection = new StructureConnection(endpoint, new BlockPos(1104, 180, -2400));
        StructureOwnerKey actualVillage =
                new StructureOwnerKey(15L, "ctov:large/village_mountain");
        Set<StructureOwnerKey> remapped =
                resolveEndpointOwnersForTest(
                        connection,
                        List.of(new StructureInfo(endpoint, "minecraft:village_snowy")),
                        List.of(box(actualVillage, 252, -2164, 263, -2155)));
        require(remapped.contains(actualVillage),
                "unique nearby generated village was not accepted as the selected endpoint exit");

        StructureOwnerKey competing =
                new StructureOwnerKey(16L, "ctov:small/village_snowy_igloo");
        Set<StructureOwnerKey> ambiguous =
                resolveEndpointOwnersForTest(
                        connection,
                        List.of(new StructureInfo(endpoint, "minecraft:village_snowy")),
                        List.of(box(actualVillage, 252, -2164, 255, -2157),
                                box(competing, 257, -2164, 260, -2157)));
        require(!ambiguous.contains(actualVillage) && !ambiguous.contains(competing),
                "ambiguous nearby generated buildings were incorrectly accepted as an endpoint exit");
    }

    private static void testProtectedGapPolicy() {
        List<BlockPos> path = path(20);
        var internal = new boolean[20];
        Arrays.fill(internal, 5, 16, true);
        require(protectedGapSpans(path, internal).equals(
                        List.of(new RoadSpan(path.get(5), path.get(15), SpanType.PROTECTED_GAP))),
                "中间建筑占用段应转成真实保护跨度");
        require(protectedGapSpans(path, mask(20, 3, 4, 12, 13)).size() == 2,
                "两段分离的建筑占用应分别保留");
        require(protectedGapSpans(path, mask(20, 0, 1, 2, 3)).size() == 1,
                "起点建筑外的可用道路应保留");
        require(protectedGapSpans(path, mask(20, 16, 17, 18, 19)).size() == 1,
                "终点建筑外的可用道路应保留");
        require(protectedGapSpans(path, new boolean[20]).isEmpty(), "无建筑占用时没有保护跨度");
        var covered = new boolean[20];
        Arrays.fill(covered, true);
        require(protectedGapSpans(path, covered).isEmpty(), "整条路被占用时不能以缺口方案交付");
    }

    private static void testEndpointOnlyGapDoesNotRequireCandidate() {
        List<BlockPos> placements = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            BlockPos pos = new BlockPos(i * 8, 64, 0);
            placements.add(pos);
        }
        StructureConnection connection = new StructureConnection(
                placements.get(0), placements.get(11));
        require(endpointOnlyProtectedGapPatternForTest(
                        List.of(placements.get(0), placements.get(11)),
                        List.of(new RoadSpan(placements.get(11), placements.get(11),
                                SpanType.PROTECTED_GAP))),
                "endpoint-only protected gap was incorrectly sent to topology fallback");

        require(!endpointOnlyProtectedGapPatternForTest(
                        List.of(placements.get(0), placements.get(11)),
                        List.of(new RoadSpan(placements.get(6), placements.get(6),
                                SpanType.PROTECTED_GAP))),
                "internal protected gap bypassed topology fallback");
    }

    private static OwnedStructureBox box(
            StructureOwnerKey owner, int minX, int minZ, int maxX, int maxZ) {
        return new OwnedStructureBox(
                owner, new BoundingBox(minX, 60, minZ, maxX, 70, maxZ), Map.of());
    }

    private static List<BlockPos> path(int size) {
        List<BlockPos> points = new ArrayList<>(size);
        for (int i = 0; i < size; i++) points.add(new BlockPos(i, 64, 0));
        return points;
    }

    private static boolean[] mask(int size, int... indexes) {
        boolean[] result = new boolean[size];
        Arrays.stream(indexes).forEach(index -> result[index] = true);
        return result;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
