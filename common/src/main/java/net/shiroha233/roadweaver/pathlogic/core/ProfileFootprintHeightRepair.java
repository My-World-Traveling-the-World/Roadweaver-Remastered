/* 文件职责：完整路幅相交时，先在同走廊试平缓平台，再交回几何搜索。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.function.Function;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

/** 平台只是候选约束。真实接点、桥面、覆土、坡限和整幅净空仍经原入口重验。 */
final class ProfileFootprintHeightRepair {
    private ProfileFootprintHeightRepair() {}

    static final class Budget {
        private int remaining;

        Budget(int limit) { remaining = limit; }

        boolean take() {
            if (remaining <= 0) return false;
            remaining--;
            return true;
        }
    }

    static RoadProfileRecovery.Profile tryCandidates(RoadProfileRecovery.Profile before, int width,
            ProfileConflict conflict, Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles) {
        return tryCandidates(before, width, conflict, profiles, Function.identity(), new Budget(3));
    }

    static RoadProfileRecovery.Profile tryCandidates(RoadProfileRecovery.Profile before, int width,
            ProfileConflict conflict, Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> profiles,
            Function<RoadProfileRecovery.Profile, RoadProfileRecovery.Profile> continuation, Budget budget) {
        int a = conflict.station(), b = conflict.limitingStation(), n = before.segments().size();
        if (a < 0 || b < 0 || a >= n || b >= n || a == b) return null;
        int low = Math.min(before.heights().get(a), before.heights().get(b));
        int high = Math.max(before.heights().get(a), before.heights().get(b));
        int context = Math.max(2, width);
        int repairFirst = Math.max(0, Math.min(a, b) - context);
        int repairLast = Math.min(n - 1, Math.max(a, b) + context);
        int[] trials = {low, low + (high - low) / 2, high};
        for (int attempt = 0; attempt < trials.length; attempt++) {
            int height = trials[attempt];
            // 两中心等高仍可能因邻站插值争用洞壳，同高平台只保留一个高度候选。
            if (attempt > 0 && height == trials[attempt - 1]) continue;
            int first = Math.min(a, b), last = Math.max(a, b);
            while (true) {
                // 平台试案、扩核心和后续恢复共用原总额度；同一试案内部的依赖重解另有原轮次限制。
                if (!budget.take()) {
                    Road.LOGGER.info("【同走廊平台候选已达本路总额度】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=trial_limit platform={}..{} repairWindow={}..{}",
                            first, last, repairFirst, repairLast);
                    return null;
                }
                long started = System.nanoTime();
                boolean continuing = false;
                Road.LOGGER.info("【完整路幅冲突先试同走廊平台调坡】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} remainingTrials={} witnessStations={}/{} witnessY={}/{}",
                        attempt + 1, first, last, repairFirst, repairLast, height, budget.remaining, b, a,
                        before.heights().get(b), before.heights().get(a));
                try {
                    var result = RoadProfileRecovery.solveRetainingPlatform(before, first, last, height,
                            repairFirst, repairLast, profiles);
                    var clash = RoadProfileRecovery.localFootprintClash(before, result, width, conflict.repairCenter());
                    if (clash == null) {
                        Road.LOGGER.info("【同走廊平台调坡已通过局部完整路幅验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=local_ready elapsedMs={}",
                                attempt + 1, first, last, repairFirst, repairLast, height, elapsedMillis(started));
                        continuing = true;
                        return continuation.apply(result);
                    }
                    Road.LOGGER.info("【同走廊平台调坡仍有完整路幅冲突】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=footprint_rejected pos={} stations={}/{} profileY={}/{} elapsedMs={}",
                            attempt + 1, first, last, repairFirst, repairLast, height, clash.column(),
                            clash.earlier(), clash.later(), result.heights().get(clash.earlier()),
                            result.heights().get(clash.later()), elapsedMillis(started));
                    int expandedFirst = Math.min(first, clash.earlier());
                    int expandedLast = Math.max(last, clash.later());
                    // 只沿实际邻接争用扩大平台，接坡窗口固定，不把远处独立矛盾并入同一片平台。
                    if (expandedFirst >= repairFirst && expandedLast <= repairLast
                            && clash.earlier() <= last && clash.later() >= first
                            && (expandedFirst < first || expandedLast > last)) {
                        Road.LOGGER.info("【邻接路幅争用沿实际见证扩大平台核心】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=core_expanded platform={}..{} nextPlatform={}..{} repairWindow={}..{} platformY={} remainingTrials={} stations={}/{}",
                                first, last, expandedFirst, expandedLast, repairFirst, repairLast, height,
                                budget.remaining, clash.earlier(), clash.later());
                        first = expandedFirst;
                        last = expandedLast;
                        continue;
                    }
                } catch (ProfileConflict.Rejected rejected) {
                    Road.LOGGER.info("【同走廊平台候选未通过验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result={} conflict={} elapsedMs={}",
                            attempt + 1, first, last, repairFirst, repairLast, height,
                            continuing ? "continuation_rejected" : "profile_rejected", rejected.conflict(), elapsedMillis(started));
                } catch (java.util.concurrent.CancellationException cancelled) {
                    throw cancelled;
                } catch (RuntimeException rejected) {
                    // 兼容仍以普通异常报告无解的严格剖面入口，失败试案不阻断后续合法几何候选。
                    Road.LOGGER.info("【同走廊平台调坡重算失败】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} platform={}..{} repairWindow={}..{} platformY={} result=evaluation_rejected cause={} elapsedMs={}",
                            attempt + 1, first, last, repairFirst, repairLast, height, rejected.toString(), elapsedMillis(started));
                }
                break;
            }
        }
        return null;
    }

    private static long elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }
}
