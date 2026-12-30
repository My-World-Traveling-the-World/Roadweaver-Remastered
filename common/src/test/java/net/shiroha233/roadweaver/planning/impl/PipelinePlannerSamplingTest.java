/* 文件职责：经生产规划入口核对采样边界、配置快照、代表点与三维限长。 */
package net.shiroha233.roadweaver.planning.impl;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.solverbridge.SampledTerrainField;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGrid;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTopologyGrid;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class PipelinePlannerSamplingTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wideRoadAvoidsHighShouldersButKeepsTheOnlyPass(boolean bothSides) {
        var a = new BlockPos(0, 64, 0);
        var b = new BlockPos(96, 64, 0);
        var c = new BlockPos(48, 64, 80);
        var points = List.of(a, b, c);
        var settings = ConfigService.captureRouteSettings().snapshot();
        // 关闭中心坡罚，单独验证路幅对开局选边的影响。采样时修改宽度只能影响下轮。
        settings.pathfindingCost().setFinslerGradeWeight(0);
        settings.roadAppearance().setRoadWidth(1);
        var planner = new PipelinePlanner(8, () -> request -> {
            settings.roadAppearance().setRoadWidth(9);
            int[] heights = new int[request.sampleCount()];
            for (int i = 0; i < heights.length; i++) {
                int x = request.blockX(i), z = request.blockZ(i);
                boolean shoulder = z == -8 || bothSides && z == 8;
                heights[i] = x >= 24 && x <= 72 && shoulder ? 88 : 64;
            }
            return new AccurateHeightGrid(request, heights, heights, heights);
        });
        try (var ignored = ConfigService.useRouteSettings(settings)) {
            var narrow = planner.plan(points, 128);
            var wide = planner.plan(points, 128);
            assertTrue(narrow.stream().anyMatch(edge -> !edge.from().equals(c) && !edge.to().equals(c)));
            assertEquals(2, wide.size());
            assertTrue(wide.stream().allMatch(edge -> edge.from().equals(c) || edge.to().equals(c)));
            assertEquals(1, planner.plan(List.of(a, b), 128).size(), "窄口是唯一通道时仍应下发连接");
        }
    }

    @org.junit.jupiter.api.Test
    void duplicateColumnsKeepTheirFirstThreeDimensionalRepresentativeAndConnectionOrder() {
        var planner = flatPlanner();
        var first = new BlockPos(16, 64, 0);
        var duplicate = new BlockPos(16, 200, 0);
        var second = new BlockPos(0, 64, 0);
        var third = new BlockPos(32, 64, 0);
        var clean = planner.plan(List.of(first, second, third), 32);

        var actual = planner.plan(Arrays.asList(first, null, duplicate, second, third), 32);

        assertEquals(clean, actual, "空值与重复列不得改变代表点对应的拓扑和连接顺序");
        assertEquals(2, actual.size());
        assertTrue(actual.stream().anyMatch(edge -> edge.from() == first || edge.to() == first));
        assertTrue(actual.stream().allMatch(edge -> edge.from() != duplicate && edge.to() != duplicate));
        assertTrue(actual.stream().allMatch(edge -> edge.status() == ConnectionStatus.PLANNED));
    }

    @ParameterizedTest
    @CsvSource({"39,false", "40,true", "0,true", "-1,true"})
    void edgeLimitUsesThreeDimensionalRepresentativesIncludingTheExactBoundary(int limit, boolean accepted) {
        var from = new BlockPos(0, 64, 0);
        var to = new BlockPos(24, 96, 0);

        var actual = flatPlanner().plan(List.of(from, to), limit);

        assertEquals(accepted ? 1 : 0, actual.size(), "水平距离24、高差32的端点三维距离为40");
        if (accepted) {
            assertSame(from, actual.getFirst().from());
            assertSame(to, actual.getFirst().to());
        }
    }

    @org.junit.jupiter.api.Test
    void samplingCannotChangeTheCostSnapshotOfTheCurrentTopology() {
        var config = net.shiroha233.roadweaver.config.ConfigService.get().pathfindingCost();
        double saved = config.finslerGradeWeight();
        var points = List.of(new BlockPos(-24, 64, 0), new BlockPos(24, 64, 0), new BlockPos(0, 64, 64));
        try {
            config.setFinslerGradeWeight(0);
            var reference = new PipelinePlanner(8, () -> PipelinePlannerSamplingTest::ridgeGrid).plan(points, 128);
            var planner = new PipelinePlanner(8, () -> {
                config.setFinslerGradeWeight(100);
                return PipelinePlannerSamplingTest::ridgeGrid;
            });

            var actual = planner.plan(points, 128);

            assertEquals(100, config.finslerGradeWeight());
            assertEquals(reference, actual, "采样器启动前已冻结本次度量，菜单变更从下一次规划生效");
            assertNotEquals(actual, new PipelinePlanner(8, () -> PipelinePlannerSamplingTest::ridgeGrid).plan(points, 128));
        } finally {
            config.setFinslerGradeWeight(saved);
        }
    }

    @org.junit.jupiter.api.Test
    void productionConstructorUsesCoarseTiles() throws Exception {
        // 离线 plan 可注入采样器；另查带世界的生产入口，防止测试注入成功却仍整域精采。
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        var path = java.nio.file.Path.of("src/main/java/net/shiroha233/roadweaver/planning/impl/PipelinePlanner.java");
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (com.sun.source.util.JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"),
                    null, files.getJavaFileObjects(path));
            var called = new ArrayList<String>();
            for (var unit : task.parse()) new com.sun.source.util.TreeScanner<Void, Void>() {
                @Override public Void visitMethod(com.sun.source.tree.MethodTree method, Void unused) {
                    if (method.getName().contentEquals("<init>") && method.getParameters().size() == 2
                            && method.getParameters().getFirst().getType().toString().equals("ServerLevel")) {
                        return super.visitMethod(method, unused);
                    }
                    return null;
                }
                @Override public Void visitMethodInvocation(com.sun.source.tree.MethodInvocationTree call, Void unused) {
                    called.add(call.getMethodSelect().toString());
                    return super.visitMethodInvocation(call, unused);
                }
            }.scan(unit, null);
            assertTrue(called.contains("CoarseTopologyGrid.sample"), "生产构造器必须接粗地形瓦片");
            assertFalse(called.contains("AccurateHeightSampler.create"), "选边不得额外启动精采样器");
        }
    }

    @org.junit.jupiter.api.Test
    void coarseProjectionFlattensWaterWithoutInventingWaterFromBiomeAlone() {
        var bounds = net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds.aligned(
                net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("minecraft", "overworld"), -16, 0, 0, 0, 8);
        // 第二列仅有河流群系、地面却在海平面上；这不等于实际有水。
        var tiles = new java.util.HashMap<net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey,
                net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile>();
        for (int tileX = -1; tileX <= 0; tileX++) {
            var key = net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey.forBlock(
                    bounds.dimensionId(), tileX * 16, 0, 8, 1);
            short[] heights = new short[9];
            byte[] flags = new byte[9];
            for (int i = 0; i < 9; i++) {
                int x = key.blockXAt(i % 3);
                heights[i] = (short) (x == -16 ? 41 : x == -8 ? 70 : 65);
                flags[i] = (byte) (x == -16 ? 3 : x == -8 ? 2 : 0);
            }
            tiles.put(key, new net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile(
                    key, 63, 3, 3, heights, heights.clone(), flags));
        }
        var region = new net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion(bounds, 63, tiles);
        var request = new net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGridRequest(-16, 0, 3, 1, 8);
        var grid = CoarseTopologyGrid.project(request, region);
        assertArrayEquals(new int[]{63, 70, 65}, grid.motionBlocking());
        assertArrayEquals(new int[]{41, 70, 65}, grid.oceanFloor());
    }

    @org.junit.jupiter.api.Test
    void realTopologyUsesConfiguredGradeWeightInsteadOfAnotherDefaultMetric() {
        var config = net.shiroha233.roadweaver.config.ConfigService.get().pathfindingCost();
        double saved = config.finslerGradeWeight();
        try {
            var planner = new PipelinePlanner(8, () -> request -> {
                int[] height = new int[request.sampleCount()];
                for (int i = 0; i < height.length; i++) {
                    int x = request.blockX(i), z = request.blockZ(i);
                    height[i] = 64 + (Math.abs(x) <= 8 && z < 24 ? 48 : 0);
                }
                return new AccurateHeightGrid(request, height, height, height);
            });
            var a = new BlockPos(-24, 64, 0);
            var b = new BlockPos(24, 64, 0);
            var c = new BlockPos(0, 64, 64);
            config.setFinslerGradeWeight(0);
            var flat = planner.plan(List.of(a, b, c), 128);
            config.setFinslerGradeWeight(100);
            var graded = planner.plan(List.of(a, b, c), 128);
            assertEquals(2, flat.size());
            assertEquals(2, graded.size());
            var flatEdges = flat.stream().map(edge -> java.util.Set.of(edge.from(), edge.to()))
                    .collect(java.util.stream.Collectors.toSet());
            var gradedEdges = graded.stream().map(edge -> java.util.Set.of(edge.from(), edge.to()))
                    .collect(java.util.stream.Collectors.toSet());
            assertNotEquals(flatEdges, gradedEdges, "真实规划入口必须接到新版坡度参数");
        } finally {
            config.setFinslerGradeWeight(saved);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {128, 131000})
    void planUsesInjectedSamplingBoundaryAndPreservesActualConnections(int span) {
        var samplerCreates = new java.util.concurrent.atomic.AtomicInteger();
        var requests = new ArrayList<net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGridRequest>();
        var planner = new PipelinePlanner(8, () -> {
            samplerCreates.incrementAndGet();
            // 只注入世界读取；布局与整场/瓦片选择必须由真实 plan 决定。
            return request -> {
                requests.add(request);
                // 大包围盒的远点没有准入邻居；实际 plan 必须只采近点附近。
                if (span > 1000) assertTrue(request.sampleCount() <= 4096);
                int[] motion = new int[request.sampleCount()], surface = new int[motion.length], floor = new int[motion.length];
                Arrays.fill(motion, 64); Arrays.fill(surface, 71); Arrays.fill(floor, 64);
                return new AccurateHeightGrid(request, surface, floor, motion);
            };
        });
        var a = new BlockPos(0, 64, 0); var b = new BlockPos(24, 64, 24);
        var isolated = new BlockPos(span, 64, span);
        var connections = planner.plan(List.of(a, b, isolated), 48);
        assertEquals(1, samplerCreates.get());
        assertEquals(1, connections.size(), "不能靠回退或丢空结果冒充完成规划");
        assertEquals(a, connections.getFirst().from()); assertEquals(b, connections.getFirst().to());
        assertEquals(ConnectionStatus.PLANNED, connections.getFirst().status());
        assertFalse(requests.isEmpty(), "实际 plan 必须触发地形读取边界");
        assertTrue(requests.size() <= 4);
        assertEquals(-64, requests.getFirst().minX()); assertEquals(-64, requests.getFirst().minZ());
        if (span == 128) {
            var layout = SampledTerrainField.planningLayout(0, 0, span, span, 64, 8);
            assertEquals(layout.columns(), requests.getFirst().width());
            assertEquals(layout.rows(), requests.getFirst().height());
        }
    }

    public static PipelinePlanner flatPlanner() {
        return new PipelinePlanner(8, () -> request -> {
            var heights = new int[request.sampleCount()];
            Arrays.fill(heights, 64);
            return new AccurateHeightGrid(request, heights, heights, heights);
        });
    }

    private static AccurateHeightGrid ridgeGrid(net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGridRequest request) {
        var heights = new int[request.sampleCount()];
        for (int i = 0; i < heights.length; i++) {
            int x = request.blockX(i), z = request.blockZ(i);
            heights[i] = 64 + (Math.abs(x) <= 8 && z < 24 ? 48 : 0);
        }
        return new AccurateHeightGrid(request, heights, heights, heights);
    }
}
