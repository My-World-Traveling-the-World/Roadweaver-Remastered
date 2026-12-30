/* 文件职责：按世界采样会话选择道路地形规划适配器，并收口全区域模式的安全降级。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * 道路地形规划用例入口。
 */
public final class RoadTerrainPlanningPipeline implements RoadTerrainPlanningPort {
    private final RoadTerrainPlanningPort coarseCorridor;
    private final RoadTerrainPlanningPort fullRegion;
    private final RoadTerrainPlanningPort legacyDirect;

    public RoadTerrainPlanningPipeline() {
        this(new CoarseCorridorPlanningAdapter(), new FullRegionPlanningAdapter(), new LegacyDirectPlanningAdapter());
    }

    RoadTerrainPlanningPipeline(RoadTerrainPlanningPort coarseCorridor,
                                RoadTerrainPlanningPort fullRegion,
                                RoadTerrainPlanningPort legacyDirect) {
        this.coarseCorridor = Objects.requireNonNull(coarseCorridor, "coarseCorridor");
        this.fullRegion = Objects.requireNonNull(fullRegion, "fullRegion");
        this.legacyDirect = Objects.requireNonNull(legacyDirect, "legacyDirect");
    }

    /** 提前采样的视图只交给本次开局请求。同一会话只能从全区域模式降到粗采，反向切换需要新会话。 */
    public RoadTerrainPlanningPort prepareInitial(Request request, BooleanSupplier snapshotsReady) {
        if (request.initialSolvePass() != RoadTerrainPlanningPort.InitialSolvePass.CAPTURE
                || request.hasCircularSamplingMask() || request.connections().isEmpty()
                || !(coarseCorridor instanceof CoarseCorridorPlanningAdapter adapter)) {
            return this;
        }
        var session = TerrainSamplingSessions.forLevel(request.level());
        if (session.effectiveMode() != TerrainSamplingMode.COARSE_CORRIDOR) return this;
        SamplingTelemetry.setSamplingMode(session.effectiveMode().name());
        var sampler = beginSampling(request, session);
        var sampled = adapter.prepareInitial(request, snapshotsReady);
        return next -> {
            if (next != request || session != TerrainSamplingSessions.forLevel(next.level())) return plan(next);
            var result = adapter.plan(next, sampled);
            session.recordBackend(sampler.backendName(), sampler.deviceName());
            return result;
        };
    }

    private static AccurateHeightSampler beginSampling(Request request, TerrainSamplingSession session) {
        var sampler = AccurateHeightSampler.create(request.level());
        session.recordBackend(sampler.backendName(), sampler.deviceName());
        SamplingTelemetry.setBackend(sampler.backendName(), sampler.deviceName(), "");
        return sampler;
    }

    @Override
    public RoadTerrainPlanningPort.Result plan(RoadTerrainPlanningPort.Request request) {
        Objects.requireNonNull(request, "request");
        TerrainSamplingSession session = TerrainSamplingSessions.forLevel(request.level());
        if (!request.hasCircularSamplingMask()) SamplingTelemetry.setSamplingMode(session.effectiveMode().name());
        // 有冲突圆窗时仍走掩码采样，世界的直接采样模式不应把局部请求变成无界搜索。
        if (!request.hasCircularSamplingMask() && session.effectiveMode() == TerrainSamplingMode.LEGACY_DIRECT) {
            return legacyDirect.plan(request);
        }
        AccurateHeightSampler sampler = beginSampling(request, session);

        if (request.hasCircularSamplingMask()) {
            try {
                return fullRegion.plan(request);
            } catch (FullRegionUnavailableException unavailable) {
                // 局部修复保持以冲突为中心的圆域；广域走廊候选交由调用方的后续阶段处理。

                SamplingTelemetry.setBackend(
                        sampler.backendName(), sampler.deviceName(), fallbackReason(unavailable));
                throw unavailable;
            }
        }
        if (session.effectiveMode() != TerrainSamplingMode.FULL_REGION) {
            return planCorridor(request, session, sampler);
        }

        try {
            RoadTerrainPlanningPort.Result result = fullRegion.plan(request);
            session.recordBackend(sampler.backendName(), sampler.deviceName());
            return session.effectiveMode() == TerrainSamplingMode.FULL_REGION
                    ? result
                    : planCorridor(request, session, sampler);
        } catch (FullRegionUnavailableException unavailable) {
            String reason = fallbackReason(unavailable);
            session.downgrade(reason, sampler.backendName(), sampler.deviceName());
            SamplingTelemetry.setSamplingMode(session.effectiveMode().name());
            SamplingTelemetry.setBackend(sampler.backendName(), sampler.deviceName(), reason);
            return planCorridor(request, session, sampler);
        }
    }

    private RoadTerrainPlanningPort.Result planCorridor(RoadTerrainPlanningPort.Request request,
                                                        TerrainSamplingSession session,
                                                        AccurateHeightSampler sampler) {
        RoadTerrainPlanningPort.Result result = coarseCorridor.plan(request);
        session.recordBackend(sampler.backendName(), sampler.deviceName());
        return result;
    }

    private static String fallbackReason(FullRegionUnavailableException unavailable) {
        String message = unavailable.getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        return "full-region FP64 GPU sampling unavailable";
    }
}
