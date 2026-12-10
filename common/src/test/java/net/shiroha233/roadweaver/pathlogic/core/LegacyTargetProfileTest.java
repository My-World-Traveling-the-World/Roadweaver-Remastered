/* 文件职责：直接执行保留模式编排，独立对拍产物并钉住世界操作顺序和末次端点重座。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.*;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class LegacyTargetProfileTest {
    @Test
    void disablingTheSlopeLimitKeepsAnOrdinaryUnpinnedProfile() {
        int[] heights = {64, 67, 70, 73, 76};
        var centers = java.util.stream.IntStream.range(0, heights.length)
                .mapToObj(i -> new BlockPos(i, heights[i], 0)).toList();
        var stations = new LegacyTargetProfile.Stations(centers, heights.clone(), new boolean[heights.length],
                new boolean[heights.length], new boolean[heights.length], List.of());
        var locks = new LegacyTargetProfile.BoundaryLocks(false, false, false, false, false,
                null, null, heights[0], heights[heights.length - 1]);
        var config = new ModConfig();
        config.roadAppearance().setSlopeLimitEnabled(false);
        var passes = new LegacyTargetProfile.WorldPasses() {
            public void crossing(int[] profile) {}
            public int[] undersea(int[] profile) { return profile; }
        };
        assertArrayEquals(heights, LegacyTargetProfile.apply(heights.clone(), stations, List.of(),
                RoadGenerationConfig.from(config), locks, null, passes),
                "普通路面关闭坡限时，后道工序也须保留该开关语义");
        config.roadAppearance().setSlopeLimitEnabled(true);
        int[] limited = LegacyTargetProfile.apply(heights.clone(), stations, List.of(),
                RoadGenerationConfig.from(config), locks, null, passes);
        for (int i = 1; i < limited.length; i++) assertTrue(Math.abs(limited[i] - limited[i - 1]) <= 1);
    }

    @Test
    void convertedSeaTunnelParticipatesInContinuousGradeClosure() {
        var fixture = fixture(2);
        Arrays.fill(fixture.stations().isCrossing(), true);
        int[] result = run(fixture, new LegacyTargetProfile.WorldPasses() {
            public void crossing(int[] profile) {}
            public int[] undersea(int[] profile) {
                fixture.spans().clear();
                fixture.spans().add(new RoadSpan(fixture.stations().centers().getFirst(),
                        fixture.stations().centers().getLast(), SpanType.TUNNEL));
                return new int[]{70, 70, 75, 80, 80, 80, 80, 80, 80, 80, 75, 70, 70};
            }
        });
        for (int i = 1; i < result.length; i++) assertTrue(Math.abs(result[i] - result[i - 1]) <= 2);
        for (int i = 2; i < result.length; i++) assertTrue(Math.abs(result[i] - result[i - 2]) <= 4);
    }
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 6})
    void representativeModesMatchFrozenOrderedProductAndPortInputs(int scenario) {
        Fixture old = fixture(scenario), now = fixture(scenario);
        var before = new Passes(old, false);
        var after = new Passes(now, false);
        int[] expected = FrozenLegacyTargetProfile.apply(old.initial(), old.stations(), old.spans(),
                old.config(), old.locks(), old.connection(), before);
        int[] actual = run(now, after);
        assertEquals(13, actual.length);
        assertArrayEquals(expected, actual);
        assertEquals(before.trace, after.trace, "只比终态会漏掉后道工序掩盖的前序差异");
        assertEquals(List.of("crossing", "undersea"), after.order);
        assertEquals(old.spans(), now.spans(), "海底重分类对跨度列表的副作用也必须等价");
    }

    @Test
    void disabledSlopeStillRunsTheWorldPassesInOrder() {
        var fixture = fixture(7);
        var passes = new Passes(fixture, false);
        int[] result = run(fixture, passes);
        assertEquals(List.of("crossing", "undersea"), passes.order);
        assertEquals(passes.trace.get(0), passes.trace.get(1));
        assertEquals(passes.trace.get(1), Arrays.toString(result),
                "关闭通用坡限仍保留世界工序得到的剖面，包括已选山体隧道");
        assertEquals(76, result[10], "后道工序不能恢复旧版强制压坡");
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5})
    void finalUnknownBoundaryApproachKeepsLocksWithoutTheFormerCliff(int scenario) {
        var fixture = fixture(scenario);
        int[] result = run(fixture, new Passes(fixture, false));
        assertEquals(fixture.locks().startBoundary(), result[0]);
        assertEquals(fixture.locks().endBoundary(), result[result.length - 1]);
        for (int i = 1; i < result.length; i++) assertTrue(Math.abs(result[i] - result[i - 1]) <= 2);
        for (int i = 2; i < result.length; i++) assertTrue(Math.abs(result[i] - result[i - 2]) <= 4);
    }

    @Test
    void worldPassReturnedProfileIsUsedAndSingleTunnelSpikeIsRemoved() {
        Fixture f = fixture(1);
        // 交叉掩码阻止坡度闭合先抹平尖峰，确保真的测到最后的隧道去尖峰调用。
        Arrays.fill(f.stations().isCrossing(), true);
        Arrays.fill(f.stations().tunnelMask(), true);
        var passes = new Passes(f, true);
        int[] result = run(f, passes);
        int[] expected = new int[13]; Arrays.fill(expected, 70);
        assertArrayEquals(expected, result);
        assertEquals(List.of("crossing", "undersea"), passes.order);
    }

    @Test
    void seaConversionUsesFinalTunnelSpansForSpikeRemoval() {
        for (SpanType finalType : List.of(SpanType.TUNNEL, SpanType.TUNNEL_JUNCTION, SpanType.BRIDGE)) {
            boolean convertedToTunnel = finalType != SpanType.BRIDGE;
            Fixture f = fixture(convertedToTunnel ? 2 : 1);
            Arrays.fill(f.stations().isCrossing(), true);
            int[] result = run(f, new LegacyTargetProfile.WorldPasses() {
                public void crossing(int[] profile) {}
                public int[] undersea(int[] profile) {
                    f.spans().clear();
                    f.spans().add(new RoadSpan(f.stations().centers().getFirst(),
                            f.stations().centers().getLast(), finalType));
                    int[] seaProfile = new int[profile.length];
                    Arrays.fill(seaProfile, 70);
                    seaProfile[6] = 71;
                    return seaProfile;
                }
            });
            assertEquals(convertedToTunnel ? 70 : 71, result[6],
                    "海底重分类后的真实跨度决定去尖峰范围，不能使用求解前掩码");
        }
    }

    @Test
    void lateWorldPassCannotEraseVillageOrSharedApproachLocks() {
        Fixture f = fixture(5);
        var passes = new Passes(f, true);
        int[] result = run(f, passes);
        assertArrayEquals(new int[]{76, 75, 74}, Arrays.copyOfRange(result, 0, 3));
        assertArrayEquals(new int[]{73, 74, 75}, Arrays.copyOfRange(result, 10, 13));
        assertEquals(76, result[0]);
        assertEquals(75, result[12]);
    }

    @Test
    void crossingFailurePropagatesAndUnderseaIsNeverCalled() {
        Fixture f = fixture(0);
        RuntimeException fault = new IllegalStateException("controlled crossing failure");
        var calls = new ArrayList<String>();
        var passes = new LegacyTargetProfile.WorldPasses() {
            public void crossing(int[] profile) { calls.add("crossing"); throw fault; }
            public int[] undersea(int[] profile) { calls.add("undersea"); return profile; }
        };
        assertSame(fault, assertThrows(IllegalStateException.class, () -> run(f, passes)));
        assertEquals(List.of("crossing"), calls);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
    void mountainProposalLeavesEveryInputAvailableForStrictRevalidation(int scenario) {
        Fixture f = fixture(scenario);
        int[] initial = f.initial().clone(), terrain = f.stations().terrainY().clone();
        boolean[] crossing = f.stations().isCrossing().clone(), tunnel = f.stations().tunnelMask().clone();
        boolean[] pinned = f.stations().pinnedMask().clone();
        var centers = List.copyOf(f.stations().centers());
        var ranges = List.copyOf(f.stations().crossingRanges());
        var spans = List.copyOf(f.spans());
        int[] sharedStart = f.locks().startSharedProfile() == null ? null : f.locks().startSharedProfile().clone();
        int[] sharedEnd = f.locks().endSharedProfile() == null ? null : f.locks().endSharedProfile().clone();

        int[] proposed = LegacyTargetProfile.proposeMountainProfile(f.initial(), f.stations(), f.config(), f.locks());

        assertNotSame(f.initial(), proposed);
        assertEquals(initial.length, proposed.length);
        assertArrayEquals(initial, f.initial());
        assertArrayEquals(terrain, f.stations().terrainY());
        assertArrayEquals(crossing, f.stations().isCrossing());
        assertArrayEquals(tunnel, f.stations().tunnelMask());
        assertArrayEquals(pinned, f.stations().pinnedMask());
        assertEquals(centers, f.stations().centers());
        assertEquals(ranges, f.stations().crossingRanges());
        assertEquals(spans, f.spans());
        assertArrayEquals(sharedStart, f.locks().startSharedProfile());
        assertArrayEquals(sharedEnd, f.locks().endSharedProfile());
        assertArrayEquals(proposed, LegacyTargetProfile.proposeMountainProfile(
                f.initial(), f.stations(), f.config(), f.locks()));
    }

    @Test
    void mountainProposalCutsIntoSustainedMassifWithoutMovingCrossingHeights() {
        int[] terrain = {64, 64, 72, 84, 92, 94, 92, 84, 72, 64, 64};
        var f = mountainFixture(terrain, 2);

        int[] proposed = LegacyTargetProfile.proposeMountainProfile(f.initial(), f.stations(), f.config(), f.locks());

        assertTrue(proposed[4] <= terrain[4] - 7);
        assertTrue(proposed[5] <= terrain[5] - 7);
        for (int i = 0; i < proposed.length; i++) assertTrue(proposed[i] <= terrain[i]);
        f.stations().isCrossing()[4] = true;
        f.stations().isCrossing()[5] = true;
        f.stations().crossingRanges().add(new RoadSpanProfileOps.SpanRange(4, 5, SpanType.BRIDGE));
        int[] crossing = LegacyTargetProfile.proposeMountainProfile(f.initial(), f.stations(), f.config(), f.locks());
        assertEquals(terrain[4], crossing[4]);
        assertEquals(terrain[5], crossing[5]);
    }

    @Test
    void mountainProposalRetainsInteriorPinAndSharedApproachAfterWholeLineSmoothing() {
        Fixture f = fixture(5);
        f.stations().pinnedMask()[6] = true;

        int[] proposed = LegacyTargetProfile.proposeMountainProfile(f.initial(), f.stations(), f.config(), f.locks());

        assertEquals(f.initial()[6], proposed[6]);
        assertArrayEquals(new int[]{76, 75, 74}, Arrays.copyOfRange(proposed, 0, 3));
        assertArrayEquals(new int[]{73, 74, 75}, Arrays.copyOfRange(proposed, 10, 13));
    }

    @Test
    void unknownBoundaryProposalRearrangesApproachBeyondNinetySixStations() {
        int[] terrain = new int[241];
        Arrays.fill(terrain, 110);
        Fixture f = mountainFixture(terrain, 1);
        f.stations().pinnedMask()[0] = true;
        var locks = new LegacyTargetProfile.BoundaryLocks(true, false, false, true, false,
                null, null, -8, 110);

        int[] proposed = LegacyTargetProfile.proposeMountainProfile(f.initial(), f.stations(), f.config(), locks);

        assertEquals(-8, proposed[0]);
        assertTrue(proposed[97] < terrain[97], "长段接坡不能退回仅修村口的局部窗口");
        for (int i = 2; i < proposed.length; i++) {
            assertTrue(Math.abs(proposed[i] - proposed[i - 2]) <= 1);
        }
        assertArrayEquals(terrain, f.initial());
    }

    @Test
    void completeCandidateRunsOrderedPassesAndFreezesAllInputs() {
        Fixture f = fixture(5);
        int[] original = f.initial().clone();
        int[] terrain = f.stations().terrainY().clone();
        var order = new ArrayList<String>();
        var proposal = LegacyTargetProfile.candidate(f.initial(), f.stations(), f.spans(), f.config(), f.locks(),
                new LegacyTargetProfile.CandidatePasses() {
                    public void crossing(int[] heights, LegacyTargetProfile.Stations inputs) {
                        order.add("crossing");
                        assertArrayEquals(terrain, inputs.terrainY());
                        assertEquals(76, heights[0]);
                        assertEquals(75, heights[heights.length - 1]);
                        Arrays.fill(heights, 69);
                    }
                    public int[] undersea(int[] heights, List<RoadSpan> spans) {
                        order.add("undersea");
                        assertTrue(spans.isEmpty());
                        assertEquals(76, heights[0]);
                        assertEquals(75, heights[heights.length - 1]);
                        for (int i = 1; i + 1 < heights.length; i++) assertEquals(69, heights[i]);
                        return heights.clone();
                    }
                });
        assertTrue(order.isEmpty(), "普通求解成功时完整旧链仍须保持懒执行");
        Arrays.fill(f.initial(), -100);
        Arrays.fill(f.stations().terrainY(), -200);
        Arrays.fill(f.stations().pinnedMask(), false);
        f.stations().centers().clear();
        f.spans().add(new RoadSpan(BlockPos.ZERO, BlockPos.ZERO, SpanType.BRIDGE));
        f.locks().startSharedProfile()[0] = -300;
        f.locks().endSharedProfile()[0] = -300;
        int[] first = proposal.get();
        int[] second = proposal.get();
        assertArrayEquals(first, second);
        assertArrayEquals(new int[]{76, 75, 74}, Arrays.copyOfRange(first, 0, 3));
        assertArrayEquals(new int[]{73, 74, 75}, Arrays.copyOfRange(first, 10, 13));
        assertEquals(List.of("crossing", "undersea", "crossing", "undersea"), order);
        assertFalse(Arrays.equals(original, first));
    }

    @Test
    void completeCandidateUsesFullTunnelForSpikeRemovalAndRestoresInteriorPins() {
        Fixture f = fixture(1);
        Arrays.fill(f.stations().isCrossing(), true);
        Arrays.fill(f.stations().tunnelMask(), false);
        f.stations().pinnedMask()[3] = true;
        int pin = f.initial()[3];
        var proposal = LegacyTargetProfile.candidate(f.initial(), f.stations(), f.spans(), f.config(), f.locks(),
                new LegacyTargetProfile.CandidatePasses() {
                    public void crossing(int[] heights, LegacyTargetProfile.Stations inputs) {
                        assertEquals(pin, heights[3]);
                    }
                    public int[] undersea(int[] heights, List<RoadSpan> spans) {
                        int[] changed = new int[heights.length];
                        Arrays.fill(changed, 70);
                        changed[6] = 71;
                        return changed;
                    }
                });
        int[] result = proposal.get();
        assertEquals(70, result[6], "去尖峰覆盖实际隧道跨度，不能误用仅供覆土的核心掩码");
        assertEquals(pin, result[3]);
    }

    @Test
    void completeCandidateRunsWaterBoundaryAfterCrossingBeforeFinalEndpointSeating() {
        Fixture f = fixture(0);
        f.spans().add(new RoadSpan(f.stations().centers().get(1), f.stations().centers().get(5), SpanType.TUNNEL));
        f.spans().add(new RoadSpan(f.stations().centers().get(6), f.stations().centers().get(8), SpanType.BRIDGE));
        Arrays.fill(f.stations().isCrossing(), true);
        var proposal = LegacyTargetProfile.candidate(f.initial(), f.stations(), f.spans(), f.config(), f.locks(),
                new LegacyTargetProfile.CandidatePasses() {
                    public void crossing(int[] heights, LegacyTargetProfile.Stations inputs) {}
                    public int[] undersea(int[] heights, List<RoadSpan> spans) {
                        int[] changed = new int[heights.length];
                        Arrays.fill(changed, 85);
                        Arrays.fill(changed, 6, 9, 70);
                        return changed;
                    }
                });
        int[] result = proposal.get();
        assertEquals(71, result[5]);
        assertEquals(72, result[4]);
        assertEquals(70, result[6]);
    }

    @Test
    void completeCandidateUsesCurrentFormalPinsBeforeEveryWorldPass() {
        Fixture f = fixture(5);
        int[] pins = new int[f.initial().length];
        boolean[] fixed = new boolean[pins.length];
        pins[0] = 76;
        pins[3] = 79;
        pins[pins.length - 1] = 75;
        fixed[0] = fixed[3] = fixed[pins.length - 1] = true;
        var constraints = new net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource.Constraints(
                pins, new boolean[pins.length], 8, null, fixed);
        var order = new ArrayList<String>();
        var proposal = LegacyTargetProfile.candidate(f.initial(), f.stations(), f.spans(), f.config(), f.locks(),
                new LegacyTargetProfile.CandidatePasses() {
                    public void crossing(int[] heights, LegacyTargetProfile.Stations inputs) {
                        order.add("crossing");
                        assertEquals(79, heights[3]);
                        heights[3] = 40;
                    }
                    public int[] undersea(int[] heights, List<RoadSpan> spans) {
                        order.add("undersea");
                        assertEquals(79, heights[3], "桥头调整后恢复正式锚点，再安排海底引道");
                        int[] result = heights.clone();
                        result[3] = 20;
                        return result;
                    }
                }, constraints);
        pins[3] = 5;
        fixed[3] = false;
        int[] result = proposal.get();
        assertEquals(79, result[3]);
        assertEquals(List.of("crossing", "undersea"), order);
        assertEquals(76, result[0]);
        assertEquals(75, result[pins.length - 1]);
    }

    @Test
    void completeCandidateFailureAndCancellationKeepCallerState() {
        Fixture f = fixture(1);
        int[] original = f.initial().clone();
        var spans = List.copyOf(f.spans());
        var calls = new ArrayList<String>();
        var fault = new IllegalStateException("controlled complete candidate failure");
        var proposal = LegacyTargetProfile.candidate(f.initial(), f.stations(), f.spans(), f.config(), f.locks(),
                new LegacyTargetProfile.CandidatePasses() {
                    public void crossing(int[] heights, LegacyTargetProfile.Stations inputs) {
                        calls.add("crossing");
                        Arrays.fill(heights, 0);
                        throw fault;
                    }
                    public int[] undersea(int[] heights, List<RoadSpan> selected) {
                        fail("失败后不得继续海底剖面");
                        return heights;
                    }
                });
        assertSame(fault, assertThrows(IllegalStateException.class, proposal::get));
        assertEquals(List.of("crossing"), calls);
        Thread.currentThread().interrupt();
        try { assertThrows(java.util.concurrent.CancellationException.class, proposal::get); }
        finally { Thread.interrupted(); }
        assertEquals(List.of("crossing"), calls);
        assertArrayEquals(original, f.initial());
        assertEquals(spans, f.spans());
    }

    @Test
    void earlySectionTrialsConsumeAndRestoreTheSameRouteBudget() {
        var remaining = new java.util.concurrent.atomic.AtomicInteger(2);
        assertFalse(ProfileCandidateScope.takeRecoveryTrial());
        ProfileCandidateScope.inRoute(() -> remaining.getAndDecrement() > 0, () -> {
            assertTrue(ProfileCandidateScope.takeRecoveryTrial());
            ProfileCandidateScope.inRoute(() -> {
                assertFalse(ProfileCandidateScope.takeRecoveryTrial());
                return null;
            });
            assertTrue(ProfileCandidateScope.takeRecoveryTrial());
            assertFalse(ProfileCandidateScope.takeRecoveryTrial());
            return null;
        });
        assertFalse(ProfileCandidateScope.takeRecoveryTrial());
    }

    @Test
    void callerHeightMutationCannotChangeTheCapturedReference() {
        int[] initial = {70, 70, 70, 70, 70};
        var centers = List.of(new BlockPos(0, 70, 0), new BlockPos(1, 70, 0), new BlockPos(2, 70, 0),
                new BlockPos(3, 70, 0), new BlockPos(4, 70, 0));
        var stations = new LegacyTargetProfile.Stations(centers, initial.clone(), new boolean[5],
                new boolean[5], new boolean[5], List.of());
        var locks = new LegacyTargetProfile.BoundaryLocks(false, false, false, false, false, null, null, 70, 70);
        var proposal = LegacyTargetProfile.candidate(initial, stations, List.of(),
                RoadGenerationConfig.from(new ModConfig()), locks, new LegacyTargetProfile.CandidatePasses() {
                    public void crossing(int[] profile, LegacyTargetProfile.Stations inputs) {
                        assertArrayEquals(new int[]{70, 70, 70, 70, 70}, profile);
                    }
                    public int[] undersea(int[] profile, List<RoadSpan> spans) { return profile; }
                });
        Arrays.fill(initial, 10);
        assertArrayEquals(new int[]{70, 70, 70, 70, 70}, proposal.get());
    }

    @Test
    void sharedBoundaryKeepsInteriorPinAtBothWorldPasses() {
        int size = 13;
        int[] initial = new int[size];
        Arrays.fill(initial, 70);
        initial[1] = 100;
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i < size; i++) centers.add(new BlockPos(i, 70, 0));
        boolean[] pins = new boolean[size];
        pins[0] = pins[1] = true;
        var stations = new LegacyTargetProfile.Stations(centers, initial.clone(), new boolean[size],
                new boolean[size], pins, List.of());
        var locks = new LegacyTargetProfile.BoundaryLocks(true, true, false, false, false,
                new int[]{70, 71, 72}, null, 70, 70);
        var config = RoadGenerationConfig.from(new ModConfig());
        var calls = new ArrayList<String>();
        var proposal = LegacyTargetProfile.candidate(initial, stations, List.of(), config, locks,
                new LegacyTargetProfile.CandidatePasses() {
                    public void crossing(int[] profile, LegacyTargetProfile.Stations inputs) {
                        calls.add("crossing");
                        assertEquals(100, profile[1], "共享入口重座后保留内部硬锚");
                        profile[1] = 5;
                    }
                    public int[] undersea(int[] profile, List<RoadSpan> spans) {
                        calls.add("undersea");
                        assertEquals(100, profile[1], "桥头调整后先恢复硬锚再计算海底引道");
                        profile[1] = 6;
                        return profile;
                    }
                });
        assertEquals(100, proposal.get()[1]);
        assertEquals(List.of("crossing", "undersea"), calls);
        assertEquals(100, initial[1]);
    }

    @Test
    void releasingOneFormalPinBetweenAttemptsBuildsAFreshCandidate() {
        int[] initial = {70, 70, 70, 70, 70};
        var centers = List.of(new BlockPos(0, 70, 0), new BlockPos(1, 70, 0), new BlockPos(2, 70, 0),
                new BlockPos(3, 70, 0), new BlockPos(4, 70, 0));
        var stations = new LegacyTargetProfile.Stations(centers, initial.clone(), new boolean[5],
                new boolean[5], new boolean[5], List.of());
        var locks = new LegacyTargetProfile.BoundaryLocks(false, false, false, false, false, null, null, 70, 70);
        var config = RoadGenerationConfig.from(new ModConfig());
        int[] pinValues = {0, 0, 100, 0, 0};
        boolean[] pinned = {false, false, true, false, false};
        var formal = new ProfileDpSource.Constraints(pinValues, new boolean[5], 8, null, pinned);
        var passes = new LegacyTargetProfile.CandidatePasses() {
            public void crossing(int[] profile, LegacyTargetProfile.Stations inputs) {}
            public int[] undersea(int[] profile, List<RoadSpan> spans) { return profile; }
        };
        var first = LegacyTargetProfile.candidate(initial, stations, List.of(), config, locks, passes, formal);
        pinned[2] = false;
        pinValues[2] = 20;
        var second = LegacyTargetProfile.candidate(initial, stations, List.of(), config, locks, passes, formal);
        assertEquals(100, first.get()[2], "原候选冻结本次正式约束");
        assertEquals(70, second.get()[2], "释放后的下一候选采用新的正式约束");
    }

    @Test
    void exceptionRestoresParentBudgetAndClosesOuterScope() {
        var parentCalls = new AtomicInteger();
        var childCalls = new AtomicInteger();
        var failure = new IllegalStateException("controlled nested failure");
        assertFalse(ProfileCandidateScope.takeRecoveryTrial());
        assertThrows(IllegalStateException.class, () -> ProfileCandidateScope.inRoute(
                () -> parentCalls.incrementAndGet() <= 2, () -> {
                    assertTrue(ProfileCandidateScope.takeRecoveryTrial());
                    assertSame(failure, assertThrows(IllegalStateException.class, () ->
                            ProfileCandidateScope.inRoute(() -> childCalls.incrementAndGet() <= 1, () -> {
                                assertTrue(ProfileCandidateScope.takeRecoveryTrial());
                                assertFalse(ProfileCandidateScope.takeRecoveryTrial());
                                throw failure;
                            })));
                    assertTrue(ProfileCandidateScope.takeRecoveryTrial());
                    assertFalse(ProfileCandidateScope.takeRecoveryTrial());
                    throw failure;
                }));
        assertFalse(ProfileCandidateScope.takeRecoveryTrial());
        assertEquals(3, parentCalls.get());
        assertEquals(2, childCalls.get());
    }

    private static int[] run(Fixture f, LegacyTargetProfile.WorldPasses passes) {
        return LegacyTargetProfile.apply(f.initial(), f.stations(), f.spans(), f.config(), f.locks(), f.connection(), passes);
    }

    private record Fixture(int[] initial, LegacyTargetProfile.Stations stations, List<RoadSpan> spans,
                           RoadGenerationConfig config, LegacyTargetProfile.BoundaryLocks locks,
                           StructureConnection connection, int scenario) {}

    private static Fixture mountainFixture(int[] terrain, int perTwo) {
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i < terrain.length; i++) centers.add(new BlockPos(i, terrain[i], 0));
        var config = new ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(perTwo);
        var stations = new LegacyTargetProfile.Stations(centers, terrain.clone(), new boolean[terrain.length],
                new boolean[terrain.length], new boolean[terrain.length], new ArrayList<>());
        var locks = new LegacyTargetProfile.BoundaryLocks(false, false, false, false, false,
                null, null, terrain[0], terrain[terrain.length - 1]);
        return new Fixture(terrain.clone(), stations, new ArrayList<>(), RoadGenerationConfig.from(config), locks,
                new StructureConnection(centers.getFirst(), centers.getLast()), 0);
    }

    private static Fixture fixture(int scenario) {
        List<BlockPos> centers = new ArrayList<>();
        int[] initial = {70, 72, 76, 82, 87, 90, 91, 90, 87, 82, 76, 72, 70};
        int[] terrain = initial.clone();
        boolean[] crossing = new boolean[13], tunnel = new boolean[13], pinned = new boolean[13];
        List<RoadSpanProfileOps.SpanRange> ranges = new ArrayList<>();
        List<RoadSpan> spans = new ArrayList<>();
        for (int i = 0; i < 13; i++) centers.add(new BlockPos(-12 + i * 2, 70, -6));
        if (scenario == 1 || scenario == 6) {
            spans.add(new RoadSpan(centers.get(2), centers.get(10), SpanType.TUNNEL));
            Arrays.fill(tunnel, 2, 11, true);
        }
        if (scenario == 2 || scenario == 6) {
            ranges.add(new RoadSpanProfileOps.SpanRange(4, 6, SpanType.BRIDGE));
            spans.add(new RoadSpan(centers.get(4), centers.get(6), SpanType.BRIDGE));
            Arrays.fill(crossing, 4, 7, true);
        }
        boolean locked = scenario >= 3 && scenario <= 5;
        if (locked) { pinned[0] = true; pinned[12] = true; }
        var locks = new LegacyTargetProfile.BoundaryLocks(locked, scenario == 3, scenario == 3,
                scenario == 4 || scenario == 5, scenario == 4 || scenario == 5,
                scenario == 5 ? new int[]{76, 75, 74} : null,
                scenario == 5 ? new int[]{75, 74, 73} : null, 76, 75);
        ModConfig config = new ModConfig();
        config.roadAppearance().setMaxSlopeStepPerTwoSegments(4);
        config.roadAppearance().setSlopeLimitEnabled(scenario != 7);
        return new Fixture(initial, new LegacyTargetProfile.Stations(centers, terrain, crossing, tunnel, pinned, ranges),
                spans, RoadGenerationConfig.from(config), locks, new StructureConnection(centers.getFirst(), centers.getLast()), scenario);
    }

    private static final class Passes implements LegacyTargetProfile.WorldPasses {
        final Fixture fixture;
        final boolean replace;
        final List<String> order = new ArrayList<>(), trace = new ArrayList<>();
        Passes(Fixture fixture, boolean replace) { this.fixture = fixture; this.replace = replace; }
        public void crossing(int[] profile) {
            order.add("crossing"); trace.add(Arrays.toString(profile));
            for (RoadSpanProfileOps.SpanRange range : fixture.stations().crossingRanges())
                Arrays.fill(profile, range.start(), range.end() + 1, 69);
        }
        public int[] undersea(int[] profile) {
            order.add("undersea"); trace.add(Arrays.toString(profile));
            int[] result = profile.clone();
            if (replace) {
                Arrays.fill(result, 70);
                result[6] = 71;
                // 故意覆盖已锁端点，末次重座若被删，夹具必然失败。
            } else if (fixture.scenario() == 6) {
                fixture.spans().add(new RoadSpan(fixture.stations().centers().get(8),
                        fixture.stations().centers().get(10), SpanType.TUNNEL));
                Arrays.fill(result, 8, 11, 68);
            }
            return result;
        }
    }
}
