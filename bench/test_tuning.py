"""Regression coverage for floating-mic scheduling, diagnostics and recovery scoring."""
import unittest

from report import CONFIG, deadlines, repeats, summary
from run import POLICIES, apply_settings, recovery, schedule, stalls


class TuningTest(unittest.TestCase):
    def setUp(self):
        self.clips = [dict(clip=f"public-{b}-{i}", bucket=b) for b in range(1, 7) for i in range(1, 5)]

    def test_balance_and_settings_identity(self):
        blocks = schedule("timing", self.clips, 1729, ["base"])
        trials = [t for b in blocks for t in b["trials"]]
        old = [t["id"] for t in trials]
        apply_settings(blocks, {})
        self.assertEqual(old, [t["id"] for t in trials])
        apply_settings(blocks, {"previews": False})
        self.assertEqual(len({t["id"] for t in trials}), 96)
        self.assertTrue(all(t["id"] not in old and not t["previews"] and t["paced"] for t in trials))
        for bucket in range(1, 7):
            for policy in POLICIES:
                self.assertEqual(sum(t["bucket"] == bucket and t["policy"] == policy for t in trials), 4)
        self.assertTrue({"public-1-2", "public-6-4"} <= {t["clip"] for t in trials})

    def test_control_order_and_followup_holds(self):
        abba = stalls(self.clips)[0]["trials"]
        self.assertEqual(len(abba), 12)
        for i in range(0, 12, 4):
            subset = abba[i:i+4]
            self.assertEqual(len({t["clip"] for t in subset}), 1)
            self.assertEqual([t["no_fallback"] for t in subset], [False, True, True, False])
        pairs = recovery(self.clips)[0]["trials"]
        self.assertEqual([t["release_timeout_ms"] for t in pairs],
                         [2000, 2000, 3000, 3000, 5000, 5000])
        self.assertEqual([t["clip"] for t in pairs], ["public-1-2", "public-1-1"] * 3)

    def test_short_loops_are_diagnostic(self):
        self.assertEqual(repeats(["lectures"] * 8), 8)
        self.assertEqual(repeats(["thank", "you"] * 4), 4)
        self.assertEqual(repeats(["very", "very", "good"]), 0)

    def test_projection_uses_unrestricted_paced_trials_only_for_release(self):
        clean = dict.fromkeys(CONFIG, 0) | dict(id="a", failed=0, silent=0, word_errors=0, bucket=1,
                                               consecutive_repeats=0, release_to_transcript_ms=2100, max_call_ms=1900)
        bad = dict(clean, id="b", word_errors=7, consecutive_repeats=8, release_to_transcript_ms=44000)
        accelerated = dict(clean, id="c")
        del accelerated["release_to_transcript_ms"]
        rows = list(deadlines([clean, bad, accelerated, dict(bad, release_timeout_ms=2000),
                               dict(bad, failed=1), dict(bad, previews=True)]))
        short = [r for r in rows if r["clock"] == "release"]
        self.assertEqual([r["attempts"] for r in short], [2, 2, 2])
        self.assertEqual([r["exact_lost"] for r in short], [1, 0, 0])
        self.assertEqual([r["repeats_cut_off"] for r in short], [1, 1, 1])

    def test_timeout_counts_missing_words_and_excludes_success_time(self):
        trial = dict(clip="lost", first=True, failed=1, silent=0, words=3, word_errors=3,
                     timed_out=1, decode_ms=2001, abort_latency_ms=1, release_to_ready_ms=2004)
        result = summary([trial])
        self.assertEqual(result["timeouts"], 1)
        self.assertEqual(result["wer_pct"], 100)
        self.assertEqual(result["decode_ms_n"], 0)
        self.assertEqual(result["abort_latency_ms_median"], 1)
        self.assertEqual(result["release_to_ready_ms_n"], 1)


if __name__ == "__main__":
    unittest.main()
