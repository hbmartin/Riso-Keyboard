import json
import struct
import tempfile
import unittest
from pathlib import Path

from corpus import RATE, TARGET, bucket, mix, shorts, slots
from report import (collect, distance, email_sheet, paired, records, repeats, score_email,
                    stats, summary, term_counts, tokens, write)
from run import EXPECTED, MODELS, PATHS, POLICIES, diagnostic, editor_smoke, read_prompt, schedule


def inputs():
    public = [dict(clip=f"public-{g}-{n}", bucket=g) for g in range(1, 7) for n in range(1, 5)]
    def personal(name):
        return [dict(clip=slot, bucket=int(slot[0]), condition=slot.split("-")[1]) for slot in slots(name)]
    voice = personal("personal")
    noise = [dict(clip=f"noise-{g}-{n}", bucket=g) for g in range(1, 7) for n in range(9)]
    vocab = personal("vocabulary") + [r for r in voice if r["condition"] == "empty"]
    return dict(A=public, B=voice, C=voice, D=noise, E=vocab, F=voice, S=public, pilot=public)


class MatrixTest(unittest.TestCase):
    def test_unscored_checks(self):
        clips = inputs()["A"]
        trials = diagnostic(clips[0], "tiny.en-q5_1")[0]["trials"]
        self.assertEqual([t["policy"] for t in trials], ["LIVE", "RELEASE", "RELEASE", "LIVE"])
        self.assertEqual(len({t["id"] for t in trials}), 4)
        checks = editor_smoke(clips, 1729, tuple(MODELS))
        self.assertEqual(len(checks), 3)
        for block in checks:
            self.assertEqual(len(block["trials"]), 2)
            for trial in block["trials"]:
                self.assertTrue(trial["paced"])
                self.assertEqual((trial["stage"], trial["path"]), ("F", "floating"))

    def test_counts_uniqueness_and_balance(self):
        for stage, clips in inputs().items():
            models = ["base"] if stage == "F" else tuple(MODELS)
            blocks = schedule(stage, clips, 1729, models, "Test")
            trials = [t for b in blocks for t in b["trials"]]
            self.assertEqual(len({t["id"] for t in trials}), EXPECTED[stage])
            if stage != "S":
                for g in range(1, 7):
                    self.assertEqual(sum(t["bucket"] == g for t in trials), EXPECTED[stage]//6)
            if stage == "A":
                self.assertEqual([b["model"] for b in blocks[::3]], list(MODELS))
                for i in (0, 3, 6):
                    orders = {tuple(t["clip"] for t in b["trials"]) for b in blocks[i:i+3]}
                    self.assertEqual(len(orders), 1)

    def test_reverse_pairs_and_stage_order(self):
        for stage, field, options in [("C", "policy", POLICIES), ("F", "path", PATHS[1:])]:
            blocks = schedule(stage, inputs()[stage], 1234, ["base"])
            a, b = blocks[-2:]
            for clip in {t["clip"] for t in a["trials"]}:
                order = [[t[field] for t in x["trials"] if t["clip"] == clip] for x in (a, b)]
                self.assertCountEqual(order[0], options)
                self.assertEqual(order[0], order[1][::-1])
        self.assertEqual(blocks, sum([schedule("F", inputs()["F"], 1234, ["base"], interface=p)
                                     for p in ["floating", "keyboard"]], []))

    def test_invalid_inputs(self):
        with self.assertRaises(ValueError):
            schedule("E", inputs()["E"], 1)
        with self.assertRaises(ValueError):
            schedule("B", inputs()["B"][:-1], 1)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "terms.txt"
            path.write_text("A, B,C")
            self.assertEqual(read_prompt(path), "A, B, C")
            path.write_text("a,b,c,d,e,f,g")
            with self.assertRaises(ValueError):
                read_prompt(path)

    def test_buckets(self):
        self.assertEqual([bucket(int(t*RATE)) for t in TARGET], list(range(1, 7)))
        for i, length in enumerate([2, 5, 15, 30], 1):
            self.assertEqual(bucket(RATE*length-1), i)
            self.assertEqual(bucket(RATE*length), i+1)
        self.assertEqual(bucket(RATE*60), 5)
        self.assertEqual(bucket(RATE*60+1), 6)
        with self.assertRaises(ValueError):
            bucket(0)

    def test_paired_noise_gain(self):
        signal = struct.pack("<h", 32000) * 3217
        bed = struct.pack("<hh", 2300, -2300) * 300
        noisy, control, levels = mix(signal, bed)
        self.assertEqual(len(noisy), len(signal))
        self.assertLessEqual(max(shorts(noisy)), 32767)
        self.assertAlmostEqual(levels["snr_db"], 10, places=2)
        self.assertLess(levels["scale"], 1)
        for value, background in zip(shorts(noisy), shorts(control)):
            self.assertAlmostEqual(value - background, 32000*levels["scale"], delta=1)
        with self.assertRaises(ValueError):
            mix(signal, bytes(200))


class ReportTest(unittest.TestCase):
    def test_metrics(self):
        self.assertEqual(tokens("We’re ON-time."), ["were", "on", "time"])
        self.assertEqual(distance(["a", "b"], ["a", "c", "d"]), 2)
        self.assertEqual(distance(["a"], []), 1)
        self.assertEqual(repeats(["was", "it", "a", "cat"]*13), 13)
        self.assertEqual(stats(range(1, 20))["p95"], 19)
        self.assertEqual(stats(range(1, 21))["p95"], 19)
        self.assertEqual(stats([])["median"], "")
        self.assertEqual(term_counts(["Zoë", "Li"], "Zoë, Zoë", "Zoë, Lee, Li"), (2, 1, 1))

    def test_email_missing_times(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            email_sheet(root)
            data = records(root / "email.csv")
            self.assertEqual(len(data), 36)
            self.assertTrue(all(r["path"] == "floating" for r in data[:9]))
            for r in data[:2]:
                r.update(fps="60", release_frame="45", stable_frame="60", ready_frame="105")
            data[0].update(verified="1")
            data[1].update(verified="0", abandoned="1")
            write(root / "email.csv", data)
            email_sheet(root)
            a, b = score_email(root)
            self.assertEqual(a["release_to_visible_ms"], 250)
            self.assertEqual(a["release_to_ready_ms"], 1000)
            self.assertNotIn("release_to_visible_ms", b)
            self.assertNotIn("release_to_ready_ms", b)

    def test_first_attempt_and_blinding(self):
        clips = [dict(c, samples=RATE, reference="Send it") for c in inputs()["A"]]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for idx, block in enumerate(schedule("A", clips, 1234)):
                folder = root / block["block"]
                folder.mkdir()
                trial = block["trials"][0]
                trial["clip"] = "clip"
                uid = trial["id"]
                (folder / "plan.json").write_text(json.dumps(dict(trials=[trial])))
                (folder / "setup.json").write_text("{}")
                (folder / "complete").touch()
                event = dict(id=uid, decode_ms=idx+1)
                if idx == 6:
                    event["error"] = "test"
                (folder / "events.jsonl").write_text(json.dumps(event))
                text = "send it" if idx >= 3 else "Send in"
                (folder / "outputs.jsonl").write_text(json.dumps(dict(id=uid, text=text)))
            rows, incomplete = collect(root)
            self.assertFalse(incomplete)
            self.assertEqual(len(rows), 9)
            stats = summary(rows)
            self.assertEqual(stats["failed"], 1)
            self.assertEqual(stats["words"], 6)
            self.assertEqual(stats["decode_ms_n"], 8)
            self.assertEqual(stats["wer_pct"], 50)
            self.assertEqual(stats["changed"], "5/5")
            reviews = records(root / "review.csv")
            self.assertEqual(len(reviews), 3)
            self.assertNotIn("model", reviews[0])
            reviews[0]["meaning_error"] = "1"
            write(root / "review.csv", reviews)
            rows, _ = collect(root)
            self.assertEqual(summary(rows)["meaning_error"], "1/1")
            self.assertEqual(len(paired(rows)), 6)
            self.assertEqual(len(records(root / "review.csv")), 3)


if __name__ == "__main__":
    unittest.main()
