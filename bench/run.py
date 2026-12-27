"""Schedule reproducible blocks on one explicitly selected Android device."""
import argparse
import hashlib
import json
import os
import random
import re
import secrets
import subprocess
import time
from pathlib import Path

from corpus import MODELS, PATHS, PROJECT, ROOT, digest, slots
from report import collect, model_table, public_models, report
from verify import JFK_PCM, check_inputs, check_records, check_run

PACKAGE = "com.whispercppdemo.pttlab"
POLICIES = ["LIVE", "RELEASE", "AFTER_2S", "AFTER_5S"]
SETS = dict(A="public", B="personal", C="personal", D="noise", E="vocabulary", short="short",
            F="personal", timing="public", stalls="public", recovery="public", S="public", pilot="public", diagnostic="public", editor_smoke="public")
EXPECTED = dict(A=216, B=270, C=288, D=486, E=144, F=96, S=6, pilot=18, timing=288)


def read_prompt(path):
    if not path:
        return ""
    terms = [s.strip() for s in path.read_text(encoding="utf-8-sig").split(",")]
    if not all(terms) or len(terms) > 6 or len(set(terms)) != len(terms):
        raise ValueError("Provide one to six distinct terms, separated by commas")
    return ", ".join(terms)


def diagnostic(clip, model):
    """Unscored paired follow-up. Keep the same context for the four ABBA trials."""
    trials = []
    for repeat, order in enumerate((("LIVE", "RELEASE"), ("RELEASE", "LIVE")), 1):
        for policy in order:
            trials.append(dict(clip, id=f"repeat-{model}-{clip['clip']}-{policy}-{repeat}", stage="diagnostic",
                               path="replay", policy=policy, model=model, rms=128,
                               prompt="", repeat=repeat, paced=False))
    return [dict(block=f"diagnostic-{clip['clip']}-{model}", model=model,
                 sha256=MODELS[model], trials=trials)]


def editor_smoke(clips, seed, models):
    """Use only two public clips to verify the editor clock before collecting speech."""
    blocks = schedule("S", clips, seed, models)
    for block in blocks:
        block["block"] = "editor-smoke-" + block["model"]
        for t in block["trials"]:
            t.update(stage="F", path="floating", policy="AFTER_2S", paced=True,
                     id="editor-smoke-" + t["id"])
    return blocks


def decoder_options(parser):
    parser.add_argument("--no-previews", action="store_true", help="Match the regular floating microphone")
    parser.add_argument("--no-fallback", action="store_true", help="Single greedy temperature attempt")
    parser.add_argument("--release-timeout-ms", type=int, choices=[0, 2000, 3000, 5000], default=0)
    parser.add_argument("--segment-timeout-ms", type=int, choices=[0, 2000, 3000, 5000, 10000], default=0)


def decoder_settings(args):
    # Omit defaults so pre-existing plans, hashes and reviewer keys still verify.
    fields = {}
    if args.no_previews:
        fields["previews"] = False
    if args.no_fallback:
        fields["no_fallback"] = True
    for name in ("release_timeout_ms", "segment_timeout_ms"):
        if getattr(args, name):
            fields[name] = getattr(args, name)
    return fields


def apply_settings(blocks, settings):
    if not settings:
        return
    suffix = hashlib.sha256(json.dumps(settings, sort_keys=True).encode()).hexdigest()[:12]
    for block in blocks:
        for trial in block["trials"]:
            trial.update(settings)
            trial["id"] += "-" + suffix


def short_session(clips, seed):
    """One paced editor trial per personal take, with the regular floating mic settings."""
    expected = {f"short-{name}" for name in slots("short")}
    if len(clips) != len(expected) or {c["clip"] for c in clips} != expected:
        raise ValueError("Expected all 25 short personal takes from groups 1 to 5")
    order = list(clips)
    random.Random(seed).shuffle(order)
    trials = []
    for clip in order:
        name = clip["clip"]
        spoken = clip["condition"] != "empty"
        if (name != f"short-{clip['bucket']}-{clip['condition']}"
                or bool(clip["reference"].strip()) != spoken):
            raise ValueError(f"Check duration group, condition and reference for {name}")
        trials.append(dict(clip, id=name, stage="F", model="base", path="floating", policy="LIVE",
                           rms=128, prompt="", repeat=1, paced=True, previews=False, verbatim=True,
                           release_timeout_ms=5000, segment_timeout_ms=10000))
    return [dict(block="short-floating-base", model="base", sha256=MODELS["base"], trials=trials)]


