"""Keep the Note's built-in Phase 3 text aligned with the printable checklist."""
import json
import re
import unittest

from corpus import PROJECT, slots


class RecordingScriptTest(unittest.TestCase):
    def test_checklist_matches_android_prompts(self):
        prompts = json.loads((PROJECT / "app/src/pttLab/res/raw/personal_script.json").read_text())
        guide = (PROJECT / "bench/PHASE3.md").read_text()
        parts = re.split(r"^- \[ \] \*\*(\d-\w+)\*\*", guide, flags=re.MULTILINE)[1:]
        self.assertCountEqual(parts[::2], slots("personal"))
        self.assertEqual(set(prompts), {key for key in slots("personal")
                                       if not key.endswith(("-soft", "-empty"))})
        for key, section in zip(parts[::2], parts[1::2]):
            text = "\n\n".join(re.findall(r"^> (.+)$", section, flags=re.MULTILINE))
            expected = "" if key.endswith("-empty") else prompts[key.replace("-soft", "-ordinary")]
            self.assertEqual(text, expected, key)
