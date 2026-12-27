"""Score completed Android blocks and prepare blinded and live review sheets."""
import argparse
import csv
import hashlib
import json
import math
import os
import re
import statistics
from collections import defaultdict

from corpus import PATHS, ROOT, RATE, TARGET

CONFIG = ("stage", "model", "policy", "rms", "prompt_id", "path",
          "previews", "no_fallback", "release_timeout_ms", "segment_timeout_ms")
TIMES = ("decode_ms", "rtf", "release_to_transcript_ms", "release_to_editor_ms",
         "press_to_draft_applied_ms", "busy_after_release_ms", "release_to_request_ms",
         "release_to_ready_ms", "abort_latency_ms", "max_call_ms")
ANNOTATIONS = ("edit_or_retry", "meaning_error", "unnoticed", "clipped", "background_words",
               "duplicate", "lost_ending", "stale_commit", "missed_terms", "notes")
EMAIL = ("id", "stage", "path", "case", "bucket", "target_s", "actual_s", "setup", "script",
         "actual_words", "raw_text", "fps", "press_frame", "draft_frame", "release_frame",
         "stable_frame", "ready_frame", "verified", "edit_ms", "retries", "abandoned",
         "preview_helped", "field_ok", "cursor_ok", "surrounding_text_ok", *ANNOTATIONS)


def tokens(text):
    return re.findall(r"[^\W_]+", text.casefold().replace("’", "").replace("'", ""))


