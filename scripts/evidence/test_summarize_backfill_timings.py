import unittest

from summarize_backfill_timings import summarize


class BackfillTimingTest(unittest.TestCase):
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


if __name__ == "__main__":
    unittest.main()
