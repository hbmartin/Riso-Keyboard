"""Prepare deterministic 16 kHz, mono, signed little-endian PCM and references."""
import array
import collections
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import wave

PROJECT = Path(__file__).resolve().parents[1]
ROOT = Path(os.getenv("PTT_DIR", PROJECT / ".ptt-lab")).resolve()
RATE = 16000
TARGET = [1.5, 3.5, 10, 22, 45, 90]
PATHS = ["floating", "background", "separate", "inline"]
MODELS = {
    "base": "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe",
    "base.en": "a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002",
    "tiny.en-q5_1": "c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b",
}
ARCHIVE = "dev-clean-2.tar.gz"
ARCHIVE_HASH = "176ec501490eced2d6c1f89f4f0ddc7dfe799e649e5322f8ba49fe3ff50c8012"
NOISE = ("fan", "typing", "voices")
KINDS = {"personal": ("ordinary", "term", "soft", "office", "empty"),
         "vocabulary": ("target", "similar", "unrelated")}


def slots(which):
    if which == "short":
        return [name for name in slots("personal") if not name.startswith("6-")]
    return [f"{group}-{kind}" for group in range(1, 7) for kind in KINDS[which]]


def digest(path):
    sha = hashlib.sha256()
    with path.open("rb") as src:
        for block in iter(lambda: src.read(1 << 20), b""):
            sha.update(block)
    return sha.hexdigest()


def fetch(url, path, expected):
    path.parent.mkdir(parents=True, exist_ok=True)
    if not path.exists():
        temp = path.with_suffix(".part")
        subprocess.run(["curl", "-fsSL", "--retry", "2", "-o", temp, url], check=True)
        if digest(temp) != expected:
            raise ValueError(f"Bad download checksum for {path.name}")
        temp.replace(path)
    if digest(path) != expected:
        raise ValueError(f"Verify existing file {path} before using it")


def bucket(samples):
    if samples <= 0:
        raise ValueError("Empty clip")
    return 1 + sum(samples >= s * RATE for s in (2, 5, 15, 30)) + (samples > 60 * RATE)


def read_wav(path):
    with wave.open(str(path), "rb") as src:
        if (src.getnchannels(), src.getsampwidth(), src.getframerate()) != (1, 2, RATE):
            raise ValueError(f"Expected 16 kHz, mono, 16-bit PCM in {path}")
        return src.readframes(src.getnframes())


def save_clip(name, pcm, text, **extra):
    dest = ROOT / "audio" / (name + ".pcm")
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(pcm)
    samples = len(pcm) // 2
    return dict(clip=name, bucket=bucket(samples), samples=samples, reference=text,
                audio_sha256=digest(dest), **extra)


def write_set(name, clips):
    (ROOT / (name + ".json")).write_text(json.dumps(clips, ensure_ascii=False, indent=2) + "\n")
    print(f"{name}: {len(clips)} clips, {sum(x['samples'] for x in clips)/RATE:.1f} s")


def public():
    for model, expected in MODELS.items():
        name = f"ggml-{model}.bin"
        fetch("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/" + name,
              ROOT / "models" / name, expected)
    jfk = read_wav(PROJECT / "../../samples/jfk.wav")
    save_clip("jfk", jfk, "")
    fetch("https://www.openslr.org/resources/31/" + ARCHIVE, ROOT / ARCHIVE, ARCHIVE_HASH)
    # Never extract arbitrary paths from the archive. Read FLAC STREAMINFO for duration.
    tracks, texts = {}, {}
    with tarfile.open(ROOT / ARCHIVE) as archive:
        for member in archive:
            if member.name.endswith(".flac"):
                tracks[Path(member.name).stem] = archive.extractfile(member).read()
            elif member.name.endswith(".trans.txt"):
                for line in archive.extractfile(member).read().decode().splitlines():
                    key, words = line.split(" ", 1)
                    texts[key] = words
    chapters = collections.defaultdict(list)
    lengths = {}
    for key in sorted(tracks):
        head = int.from_bytes(tracks[key][18:26], "big")
        if head >> 44 != RATE:
            raise ValueError(key)
        lengths[key] = head & ((1 << 36) - 1)
        chapters[key.rsplit("-", 1)[0]].append(key)

    used, clips = set(), []
    for group, target in enumerate(TARGET, 1):
        candidates = []
        for chapter, keys in chapters.items():
            for pos in range(len(keys)):
                n, parts = 0, []
                for key in keys[pos:]:
                    if key in used:
                        break
                    n += lengths[key]
                    parts.append(key)
                    if bucket(n) == group and (group < 6 or 75 * RATE <= n <= 120 * RATE):
                        candidates.append((len(parts), abs(n - target * RATE), chapter, tuple(parts)))
                    if n >= target * RATE or group < 4:
                        break
        speakers = set()
        for _, _, chapter, parts in sorted(candidates):
            speaker = chapter.split("-")[0]
            if speaker in speakers or used.intersection(parts):
                continue
            segments = [subprocess.run(["ffmpeg", "-v", "error", "-f", "flac", "-i", "-",
                         "-f", "s16le", "-ac", "1", "-ar", str(RATE), "-"], input=tracks[k],
                         check=True, stdout=subprocess.PIPE).stdout for k in parts]
            pcm = b"".join(segments)
            if len(pcm) != 2 * sum(lengths[k] for k in parts):
                raise ValueError(parts)
            speakers.add(speaker)
            used.update(parts)
            clips.append(save_clip(f"public-{group}-{len(speakers)}", pcm,
                                   " ".join(texts[k] for k in parts), source_ids=parts,
                                   segment_samples=[lengths[k] for k in parts], speaker=speaker))
            if len(speakers) == 4:
                break
        if len(speakers) != 4:
            raise ValueError(f"Missing speakers for group {group}")
    write_set("public", clips)
    (ROOT / "SOURCE.txt").write_text(
        "Mini LibriSpeech dev-clean-2, V. Panayotov et al., https://www.openslr.org/31/\n"
        "CC BY 4.0 https://creativecommons.org/licenses/by/4.0/ Converted to PCM and joined "
        "within chapters. See public.json for source utterance IDs.\n")


