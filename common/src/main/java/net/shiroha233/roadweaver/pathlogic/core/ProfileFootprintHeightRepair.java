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
        // 两中心等高仍可能因邻站插值争用洞壳，同高平台保留一案，由后面的去重共用原额度。
        // 横断面插值会读取前后两站，平台须盖住这些真实取高站，避免只压平碰撞中心。
        int first = Math.max(0, Math.min(a, b) - 2), last = Math.min(n - 1, Math.max(a, b) + 2);
        int[] trials = {low, low + (high - low) / 2, high};
        for (int attempt = 0; attempt < trials.length; attempt++) {
            int height = trials[attempt];
            if (attempt > 0 && height == trials[attempt - 1]) continue;
            // 后续旧冲突失败时允许回到本处试下一高度，整条递归共享额度，避免三案逐层相乘。
            if (!budget.take()) {
                Road.LOGGER.info("【同走廊平台候选已达本路总额度】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint result=trial_limit window={}..{}",
                        first, last);
                return null;
            }
            long started = System.nanoTime();
            boolean continuing = false;
            Road.LOGGER.info("【完整路幅冲突先试同走廊平台调坡】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} window={}..{} platformY={} witnessStations={}/{} witnessY={}/{}",
                    attempt + 1, first, last, height, b, a, before.heights().get(b), before.heights().get(a));
            try {
                var result = RoadProfileRecovery.solveRetainingPlatform(before, first, last, height, profiles);
                var clash = RoadProfileRecovery.localFootprintClash(before, result, width, conflict.repairCenter());
                if (clash == null) {
                    Road.LOGGER.info("【同走廊平台调坡已通过局部完整路幅验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} window={}..{} platformY={} result=local_ready elapsedMs={}",
                            attempt + 1, first, last, height, elapsedMillis(started));
                    continuing = true;
                    return continuation.apply(result);
                }
                Road.LOGGER.info("【同走廊平台调坡仍有完整路幅冲突】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} window={}..{} platformY={} result=footprint_rejected pos={} stations={}/{} profileY={}/{} elapsedMs={}",
                        attempt + 1, first, last, height, clash.column(), clash.earlier(), clash.later(),
                        result.heights().get(clash.earlier()), result.heights().get(clash.later()), elapsedMillis(started));
            } catch (ProfileConflict.Rejected rejected) {
                Road.LOGGER.info("【同走廊平台候选未通过验收】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} window={}..{} platformY={} result={} conflict={} elapsedMs={}",
                        attempt + 1, first, last, height, continuing ? "continuation_rejected" : "profile_rejected",
                        rejected.conflict(), elapsedMillis(started));
            } catch (java.util.concurrent.CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException rejected) {
                // 兼容仍以普通异常报告无解的严格剖面入口，失败试案不阻断后续合法几何候选。
                Road.LOGGER.info("【同走廊平台调坡重算失败】 [ROAD-FIXED-CORRIDOR] source=fixed_corridor_footprint attempt={} window={}..{} platformY={} result=evaluation_rejected cause={} elapsedMs={}",
                        attempt + 1, first, last, height, rejected.toString(), elapsedMillis(started));
            }
        }
        return null;
    }

    private static long elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }
}
