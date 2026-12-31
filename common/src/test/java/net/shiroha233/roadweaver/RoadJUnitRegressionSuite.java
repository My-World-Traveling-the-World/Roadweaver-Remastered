package net.shiroha233.roadweaver;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import java.util.ArrayList;
import java.util.List;

import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** 在与模型回归相同的Minecraft运行环境中执行JUnit检查。 */
public final class RoadJUnitRegressionSuite {
    private RoadJUnitRegressionSuite() {}

    public static void main(String[] args) throws java.io.IOException {
        var report = java.nio.file.Path.of(System.getProperty("roadweaver.regression.report",
                "build/reports/road-junit/summary.json"));
        // 本轮在发现或启动阶段失败时，也不能留下上次成功报告供工具误读。
        java.nio.file.Files.deleteIfExists(report);
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.architecture.RegressionSuiteReportTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.InitialCpuHeightCacheTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseShoreWaterTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.ShorelineRouteTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.map.render.MapRoadDashPhaseTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.map.MapRoadSurfaceTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.map.MapTerrainOcclusionTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.map.RoadMapSurfaceGeometryTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.util.TaskFuturesTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.ConstructionLedgerConcurrencyTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.decoration.text.SignTextRepairTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.FossilStartColumnTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.TerrainMatchingVillageTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.NonJigsawStructureConsumersTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.PieceOccupancyStorageTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.route.RouteStorageQueueTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.opencl.DensityGraphReflectionTest"),
                                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.validation.FinalRoadHeightRepairTest"),
                                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.validation.PhysicalSpanContinuityTest"),
                                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.chunk.RoadDependencyTransactionTest"),
                                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.RoadDependencyReplannerTest"),
                                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.files.CoarseTerrainTileCodecTest"),
                                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.files.CoarseTerrainTileFileStorageTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.search.StructureVerificationServiceTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.CorridorSnapshotQueueTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.ObstacleTileCacheTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.PlanningCancellationTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.AdaptivePlanningRetryTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.InitialRoadBatchPublicationTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.files.StructureStateCompatibilityTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.InitialRouteWavesTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.InitialTaskSubmissionsTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.InitialRouteBatchReplayTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ComponentConnectorTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ConnectionTopologyReconcilerTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ConstructionRepairFinalizerTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.grade.SurfaceProfileSmoothingTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.postprocess.NetworkReuseDirectionTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.files.PendingRoadsideReadFailureTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.path.FilePlannedPathIoTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.IdleTaskCancellationTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.GenerationFailurePropagationTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.RuntimeSlotAccountingTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLSessionValidationTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLRuntimeFallbackTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.opencl.bridge.OpenCLGpuSelectionTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.SpanExtractionCacheTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLKernelAssemblyTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.map.MapSnapshotBoundaryTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.map.MapObliqueProjectionTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.map.MapPacketSplitTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.compat.StreamsPrewarmWaitTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.CoarseProfileCancellationTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.config.localization.ChineseNamesTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.route.editor.RouteEditorWorldResetTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLSubmissionGateTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.tunnel.TunnelPreflightTest"),
                        // 配置菜单与算法入口必须实际执行，不能只在编译时出现。
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileFailureSnapshotTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.WallBiomeProtectedGapTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.config.ConfigMenuBindingTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.solverbridge.ConfiguredRouteSolversTest"),
                        // 架构守卫（2026-11-12 重构起）：钉死层依赖单向、类规模、
                        // 中文注释规范、文档与代码同源。ratchet 机制 —— 只许降不许升。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.ArchitectureGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.JavaDependencyScanTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.ChineseLogGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.ChineseCommentGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.FileStorageLogTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.ReadinessOrderingReuseTest"),
                        // 配置元数据表 ↔ 配置类双向一致性（M1 起）：
                        // 表里的键必须在类里有字段、类里的字段必须在表里有条目，
                        // 且类型与默认值逐项相等。已废弃/未接线的键必须写明原因。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.config.meta.ConfigKeyTableConsistencyTest"),
                        // 度量层数学性质（M2 起）：正交/对角代价对称性、
                        // 方向性坡度、Fast Marching 逼近欧氏距离、绕障不穿障碍。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.metric.FinslerMetricTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.metric.ObstaclePotentialTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.metric.GridTerrainFieldTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.solverbridge.SampledTerrainFieldTest"),
                        // 区域状态转换与统计独立于世界读写，防止计数优化绕过行为守卫。
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ReadinessRegionTableTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ReadinessIndexStateTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.CorridorPlannerTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ReadinessPathCacheTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ReadinessCoverageStoreTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ReadinessCoverageFaultTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ReadinessPersistenceCompletionTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.ReadinessPersistenceWiringTest"),
                        // 真正跨瓦片对拍场值与落选边；新类必须显式登记，避免守卫从未运行。
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.solverbridge.TiledTerrainFieldTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.metric.TiledTerrainFmmTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.impl.PipelinePlannerSamplingTest"),
                        // 取消或精确采样失败必须保留失败，不能以旧直线MST掩盖。
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.impl.PipelinePlannerFailureTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.TiledSamplerIntegrationTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.topology.MinimumSpanningTreeTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.band.ElasticBandSolverTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.band.ElasticBandObstacleProjectionTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pipeline.RoadPipelineTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.solverbridge.AvoidanceObstacleFieldTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pipeline.ab.AbRunnerTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.SolverModeWiringTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.LegacyLedgerTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.path.SharedEndpointPathReuseTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.RegressionRegistrationTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.GradleTestEntryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.ConfigStatusHonestyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.ConfigUiHonestyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.metric.GridTerrainFieldStepTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.metric.ArrivalTimeFieldTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.solverbridge.AvoidanceObstacleFieldStepTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.DeadCodeGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.MaintainabilityReportTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.PostprocessLedgerTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.S5MethodMapTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.UiFeatureGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.construction.BuildFrameTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.SingleSourceOfTruthTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.spec.RoadSpecTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSolverTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ProfilePairTransitionsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSourceTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ModeDpSolverTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.CostModelPreferCutTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ProfileFallbackTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ProfileFallbackConstraintTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.core.EndpointProfileOpsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ModeDpBridgeTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.GroundBanSourcesTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ExistingRoadProbeTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ModeDpMergeTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceBlindQueryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.structures.FallbackBoxQueryCountTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.structures.EndpointOwnerUnresolvedCountTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.structures.precompute.StructureInjectorDropCountTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.search.StructureVerificationObservabilityTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.DutyHeaderGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.RoadBoundsGapTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.AlignJunctionProfileTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.BraidRunExtractionTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.SelfTestRunnerTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.structures.ObstacleScopeAndNew8Test"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.TunnelBelowWaterBedTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.structures.CorridorGeometryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.structures.PredictedStartIdentityTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.compat.StructureTerrainReadsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.CoarseObstacleProbesTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.ParallelBridgeReuseTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.SpanWritebackTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.SourceLineEndingGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.construction.BridgeDeckYConsistencyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.GuardPreconditionTest"),
                        // 批 4 补覆盖：并行走廊预筛与连接还原的纯判定面（386 行原本零覆盖）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.ParallelOverlapResolverTest"),
                        // 批 4 补覆盖：842 行主入口 connectPlannedBatch 的早退契约（探边界）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionBatchEntryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.JunctionOrchestrationTest"),
                        // 纯查询从路口编排拆出后仍保留跨度优先级，并且只建立一次站号索引。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.JunctionSpanIndexTest"),
                        // 批 4 补覆盖：路口合并核心判据（单 junction 选择 / 代价口径 / 候选预筛）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.JunctionSelectionCoreTest"),
                        // 批 7 补覆盖：最终校验器的 5 个从未被测的失败分支
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidatorFailureModesTest"),
                        // P0-1 回归：单条道路读失败不许把索引永久改写
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.chunk.RoadChunkStoreReadFaultTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.files.SignTextShardFaultTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.sharded.SignPendingQueueTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.RoadConstructionLedgerTest"),
                        // 新增类必须显式登记，避免正确守卫永远不运行。
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.ConstructionLedgerIncrementalTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.RoadConstructionLedgerReadFaultTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadPlanFailureRecoveryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.ChunkPlanVersionsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.ChunkPlanFlightTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadConstructionPrewarmTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.runtime.ServerTickStallProbeTest"),
                        // 批 5 量尺：perpendicularDistance / reinstateUntilDense 的契约 + 锯齿保真度实测
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.PostprocessMeasuringStickTest"),
                        // 批 3 补覆盖：桥模板纵向映射 mapTemplateX（含一个已修历史缺陷的守卫）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeTemplateMappingTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeTemplatePlacementTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeProceduralPlacementTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.validation.FinalConstructionFootprintTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.validation.SharedPavementClearanceTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.validation.VolumeKindContractTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.construction.VolumePlannerVisitTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.construction.OrdinaryFillPreflightTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.pathcalc.SideFillProfileRepairTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.pathcalc.ConstructionContinuityInspectorTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.decoration.system.RoadsideLampSearchTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.grade.CrossSectionFlattenTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.pathcalc.GeometryDriftObserverTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.pathcalc.GeometryProtectionProductTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.architecture.SourceFileSizeGuardTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ProfileAbStudyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.profile.ProfileTerrainReplayTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.solverbridge.StridedTerrainFieldTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.solverbridge.BandPathfinderEdgeSamplingTest"),
                        // 直接跑生产 BAND，防止适配器再次忘记读取走廊约束。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.solverbridge.BandPathfinderCorridorTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservationTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.solverbridge.BandPathfinderWaterCostTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.client.loading.LoadingOverlayTextTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.client.loading.StartupProgressUiTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.client.map.PrivateMapNotesTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.client.map.MapSearchControllerTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.client.map.MapRoutePreloadEstimatorTest"),
                        // 地图折线对照独立于整合客户端，必须在无渲染的回归入口登记。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.client.map.MapRoadPolylineCacheTest"),
                        // 非阻塞调度必须显式登记，避免只编译未运行。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.route.RoutePreloadWorkTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.config.sub.PerformanceSchedulingConfigTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.config.sub.PathfindingCostConfigTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.config.sub.PlanningConfigTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.ExistingRoadAttachmentTest"),
                        // 借道只在支路和主路终验接通后才能交给区块施工。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.generation.InitialNetworkAttachmentTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.EndpointReuseStatusTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.RoadOverlapDetectionTest"),
                                                                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationIndexFallbackTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessorCharacterizationTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.PathCurveRasterParityTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizerContractTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.pathcalc.LocalFoldCacheTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.PostProcessedRoadProductTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeDeckProfileCharacterizationTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.grade.GradeConstantSingleSourceTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.api.ExternalReflectionContractTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.apiimpl.ApiModulePurityTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.apiimpl.ApiLifecycleAndLoadBridgeTest"),
                        // 直接检查生产负载策略，防止 API 注册成功但消费端仍只认两个旧来源。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.runtime.RuntimeLoadSignalsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.grade.RoadCutFillAsymmetryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.TunnelRunLengthCapTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.tuning.TerrainArchetypeTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.generation.RoutePrecisionRetryPolicyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.generation.DetailedRoadGenerationStatsTest"),
                        // 加载唤醒和轮询上限必须和生产选队共用同一套离线守卫。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.generation.DeferredChunkQueueTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.generation.InitialRoadCoverageTimingTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.PlannedPathPrewarmTimingTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.DeferredConstructionCooldownTimingTest"),
                        org.junit.platform.engine.discovery.DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.generation.RoadCommitReplayTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.SpawnRoadReplayTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.SpawnFirstRoutesTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.runtime.progress.SamplingTelemetryTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.runtime.progress.SamplingProgressClockTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.TerrainProfileModeGradeLimitsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.AccurateGradeProfileSolverTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.TerrainProfileModeSearchBehaviorTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.CoarseSurfacePreferenceTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.VillageLandingReuseTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.MountainSwitchbackSymmetryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.CoarseRouteSketchRulesTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.CoarseRouteHandoffTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.PinnedApproachTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudgetTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.terrain.region.AccurateTerrainRegionTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileCacheConcurrencyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileSubmitIntervalBillingTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCacheTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.StructureBiomeEligibilityTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.client.loading.LoadingRoadsideTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSamplerCacheTest"),
                        // 真实认领、取消和关闭必须能区分成功与丢失结果，不能只守缓存容量。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateChunkBatchTest"),
                        // 网格与逐列必须用混合请求验证，单独测两种缓存会漏掉共享认领错误。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateColumnBatchTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateTileClaimsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSamplerLifecycleTest"),
                        // 只读查询仍可能读盘发布，关闭交错必须与采样入口同样受保护。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplerCacheLifecycleTest"),
                        // 旧未命中快照必须在相关发布后重查，冷请求不能无条件增加全扫描。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateSampleRecheckTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplePublicationsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.ExactCrossingSeedsTest"),
                        // 真实临时文件与共享锁覆盖缓存故障，避免 Fake 保存成功掩盖落盘失败。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.files.AccurateSampleStoreFileTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.files.AccurateSampleStoreCloseTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlannerFindViolationTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.HeightDetourGeometryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.LocalRepairConstraintsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.LocalSearchTraceTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.LocalCandidateFrontiersTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.TerrainProfileModeAUTOBehaviorTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.path.PlannedPathCacheBatchWriteTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.RouteLevelAutoTendencyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapServiceTailTrimTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.DensifyControlPointsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.SimplifyDensityTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.RelaxCapInvariantTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.SawtoothMetricTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.impl.HeadingContinuityCostTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.RoadBraidDetectorTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeShareDetectorTest"),
                        // 双扫描合一后必须保持原几何判据，并验证实际点对访问次数。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeDistanceScanTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeShareAbsorberTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.validation.ProtectedGapHeightContinuityTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightConsistencyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapServiceReuseExtendTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.StationGapDensifyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.files.StructureFileStorageSnapshotConcurrencyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.files.StructureFileStorageQueryRectTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStoreTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.sampling.opencl.GpuMemoryProbeTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompilerReuseOwnershipTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.TunnelChunkPlanCoverageTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.persistence.chunk.TunnelConstructionChunkCoverageTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionColumnsWriteTest"),
                        org.junit.platform.engine.discovery.DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.generation.InitialMergedRoadValidationTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadReuseCandidatesTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadReuseGeometryTest"),
                        // 独立钉住高度契约，避免只与旧实现对拍而保留同一个上下层误认。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadReuseHeightTest"),
                        // 首末站都要保留，复用索引不能扩大或缩小既有跨度。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadReuseStationIndexTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.compat.StreamsQueryBatchTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.architecture.OptimizationWiringTest"),
                        // 回填计划只查一次的回归走同一生产编排。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.LoadedChunkReplayTest"),
                        // 密度光栅裁边仍要保留路肩、跨路禁切填与重叠优先级。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.worldgen.road.RoadChunkDensityRasterTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.runtime.ThreadPoolCapacityDebounceTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.compat.GreatWallReadinessApiTest"),
                        // 预热门必须在首次调度失败时结案，离线时钟直接运行生产入口。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.compat.PrewarmGateWorkTest"),
                        // 归属道路：缺长城仍等河流，有长城则按河流、长城顺序消费。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.compat.RoadStartupGateTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.tunnel.RoadDeckAndTunnelGeometryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.grade.RoadGradeArcLengthTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlannerTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.metrics.RoadQualityMetricsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.config.sub.RoadAppearanceWaterAndSlopeConfigTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.WaterCrossingGateTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.config.ConfigKnobHonestyTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.construction.ProtectedColumnActionTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.WaterTierAlignmentTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeShareServiceStatsTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeShareEndpointFallbackTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeDeckGeometryTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.CrossingNegotiatorTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.junction.CrossingSharedDeckTest"),
                        // 0.9.059：拆解快照耗时（①）+ 自适应候选范围等价性（②）+ 长度界收紧（③）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.structures.PrepareTimingSplitTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.AdaptiveCandidateBoundsTest"),
                        // 0.9.060：候选余量相对化 + 预热规模保护（256/512/1024/2048 区块四档）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.AdaptiveCandidateBoundsScaleTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.LengthCapRegressionTest"),
                        // 0.9.061：最大坡度三档（tight/normal/loose + maxRise 纯函数 + 窗口约束）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.core.constants.GradeCapTest"),
                        // 0.9.061：盘山路专用度量（发卡弯 / 半径 / 腿长 / 坡度分位 / 斜着硬爬长度）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.metrics.SwitchbackMetricsTest"),
                        // 默认坡限档位与局部修复空结果的候选保留。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.core.constants.GradeCapDefaultLooseTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.planning.terrain.RepairNullKeepsCandidateTest"),
                        // 0.9.063：②隧道判据重写（下包络突起度纯函数 / 窄脊必须判出）
                        //        + ③why 四个分支 + elected 各一条
                        //   （①坡罚刻度重标定的 GradePenaltyCalibrationTest 随
                        //     旧 A* 系寻路器于 2026-11-13 一并删除）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.TunnelProminencePureFunctionTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.TunnelCandidateWhyBranchTest"),
                        // 0.9.063：管线级证据 —— 生产入口 refineTunnelSpans 真的会吐出 TUNNEL span
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathfinding.TunnelPipelineIntegrationTest"),
                        // 0.9.064：洞口段长改按坡度推（平缓→短 / 陡→长 / 上限 32 站 / 无地形退回 14 带 reason）
                        // 用施工断面区分露天路堑和真洞身，并核验超限填方与保护拒绝。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRolesTest"),
                        // 0.9.065：洞身站禁止向上清空（洞身 / 普通路段 / 洞口明挖段三档 + [TUNNEL-CLEAR] 台账）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.tunnel.TunnelBodyClearScopeTest"),
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.decoration.system.AboveColumnWallProtectionTest"),
                        // 封水实际落块与旧循环对拍，避免保护或洞口策略在优化中漂移。
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.tunnel.TunnelBoreSealerTest"),
                        // 0.9.066：相邻 BRIDGE 跨度甲板连续性（两段桥之间的台阶）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.bridge.BridgeSpanContinuityTest"),
                        // 0.9.067：急弯冻结（发卡弯顶点不参与 relax 平滑）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.SharpTurnFreezeTest"),
                        // 0.9.068：急弯段用直线代替 Catmull-Rom（发卡弯不被样条外冲）
                        DiscoverySelectors.selectClass(
                                "net.shiroha233.roadweaver.pathlogic.postprocess.SharpTurnSplineTest"),
                // 求解异常必须保留与正常路径相同的端点、桥面及覆土约束。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.TargetProfileSolverTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RoadProfileRecoveryTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RoadRecoveryPolicyTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileConstraintFeedbackTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileRecoveryCancellationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileFootprintHeightRepairTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileGradePermissionTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileFootprintPropagationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileFootprintGuidedHeightTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.IndependentPlatformContinuationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.OrdinaryPavingSupportTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RetainedProfileSlopeEnvelopeTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RetainedPlatformContinuationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RoadRouteQualityImproverTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.CompleteCorridorRecoveryTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.HistoricalFootprintReplayTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.MountainApproachProfileTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.MountainDetourCandidateFilterTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.MountainTerrainSamplesTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.worldgen.road.LegacyConstructionProfileTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkSafetyTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.PlanningBlockReadsTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.bridge.OriginalColumnReadScopeTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.validation.FinalTunnelConstructionVolumesTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.validation.FallingCapProtectionTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeLimitTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.tunnel.HalfOpenTunnelRecoveryTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.LocalCandidateFootprintRepairTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RoadUnitStationsTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.core.model.RoadSpanStationIndexTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.core.model.CoordKeysTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.ExteriorRouteContextTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.LoadedFluidRoadRepairTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.FinalBridgeClassificationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.WaterOnlyBridgePolicyTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.validation.ShortCrossingWaterValidationTest"),
                // 现场失败重放与独立可行性对拍，防止全绿却整批道路被拒。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ClientProfileRepairTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibilityTest"),
                // 观测必须连到真实候选和终态结果，不能只验证格式器。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidenceTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.RouteEvidenceWiringTest"),
                // 局部精度可调后，仍不能把重寻路扩大到冲突圆窗外。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.LocalRouteSpliceTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.UnknownEndpointApproachesTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.junction.NetworkJunctionDependenciesTest"),
                        DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.tunnel.TunnelSpanStateTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RoadRetryGridTest"),
                // 终态连通性必须实际进入手工注册的全套回归。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.InitialNetworkConnectivityTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.InitialContinuationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.DeferredRoutePreparationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.DeferredRouteBatchTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.PublishedTopologyTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.StructureTableReplayTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.generation.ConnectionPageReplayTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.InitialConnectivityCandidateTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pipeline.ConnectionEvidenceTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.TargetTerrainInputsTest"),
                // 保留模式必须直接跑编排；另用窄语法树守住世界端口接线。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.LegacyTargetProfileTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.LegacyTargetProfileWiringTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileRecoveryGeometryScopeTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.ProfileLateralDetourTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.EarlyTunnelProfileRecoveryTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.tunnel.EarlyDryRoadSectionTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.validation.DryRoadCutStampSafetyTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotActivationTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.validation.SanctuaryProtectionTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.EndpointVillageLazyVerificationTest"),
                // 村庄端点过滤必须保留外来道路、阈值边界及整轮撤销原因。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.VillageEndpointFilterTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.VillagePathConnectorTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.WorldgenVillageProtectionTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.StructureBoxIndexTest"),
                // 直接验证生产采样入口，避免只测执行器却漏掉实际三通道产物。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.CpuAccurateHeightBackendTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.RuntimeCpuSamplingWorkTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.CoarsePathTasksTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.RiverRepairSearchTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.config.StructureSelectionExportTest"),
                // 真正重放开局 BAND，防止阈值或避让变化后误用旧解。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuseTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.solverbridge.InitialDraftPromotionTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.planning.terrain.InitialBandHandoffTest"),
                // 停服终态必须随全量执行，避免只在定向任务中通过。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.runtime.TaskLifecycleTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.runtime.ServerTickTimingStatsTest"),
                // 分配前校验必须随全量运行，避免大范围异常被整型溢出伪装成小请求。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.metric.GridLayoutTest"),
                // 压缩状态必须与冻结的整场版本对拍场值和终态拓扑。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.metric.FmmWorkingSetTest"),
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.metric.DirectionalUpwindCandidateTest"),
                // 方向候选只做离线实验，缓存等价与解析面细化趋势单独约束。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.metric.DirectionalCandidateStudyTest"),
                // 分页场必须同时证明近目标少分配、远端不断路和稠密访问数值不漂移。
                DiscoverySelectors.selectClass("net.shiroha233.roadweaver.metric.FmmPagedWorkspaceTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.worldgen.road.RoadPreviewProviderTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.worldgen.road.RoadStepAdvancementsTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.map.MapPatchServiceTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.map.RoadOverlayGeometryTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.core.model.RoadPublicationTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.util.WeakIdentityCacheTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapCacheLifecycleTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.architecture.ConstructionBudgetWiringTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.bridge.BridgePairIndexTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.chunk.RoadSnapshotReuseTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.chunk.RoadShardRepairTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasksTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentIndexTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.worldgen.road.CompilePreparationTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.pathcalc.HeightProfileWindowTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.pathcalc.StableHeightWindowTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.pathcalc.ProjectionSupportTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationCursorTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkTransactionTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.worldgen.road.ConstructionStationWorkTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.worldgen.road.ConstructionGapWriteTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.architecture.ConstructionStationSequenceTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.persistence.chunk.RoadShardDocumentReaderTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.SurfaceEstimateSearchTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathfinding.sampling.NoiseChunkHeightSamplerParityTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.WallPavementProtectionTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.TreeReservationOutcomeTest"))
                // 公开河流契约必须实际进入套件，不能靠测试类存在推断覆盖。
                // 配置清理必须走实际序列化与界面绑定，防止旧键重新混入。
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.config.CurrentConfigContractTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.compat.StreamsPlanContractAccessTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.compat.StreamsPrewarmCompletionTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.construction.ConstructionTransactionCursorTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.grade.RoadbedHeightRecoveryTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.ConstructionReplayMetricsTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.SharedSearchBenchmarkTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.TopologyReplayMetricsTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.SavedRouteProfileReplayTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.WaterRecoveryFinalizerTest"))
                        .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.RouteParityReplayTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.SavedTerrainExportTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.tuning.LocalSurfaceProfilePrefilterTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.structures.StructureRepairCandidateTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.pathcalc.ConstructionHeightGapFallbackTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.RetainedProfileContinuationTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.LegacyFinalGradeTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.core.VillageDryApproachTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.structures.precompute.RoadsideVillagePrecomputerTest"))
                .selectors(DiscoverySelectors.selectClass("net.shiroha233.roadweaver.pathlogic.postprocess.EndpointConnectOpsTest"));
        // NOSHARE 依赖 Windows 的文件共享语义。仅在发现阶段分组，执行阶段仍严格检查中止和跳过。
        boolean portable = !System.getProperty("os.name").startsWith("Windows") || List.of(args).contains("--portable");
        Launcher launcher = LauncherFactory.create();
        if (portable) {
            var plan = launcher.discover(request.build());
            long excluded = plan.countTestIdentifiers(id -> id.isTest()
                    && id.getTags().stream().anyMatch(tag -> tag.getName().equals("windows-file-lock")));
            System.out.println("RoadJUnitRegressionSuite: portable excludedWindowsFileLocks=" + excluded);
            request.filters(TagFilter.excludeTags("windows-file-lock"));
        }
        SummaryGeneratingListener summary = new SummaryGeneratingListener();
        // 独立列出跳过用例；跳过或中止任一回归均判定整套验证失败。
        List<String> skipped = new ArrayList<>();
        TestExecutionListener skipCollector = new TestExecutionListener() {
            @Override
            public void executionSkipped(TestIdentifier id, String reason) {
                String cls = id.getSource()
                        .map(src -> src.toString())
                        .orElse(id.getDisplayName());
                skipped.add(cls + "   ← " + reason);
            }
        };
        launcher.registerTestExecutionListeners(summary, skipCollector);
        launcher.execute(request.build());
        boolean passed = net.shiroha233.roadweaver.architecture.RegressionSuiteReport.write(report,
                System.getProperty("roadweaver.regression.version", "unspecified"), summary.getSummary(), skipped);
        long succeeded = summary.getSummary().getTestsSucceededCount();
        long failed = summary.getSummary().getTestsFailedCount();
        long aborted = summary.getSummary().getTestsAbortedCount()
                + summary.getSummary().getContainersAbortedCount();
        long skippedCount = summary.getSummary().getTestsSkippedCount()
                + summary.getSummary().getContainersSkippedCount();
        if (!passed) {
            summary.getSummary().printFailuresTo(new java.io.PrintWriter(System.err, true));
            throw new AssertionError("回归未全部通过 found=" + summary.getSummary().getTestsFoundCount()
                    + " failures=" + summary.getSummary().getTotalFailureCount()
                    + " aborted=" + aborted + " skipped=" + skipped);
        }
        System.out.println("RoadJUnitRegressionSuite: PASS tests=" + succeeded
                + " skipped=" + skippedCount
                + " aborted=" + aborted
                + " failed=" + failed);
    }
}
