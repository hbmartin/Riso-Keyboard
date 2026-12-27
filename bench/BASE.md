# Base tuning and recovery on the Note

The [Note Air4 C public results](NOTE_BASE.md) support keeping LIVE and normal fallback for the first personal trials. The full protocol below includes the long recording and the second timing pass that were excluded from that comparison.

The regular app keeps `base` warm, decodes in English and skips optional previews. The test build retains `LIVE`, RMS 128, no prompt and normal temperature fallback. **Provisional safeguards** limit short holds (under five seconds) to five seconds of decoding after release and each native call to ten seconds. The earlier Note run included a useful 9.46 s segment on `public-6-4`. A five-second limit on every segment would discard its ending. The release deadline can shorten a call already in progress. Native cancellation is cooperative, so measure the delay between the deadline and the worker becoming free.

## Public runs

Use the [setup instructions](README.md#set-up-once) to build both lab APKs and cache the fixtures. Set `NOTE` to the Note's ADB serial. The tests below use the app-private lab package. Keep the display awake for the editor tests.

```sh
python3 bench/run.py A --model base --no-previews --serial "$NOTE" --install --run base-public
python3 bench/run.py A --model base --no-previews --verify --run base-public
python3 bench/run.py stalls --serial "$NOTE" --run base-stalls
python3 bench/run.py recovery --serial "$NOTE" --run base-recovery
adb -s "$NOTE" shell am instrument -w -e class com.whispercppdemo.bench.NativeRecoveryTest \
  com.whispercppdemo.pttlab.test/androidx.test.runner.AndroidJUnitRunner
python3 bench/run.py timing --serial "$NOTE" --run base-timing
```

| Run | What to check |
|---|---|
| A | 24 public clips × 3 shuffled passes. Score the first pass once. Compare every output to the earlier baseline. |
| stalls | Two difficult clips and one control. Use normal fallback, greedy only, greedy only, normal fallback on identical audio. Inspect `calls` in events.jsonl for attempts and fallback counts per window. |
| recovery | At 2, 3 and 5 seconds, follow the looping clip with a normal reply on the same model. A timeout counts as a transcription failure. It must make zero commits, preserve the field and allow the next reply to commit once. |
| NativeRecoveryTest | Interrupt in-flight native inference by cancellation and deadline. Reuse the same context. Check release and cancellation after a simulated mid-hold stall in an Android editor. |
| timing | 12 public clips × 4 policies × 2 paced passes. Include both historical stalls. Compare LIVE, RELEASE, AFTER_2S and AFTER_5S with optional previews off. |

The three tuning runs select `base` and disable previews automatically. `RELEASE` retains the entire speech buffer and cannot recover an earlier confirmed prefix. Use it as a control for long messages. The only switch in the fallback comparison is `temperature_inc=0` for the greedy-only calls. Never enable automatic repeat suppression from these measurements.

## Read the findings

Each run writes `summary.md` under `.ptt-lab/runs/<name>/`. Keep the original Note run untouched. Use a fresh run name for each configuration and each build.

- `deadlines.csv` projects 2, 3 and 5 s release limits from unrestricted paced short replies. Separate rows project 2, 3, 5 and 10 s per-call limits using the slowest non-preview call. `exact_lost` counts normalized exact replies that would be cut off. `repeats_cut_off` counts flagged replies, including possible intentional repetitions. Inspect the affected IDs before drawing conclusions.
- `trials.csv` includes the outcome, fallback counts, repetitions, missing audio and timing. `groups.csv` gives median, p95 and maximum by duration and condition. A timeout or truncated result includes missing words in accuracy scoring. It has no successful transcription latency. The recovery timings include those attempts.
- `release_to_request_ms` measures a request, `release_to_editor_ms` measures confirmed insertion in the controlled editor and `email_summary.csv` uses verified visible frames. Keep these clocks separate.
- The segment policy observes short phrases repeated four times or longer phrases repeated twice. It accepts the text unchanged. A future rejecting policy can stop at the previous completed segment. Tests cover that path with a fake policy.

## Personal and email trials

For a single pass through 25 personal clips up to 60 seconds, follow the [short set instructions](README.md#short-set-for-one-pass-on-the-note). The longer protocol below is independent.

Follow the [recording instructions](README.md#collect-the-personal-recordings) for home and office. After importing takes and preparing the personal corpus, run the following with the same APKs.

```sh
python3 bench/run.py B --model base --no-previews --serial "$NOTE" --run base-personal
python3 bench/run.py C --model base --no-previews --serial "$NOTE" --run base-personal
python3 bench/corpus.py noise
python3 bench/run.py D --model base --no-previews --serial "$NOTE" --run base-personal
```

B has 90 trials, C has 96 and D has 162. Complete the blinded review, then rerun `python3 bench/report.py base-personal`. Only run [E](README.md#optional-vocabulary-comparison) if a name or term was missed in two distinct messages. Freeze up to six terms. Use `--model base --no-previews` for its 48 held-out trials.

Review all six duration groups equally. Compare missed messages, exact replies lost, edit time, meaning errors, false insertions, repetitions and long waits. No combined score selects a winner. To validate the provisional settings before choosing final defaults, use the same arguments for the lab mic and the controlled editor.

```sh
settings=(--model base --policy LIVE --rms 128 --no-previews --release-timeout-ms 5000 --segment-timeout-ms 10000)
python3 bench/device.py configure --serial "$NOTE" "${settings[@]}"
python3 bench/run.py F --serial "$NOTE" --run base-floating --interface floating "${settings[@]}"
python3 bench/device.py G --serial "$NOTE" --run base-floating --interface floating
python3 bench/report.py base-floating --email
```

Check the 24 editor replays and 20 interruption cases. Complete the nine floating [email checks](README.md#live-email-worksheet) using recipient-free, unsent drafts. Include switching fields and returning, replacing a selection, a quiet voice and empty presses. Rerun the report. Before adoption, repeat the live checks with the regular app and the lab service disabled. Require zero duplicate, stale or protected-field commits and successful recovery for the next hold.

## Implementation check on Android 13

These checks used an arm64 emulator with two decoder threads. The [six-thread Note run](NOTE_BASE.md) measures the same build on hardware. Visible e-ink insertion still needs a live email test.

| Check | Result |
|---|---|
| Public regression with previews disabled and unrestricted calls | All 72 outputs matched the prior Note `base` outputs. Pooled WER was 8.56% and equal-duration WER was 25.86%. |
| `public-1-2`, two trials per setting | Normal fallback used five retries, took 10.13–10.28 s and returned eight copies of “lectures.” Greedy only took 0.69–0.71 s and returned 220 copies. |
| `public-6-4`, two trials per setting | The slow segment took 1.97 s with fallback and 0.70 s without it. Whole-message word edits rose from 15 to 183 when fallback was disabled. |
| Short deadlines | The three interrupted replies made zero commits. At deadlines of 2, 3 and 5 s, the editor was ready at 2.012, 3.003 and 5.011 s. Each following reply committed once. |
| Other checks | All four policies completed a two-clip paced smoke test. All 20 floating lifecycle cases passed. A cancellation and a deadline each allowed reuse of the native context. A simulated mid-hold stall waited for release or cancellation. |
| Regular app | The packaged model loaded and transcribed the JFK sample. The overlay hid for a password field and returned for ordinary text. A silent hold left the field unchanged. |

Keep normal fallback while evaluating the deadlines. Processing the loop more quickly still produced an incorrect transcript. The eight paced smoke trials are too few to choose a start policy.
