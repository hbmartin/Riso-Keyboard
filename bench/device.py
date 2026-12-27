"""Prepare the local lab, download recordings, or exercise the editor's interruptions."""
import argparse
import csv
import json
import os
import re
import time
from pathlib import Path

from corpus import PROJECT, ROOT, MODELS, NOISE, slots
from run import Device, PACKAGE, POLICIES, PATHS, read_prompt, decoder_options, decoder_settings


def configure(device, args):
    model = args.model
    prompt = read_prompt(args.prompt)
    config = dict(model=model, policy=args.policy, rms=args.rms, prompt=prompt, **decoder_settings(args))
    device.private("mkdir", "-p", "files/ptt")
    device.send(model + ".bin", ROOT / "models" / f"ggml-{model}.bin", MODELS[model])
    device.adb("shell", "am", "force-stop", PACKAGE)
    device.private("mkdir", "-p", "files/samples")
    device.private("tee", "files/samples/jfk.wav", ">/dev/null",
                   input=(PROJECT / "../../samples/jfk.wav").read_bytes())
    device.private("tee", "files/ptt/active.tmp", ">/dev/null", input=json.dumps(config).encode())
    device.private("mv", "files/ptt/active.tmp", "files/ptt/active.json")
    print(f"Lab configured for {model}, {args.policy}, RMS {args.rms}, prompt {'on' if prompt else 'off'}")


def pull(device, which):
    folder = ROOT / which
    folder.mkdir(parents=True, exist_ok=True)
    source = "personal" if which == "short" else which
    path = "files/ptt/recordings/" + source + "/"
    remote = set(device.private("ls", "-1", path).decode().splitlines())
    names = slots(which)
    refs = folder / "references.csv"
    words = {}
    if refs.exists():
        with refs.open(newline="", encoding="utf-8-sig") as src:
            words = {row["id"]: row["reference"] for row in csv.DictReader(src)}
    downloaded = []
    for key in names + (["room", *NOISE] if which == "personal" else []):
        name = key + ".wav"
        if name not in remote:
            continue
        data = device.private("cat", path + name)
        out = folder / name
        if out.exists() and out.read_bytes() != data:
            raise ValueError(f"Move the previous take {out} aside before importing its replacement")
        if not data.startswith(b"RIFF") or len(data) < 46:
            raise ValueError(f"Invalid audio for {name}")
        if key + ".txt" in remote:
            reference = device.private("cat", path + key + ".txt").decode().strip()
            if words.get(key) and words[key] != reference:
                raise ValueError(f"Resolve reference conflict for {key} in {refs}")
            words[key] = reference
        if not out.exists():
            out.write_bytes(data)
        downloaded.append(name)
    with refs.with_suffix(".tmp").open("w", newline="") as dst:
        writer = csv.writer(dst)
        writer.writerow(["id", "reference"])
        writer.writerows((name, words.get(name, "")) for name in names)
    refs.with_suffix(".tmp").replace(refs)
    print(f"Verified {len(downloaded)} recordings in {folder}")


def interruptions(device, args):
    out = ROOT / "runs" / args.run / "G"
    out.mkdir(parents=True, exist_ok=True)
    paths = PATHS[:1] if args.interface == "floating" else PATHS[1:]
    for path in paths:
        target = out / f"{path}-{time.time_ns()}"
        device.private("rm", "-f", "files/interruptions.jsonl")
        report = device.adb("shell", "am", "instrument", "-w", "-e", "class",
                            "com.whispercppdemo.bench.EditorTest", "-e", "path", path,
                            PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner").decode()
        target.with_suffix(".txt").write_text(report)
        data = device.private("cat", "files/interruptions.jsonl", "2>/dev/null", "||", "true")
        target.with_suffix(".jsonl").write_bytes(data)
        rows = [json.loads(line) for line in data.splitlines()]
        print(f"{path}: {sum(r['ok'] for r in rows)} / 20 checks passed")
        if len(rows) != 20 or not all(r["ok"] for r in rows) or "OK (1 test)" not in report:
            raise RuntimeError(report[-1500:])


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("action", choices=("configure", "record", "pull", "G"))
    p.add_argument("--serial", required=True)
    p.add_argument("--install", action="store_true", help="Update the lab APKs before opening the recorder")
    p.add_argument("--run", default="study")
    p.add_argument("--set", choices=("personal", "short", "vocabulary"), default="personal")
    p.add_argument("--model", choices=MODELS, default="base")
    p.add_argument("--policy", choices=POLICIES, default="AFTER_2S")
    p.add_argument("--rms", choices=(64, 128, 256), type=int, default=128)
    p.add_argument("--prompt", type=Path)
    p.add_argument("--interface", choices=("floating", "keyboard"))
    decoder_options(p)
    args = p.parse_args()
    if not re.fullmatch("[a-zA-Z0-9_-]+", args.run):
        p.error("Use a simple run name")
    if args.install and args.action != "record":
        p.error("--install is for record only")
    device = Device(args.serial)
    if args.action == "record":
        if args.set == "vocabulary":
            p.error("Open the full personal checklist to select vocabulary slots")
        if args.install:
            device.install()
        result = device.adb("shell", "am", "start", "-W", "-n",
                            PACKAGE + "/com.whispercppdemo.bench.CollectionActivity",
                            "--ez", "short_set", "true" if args.set == "short" else "false")
        print(result.decode().strip())
    elif args.action == "configure":
        configure(device, args)
    elif args.action == "pull":
        pull(device, args.set)
    elif not args.interface:
        p.error("G requires --interface floating or keyboard")
    else:
        interruptions(device, args)


if __name__ == "__main__":
    os.umask(0o077)
    main()