def recovery(clips):
    """Paced editor pairs. Always follow the stall with a normal reply on the same context."""
    source = {c["clip"]: c for c in clips}
    trials = []
    for limit in (2000, 3000, 5000):
        for name in ("public-1-2", "public-1-1"):
            trials.append(dict(source[name], id=f"recovery-{limit}-{name}", stage="F",
                               model="base", policy="LIVE", path="floating", rms=128, prompt="",
                               paced=True, repeat=1, previews=False, release_timeout_ms=limit))
    return [dict(block="recovery-base", model="base", sha256=MODELS["base"], trials=trials)]


def stalls(clips):
    """Compare the same live PCM with and without temperature fallback, in ABBA order."""
    source = {c["clip"]: c for c in clips}
    trials = []
    for name in ("public-1-2", "public-1-1", "public-6-4"):
        for i, greedy_only in enumerate((False, True, True, False)):
            trials.append(dict(source[name], id=f"stalls-{name}-{i}", stage="stalls",
                               model="base", policy="LIVE", path="replay", rms=128, prompt="",
                               paced=False, repeat=1 + i // 2, previews=False, no_fallback=greedy_only))
    return [dict(block="stalls-base", model="base", sha256=MODELS["base"], trials=trials)]


def schedule(stage, clips, seed, models=tuple(MODELS), prompt="", policy="AFTER_2S", rms=128,
             interface=None):
    """Return ordered cold-process blocks. A/B/C are balanced within each pass."""
    if stage == "timing":
        # Two public recordings per length including both historic stalls.
        clips = [c for c in clips if c["clip"].endswith("-1") or
                 c["clip"].endswith("-4" if c["bucket"] == 6 else "-2")]
    if stage in ("C", "F"):
        clips = [c for c in clips if c["condition"] in ("ordinary", "term")]
    if stage == "S":
        clips = [c for c in clips if c["clip"] in ("public-1-1", "public-2-1")]
    if stage == "pilot":
        clips = [c for c in clips if c["clip"].endswith("-1")]
    if stage == "E" and not prompt.strip():
        raise ValueError("E needs a frozen prompt from personal errors")
    blocks = []
    paths = ["floating", "keyboard"] if stage == "F" else ["replay"]
    if interface:
        if stage != "F" or interface not in paths:
            raise ValueError("Only F accepts --interface floating or keyboard")
        paths = [interface]
    for path in paths:
        for repeat in range(dict(A=3, B=3, C=2, timing=2, F=2).get(stage, 1)):
            order = list(clips)
            random.Random(seed + repeat).shuffle(order)
            for model in models[repeat:] + models[:repeat]:
                trials = []
                for index, clip in enumerate(order):
                    variants = {
                        "C": [(p, 128, "") for p in POLICIES],
                        "timing": [(p, 128, "") for p in POLICIES],
                        "D": [("LIVE", r, "") for r in (64, 128, 256)],
                        "E": [("LIVE", 128, ""), ("LIVE", 128, prompt)],
                        "F": [(policy, rms, prompt)],
                    }.get(stage, [("LIVE", 128, "")])
                    modes = PATHS[1:] if path == "keyboard" else [path]
                    variants = [(mode, *variant) for mode in modes for variant in variants]
                    # Match the same clip's paired order across shuffled passes.
                    shift = (clips.index(clip) if stage in ("C", "F", "timing") else index) % len(variants)
                    variants = variants[shift:] + variants[:shift]
                    if repeat % 2:
                        variants.reverse()
                    for mode, timing, threshold, hint in variants:
                        trial = dict(stage=stage, model=model, path=mode, policy=timing,
                                     rms=threshold, prompt=hint, repeat=repeat+1,
                                     paced=stage in ("C", "F", "timing"), **clip)
                        uid = hashlib.sha256(json.dumps(trial, sort_keys=True).encode()).hexdigest()[:16]
                        trial["id"] = f"{stage}-{model}-{uid}"
                        trials.append(trial)
                blocks.append(dict(block=f"{stage}-{path}-{repeat+1}-{model}", model=model,
                                   sha256=MODELS[model], trials=trials))
    expected = EXPECTED[stage] * len(models) // (1 if stage == "F" else 3)
    if interface:
        expected = expected * (1 if interface == "floating" else 3) // 4
    ids = [t["id"] for b in blocks for t in b["trials"]]
    if len(ids) != expected or len(set(ids)) != expected:
        raise ValueError(f"Expected {expected} distinct trials, got {len(set(ids))}")
    return blocks


class Device:
    def __init__(self, serial):
        self.serial = serial
        self.sent = set()

    def adb(self, *args, **kwargs):
        return subprocess.run(["adb", "-s", self.serial, *args], check=True,
                              stdout=subprocess.PIPE, **kwargs).stdout

    def private(self, *args, **kwargs):
        return self.adb("shell", "-T", "run-as", PACKAGE, *args, **kwargs)

    def send(self, name, file, sha):
        if not re.fullmatch(r"[\w.-]+", name):
            raise ValueError(name)
        if (name, sha) in self.sent:
            return
        remote = "files/ptt/" + name
        if digest(file) != sha:
            raise ValueError(f"Unexpected content in {file}")
        if self.private("test", "-f", remote, "&&", "echo", "ok", "||", "true").strip():
            if self.private("sha256sum", remote).decode().split()[0] == sha:
                self.sent.add((name, sha))
                return
        with file.open("rb") as f:
            self.private("tee", remote, ">/dev/null", stdin=f)
        if self.private("sha256sum", remote).decode().split()[0] != sha:
            raise IOError(f"Incomplete transfer of {name}")
        self.sent.add((name, sha))

    def status(self):
        return self.private("cat", "files/ptt/status", "2>/dev/null", "||", "true").decode().split()

    def wait_for_idle(self, out):
        # ADB can disconnect while instrumentation continues in the lab process.
        state = self.status()
        if len(state) != 3 or state[0] != "running":
            return
        _, token, pid = state
        own = any(f.read_text().strip() == token for f in out.glob("*/attempt"))
        while pid in self.adb("shell", "pidof", PACKAGE, "||", "true").decode().split():
            if not own:
                raise RuntimeError("Another replay is running on this device")
            print("Waiting for the interrupted replay to finish on device…", flush=True)
            time.sleep(15)
            if self.status() != state:
                break

    def install(self, expected=None):
        apks = []
        for kind, apk in [("debug", "app-debug.apk"), ("androidTest/debug", "app-debug-androidTest.apk")]:
            for where in ("intermediates", "outputs"):
                folder = PROJECT / "app/build" / where / "apk" / kind
                if (folder / apk).exists():
                    meta = json.loads((folder / "output-metadata.json").read_text())
                    if meta["applicationId"] != PACKAGE + (".test" if "Test" in kind else ""):
                        raise ValueError("Rebuild both APKs with -PpttBench")
                    if expected and digest(folder / apk) != expected[meta["applicationId"]]:
                        raise ValueError("APK changed. Use a fresh --run name.")
                    apks.append(folder / apk)
                    break
            else:
                raise FileNotFoundError(apk)
        for apk in apks:
            print(self.adb("install", "-r", "-t", apk).decode().strip())

    def pull_records(self, folder):
        for name in ("setup.json", "outputs.jsonl", "events.jsonl"):
            data = self.private("cat", "files/ptt/" + name, "2>/dev/null", "||", "true")
            if data:
                (folder / name).write_bytes(data)

    def finish(self, block, folder):
        failed = check_records(folder, block)
        (folder / "complete").touch()
        print(f"  {len(block['trials'])} attempts, {failed} failures", flush=True)

    def recover(self, block, folder):
        attempt = folder / "attempt"
        if not attempt.exists():
            return False
        status = self.status()
        if len(status) < 2 or status[1] != attempt.read_text().strip():
            return False
        self.pull_records(folder)
        if status[0] != "done":
            return False  # Archive the partial files before the next attempt.
        self.finish(block, folder)
        print(f"Recovered {folder.name} from the device", flush=True)
        return True

    def run(self, block, folder):
        model = block["model"]
        self.private("mkdir", "-p", "files/ptt")
        self.send(model + ".bin", ROOT / "models" / f"ggml-{model}.bin", block["sha256"])
        self.send("jfk.pcm", ROOT / "audio/jfk.pcm", JFK_PCM)
        for trial in block["trials"]:
            name = trial["clip"] + ".pcm"
            self.send(name, ROOT / "audio" / name, trial["audio_sha256"])
        # Reference words never go into the decoder.
        token = secrets.token_hex(16)
        (folder / "attempt").write_text(token)
        trials = [{k: v for k, v in t.items() if k != "reference"} for t in block["trials"]]
        payload = dict(block, attempt=token, trials=trials)
        self.private("tee", "files/ptt/block.json", ">/dev/null", input=json.dumps(payload).encode())
        self.private("rm", "-f", "files/ptt/events.jsonl", "files/ptt/outputs.jsonl", "files/ptt/setup.json")
        try:
            result = self.adb("shell", "am", "instrument", "-w", "-e", "class",
                              "com.whispercppdemo.bench.ReplayTest",
                              PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner").decode()
            (folder / "instrumentation.txt").write_text(result)
            self.pull_records(folder)
        except subprocess.CalledProcessError:
            print(f"ADB interrupted. Waiting up to 120 s for {self.serial} to reconnect…", flush=True)
            self.adb("wait-for-device", timeout=120)
            self.wait_for_idle(folder.parent)
            if self.recover(block, folder):
                return
            raise
        if "OK (1 test)" not in result:
            raise RuntimeError(result[-1800:] or "Instrumentation did not finish")
        self.finish(block, folder)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=SETS)
    parser.add_argument("--serial", help="ADB serial. Omit to only print the schedule.")
    parser.add_argument("--install", action="store_true")
    parser.add_argument("--verify", action="store_true",
                        help="Check a saved run against the schedule and inputs, without writing files")
    parser.add_argument("--run", help="Run directory name. Defaults to study for A through E.")
    parser.add_argument("--seed", default=1729, type=int)
    parser.add_argument("--model", choices=MODELS)
    parser.add_argument("--clip", help="One public clip ID for the diagnostic")
    parser.add_argument("--interface", choices=("floating", "keyboard"))
    parser.add_argument("--policy", choices=POLICIES, default="AFTER_2S")
    parser.add_argument("--rms", choices=(64, 128, 256), default=128, type=int)
    parser.add_argument("--prompt", type=Path)
    parser.add_argument("--blocks", type=int, help="Stop after this many uncompleted blocks")
    parser.add_argument("--cooldown", type=int, default=10)
    decoder_options(parser)
    args = parser.parse_args()
    if args.stage == "short":
        if args.model not in (None, "base") or args.no_fallback or args.release_timeout_ms or args.segment_timeout_ms:
            parser.error("short uses base and the fixed floating mic settings")
        args.model = "base"
        args.run = args.run or "short"
    if args.stage in ("stalls", "timing", "recovery"):
        if args.model not in (None, "base"):
            parser.error("Public tuning stages use base")
        args.model = "base"
        args.no_previews = True
    if args.stage == "recovery" and (args.no_fallback or args.segment_timeout_ms or args.release_timeout_ms):
        parser.error("recovery uses fixed release deadlines and normal fallback")
    if args.stage == "stalls" and (args.no_fallback or args.segment_timeout_ms):
        parser.error("stalls compares unrestricted fallback on and off")
    if args.release_timeout_ms and args.stage not in ("timing", "C", "F", "editor_smoke"):
        parser.error("A release deadline requires paced audio")
    if args.verify and (args.serial or args.install or args.blocks is not None):
        parser.error("--verify is offline. Omit --serial, --install and --blocks.")
    if args.install and not args.serial:
        parser.error("--install needs --serial")
    if not args.run:
        args.run = args.stage if args.stage in ("S", "pilot", "editor_smoke", "diagnostic", "timing", "stalls", "recovery") else "study"
    if not re.fullmatch("[a-zA-Z0-9_-]+", args.run):
        parser.error("Use a simple run name")
    if args.stage == "F" and (not args.model or not args.interface):
        parser.error("Choose a finalist with --model and specify --interface floating or keyboard")
    if args.stage != "F" and (args.interface or args.policy != "AFTER_2S" or args.rms != 128):
        parser.error("Only F accepts custom interface, policy or RMS settings")
    if args.stage != "diagnostic" and args.clip:
        parser.error("--clip is for diagnostic only")
    if args.stage not in ("E", "F") and args.prompt:
        parser.error("Only E and F accept a prompt")
    if args.stage == "E" and not args.prompt:
        parser.error("E requires --prompt")
    clips = json.loads((ROOT / (SETS[args.stage] + ".json")).read_text())
    if args.stage == "E":
        clips += [c for c in json.loads((ROOT / "personal.json").read_text()) if c["condition"] == "empty"]
    models = [args.model] if args.model else list(MODELS)
    if args.stage == "short":
        blocks = short_session(clips, args.seed)
    elif args.stage == "recovery":
        blocks = recovery(clips)
    elif args.stage == "stalls":
        blocks = stalls(clips)
    elif args.stage == "diagnostic":
        clip = next((r for r in clips if r["clip"] == args.clip), None)
        if not args.model or clip is None:
            parser.error("Specify --model and --clip with an ID from public.json")
        blocks = diagnostic(clip, args.model)
    elif args.stage == "editor_smoke":
        blocks = editor_smoke(clips, args.seed, models)
    else:
        blocks = schedule(args.stage, clips, args.seed, models,
                          read_prompt(args.prompt), args.policy, args.rms, args.interface)
    if args.stage != "short":
        apply_settings(blocks, decoder_settings(args))
    print(f"{len(blocks)} blocks, {sum(len(b['trials']) for b in blocks)} trials", flush=True)
    check_inputs(clips, models, public=SETS[args.stage] == "public")
    out = ROOT / "runs" / args.run
    if args.verify:
        check_run(out, blocks, args.seed)
        if args.stage == "A":
            rows, notes = collect(out, save=False, selected={b["block"] for b in blocks})
            print("\n".join(model_table(public_models(rows)) + notes))
        return
    if not args.serial:
        return
    if args.blocks is not None and args.blocks < 1 or args.cooldown < 0:
        parser.error("Specify a positive block count and a nonnegative cooldown")
    device = Device(args.serial)
    fingerprint = out / "device.json"
    saved = json.loads(fingerprint.read_text()) if fingerprint.exists() else None
    if saved and (saved["serial"] != args.serial or saved["seed"] != args.seed):
        parser.error("Changed device or seed. Use a fresh --run name.")
    if device.adb("shell", "pm", "path", PACKAGE, "||", "true").strip():
        device.wait_for_idle(out)
    if args.install:
        device.install(saved)
    out.mkdir(parents=True, exist_ok=True)
    if args.stage == "F":
        candidate = out / "finalist.json"
        first = blocks[0]["trials"][0]
        settings = {key: first[key] for key in ("model", "policy", "rms", "prompt")}
        settings.update(decoder_settings(args))
        if candidate.exists() and json.loads(candidate.read_text()) != settings:
            parser.error("Finalist settings changed. Choose a new --run for each configuration.")
        candidate.write_text(json.dumps(settings, indent=2) + "\n")
    build = dict(serial=args.serial, seed=args.seed,
                 revision=subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=PROJECT, text=True).strip(),
                 dirty=bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=PROJECT)))
    for pkg in (PACKAGE, PACKAGE+".test"):
        paths = device.adb("shell", "pm", "path", pkg, "||", "true").decode().splitlines()
        if not paths or not paths[0].startswith("package:"):
            parser.error(f"Missing {pkg}. Build the lab APKs and use --install.")
        apk = paths[0].split(":", 1)[1]
        build[pkg] = device.adb("shell", "sha256sum", apk).decode().split()[0]
    if saved and saved != build:
        parser.error("Changed device, seed or build. Use a fresh --run name.")
    fingerprint.write_text(json.dumps(build, indent=2) + "\n")
    completed = 0
    for block in blocks:
        folder = out / block["block"]
        folder.mkdir(parents=True, exist_ok=True)
        plan = folder / "plan.json"
        version = dict(block, seed=args.seed, serial=args.serial)
        if plan.exists() and json.loads(plan.read_text()) != version:
            raise ValueError(f"Changed inputs in {plan}. Use a fresh --run name.")
        if (folder / "complete").exists():
            if not plan.exists():
                raise ValueError(f"Missing saved plan in {folder}")
            check_records(folder, block)
            continue
        if plan.exists():
            if device.recover(block, folder):
                continue
            previous = folder / "attempts" / str(time.time_ns())
            previous.mkdir(parents=True)
            for item in folder.iterdir():
                if item.is_file():
                    item.replace(previous / item.name)
        if completed:
            time.sleep(args.cooldown)
        plan.write_text(json.dumps(version, indent=2) + "\n")
        print(f"Running {folder.name} on {args.serial}", flush=True)
        device.run(block, folder)
        completed += 1
        if completed == args.blocks:
            break
    report(out)


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
        raise SystemExit(f"{exc}. For a USB interruption reconnect and rerun with the same --run.") from None
    except (OSError, ValueError, RuntimeError, KeyError) as exc:
        raise SystemExit(str(exc)) from None
