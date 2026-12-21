/* 文件职责：在早期求坡与全幅恢复之间尝试已精采的施工断面，并共用原恢复额度。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.pathfinding.FillBridgeExtender;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathfinding.UnderseaTunnelPlanner;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.validation.DryRoadCutStampSafety;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.util.TaskFailures;

final class EarlyTunnelProfileRecovery {
    record Variant(String source, RoadData before, RoadData selected, int[] reference) {}
    /** 本轮恢复的道路所有者、采样会话和施工模式；每条候选继续沿用同一预算及模板。 */
    record Context(Road owner, ServerLevel level, TerrainSamplingCache cache, PathTerrainField terrain,
                   StreamsReflowingCompat.SamplingSession streams, boolean steep, PavementMode mode,
                   RoadData template) {}

    private EarlyTunnelProfileRecovery() {}

    static RoadProfileRecovery.Profile solve(Context context, List<RoadSegmentPlacement> segments,
            boolean automatic, PathSpanExtractor.ReuseCache spanExtractionCache) {
        var owner = context.owner();
        var template = context.template();
        long started = System.nanoTime();
        var spans = PathSpanExtractor.extractSpans(segments, context.level(), context.cache(), context.terrain(), context.streams(),
                owner.routeBridgeMinWaterDepth(), spanExtractionCache);
        long elapsed = System.nanoTime() - started;
        DetailedRoadGenerationStats.recordSpanExtraction(elapsed);
        var timing = DetailedRoadGenerationStats.routeTiming();
        if (timing != null) timing.addSpanExtraction(elapsed);
        Road.LOGGER.info("【路线跨度提取阶段结果】 RoadWeaver route stage=span_extraction connection={}->{} spans={} {}",
                owner.connection.from(), owner.connection.to(), spans.size(), RoadSpanProfileOps.summarizeSpans(spans));
        // 所有求坡模式都先比较水下穿行，再按实际覆土保留地上跨越。
        Supplier<RoadProfileRecovery.Profile> initial = () -> finish(context, segments, spans, UnaryOperator.identity(), true);
        if (!automatic) return initial.get();
        var raw = data(template, segments, spans, segments.stream().map(station -> station.middlePos().getY()).toList());
        return recover(initial, () -> variants(context, raw), variant -> {
            UnaryOperator<List<RoadSpan>> filter = refined -> DryRoadCutFinalizer.retainSelectedSections(
                    variant.before(), variant.selected(), refined);
            Supplier<RoadProfileRecovery.Profile> solve = () -> finish(context, variant.selected().roadSegmentList(),
                    variant.selected().spans(), filter, false);
            return variant.reference() == null ? solve.get() : ProfileCandidateScope.vertical(
                    variant.selected().roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList(),
                    variant.reference(), solve);
        }, profile -> adapt(context, profile), ProfileCandidateScope::takeRecoveryTrial, (variant, profile) -> {
            var selected = data(template, profile.segments(), profile.spans(), profile.heights());
            var failure = checkGeometryAndSafety(selected, true, () -> checkSafety(context, variant.before(), selected));
            if (failure != null) throw new ProfileConflict.Rejected(new ProfileConflict(
                    ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0, failure.position()));
        });
    }

    /** 只有真正纵断面拒绝才重复求坡，预算耗尽与所有候选失败均保留原见证。 */
    static RoadProfileRecovery.Profile recover(Supplier<RoadProfileRecovery.Profile> initial,
            Supplier<List<Variant>> alternatives, Function<Variant, RoadProfileRecovery.Profile> solve,
            Function<RoadProfileRecovery.Profile, RoadProfileRecovery.Profile> adapt, BooleanSupplier budget) {
        return recover(initial, alternatives, solve, adapt, budget, (variant, profile) -> {});
    }

    static RoadProfileRecovery.Profile recover(Supplier<RoadProfileRecovery.Profile> initial,
            Supplier<List<Variant>> alternatives, Function<Variant, RoadProfileRecovery.Profile> solve,
            Function<RoadProfileRecovery.Profile, RoadProfileRecovery.Profile> adapt, BooleanSupplier budget,
            BiConsumer<Variant, RoadProfileRecovery.Profile> check) {
        try {
            return ProfileCandidateScope.gradeTrial(() -> adapt.apply(initial.get()), result -> result != null);
        } catch (ProfileConflict.Rejected original) {
            List<Variant> choices;
            try {
                choices = alternatives.get();
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                Road.LOGGER.info("【早期断面补采失败，保留原纵断面见证】 [ROAD-EARLY-SECTION] source=enumeration variant=0 elapsedMs=0 failure={}", failure.toString());
                throw original;
            }
            int tried = 0;
            RoadProfileRecovery.Profile pendingFootprint = null;
            ProfileCandidateScope.GradeState pendingGrades = null;
            for (var variant : choices) {
                if (tried == 3 || !budget.getAsBoolean()) break;
                tried++;
                long started = System.nanoTime();
                var before = ProfileCandidateScope.gradeState();
                boolean accepted = false;
                try {
                    var result = adapt.apply(solve.apply(variant));
                    // 与正常首稿相同，先比较断面以消除壳体争用，再验最终选中方案的完整安全约束。
                    check.accept(variant, result);
                    if (RoadProfileRecovery.clashAtNewFootprint(List.of(), result, variant.selected().width()) != null) {
                        // 后续断面可能直接消除争用，先保留已定高结果，全部比较后再交外层修复。
                        if (pendingFootprint == null) {
                            pendingFootprint = result;
                            pendingGrades = ProfileCandidateScope.gradeState();
                        }
                        continue;
                    }
                    Road.LOGGER.info("【早期断面候选已完成正式求坡】 [ROAD-EARLY-SECTION] source={} variant={} elapsedMs={} result=profile_ready",
                            variant.source(), tried, (System.nanoTime() - started) / 1_000_000L);
                    accepted = true;
                    return result;
                } catch (RuntimeException rejected) {
                    TaskFailures.rethrowIfCancelledOrFatal(rejected);
                    Road.LOGGER.info("【早期断面候选未通过，继续原恢复】 [ROAD-EARLY-SECTION] source={} variant={} elapsedMs={} result=rejected failure={}",
                            variant.source(), tried, (System.nanoTime() - started) / 1_000_000L, rejected.toString());
                } finally {
                    if (!accepted) ProfileCandidateScope.restoreGrades(before);
                }
            }
            if (pendingFootprint != null) {
                ProfileCandidateScope.restoreGrades(pendingGrades);
                return pendingFootprint;
            }
            throw original;
        }
    }

    private static List<Variant> variants(Context context, RoadData raw) {
        var variants = new ArrayList<>(dryVariants(raw, context.level(), context.cache(),
                classified -> DryRoadCutFinalizer.sectionCandidates(context.level(), classified, context.cache())));
        if (UnderseaTunnelPlanner.conversionChance() > 0
                && raw.spans().stream().anyMatch(span -> span.type() == SpanType.BRIDGE)) {
            var centers = raw.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            var samples = context.cache().getAccurateSampler(context.level()).cachedSamples(centers);
            var spans = UnderseaTunnelPlanner.convertLongOceanBridgesToUnderseaTunnels(raw.spans(), raw.roadSegmentList(),
                    context.level(), context.cache(), samples);
            if (!spans.equals(raw.spans())) {
                var heights = UnderseaTunnelPlanner.applyUnderseaTunnelProfile(raw.targetY(), spans, raw.roadSegmentList(),
                        context.level(), context.cache(), samples, context.owner().genConfig.tunnelClearHeight());
                var sea = data(raw, raw.roadSegmentList(), spans, heights);
                variants.addFirst(new Variant("undersea", raw, sea, heights.stream().mapToInt(Integer::intValue).toArray()));
            }
        }
        return variants;
    }

    /** 初提取只包含水域跨度；按本次参考剖面先识别实际洞段，断面转换才有可比较的输入。 */
    static List<Variant> dryVariants(RoadData raw, ServerLevel level, TerrainSamplingCache cache,
            Function<RoadData, List<RoadData>> sections) {
        var centers = raw.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] reference = ProfileCandidateScope.reference(centers, null);
        var heights = reference == null ? raw.targetY() : java.util.Arrays.stream(reference).boxed().toList();
        var refined = PathSpanExtractor.refineTunnelSpans(raw.spans(), raw.roadSegmentList(), heights, level, cache);
        var classified = data(raw, raw.roadSegmentList(), refined, heights);
        var variants = new ArrayList<Variant>();
        for (var selected : sections.apply(classified)) {
            variants.add(new Variant("dry_section", classified, selected, reference));
        }
        Road.LOGGER.info("【早期参考剖面已识别施工断面候选】 [ROAD-EARLY-SECTION] source=dry_section rawSpans={} classifiedSpans={} candidates={} reference={}",
                raw.spans().size(), refined.size(), variants.size(), reference == null ? "route" : "selected");
        return variants;
    }

    private static RoadProfileRecovery.Profile finish(Context context, List<RoadSegmentPlacement> segments,
            List<RoadSpan> selected, UnaryOperator<List<RoadSpan>> filter, boolean previewBridges) {
        var owner = context.owner();
        var spans = selected;
        if (previewBridges && spans.stream().anyMatch(EarlyTunnelProfileRecovery::isWaterCrossing)) {
            try {
                var nonCrossings = spans.stream().filter(span -> !isWaterCrossing(span)).toList();
                var preview = ProfileCandidateScope.gradeTrial(() -> owner.computeTargetY(segments,
                        new ArrayList<>(nonCrossings), context.cache(), context.terrain(), context.streams(), false, filter),
                        ignored -> false);
                var tunnels = filter.apply(PathSpanExtractor.refineTunnelSpans(nonCrossings, segments, preview, context.level(), context.cache()));
                var candidate = new SpanConflictResolver.TunnelPreview(tunnels, segments, preview, owner.genConfig.tunnelClearHeight());
                var retained = new ArrayList<>(nonCrossings);
                var crossings = spans.stream().filter(EarlyTunnelProfileRecovery::isWaterCrossing).toList();
                retained.addAll(SpanConflictResolver.retainVerticallyRelevantCrossings(crossings, candidate,
                        context.level(), context.cache(), context.terrain(), context.streams()));
                spans = retained;
            } catch (ProfileConflict.Rejected unusableTunnel) {
                Road.LOGGER.debug("【水底方案不可行，继续求解已选跨越】 {}", unusableTunnel.conflict());
            }
        }
        BiFunction<List<RoadSpan>, List<Integer>, List<RoadSpan>> classifyFill = (physical, profile) ->
                filter.apply(FillBridgeExtender.refineFinalFillBridgeSpans(
                        physical, segments, profile, context.level(), context.cache()));
        // 高架折返先用提案划出临空段，否则普通路基填方上限会在首次求坡前压低山尖锁高。
        var proposedDeck = ProfileCandidateScope.viaductProfile(segments);
        if (proposedDeck != null) spans = classifyFill.apply(spans, proposedDeck);
        var mutable = new ArrayList<>(spans);
        var heights = compute(context, segments, mutable, filter);
        spans = filter.apply(PathSpanExtractor.refineTunnelSpans(mutable, segments, heights, context.level(), context.cache()));
        var planned = context.steep() ? ProfileCandidateGeometry.markSteepStations(segments, heights)
                : RoadProfileRecovery.retainPermittedSteepStations(segments, heights);
        var finished = RoadProfileRecovery.finish(new RoadProfileRecovery.Profile(planned, spans, heights, context.mode()),
                current -> FillBridgeExtender.extendExistingStreamsBridgeApproaches(current, segments, context.streams()),
                current -> {
                    boolean settleSteep = context.steep() && planned.stream().anyMatch(RoadSegmentPlacement::steepGrade);
                    var settled = new ArrayList<>(current);
                    var profile = owner.computeTargetY(planned, settled, context.cache(),
                            context.terrain(), context.streams(), settleSteep, filter);
                    var refined = filter.apply(PathSpanExtractor.refineTunnelSpans(settled, planned, profile, context.level(), context.cache()));
                    var marked = settleSteep ? ProfileCandidateGeometry.markSteepStations(planned, profile)
                            : RoadProfileRecovery.retainPermittedSteepStations(planned, profile);
                    return new RoadProfileRecovery.Profile(marked, refined, profile, context.mode());
                }, current -> classifyFill.apply(current.spans(), current.heights()));
        // canonicalize 若报告同层自交端点，保留带第二冲突站的局修见证，由外层会话恢复。
        var canonical = RoadUnitStations.canonicalize(finished);
        if (canonical != finished) Road.LOGGER.info("【定稿高程消除同列路层端点歧义】 [ROAD-PROFILE-UNIT] stage=profile stations={}",
                canonical.segments().size());
        return canonical;
    }

    private static boolean isWaterCrossing(RoadSpan span) {
        return span.type() == SpanType.BRIDGE || span.type() == SpanType.ROAD_CROSSING
                || span.type() == SpanType.CULVERT;
    }

    private static List<Integer> compute(Context context, List<RoadSegmentPlacement> segments, List<RoadSpan> spans,
            UnaryOperator<List<RoadSpan>> filter) {
        return context.owner().computeTargetY(segments, spans, context.cache(), context.terrain(),
                context.streams(), context.steep(), filter);
    }

    private static RoadProfileRecovery.Profile adapt(Context context, RoadProfileRecovery.Profile profile) {
        var before = data(context.template(), profile.segments(), profile.spans(), profile.heights());
        if (RoadProfileRecovery.clashAtNewFootprint(List.of(), profile, before.width()) == null) return profile;
        List<RoadData> choices;
        try {
            choices = DryRoadCutFinalizer.sectionCandidates(context.level(), before, context.cache());
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            Road.LOGGER.info("【早期断面补采失败，继续原全幅恢复】 [ROAD-EARLY-SECTION] source=fixed_profile variant=0 elapsedMs=0 failure={}", failure.toString());
            return profile;
        }
        for (var candidate : choices) {
            // 断面本身不重新求坡，整路水域和保护复验仍有成本，必须纳入本路共同额度。
            if (!ProfileCandidateScope.takeRecoveryTrial()) return profile;
            long started = System.nanoTime();
            DryRoadCutFinalizer.Rejection rejection;
            try {
                rejection = check(context, before, candidate);
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                rejection = new DryRoadCutFinalizer.Rejection(failure.toString(), null);
            }
            Road.LOGGER.info("【早期全幅争用比较已采断面】 [ROAD-EARLY-SECTION] source=fixed_profile variant=section budget=shared elapsedMs={} result={} failure={}",
                    (System.nanoTime() - started) / 1_000_000L, rejection == null ? "accepted" : "rejected", rejection);
            if (rejection == null) return new RoadProfileRecovery.Profile(candidate.roadSegmentList(), candidate.spans(),
                    candidate.targetY(), profile.pavementMode());
        }
        return profile;
    }

    private static DryRoadCutFinalizer.Rejection check(Context context, RoadData before, RoadData candidate) {
        return checkGeometryAndSafety(candidate, false, () -> checkSafety(context, before, candidate));
    }

    /** 已定高的早期候选仍可交回外层修路幅；水、保护和断面安全须先逐项核验。 */
    static DryRoadCutFinalizer.Rejection checkGeometryAndSafety(RoadData candidate, boolean allowFootprintRecovery,
            Supplier<DryRoadCutFinalizer.Rejection> safety) {
        var geometry = RoadDataValidator.validateForPublication(candidate);
        if (!geometry.valid()) {
            if (!allowFootprintRecovery || !"full-width-clearance-conflict".equals(geometry.reason()))
                return new DryRoadCutFinalizer.Rejection(geometry.reason(), geometry.position());
            Road.LOGGER.info("【早期已定高断面仍需全幅恢复，交回外层规划】 [ROAD-EARLY-SECTION] result=footprint_recovery pos={} reason={}",
                    geometry.position(), geometry.reason());
        }
        return safety.get();
    }

    private static DryRoadCutFinalizer.Rejection checkSafety(Context context, RoadData before, RoadData candidate) {
        if (!gradeFits(candidate, context.owner().genConfig.slopeLimitEnabled(),
                context.owner().genConfig.maxSlopeStepPerTwoSegments()))
            return new DryRoadCutFinalizer.Rejection("section-grade-limit", null);
        if (!DryRoadCutFinalizer.selectionFits(context.level(), before, candidate, context.cache()))
            return new DryRoadCutFinalizer.Rejection("section-terrain-changed", null);
        var sampler = context.cache().getAccurateSampler(context.level());
        var tunnel = newTunnelWaterRejection(before, candidate,
                FinalRoadWaterValidator.probe(context.level(), context.cache(), context.streams()), (x, z, roof) -> {
                    Integer surface = sampler.cachedWorldSurfaceWg(x, z);
                    return surface != null && surface <= roof;
                });
        if (tunnel != null) return tunnel;
        if (!RoadPathCalculator.hasBuildableConstructionHeight(candidate, context.level(), context.cache()))
            return new DryRoadCutFinalizer.Rejection("construction-height", null);
        PathFinalizeOps.refreshPlanningSnapshot(context.level(), context.owner().connection,
                candidate.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        var stamp = DryRoadCutStampSafety.rejection(context.level(), before, candidate, context.cache(), context.streams());
        if (stamp != null) return stamp;
        var water = FinalRoadWaterValidator.validate(context.level(), candidate, context.cache(), context.streams());
        if (!water.safe()) return new DryRoadCutFinalizer.Rejection(water.reason(),
                water.collision() == null ? null : water.collision().position());
        var structure = FinalRoadStructureValidator.validate(context.level(), context.owner().connection, candidate,
                context.cache(), context.streams());
        return structure.safe() ? null : new DryRoadCutFinalizer.Rejection(structure.reason(),
                structure.collision() == null ? null : structure.collision().position());
    }

    static boolean gradeFits(RoadData road, boolean enabled, int perTwo) {
        if (!enabled) return true;
        int two = Math.max(1, perTwo), step = Math.max(1, (two + 1) / 2);
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        boolean[] pairs = two == 1 ? TargetYComputation.plannedWholeStepPairs(road.roadSegmentList()) : null;
        return java.util.Arrays.equals(heights, ProfileFeasibility.upperEnvelope(heights, step, two, pairs));
    }

    /** 新增水下洞身按真实壳体各列验海床和岩层，中心列通过不能代替两侧封水。 */
    static DryRoadCutFinalizer.Rejection newTunnelWaterRejection(RoadData before, RoadData candidate,
            CulvertPlanner.Probe water, TunnelStationRoles.Ground ground) {
        var original = ConstructionSpanMasks.of(before, 0);
        var selected = ConstructionSpanMasks.of(candidate, 0);
        var centers = candidate.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = candidate.targetY().stream().mapToInt(Integer::intValue).toArray();
        for (int i = 0; i < centers.size(); i++) {
            if (!selected.tunnelAt(i) || original.tunnelAt(i) && before.targetY().get(i).equals(candidate.targetY().get(i))) continue;
            var section = PlannedSectionBuilder.plannedSection(candidate.roadSegmentList().get(i), i, centers, heights, i);
            if (section == null) return new DryRoadCutFinalizer.Rejection("undersea-missing-section", centers.get(i));
            var samples = new java.util.HashMap<BlockPos, CulvertPlanner.Water>();
            for (var column : section.shell()) {
                var sample = water.at(column.getX(), column.getZ());
                if (!sample.available()) return new DryRoadCutFinalizer.Rejection("undersea-missing-column", column);
                samples.put(column, sample);
            }
            // 全路起终点需要可接入的干地，内部跨度端点则可能仍在山体内。
            boolean routeEnd = i == 0 || i + 1 == centers.size();
            boolean endpoint = routeEnd || !selected.tunnelAt(i - 1) || !selected.tunnelAt(i + 1);
            boolean portal = candidate.roadSegmentList().get(i).openTunnelSide() == 0
                    && TunnelStationRoles.isPortal(section, ground, RoadTunnelBuilder.roofOffset(), endpoint);
            for (var column : section.shell()) {
                var sample = samples.get(column);
                if (sample.water() && (routeEnd || portal || column.getY() > UnderseaTunnelPlanner.underseaRoadY(sample.bedY())))
                    return new DryRoadCutFinalizer.Rejection("undersea-insufficient-rock", column);
            }
        }
        return null;
    }

    private static RoadData data(RoadData template, List<RoadSegmentPlacement> stations, List<RoadSpan> spans, List<Integer> heights) {
        return new RoadData(template.width(), template.roadType(), template.materials(), template.slabMaterials(),
                stations, spans, heights, template.ownerA2dKey(), template.ownerB2dKey());
    }
}
