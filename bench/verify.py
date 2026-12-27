"""Validate the on-disk inputs and raw Android replay records, without a device."""
import json
import math
import re
from collections import Counter

from corpus import MODELS, ROOT, bucket, digest

JFK_PCM = "a29462b8ebd467318000e683b9117ade46230d3255ed2024e7db894abd9b38c9"


def check_file(path, expected):
    if not path.is_file() or digest(path) != expected:
        raise ValueError(f"Missing or changed benchmark input: {path}")


def check_inputs(clips, models, root=ROOT, public=False):
    """Fail before installing or uploading anything if the cached fixtures drifted."""
    check_file(root / "audio/jfk.pcm", JFK_PCM)
    for model in models:
        check_file(root / "models" / f"ggml-{model}.bin", MODELS[model])
    seen, sources = set(), set()
    for clip in clips:
        name = clip["clip"]
        if not re.fullmatch(r"[\w.-]+", name) or name in seen:
            raise ValueError(f"Invalid or duplicate clip: {name}")
        seen.add(name)
        pcm = root / "audio" / (name + ".pcm")
        check_file(pcm, clip["audio_sha256"])
        if pcm.stat().st_size != 2 * clip["samples"] or bucket(clip["samples"]) != clip["bucket"]:
            raise ValueError(f"Wrong sample count or hold group: {name}")
        if public:
            ids = clip["source_ids"]
            if (not clip["reference"].strip() or not ids or len(ids) != len(set(ids))
                    or sources.intersection(ids) or len(ids) != len(clip["segment_samples"])
                    or sum(clip["segment_samples"]) != clip["samples"]):
                raise ValueError(f"Invalid public reference or reused source audio: {name}")
            sources.update(ids)
    if public and Counter(c["bucket"] for c in clips) != {g: 4 for g in range(1, 7)}:
        raise ValueError("Expected four public clips per duration")


def check_records(folder, block):
    """Match both streams in order. A recorded failure is still a real attempt."""
    meta = json.loads((folder / "setup.json").read_text())
    token = folder / "attempt"
    expected = token.read_text().strip() if token.exists() else None
    if meta.get("attempt") != expected:
        raise ValueError(f"{folder.name}: attempt mismatch. Check the lab APK version and --install.")
    if (any(meta.get(k) != block[k] for k in ("block", "model", "sha256"))
            or "country" not in meta.get("warmup", "").casefold()):
        raise ValueError(f"{folder.name}: setup or JFK warmup mismatch")
    trials = block["trials"]
    ids = [t["id"] for t in trials]

    def read(name):
        rows = [json.loads(line) for line in (folder / name).read_text().splitlines()]
        if len(set(ids)) != len(ids) or [r["id"] for r in rows] != ids:
            raise ValueError(f"{folder.name}: missing, duplicate or out-of-order {name}")
        return rows

    outputs = read("outputs.jsonl")
    events = read("events.jsonl")
    for trial, event, output in zip(trials, events, outputs):
        uid = trial["id"]
        if (event.get("block") != block["block"] or event.get("samples") != trial["samples"]
                or not isinstance(output.get("text"), str)):
            raise ValueError(f"{uid}: mismatched trial data")
        if "error" in event:
            continue
        if "unconsumed_samples" not in event or any("prompted" not in c for c in event["calls"]):
            raise ValueError(f"{uid}: missing audio or prompt tracking. Older logs can still be read by report.py.")
        interrupted = event.get("outcome") in ("INTERRUPTED", "TIMED_OUT")
        if any(name in trial for name in ("previews", "no_fallback", "release_timeout_ms", "segment_timeout_ms")):
            if (event.get("previews") != trial.get("previews", True)
                    or event.get("verbatim", False) != trial.get("verbatim", False)
                    or event.get("no_fallback") != trial.get("no_fallback", False)
                    or event.get("outcome") not in ("INTERRUPTED", "TIMED_OUT", "COMPLETED")):
                raise ValueError(f"{uid}: decoder configuration mismatch")
        if bool(event.get("timed_out")) != interrupted:
            raise ValueError(f"{uid}: unexpected timeout status")
        if interrupted:
            if (not event.get("timed_out") or not event["calls"]
                    or event["calls"][-1].get("status") != "timed_out"
                    or not (trial.get("segment_timeout_ms") or trial.get("release_timeout_ms"))
                    or event.get("abort_latency_ms", -1) < 0 or not math.isfinite(event["abort_latency_ms"])
                    or bool(output["text"]) != (event["outcome"] == "INTERRUPTED")
                    or (trial["bucket"] <= 2 and output["text"])):
                raise ValueError(f"{uid}: invalid timeout recovery")
        remaining = event.get("unconsumed_samples", -1)
        if (not 0 <= remaining <= trial["samples"]
                or event.get("consumed_samples", -1) != trial["samples"] - remaining
                or (remaining and not interrupted)):
            raise ValueError(f"{uid}: incomplete audio")
        if uid.startswith(("recovery-", "short-")):
            committed = bool(output["text"])
            if (event.get("commits") != int(committed) or event.get("commit_accepted") != committed
                    or event.get("editor_matches") is not True or event.get("ready") is not True
                    or (trial["clip"] == "public-1-1" and not committed)):
                raise ValueError(f"{uid}: incorrect field, commit count or editor state")
        total = previous = 0
        for call in event["calls"]:
            start, end = call["start_ms"], call["end_ms"]
            if (not previous <= start <= end or not math.isfinite(end)
                    or call["samples"] <= 0 or call["prompted"] != bool(trial["prompt"])):
                raise ValueError(f"{uid}: invalid decoder trace")
            if (not trial.get("previews", True) and call.get("kind") == "preview"
                    or trial.get("no_fallback") and call.get("fallbacks") != 0):
                raise ValueError(f"{uid}: unexpected preview or fallback")
            total += end - start
            previous = end
        if not math.isclose(total, event["decode_ms"], abs_tol=0.001):
            raise ValueError(f"{uid}: decoder total disagrees with calls")
        if trial["paced"]:
            elapsed = event.get("release_to_ready_ms" if interrupted else "release_to_transcript_ms", -1)
            if elapsed < 0 or not math.isfinite(elapsed):
                raise ValueError(f"{uid}: missing paced release timing")
        elif any(k.startswith("release_") for k in event):
            raise ValueError(f"{uid}: accelerated trial contains release timing")
    return sum("error" in e or e.get("editor_matches") is False or bool(e.get("timed_out")) for e in events)


def check_run(root, blocks, seed):
    build = json.loads((root / "device.json").read_text())
    if build["seed"] != seed:
        raise ValueError(f"Run uses --seed {build['seed']}")
    count = failures = 0
    hardware = None
    for block in blocks:
        folder = root / block["block"]
        if not (folder / "complete").is_file():
            raise ValueError(f"Missing complete block: {folder.name}. Check the run name and schedule version.")
        plan = json.loads((folder / "plan.json").read_text())
        if plan != dict(block, seed=seed, serial=build["serial"]):
            raise ValueError(f"{folder.name}: plan differs from the current inputs or schedule")
        failures += check_records(folder, block)
        meta = json.loads((folder / "setup.json").read_text())
        current = (meta["device"], meta["sdk"], meta["threads"])
        if hardware and hardware != current:
            raise ValueError(f"{folder.name}: device, Android version or thread count changed")
        hardware = current
        count += len(block["trials"])
    print(f"Verified {count} attempts across {len(blocks)} blocks, {failures} failed trials.")