def shorts(pcm):
    data = array.array("h")
    data.frombytes(pcm)
    if sys.byteorder != "little":
        data.byteswap()
    return data


def mix(clean, noise, db=10):
    """Set background gain from active speech frames. Keep that gain in the control."""
    a, b = shorts(clean), shorts(noise)
    if not b:
        raise ValueError("Empty background track")
    b = (b * math.ceil(len(a) / len(b)))[:len(a)]
    power = [sum(x*x for x in a[i:i+1600]) for i in range(0, len(a), 1600)]
    peak = max(power)
    active = [i for i, p in enumerate(power) if p > peak * .01]
    noise_energy = sum(sum(x*x for x in b[i*1600:(i+1)*1600]) for i in active)
    if not noise_energy:
        raise ValueError("Silent signal or noise track")
    gain = math.sqrt(sum(power[i] for i in active) / noise_energy) * 10 ** (-db / 20)
    background = [round(y * gain) for y in b]
    combined = [x+y for x, y in zip(a, background)]
    scale = min(1, 32767 / max(1, max(map(abs, combined)), max(map(abs, background))))
    def encode(data):
        out = array.array("h", (round(x * scale) for x in data))
        if sys.byteorder != "little":
            out.byteswap()
        return out.tobytes()
    joined, control = encode(combined), encode(background)
    processed = shorts(control)
    measured = sum(sum(x*x for x in processed[i*1600:(i+1)*1600]) for i in active)
    if not measured:
        raise ValueError("Background below 16-bit precision")
    ratio = sum(power[i] for i in active) * scale**2 / measured
    return joined, control, dict(snr_db=10 * math.log10(ratio), gain=gain, scale=scale)


def personal(which):
    folder = ROOT / which
    folder.mkdir(parents=True, exist_ok=True)
    refs = folder / "references.csv"
    names = slots(which)
    if not refs.exists():
        with refs.open("w", newline="") as out:
            writer = csv.writer(out)
            writer.writerow(["id", "reference"])
            writer.writerows((name, "") for name in names)
        raise SystemExit(f"Fill {refs} and put the matching WAVs beside it.")
    with refs.open(newline="", encoding="utf-8-sig") as f:
        words = {r["id"]: r["reference"].strip() for r in csv.DictReader(f)}
    clips = []
    for name in names:
        g, kind = name.split("-")
        if (kind != "empty") != bool(words.get(name, "")):
            raise ValueError(f"Check reference for {name}")
        pcm = read_wav(folder / (name + ".wav"))
        row = save_clip(which + "-" + name, pcm, words.get(name, ""), condition=kind)
        if row["bucket"] != int(g):
            raise ValueError(f"{name} falls into duration group {row['bucket']}")
        if kind == "soft" and row["reference"].casefold() != words[f"{g}-ordinary"].casefold():
            raise ValueError(f"Quiet pair has different wording in group {g}")
        clips.append(row)
    write_set(which, clips)


def acoustic():
    folder = ROOT / "personal"
    clips = []
    personal_set = json.loads((ROOT / "personal.json").read_text())
    room = read_wav(folder / "room.wav")
    if not room:
        raise ValueError("Empty room track")
    for group in range(1, 7):
        pair = {c["condition"]: c for c in personal_set if c["bucket"] == group}
        normal = pair["ordinary"]
        clips.extend([normal, pair["soft"]])
        clean = read_wav(folder / f"{group}-ordinary.wav")
        quiet = (room * math.ceil(len(clean) / len(room)))[:len(clean)]
        clips.append(save_clip(f"noise-{group}-room", quiet, "", condition="room"))
        if digest(ROOT / "audio" / (normal["clip"] + ".pcm")) != hashlib.sha256(clean).hexdigest():
            raise ValueError("Rebuild personal set after changing the clean recording")
        for name in NOISE:
            mixed, control, levels = mix(clean, read_wav(folder / (name + ".wav")))
            for label, pcm, reference in [(name, mixed, normal["reference"]), (name+"-only", control, "")]:
                clips.append(save_clip(f"noise-{group}-{label}", pcm, reference, condition=label, **levels))
    write_set("noise", clips)


if __name__ == "__main__":
    os.umask(0o077)
    options = {"public": public, "personal": lambda: personal("personal"), "short": lambda: personal("short"),
               "noise": acoustic, "vocabulary": lambda: personal("vocabulary")}
    if len(sys.argv) != 2 or sys.argv[1] not in options:
        raise SystemExit("Usage: python3 bench/corpus.py public|personal|short|noise|vocabulary")
    options[sys.argv[1]]()