def repeats(words):
    """Use the same observational thresholds as the Android segment policy."""
    longest = 0
    for width in range(1, min(32, len(words)//2) + 1):
        matching = 0
        for i in range(width, len(words)):
            matching = matching + 1 if words[i] == words[i-width] else 0
            copies = 1 + matching // width
            if copies >= (4 if width < 4 else 2):
                longest = max(longest, copies)
    return longest


def distance(a, b):
    row = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        updated = [i]
        for j, y in enumerate(b, 1):
            updated.append(min(row[j] + 1, updated[-1] + 1, row[j-1] + (x != y)))
        row = updated
    return row[-1]


def stats(data):
    values = sorted(x for x in data if x is not None and x != "")
    if not values:
        return {"n": 0, "median": "", "p95": "", "max": ""}
    return dict(n=len(values), median=round(statistics.median(values), 4),
                p95=round(values[math.ceil(.95 * len(values))-1], 4), max=round(values[-1], 4))


def records(path):
    if not path.exists():
        return []
    with path.open(encoding="utf-8-sig", newline="") as rows:
        return list(csv.DictReader(rows))


def write(path, rows, columns=None):
    if not rows and not columns:
        return
    keys = columns or list(dict.fromkeys(k for row in rows for k in row))
    with path.open("w", newline="") as target:
        writer = csv.DictWriter(target, fieldnames=keys)
        writer.writeheader()
        writer.writerows(rows)


def groups(rows, fields):
    result = defaultdict(list)
    for r in rows:
        result[tuple(r[k] for k in fields)].append(r)
    return result


def flag_counts(rows, field):
    values = [str(r.get(field, "")).strip() for r in rows]
    return f"{values.count('1')}/{sum(v in ('0', '1') for v in values)}"


def term_counts(terms, ref, hyp):
    spoken = correct = extra = 0
    for term in terms:
        pattern = r"(?<!\w)" + re.escape(term) + r"(?!\w)"
        n = len(re.findall(pattern, ref))
        found = len(re.findall(pattern, hyp))
        spoken += n
        correct += min(n, found)
        extra += max(0, found - n)
    return spoken, correct, int(extra > 0)


def collect(root, *, save=True, selected=None):
    rows, blind, incomplete, setups = [], {}, [], []
    review = root / "review.csv"
    annotations = {r["key"]: r for r in records(review)}
    for folder in sorted(root.glob("*/plan.json")):
        block = folder.parent
        if selected is not None and block.name not in selected:
            continue
        if (block / "attempts").exists():
            incomplete.append(block.name + " has archived partial attempts")
        if not (block / "complete").exists():
            incomplete.append(block.name)
            continue
        def indexed(name):
            return {r["id"]: r for r in map(json.loads, (block / name).read_text().splitlines())}
        outputs, events = indexed("outputs.jsonl"), indexed("events.jsonl")
        setup = json.loads((block / "setup.json").read_text())
        setups.append({k: v for k, v in setup.items() if k != "warmup"})
        trials = json.loads(folder.read_text())["trials"]
        terms = next((t["prompt"] for t in trials if t["prompt"]), "")
        terms = [x.strip() for x in terms.split(",") if x.strip()]
        for ordinal, trial in enumerate(trials, 1):
            uid = trial["id"]
            event = events[uid]
            text, ref = outputs[uid]["text"], trial["reference"]
            key = hashlib.sha256((uid + "\0" + text).encode()).hexdigest()[:16]
            failed = int("error" in event or event.get("editor_matches") is False)
            row = {k: trial[k] for k in ("id", "stage", "model", "policy", "rms", "path",
                                         "bucket", "clip", "repeat", "samples")}
            payload = trial["prompt"]
            row.update(key=key, ordinal=ordinal, condition=trial.get("condition", "public"),
                       prompt_id=hashlib.sha256(payload.encode()).hexdigest()[:10] if payload else "off",
                       failed=failed, silent=int(not ref), call_count=len(event.get("calls", [])),
                       first=trial["repeat"] == 1, audio_s=trial["samples"]/RATE)
            row.update(previews=trial.get("previews", True), no_fallback=trial.get("no_fallback", False),
                       release_timeout_ms=trial.get("release_timeout_ms", 0),
                       segment_timeout_ms=trial.get("segment_timeout_ms", 0))
            row.update({k: v for k, v in event.items() if k != "calls"})
            calls = event.get("calls", [])
            durations = [c["end_ms"] - c["start_ms"] for c in calls if c.get("kind") != "preview"]
            if durations:
                row["max_call_ms"] = max(durations)
            if calls and all("attempts" in c for c in calls):
                row["attempts_native"] = sum(c["attempts"] for c in calls)
                row["fallbacks"] = sum(c["fallbacks"] for c in calls)
            row["timed_out"] = int(event.get("timed_out", False))
            row["partial"] = int(event.get("outcome") == "INTERRUPTED")
            if not failed:
                row["rtf"] = row["decode_ms"] / (1000 * row["audio_s"])
                if ref:
                    a, b = tokens(ref), tokens(text)
                    row.update(word_errors=distance(a, b), words=len(a), missed=int(not text.strip()),
                               consecutive_repeats=repeats(b))
                else:
                    row["false_text"] = int(bool(text.strip()))
                if trial["stage"] == "E":
                    hits = term_counts(terms, ref, text)
                    row.update(zip(("term_count", "term_correct", "intrusion"), hits))
                if row["first"]:
                    blind[key] = dict(key=key, reference=ref, hypothesis=text,
                                      **{k: "" for k in ANNOTATIONS})
                    old = annotations.get(key, {})
                    row.update({k: old.get(k, "") for k in ANNOTATIONS if k not in ("notes", "missed_terms")})
            # Keep empty and truncated results in WER even though decoding failed.
            row["failed"] = int(failed or row["timed_out"] or row["partial"])
            row["_text"] = text
            rows.append(row)
    for series in groups(rows, (*CONFIG, "clip")).values():
        first = next((r["_text"] for r in series if r["first"] and not r["failed"]), None)
        for r in series:
            if first is not None and not r["first"] and not r["failed"]:
                r["changed"] = int(first != r["_text"])
            del r["_text"]
    if not save:
        return rows, incomplete
    # Append only. Never overwrite a reviewer's entries, including edits to free text.
    new = sorted(set(blind) - annotations.keys())
    if new:
        with review.open("a", newline="") as f:
            writer = csv.DictWriter(f, fieldnames=["key", "reference", "hypothesis", *ANNOTATIONS])
            if f.tell() == 0:
                writer.writeheader()
            writer.writerows(blind[k] for k in new)
    recurring = defaultdict(set)
    for r in rows:
        if (r["stage"] == "B" or r["id"].startswith("short-")) and r["first"] and not r["silent"]:
            missed = annotations.get(r["key"], {}).get("missed_terms", "")
            for term in missed.split(","):
                if term.strip():
                    recurring[term.strip()].add(r["clip"])
    terms = [dict(term=term, messages=len(ids)) for term, ids in sorted(recurring.items()) if len(ids) >= 2]
    write(root / "recurring.csv", terms, ["term", "messages"])
    write(root / "startups.csv", setups)
    return rows, incomplete


def summary(rows):
    good = [r for r in rows if not r["failed"]]
    first = [r for r in rows if r["first"] and (not r["failed"] or r.get("timed_out") or r.get("partial"))]
    spoken = [r for r in first if not r["silent"]]
    silent = [r for r in first if r["silent"]]
    errors = sum(r["word_errors"] for r in spoken)
    words = sum(r["words"] for r in spoken)
    out = dict(unique=len({r["clip"] for r in rows}), attempts=len(rows), failed=len(rows)-len(good),
               timeouts=sum(r.get("timed_out", 0) for r in rows),
               partials=sum(r.get("partial", 0) for r in rows),
               repetitions=sum(r.get("consecutive_repeats", 0) > 1 for r in first),
               word_errors=errors, words=words, wer_pct=round(100*errors/words, 2) if words else "",
               false_text=flag_counts(silent, "false_text"), missed=flag_counts(spoken, "missed"),
               changed=flag_counts(good, "changed"), intrusion=flag_counts(first, "intrusion"),
               term_correct=sum(r.get("term_correct", 0) for r in first),
               term_count=sum(r.get("term_count", 0) for r in first),
               unconsumed_samples=sum(r.get("unconsumed_samples", 0) for r in rows))
    for flag in ANNOTATIONS[:-2]:
        out[flag] = flag_counts(spoken if flag in ("edit_or_retry", "meaning_error") else first, flag)
    for name in TIMES:
        samples = rows if name in ("abort_latency_ms", "release_to_ready_ms") else good
        out.update({name+"_"+k: v for k, v in stats(r.get(name) for r in samples).items()})
    return out


def public_models(rows):
    """Compare Stage A only. Count accuracy once per clip and time every successful pass."""
    results = []
    for (model,), attempts in sorted(groups((r for r in rows if r["stage"] == "A"), ("model",)).items()):
        good = [r for r in attempts if not r["failed"]]
        first = [r for r in attempts if r["first"] and (not r["failed"] or r.get("timed_out") or r.get("partial"))]
        buckets = groups(first, ("bucket",))
        rates = []
        for i in range(1, 7):
            group = buckets[(i,)]
            words = sum(r["words"] for r in group)
            if words and len({r["clip"] for r in group}) == 4:
                rates.append(sum(r["word_errors"] for r in group) / words)
        totals = summary(attempts)
        decode = sum(r["decode_ms"] for r in good)
        audio = sum(r["audio_s"] for r in good)
        results.append(dict(
            model=model, attempts=len(attempts), failed=totals["failed"], scored=len(first),
            equal_duration_wer_pct=round(100 * statistics.mean(rates), 2) if len(rates) == 6 else "",
            pooled_wer_pct=totals["wer_pct"], word_errors=totals["word_errors"], words=totals["words"],
            exact=sum(r["word_errors"] == 0 for r in first),
            repeated_phrases=sum(r["consecutive_repeats"] > 1 for r in first),
            changed=totals["changed"], decode_median_ms=totals["decode_ms_median"],
            decode_p95_ms=totals["decode_ms_p95"], decode_max_ms=totals["decode_ms_max"],
            decode_total_s=round(decode / 1000, 3), total_rtf=round(decode / (1000 * audio), 4) if audio else "",
            cooldown_s=round(sum(r.get("cooldown_ms", 0) for r in attempts) / 1000, 1)
            if all("cooldown_ms" in r for r in attempts) else ""))
    return results


def model_table(models):
    if not models:
        return []
    lines = [
        "## Public audio · Stage A", "",
        "WER uses the first pass. Each duration counts equally in the first WER column. "
        "Pooled WER counts every reference word equally. Decode times include all successful passes. "
        "Accelerated replay cannot measure release-to-insertion latency.", "",
        "| Model | Attempts | Failed | Scored clips | Equal duration WER | Pooled WER | Decode median | Decode p95 |",
        "|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for m in models:
        def show(key, unit):
            value = m[key]
            if value == "":
                return "—"
            return f"{value/1000:.2f} s" if unit == "s" else f"{value:.2f}%"
        lines.append(f"| {m['model']} | {m['attempts']}/72 | {m['failed']} | {m['scored']}/24 | "
                     f"{show('equal_duration_wer_pct', '%')} | {show('pooled_wer_pct', '%')} | "
                     f"{show('decode_median_ms', 's')} | {show('decode_p95_ms', 's')} |")
    if len(models) == 1 and models[0]["attempts"] == 72:
        lines.extend(["", "Single-model regression. All 72 attempts are recorded."])
    elif len(models) < 3 or any(m["attempts"] < 72 or m["failed"] for m in models):
        lines.extend(["", "Partial comparison. Check coverage and failures against the 216 planned attempts."])
    return lines + [""]


def paired(rows):
    result = []
    keys = (*CONFIG, "clip", "repeat")
    index = {tuple(r[k] for k in keys): r for r in rows}
    for row in rows:
        field, value = {"timing": ("policy", "LIVE"), "stalls": ("no_fallback", False),
                        "C": ("policy", "LIVE"), "diagnostic": ("policy", "LIVE"), "D": ("rms", 128),
                        "E": ("prompt_id", "off"), "F": ("path", "floating")}.get(
                            row["stage"], ("model", "base"))
        if row[field] == value:
            continue
        control = index.get(tuple(value if k == field else row[k] for k in keys))
        pair = {k: row[k] for k in (*keys, "bucket", "condition")}
        pair.update(id=row["id"], baseline=value, control_id=control["id"] if control else "",
                    matched=int(bool(control and not control["failed"] and not row["failed"])))
        if pair["matched"]:
            for field in (*TIMES, "word_errors", "missed", "false_text", "term_correct", "intrusion",
                          "edit_or_retry", "meaning_error"):
                if field not in TIMES and not row["first"]:
                    continue
                if row.get(field, "") != "" and control.get(field, "") != "":
                    pair[field+"_delta"] = round(float(row[field])-float(control[field]), 4)
        result.append(pair)
    return result


def email_sheet(root):
    path = root / "email.csv"
    if path.exists():
        return
    rows = []
    for modes in [PATHS[:1], PATHS[1:]]:
        for i, task in enumerate(["body"]*6 + ["subject-switch", "selection", "reply"]):
            start = i % len(modes)
            for mode in modes[start:] + modes[:start]:
                rows.append(dict(id=f"{mode}-{i+1}", stage="H" if i < 6 else "I",
                                 path=mode, case=task, bucket=i+1 if i < 6 else "",
                                 target_s=TARGET[i] if i < 6 else ""))
    write(path, rows, EMAIL)


def score_email(root):
    scored = []
    for r in records(root / "email.csv"):
        if not any(r.get(key) for key in ("release_frame", "edit_or_retry", "field_ok", "abandoned")):
            continue
        out = {k: r[k] for k in ("id", "stage", "path", "case", "bucket", "actual_s", "abandoned",
                                  "edit_or_retry", "meaning_error", "edit_ms", "retries",
                                  "field_ok", "cursor_ok", "surrounding_text_ok")}
        for label, start, end in [("preview_ms", "press_frame", "draft_frame"),
                                  ("release_to_visible_ms", "release_frame", "stable_frame"),
                                  ("release_to_ready_ms", "release_frame", "ready_frame")]:
            if not all(r.get(k) for k in ("fps", start, end)):
                continue
            if end == "stable_frame" and r["verified"] != "1":
                continue
            if end == "ready_frame" and r["abandoned"] == "1":
                continue
            if float(r["fps"]) <= 0 or float(r[end]) < float(r[start]):
                raise ValueError("Check frame order in " + r["id"])
            out[label] = round(1000*(float(r[end])-float(r[start]))/float(r["fps"]), 2)
        scored.append(out)
    write(root / "email_results.csv", scored)
    return scored


def deadlines(rows):
    """Counterfactual exposure only. Do not treat time saved as corrected dictation."""
    eligible = [r for r in rows if not r["failed"] and not r["silent"] and not r["previews"]
                and not r["release_timeout_ms"] and not r["segment_timeout_ms"]]
    for config, trials in groups(eligible, (*CONFIG, "bucket")).items():
        for kind, metric, limits in [("release", "release_to_transcript_ms", (2000, 3000, 5000)),
                                     ("segment", "max_call_ms", (2000, 3000, 5000, 10000))]:
            baseline = [r for r in trials if metric in r and (kind != "release" or r["bucket"] <= 2)]
            if not baseline:
                continue
            for limit in limits:
                hits = [r for r in baseline if r[metric] >= limit]
                yield dict(zip((*CONFIG, "bucket"), config)) | dict(
                    clock=kind, limit_ms=limit, attempts=len(baseline), cut_off=len(hits),
                    exact_lost=sum(r["word_errors"] == 0 for r in hits),
                    repeats_cut_off=sum(r["consecutive_repeats"] > 1 for r in hits),
                    affected_ids=" ".join(r["id"] for r in hits))


def report(root):
    rows, incomplete = collect(root)
    models = public_models(rows)
    write(root / "public-models.csv", models)
    manual = score_email(root)
    write(root / "trials.csv", rows)
    write(root / "deadlines.csv", list(deadlines(rows)))
    email_summary = []
    for (path,), entries in groups([r for r in manual if r["stage"] == "H"], ("path",)).items():
        item = {"path": path}
        for metric in ("release_to_visible_ms", "release_to_ready_ms"):
            item.update({metric + "_" + k: v for k, v in stats(r.get(metric) for r in entries).items()})
        email_summary.append(item)
    write(root / "email_summary.csv", email_summary)
    write(root / "pairs.csv", paired(rows))
    by_group = []
    for fields in [(*CONFIG, "bucket"), (*CONFIG, "bucket", "condition")]:
        for keys, samples in groups(rows, fields).items():
            by_group.append(dict(condition="all", **summary(samples)) | dict(zip(fields, keys)))
    write(root / "groups.csv", by_group)
    title = ["# Whisper PTT · " + root.name, "", *model_table(models),
             "Each row below is one duration group. Decode time sums all calls per clip. "
             "The editor column requires a confirmed insertion with composition finished. "
             "A dash means unmeasured. WER uses first-pass words only. "
             "With fewer than 20 observations, the nearest-rank p95 equals the maximum.", "",
             "| Test / model / policy / RMS / prompt / path / previews / fallback off / release ms / segment ms | Group | Attempts | Failed | Decode median ms | "
             "WER | Release to transcript ms | Release to editor ms | Edits | Meaning errors |",
             "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|"]
    for config, trials in sorted(groups(rows, CONFIG).items()):
        for (bucket,), values in sorted(groups(trials, ("bucket",)).items()):
            s = summary(values)
            def ms(metric):
                value = s[metric + "_ms_median"]
                return "—" if value == "" else str(round(value))
            wer = "—" if not s["words"] else f"{s['wer_pct']}%"
            title.append(f"| {' / '.join(map(str, config))} | {bucket} | {s['attempts']} | {s['failed']} | "
                         f"{ms('decode')} | {wer} | {ms('release_to_transcript')} | "
                         f"{ms('release_to_editor')} | {s['edit_or_retry']} | {s['meaning_error']} |")
    title.extend(["", "Groups 1–6 cover <2, 2–<5, 5–<15, 15–<30, 30–60 and >60 seconds. "
                  "0/0 means no reviewed attempts. No weighted score or default was selected.", "",
                  "## Review", ""])
    for file, label in [("review", "Blinded review"), ("public-models", "Public model comparison"),
                        ("trials", "Individual results"), ("deadlines", "Projected cutoff tradeoffs"),
                        ("email_summary", "Visible email timing summary"),
                        ("pairs", "Paired differences"), ("groups", "Group details"),
                        ("startups", "Startup measurements"), ("recurring", "Recurring terms"),
                        ("email", "Live worksheet"), ("email_results", "Live timings")]:
        if (root / (file + ".csv")).is_file():
            title.append(f"- [{label}]({file}.csv)")
    flagged = [r for r in rows if r.get("consecutive_repeats", 0) > 1 and r["first"]]
    if flagged:
        title.extend(["", "### Repeated phrases to review", "",
                      "WER can exceed 100% when extra words outnumber the reference words. "
                      "Inspect the raw text before deciding whether a repeat was intended.", ""])
        for r in flagged[:12]:
            title.append(f"- {r['clip']} · {r['model']} · {r['consecutive_repeats']} consecutive "
                         f"copies · review key `{r['key']}`")
    title.extend(["", "### Coverage and limitations", ""])
    short = [r for r in rows if r["id"].startswith("short-")]
    if short:
        totals = summary(short)
        title.append(f"- Short set · {len(short)}/25 personal trials. "
                     f"Missed speech {totals['missed']}, empty holds with text {totals['false_text']}. "
                     "Insertion is measured in a controlled Android editor. Email display timing is unmeasured.")
    if any(r.get("timed_out") for r in rows):
        title.append("- Timeouts count as failed attempts. WER includes missing words. "
                     "Recovery timings include the interrupted attempts.")
    if any(r["stage"] == "stalls" for r in rows):
        title.append("- Matched accelerated calls with normal fallback and single-temperature greedy decoding. "
                     "Review the words alongside speed and fallback counts.")
    if any(r["id"].startswith("recovery-") for r in rows):
        title.extend(["", "### Release deadline checks", "",
                      "| Deadline ms | Clip | Outcome | Commits | Editor correct | Ready ms |",
                      "|---:|---|---|---:|---|---:|"])
        for r in rows:
            if r["id"].startswith("recovery-"):
                ms = r.get("release_to_ready_ms")
                title.append(f"| {r['release_timeout_ms']} | {r['clip']} | {r.get('outcome', 'FAILED')} | "
                             f"{r.get('commits', '—')} | {r.get('editor_matches', '—')} | "
                             f"{round(ms) if ms is not None else '—'} |")
        title.extend(["", "A timeout on public-1-2 must leave the field unchanged. "
                      "The following public-1-1 must insert once on the same context.", ""])
    if any(r["id"].startswith("editor-smoke-") for r in rows):
        title.append("- Unscored public clips in a local Android EditText. The floating control uses "
                     "the two-second gate. No accessibility IPC, physical button, microphone or e-ink timing.")
    if any(r["stage"] == "diagnostic" for r in rows):
        title.append("- One accelerated public clip in live, release, release, live order. "
                     "These paired repetitions measure decoder work. They cannot establish insertion latency.")
    for block in incomplete:
        title.append("- " + block)
    if rows and all(r["stage"] in ("pilot", "S") for r in rows):
        title.append("- Preliminary accelerated public replays only. No personal speech, screen or email measurements.")
    if any("sleep_ms" not in r for r in rows):
        title.append("- Suspend time was unmeasured in this build. Inspect individual call outliers before comparing speed.")
    if any(r.get("sleep_ms", 0) > 1 for r in rows):
        title.append("- Possible device sleep during a trial. Check sleep_ms and retain the attempt.")
    pauses = [r["cooldown_ms"] for r in rows if r.get("cooldown_ms", 0) > 0]
    if pauses:
        title.append(f"- {len(pauses)} thermal pauses took {sum(pauses) / 1000:.1f} s outside trial timings.")
    if any(r["failed"] for r in rows):
        title.append("- See failed attempts in trials.csv. They are excluded from successful transcription timing distributions.")
    g = [json.loads(line) for f in (root / "G").glob("*.jsonl") for line in f.read_text().splitlines()]
    if g:
        title.append(f"- Editor interruption checks passed {sum(r['ok'] for r in g)}/{len(g)} including reruns.")
    for (path,), live in groups(manual, ("path",)).items():
        spoken = [r for r in live if r["stage"] == "H"]
        title.append(f"- Email · {path} · {len(live)} checks, edits {flag_counts(spoken,'edit_or_retry')}, "
                     f"meaning changes {flag_counts(spoken,'meaning_error')}.")
    (root / "summary.md").write_text("\n".join(title) + "\n")
    print(f"{len(rows)} attempts, {sum(r['failed'] for r in rows)} failed. {root / 'summary.md'}")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run")
    parser.add_argument("--email", action="store_true", help="Create the 36-row worksheet if absent")
    args = parser.parse_args()
    if not re.fullmatch("[a-zA-Z0-9_-]+", args.run):
        parser.error("Use a simple run name")
    folder = ROOT / "runs" / args.run
    if args.email:
        folder.mkdir(parents=True, exist_ok=True)
        email_sheet(folder)
    if not folder.is_dir():
        parser.error("Unknown run")
    report(folder)
