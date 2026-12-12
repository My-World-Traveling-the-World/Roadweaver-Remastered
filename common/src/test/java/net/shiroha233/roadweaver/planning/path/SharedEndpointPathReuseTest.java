package net.shiroha233.roadweaver.planning.path;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedEndpointPathReuseTest {
    public static void main(String[] args) {
        SharedEndpointPathReuseTest test = new SharedEndpointPathReuseTest();
        test.sameEndpointUsesOneTrunkAndPreservesBothFarEndpoints();
        test.providedCoordinateAndSpawnScenariosKeepSingleTrunks();
        System.out.println("SharedEndpointPathReuseTest: PASS");
    }

    @Test
    void sameEndpointUsesOneTrunkAndPreservesBothFarEndpoints() {
        BlockPos shared = p(0, 0);
        BlockPos farA = p(64, 0);
        BlockPos farB = p(64, 20);
        StructureConnection a = new StructureConnection(shared, farA, ConnectionStatus.PLANNED);
        StructureConnection b = new StructureConnection(shared, farB, ConnectionStatus.PLANNED);

        List<BlockPos> primary = lineTo(64, 0);
        List<BlockPos> secondary = new ArrayList<>();
        secondary.add(shared);
        for (int x = 4; x <= 32; x += 4) secondary.add(p(x, 1));
        for (int x = 36; x <= 64; x += 4) secondary.add(p(x, 20));

        LinkedHashMap<StructureConnection, List<BlockPos>> paths = new LinkedHashMap<>();
        paths.put(a, primary);
        paths.put(b, secondary);
        RoadTerrainPlanningPort.Result result = SharedEndpointPathReuse.reuseSharedEndpointTails(
                new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR, paths), 4);

        List<BlockPos> merged = result.paths().get(b);
        assertEquals(shared, merged.get(0), "the shared endpoint must remain the route start");
        assertEquals(farB, merged.get(merged.size() - 1), "the secondary structure endpoint must remain");
        assertTrue(merged.stream().anyMatch(pos -> pos.getX() == 32 && pos.getZ() == 0),
                "the route must contain the primary shared trunk before branching");
        assertTrue(merged.stream().anyMatch(pos -> pos.getX() == 36 && pos.getZ() == 20),
                "the route must keep the secondary branch after the single split");
    }

    @Test
    void sharedTrunkAndReversedBranchKeepModesAndIndependentAlternatives() {
        var trunk = lineTo(64, 0);
        var branch = new ArrayList<BlockPos>();
        branch.add(p(0, 0));
        for (int x = 4; x <= 32; x += 4) branch.add(p(x, 1));
        for (int x = 36; x <= 64; x += 4) branch.add(p(x, 20));
        var trunkKey = new StructureConnection(trunk.getLast(), trunk.getFirst(), ConnectionStatus.PLANNED);
        var branchKey = new StructureConnection(branch.getLast(), branch.getFirst(), ConnectionStatus.PLANNED);
        var primary = marked(trunk.reversed(), p(8, 0), PlannedRoute.Mode.TUNNEL);
        var secondary = marked(branch.reversed(), p(36, 20), PlannedRoute.Mode.BRIDGE);
        var alternative = marked(branch.reversed(), p(36, 20), PlannedRoute.Mode.SHORT_CROSSING);
        var input = new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR,
                Map.of(trunkKey, primary, branchKey, secondary.withAlternatives(List.of(alternative))));
        var result = SharedEndpointPathReuse.reuseSharedEndpointTails(input, 4);
        var route = assertInstanceOf(PlannedRoute.class, result.paths().get(branchKey));
        assertEquals(branchKey.from(), route.getFirst());
        assertEquals(branchKey.to(), route.getLast());
        assertEquals(PlannedRoute.Mode.TUNNEL, route.modeAt(route.indexOf(p(8, 0))));
        assertEquals(PlannedRoute.Mode.BRIDGE, route.modeAt(route.indexOf(p(36, 20))));
        assertEquals(PlannedRoute.Mode.ROAD, route.modeAt(route.indexOf(p(36, 20)) + 1));
        assertEquals(PlannedRoute.Mode.SHORT_CROSSING, PlannedRoute.alternativesOf(route).getFirst()
                .modeAt(secondary.indexOf(p(36, 20))));
    }

    @Test
    void coincidentInteriorStillInheritsThePrimaryTunnel() {
        var trunk = lineTo(64, 0);
        var branch = new ArrayList<>(trunk);
        branch.set(0, p(0, 2));
        branch.set(branch.size() - 1, p(64, 2));
        var a = new StructureConnection(trunk.getFirst(), trunk.getLast());
        var b = new StructureConnection(branch.getFirst(), branch.getLast());
        var input = new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR, Map.of(
                a, marked(trunk, p(32, 0), PlannedRoute.Mode.TUNNEL),
                b, marked(branch, p(64, 2), PlannedRoute.Mode.BRIDGE)));
        var result = SharedEndpointPathReuse.reuseSharedEndpointTails(input, 4);
        var route = assertInstanceOf(PlannedRoute.class, result.paths().get(b));
        assertEquals(branch, route);
        assertEquals(PlannedRoute.Mode.TUNNEL, route.modeAt(8));
        assertEquals(PlannedRoute.Mode.BRIDGE, route.modeAt(16));
    }

    @Test
    void spatialMergeUsesDonorModesAndKeepsBothBranchEndpoints() {
        var paths = new LinkedHashMap<StructureConnection, List<BlockPos>>();
        for (int z : List.of(0, 1)) {
            var line = lineTo(64, z);
            var key = new StructureConnection(line.getFirst(), line.getLast(), ConnectionStatus.PLANNED);
            paths.put(key, marked(line, p(4, z), z == 0 ? PlannedRoute.Mode.CULVERT : PlannedRoute.Mode.SHORT_CROSSING));
        }
        var input = new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR, paths);
        var result = SharedEndpointPathReuse.reuseSharedEndpointTails(input, 4);
        var branch = result.paths().entrySet().stream()
                .filter(e -> !paths.get(e.getKey()).equals(e.getValue())).findFirst().orElseThrow();
        var route = assertInstanceOf(PlannedRoute.class, branch.getValue());
        assertEquals(branch.getKey().from(), route.getFirst());
        assertEquals(branch.getKey().to(), route.getLast());
        assertEquals(PlannedRoute.Mode.CULVERT, route.modeAt(route.indexOf(p(4, 0))));
        assertEquals(PlannedRoute.Mode.SHORT_CROSSING, route.modeAt(route.indexOf(p(4, 1))));
    }

    private static PlannedRoute marked(List<BlockPos> path, BlockPos marked, PlannedRoute.Mode mode) {
        return new PlannedRoute(path, path.stream().map(p -> p.equals(marked) ? mode : PlannedRoute.Mode.ROAD).toList());
    }

    @Test
    void oppositeParallelRoutesKeepTheirOwnStationOrder() {
        var east = lineTo(64, 0);
        var west = lineTo(64, 1).reversed();
        var first = new StructureConnection(east.getFirst(), east.getLast(), ConnectionStatus.PLANNED);
        var second = new StructureConnection(west.getFirst(), west.getLast(), ConnectionStatus.PLANNED);
        var input = new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR,
                Map.of(first, east, second, west));

        var result = SharedEndpointPathReuse.reuseSharedEndpointTails(input, 4);
        assertEquals(input.paths(), result.paths(), "反向平行段若按主路正序拼接，会使次路整段折返");
    }

    @Test
    void providedCoordinateAndSpawnScenariosKeepSingleTrunks() {
        BlockPos near1898 = p(21, -1898);
        assertSingleTrunkGroup(near1898,
                List.of(p(0, 0), p(192, -2080), p(-176, -2080)));

        BlockPos spawn = p(0, 0);
        assertSingleTrunkGroup(spawn,
                List.of(p(21, -1898), p(192, -1800), p(-180, -1700)));
    }

    private static void assertSingleTrunkGroup(BlockPos shared, List<BlockPos> farEndpoints) {
        LinkedHashMap<StructureConnection, List<BlockPos>> paths = new LinkedHashMap<>();
        for (BlockPos far : farEndpoints) {
            StructureConnection connection = new StructureConnection(shared, far, ConnectionStatus.PLANNED);
            paths.put(connection, pathFromShared(shared, far));
        }
        RoadTerrainPlanningPort.Result result = SharedEndpointPathReuse.reuseSharedEndpointTails(
                new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR, paths), 4);

        for (Map.Entry<StructureConnection, List<BlockPos>> entry : result.paths().entrySet()) {
            List<BlockPos> route = entry.getValue();
            assertEquals(shared, route.get(0), "common endpoint was lost at " + shared);
            assertEquals(entry.getKey().to(), route.get(route.size() - 1),
                    "far endpoint was replaced at " + shared);
        }
        List<List<BlockPos>> routes = new ArrayList<>(result.paths().values());
        int commonPrefix = 0;
        while (commonPrefix < routes.get(0).size()) {
            boolean same = true;
            for (List<BlockPos> route : routes) {
                if (commonPrefix >= route.size()
                        || !route.get(commonPrefix).equals(routes.get(0).get(commonPrefix))) {
                    same = false;
                    break;
                }
            }
            if (!same) break;
            commonPrefix++;
        }
        assertTrue(commonPrefix >= 4, "routes near " + shared + " did not form a shared trunk");
    }

    private static List<BlockPos> pathFromShared(BlockPos shared, BlockPos far) {
        BlockPos trunk = p(shared.getX(), shared.getZ() - 48);
        List<BlockPos> result = new ArrayList<>();
        appendSegment(result, shared, trunk, 4);
        appendSegment(result, trunk, far, 4);
        return result;
    }

    private static void appendSegment(List<BlockPos> out, BlockPos from, BlockPos to, int step) {
        int distance = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ()));
        int count = Math.max(1, (distance + step - 1) / step);
        for (int i = out.isEmpty() ? 0 : 1; i <= count; i++) {
            double fraction = (double) i / count;
            out.add(p((int) Math.round(from.getX() + (to.getX() - from.getX()) * fraction),
                    (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * fraction)));
        }
    }

    @Test
    void spatialReusePicksTheSameCanonicalTrunkForEveryInputOrder() {
        // 三条平行路任意两条都能合并。两端同时平移三格，使连接键容易在小表中冲突。
        var lines = List.of(lineTo(64, -10), lineTo(64, -7), lineTo(64, -4));
        var routes = lines.stream().map(line -> new StructureConnection(line.getFirst(), line.getLast())).toList();
        for (int first = 0; first < 3; first++) {
            for (int second = 0; second < 3; second++) {
                if (first == second) continue;
                var paths = new LinkedHashMap<StructureConnection, List<BlockPos>>();
                for (int index : List.of(first, second, 3 - first - second)) {
                    paths.put(routes.get(index), lines.get(index));
                }
                var input = new RoadTerrainPlanningPort.Result(TerrainSamplingMode.COARSE_CORRIDOR, paths);
                var merged = SharedEndpointPathReuse.reuseSharedEndpointTails(input, 4).paths();
                assertEquals(lines.getFirst(), merged.get(routes.getFirst()), "主路应保留原走廊");
                for (var route : routes) {
                    var path = merged.get(route);
                    assertEquals(route.from(), path.getFirst());
                    assertEquals(route.to(), path.getLast());
                    assertTrue(path.contains(p(32, -10)), "三条路应使用同一主路中段");
                }
            }
        }
    }

    private static List<BlockPos> lineTo(int x, int z) {
        List<BlockPos> result = new ArrayList<>();
        for (int current = 0; current <= x; current += 4) result.add(p(current, z));
        return result;
    }

    private static BlockPos p(int x, int z) {
        return new BlockPos(x, 64, z);
    }
}
