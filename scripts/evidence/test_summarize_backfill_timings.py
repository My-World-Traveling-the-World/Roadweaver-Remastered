import unittest

from summarize_backfill_timings import summarize


class BackfillTimingTest(unittest.TestCase):
    def test_warmup_keeps_elapsed_milestones_separate_from_batch_times(self):
        result = summarize([
            "[INITIAL-WARMUP] milestone=planned elapsedUs=1000",
            "[INITIAL-BATCH] background=false routes=2 prepareUs=1 originalUs=2 repairUs=3 persistUs=4",
            "[INITIAL-WARMUP] milestone=spawn_ready elapsedUs=2000",
            "[INITIAL-BATCH] background=true routes=1 prepareUs=5 originalUs=6 repairUs=7 persistUs=8",
            "[INITIAL-WARMUP] milestone=network_saved elapsedUs=3200",
        ])
        self.assertEqual(0, result["malformed"])
        self.assertEqual(3, result["totals"]["INITIAL-BATCH/routes"])
        metrics = result["metricsInMicroseconds"]
        self.assertEqual(2000, metrics["INITIAL-WARMUP/spawn_ready/elapsedUs"]["max"])
        self.assertEqual(3200, metrics["INITIAL-WARMUP/network_saved/elapsedUs"]["max"])
        self.assertEqual(2, metrics["INITIAL-BATCH/false/originalUs"]["max"])
        self.assertEqual(6, metrics["INITIAL-BATCH/true/originalUs"]["max"])

    def test_interruption_and_truncated_batches_never_report_completion(self):
        result = summarize([
            "[INITIAL-BATCH] background=true routes=1 prepareUs=5 originalUs=6 repairUs=7",
            "[INITIAL-WARMUP] milestone=aborted elapsedUs=300",
            "[INITIAL-WARMUP] milestone=unknown elapsedUs=400",
        ])
        self.assertEqual(2, result["malformed"])
        self.assertEqual({}, result["totals"])
        self.assertEqual(["INITIAL-WARMUP/aborted/elapsedUs"], list(result["metricsInMicroseconds"]))

    def test_tail_and_exceptions_use_separate_samples(self):
        # 100 条样本可把 p95、p99 和最大值分开，避免夹具过小让三个断言等价。
        lines = [f"[CHUNK-REPLAY-TIMING] chunk=[0, 1] outcome=PLACED replayUs={i}" for i in range(100, 0, -1)]
        lines.append("[CHUNK-REPLAY-TIMING] chunk=[0, 1] outcome=exception replayUs=250000")
        metrics = summarize(lines)["metricsInMicroseconds"]
        self.assertEqual({"count": 100, "p50": 50, "p95": 95, "p99": 99, "max": 100},
                         metrics["CHUNK-REPLAY-TIMING/PLACED/replayUs"])
        self.assertEqual(250000, metrics["CHUNK-REPLAY-TIMING/exception/replayUs"]["p99"])

    def test_incomplete_pass_does_not_enter_any_metric(self):
        result = summarize([
            "[BACKFILL-PASS-TIMING] loaded=1 flushRequested=true selectionUs=3 checkAndReplayUs=6 settlementUs=12 totalUs=21",
            "[BACKFILL-PASS-TIMING] flushRequested=true selectionUs=999",
            "[CONSTRUCTION-LEDGER-TIMING] written=false gatherUs=1 sortUs=2 serializeUs=4 writeUs=21",
        ])
        self.assertEqual(1, result["malformed"])
        metrics = result["metricsInMicroseconds"]
        self.assertEqual(3, metrics["BACKFILL-PASS-TIMING/true/selectionUs"]["max"])
        self.assertEqual(21, metrics["CONSTRUCTION-LEDGER-TIMING/false/writeUs"]["max"])

    def test_waiting_for_dependencies_has_its_own_sample(self):
        result = summarize([
            "[CHUNK-REPLAY-TIMING] chunk=[0, 1] outcome=DEFERRED replayUs=70",
            "[CHUNK-REPLAY-TIMING] chunk=[0, 1] outcome=PLACED replayUs=5000",
        ])
        self.assertEqual(0, result["malformed"])
        metrics = result["metricsInMicroseconds"]
        self.assertEqual(70, metrics["CHUNK-REPLAY-TIMING/DEFERRED/replayUs"]["max"])
        self.assertEqual(1, metrics["CHUNK-REPLAY-TIMING/PLACED/replayUs"]["count"])

    def test_phase_timings_keep_returned_and_exception_independent(self):
        prefix = "[CHUNK-PHASE-TIMING] chunk=minecraft:overworld:1,-2 "
        phases = "planReadUs=1 prepareUs=2 paintUs=321 repairUs=3 decorateUs=4 ledgerUs=5 finishUs=6 releaseUs=7"
        result = summarize([f"{prefix}outcome=returned {phases} totalUs=360",
                            f"{prefix}outcome=exception {phases} totalUs=250000",
                            f"{prefix}outcome=PLACED {phases} totalUs=999"])
        self.assertEqual(1, result["malformed"])
        metrics = result["metricsInMicroseconds"]
        self.assertEqual(321, metrics["CHUNK-PHASE-TIMING/returned/paintUs"]["p99"])
        self.assertEqual(360, metrics["CHUNK-PHASE-TIMING/returned/totalUs"]["max"])
        self.assertEqual(250000, metrics["CHUNK-PHASE-TIMING/exception/totalUs"]["max"])

    def test_pause_and_dependency_wait_do_not_share_percentiles(self):
        prefix = "[CHUNK-REPLAY-TIMING] outcome=DEFERRED replayUs="
        result = summarize([prefix + "4000 paused=true", prefix + "12 paused=false", prefix + "70",
                            prefix + "9900 paused=", prefix + "9900 paused=no"])
        self.assertEqual(2, result["malformed"])
        metrics = result["metricsInMicroseconds"]
        self.assertEqual(4000, metrics["CHUNK-REPLAY-TIMING/DEFERRED/paused=true/replayUs"]["max"])
        self.assertEqual(12, metrics["CHUNK-REPLAY-TIMING/DEFERRED/paused=false/replayUs"]["max"])
        self.assertEqual(1, metrics["CHUNK-REPLAY-TIMING/DEFERRED/replayUs"]["count"])

    def test_phase_elapsed_includes_explicit_wait_only(self):
        prefix = ("[CHUNK-PHASE-TIMING] outcome=returned planReadUs=1 prepareUs=1 paintUs=4 repairUs=1 "
                  "decorateUs=1 ledgerUs=1 finishUs=1 releaseUs=1 totalUs=")
        result = summarize([prefix + "4007 waitUs=100000", prefix + "8000 waitUs=0", prefix + "20",
                            prefix + "9900 waitUs=-1", prefix + "9900 waitUs="])
        self.assertEqual(2, result["malformed"])
        metrics = result["metricsInMicroseconds"]
        self.assertEqual(3, metrics["CHUNK-PHASE-TIMING/returned/totalUs"]["count"])
        self.assertEqual(2, metrics["CHUNK-PHASE-TIMING/returned/waitUs"]["count"])
        self.assertEqual(100000, metrics["CHUNK-PHASE-TIMING/returned/waitUs"]["max"])
        self.assertEqual(104007, metrics["CHUNK-PHASE-TIMING/returned/elapsedUs"]["max"])

    def test_processed_and_settled_counts_do_not_double_count_selection(self):
        prefix = "[BACKFILL-PASS-TIMING] flushRequested=true selectionUs=1 checkAndReplayUs=2 settlementUs=3 totalUs=6"
        result = summarize([prefix + " processed=2", prefix + " processed=4", prefix + " processed=-1",
                            "[DEFERRED-CHUNK-TIMING] pending=16 buildable=3 settled=1 selectUs=4",
                            "RoadWeaver deferred initial construction drain: pending=12 sample=3 placed=2 settled=3"])
        self.assertEqual(1, result["malformed"])
        self.assertEqual(2, result["metricsInMicroseconds"]["BACKFILL-PASS-TIMING/true/selectionUs"]["count"])
        totals = result["totals"]
        self.assertEqual(6, totals["BACKFILL-PASS-TIMING/processed"])
        self.assertEqual(1, totals["DEFERRED-CHUNK-TIMING/settled"])
        self.assertEqual(3, totals["DEFERRED-DRAIN/settled"])
        self.assertEqual(2, totals["DEFERRED-DRAIN/placed"])


if __name__ == "__main__":
    unittest.main()
