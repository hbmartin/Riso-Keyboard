"""Exercise the short Note checklist, import and single-pass replay together."""
import io
import json
import tempfile
import unittest
import wave
from pathlib import Path
from unittest.mock import Mock, patch

from corpus import RATE, TARGET, personal, slots
from device import pull
from run import short_session


def fixture(group):
    data = io.BytesIO()
    with wave.open(data, "wb") as wav:
        wav.setparams((1, 2, RATE, 0, "NONE", ""))
        wav.writeframes(bytes(int(TARGET[group - 1] * RATE) * 2))
    return data.getvalue()


class ShortTest(unittest.TestCase):
    def test_import_and_replay_only_the_25_requested_clips(self):
        names = slots("short")
        self.assertEqual(len(names), 25)
        self.assertEqual(names, slots("personal")[:25])
        files = {key + ".wav": fixture(int(key[0])) for key in names}
        files.update({key + ".txt": b"Test" for key in names if not key.endswith("-empty")})

        def private(command, *args):
            path = args[-1]
            self.assertTrue(path.startswith("files/ptt/recordings/personal/"))
            if command == "ls":
                return ("\n".join(files) + "\n6-term.wav\nroom.wav\n").encode()
            return files[Path(path).name]

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch("device.ROOT", root), patch("corpus.ROOT", root):
                pull(Mock(private=private), "short")
                personal("short")
            self.assertFalse((root / "personal").exists())
            clips = json.loads((root / "short.json").read_text())
        block, = short_session(clips, 1729)
        self.assertEqual([block], short_session(clips, 1729))
        trials = block["trials"]
        self.assertCountEqual([t["clip"] for t in trials], ["short-" + k for k in names])
        self.assertEqual(len({t["id"] for t in trials}), 25)
        self.assertEqual(sum(not t["reference"] for t in trials), 5)
        for t in trials:
            self.assertLessEqual(t["samples"], 60 * RATE)
            self.assertEqual((t["stage"], t["path"], t["model"], t["policy"], t["repeat"]),
                             ("F", "floating", "base", "LIVE", 1))
            self.assertTrue(t["paced"] and t["verbatim"])
            self.assertFalse(t["previews"] or t["prompt"] or t.get("no_fallback"))
            self.assertEqual((t["rms"], t["release_timeout_ms"], t["segment_timeout_ms"]),
                             (128, 5000, 10000))

    def test_incomplete_duplicate_long_or_mislabeled_takes_fail(self):
        clips = [dict(clip="short-" + name, bucket=int(name[0]), condition=name.split("-")[1],
                      reference="" if name.endswith("-empty") else "Test") for name in slots("short")]
        for malformed in [clips[1:], clips[1:] + [clips[1]], clips + [dict(clip="short-6-office")],
                          [dict(clips[0], bucket=6)] + clips[1:], [dict(clips[0], reference="")] + clips[1:]]:
            with self.assertRaises(ValueError):
                short_session(malformed, 1729)
