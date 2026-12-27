"""Host-only checks for the replay protocol and public comparison."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from corpus import digest
from report import collect, public_models
from run import Device, schedule
from verify import check_inputs, check_records, check_run


class FixtureTest(unittest.TestCase):
    def test_manifest_and_pcm(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "audio").mkdir()
            pcm = root / "audio/test.pcm"
            pcm.write_bytes(bytes(200))
            probe = root / "audio/jfk.pcm"
            probe.write_bytes(b"probe")
            clip = dict(clip="test", audio_sha256=digest(pcm), bucket=1, samples=100,
                        reference="English", source_ids=["1"], segment_samples=[100])
            with patch("verify.JFK_PCM", digest(probe)):
                check_inputs([clip], [], root)
                with self.assertRaisesRegex(ValueError, "duplicate"):
                    check_inputs([clip, clip], [], root)
                with self.assertRaisesRegex(ValueError, "hold group"):
                    check_inputs([dict(clip, bucket=2)], [], root)
                with self.assertRaisesRegex(ValueError, "four public clips"):
                    check_inputs([clip], [], root, public=True)
                (root / "audio/other.pcm").write_bytes(pcm.read_bytes())
                with self.assertRaisesRegex(ValueError, "reused source"):
                    check_inputs([clip, dict(clip, clip="other")], [], root, public=True)
                pcm.write_bytes(bytes(201))
                with self.assertRaisesRegex(ValueError, "changed"):
                    check_inputs([clip], [], root)


class ReplayTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        clips = [dict(clip=f"public-{i}-1", bucket=i, samples=16000*i, reference="Test") for i in (1, 2)]
        self.block, = schedule("S", clips, 1729, ["base"])
        self.folder = self.root / self.block["block"]
        self.folder.mkdir()
        (self.root / "device.json").write_text(json.dumps(dict(seed=1729, serial="note")))
        (self.folder / "plan.json").write_text(json.dumps(dict(self.block, seed=1729, serial="note")))
        (self.folder / "attempt").write_text("token")
        meta = {k: v for k, v in self.block.items() if k != "trials"}
        meta.update(warmup="country", attempt="token", device="test", sdk=33, threads=6)
        (self.folder / "setup.json").write_text(json.dumps(meta))
        self.events, outputs = [], []
        for trial in self.block["trials"]:
            n = trial["samples"]
            call = dict(samples=n, start_ms=2, end_ms=5, prompted=False)
            self.events.append(dict(id=trial["id"], block=self.folder.name, samples=n, consumed_samples=n,
                                    unconsumed_samples=0, decode_ms=3, calls=[call]))
            outputs.append(dict(id=trial["id"], text="Test"))
        self.save("outputs.jsonl", outputs)
        self.save("events.jsonl", self.events)

    def save(self, name, rows):
        (self.folder / name).write_text("".join(json.dumps(r) + "\n" for r in rows))

    def test_requires_complete_matching_plan_and_read_only_scores(self):
        with self.assertRaisesRegex(ValueError, "Missing complete"):
            check_run(self.root, [self.block], 1729)
        (self.folder / "complete").touch()
        check_run(self.root, [self.block], 1729)
        rows, _ = collect(self.root, save=False, selected={self.folder.name})
        self.assertEqual(len(rows), 2)
        self.assertEqual(collect(self.root, save=False, selected=set())[0], [])
        self.assertFalse((self.root / "review.csv").exists())
        (self.folder / "plan.json").write_text("{}")
        with self.assertRaisesRegex(ValueError, "plan differs"):
            check_run(self.root, [self.block], 1729)

    def test_rejects_missing_duplicate_and_reordered_records(self):
        for events in [self.events[:1], self.events[:1]*2, self.events[::-1]]:
            self.save("events.jsonl", events)
            with self.assertRaisesRegex(ValueError, "events.jsonl"):
                check_records(self.folder, self.block)

    def test_checks_timing_and_sample_accounting(self):
        for changes in [dict(consumed_samples=0), dict(release_to_transcript_ms=1),
                        dict(decode_ms=0), dict(calls=[dict(start_ms=0, end_ms=3, samples=1, prompted=True)])]:
            self.save("events.jsonl", [dict(self.events[0], **changes), self.events[1]])
            with self.assertRaises(ValueError):
                check_records(self.folder, self.block)
        self.events[0].update(error="inference failed", consumed_samples=0)
        self.save("events.jsonl", self.events)
        self.assertEqual(check_records(self.folder, self.block), 1)

    def test_timeout_must_have_a_deadline_trace_and_no_short_commit(self):
        trial = self.block["trials"][0]
        trial.update(previews=False, release_timeout_ms=2000, paced=True)
        event = self.events[0]
        event.update(previews=False, no_fallback=False, outcome="TIMED_OUT", timed_out=True,
                     abort_latency_ms=2, release_to_ready_ms=2002)
        event["calls"][0]["status"] = "timed_out"
        self.save("events.jsonl", self.events)
        with self.assertRaisesRegex(ValueError, "timeout recovery"):
            check_records(self.folder, self.block)
        self.save("outputs.jsonl", [dict(id=t["id"], text="") for t in self.block["trials"]])
        self.assertEqual(check_records(self.folder, self.block), 1)
        event["calls"][0]["status"] = "completed"
        self.save("events.jsonl", self.events)
        with self.assertRaisesRegex(ValueError, "timeout recovery"):
            check_records(self.folder, self.block)

    def test_only_recovers_the_right_attempt(self):
        device = Device("note")
        with patch.object(device, "status") as status, patch.object(device, "pull_records") as pull:
            status.return_value = ["done", "unrelated"]
            self.assertFalse(device.recover(self.block, self.folder))
            pull.assert_not_called()
            status.return_value = ["failed", "token"]
            self.assertFalse(device.recover(self.block, self.folder))
            pull.assert_called_once()
            self.assertFalse((self.folder / "complete").exists())
            status.return_value = ["done", "token"]
            self.assertTrue(device.recover(self.block, self.folder))
            self.assertTrue((self.folder / "complete").exists())
        (self.folder / "attempt").write_text("unrelated")
        with self.assertRaisesRegex(ValueError, "attempt mismatch"):
            check_records(self.folder, self.block)

    def test_waits_only_for_own_replay(self):
        device = Device("note")
        with patch.object(device, "adb", return_value=b"42"), patch("run.time.sleep") as sleep:
            with patch.object(device, "status", return_value=["running", "other", "42"]):
                with self.assertRaisesRegex(RuntimeError, "Another replay"):
                    device.wait_for_idle(self.root)
            with patch.object(device, "status", side_effect=[["running", "token", "42"], ["done", "token"]]):
                device.wait_for_idle(self.root)
            sleep.assert_called_once()


class ComparisonTest(unittest.TestCase):
    def test_duration_weights_and_passes(self):
        rows = [dict(stage="A", model="base", clip=f"{b}-{i}", bucket=b, first=p == 1, failed=0,
                     silent=0, words=b, word_errors=int(b == 1 and p == 1), consecutive_repeats=0,
                     decode_ms=p*100, audio_s=b) for b in range(1, 7) for i in range(4) for p in range(1, 4)]
        totals, = public_models(rows + [dict(rows[0], stage="pilot", model="base.en")])
        self.assertEqual((totals["attempts"], totals["scored"], totals["words"]), (72, 24, 84))
        self.assertEqual(totals["equal_duration_wer_pct"], 16.67)
        self.assertEqual(totals["pooled_wer_pct"], 4.76)
        self.assertEqual(totals["decode_median_ms"], 200)
        rows[0]["failed"] = 1
        partial, = public_models(rows)
        self.assertEqual(partial["failed"], 1)
        self.assertEqual(partial["equal_duration_wer_pct"], "")


if __name__ == "__main__":
    unittest.main()
