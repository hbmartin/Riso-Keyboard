# English push-to-talk tests on the Note

Start with public audio. Use your own recordings only after comparing the public runs. Choose finalists after reviewing the tradeoffs. The scripts leave the choice and acceptance criteria open.

| Test | Input and settings | Planned trials |
|---|---|---:|
| A | 24 Mini LibriSpeech clips × 3 models × 3 passes | 216 |
| B | 24 spoken messages and 6 empty presses × 3 models × 3 passes | 270 |
| C | 12 personal clips × 4 hold policies × 3 models × 2 passes | 288 |
| D | 6 lengths × 9 sound conditions × 3 frame thresholds × 3 models | 486 |
| E, optional | 18 new phrases and 6 empty controls × prompt off/on × 3 models | 144 |
| F, per finalist | 12 paced clips × 2 passes × 4 editor paths | 96 |
| G, per finalist | 10 scripted interruptions × 2 passes × 4 paths | 80 |
| H and I, per finalist | 6 fresh email messages and 3 field checks × 4 paths | 36 manual |

A–D total 1,260 replays. E brings this to 1,404. Smoke tests, pilot runs, model starts and JFK warmups are separate. Each model gets the same data. The six duration groups have equal clip counts.

## Set up once

Run commands in `examples/whisper.android` inside the full whisper.cpp tree. Use JDK 17, Android SDK 34, NDK 25.2.9519653, CMake, Gradle 8.2 or the wrapper, adb, Python 3.10+, curl and ffmpeg. The following build targets the arm64 Note. Use its serial from `adb devices`.

```sh
export NOTE="YOUR_NOTE_SERIAL"
./gradlew -PpttBench -Pandroid.injected.build.abi=arm64-v8a \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest
python3 -m unittest discover -s bench -v
# Skip corpus preparation if .ptt-lab/public.json and its cached files already exist.
python3 bench/corpus.py public
python3 bench/run.py A
python3 bench/run.py S --serial "$NOTE" --install --run smoke
```

The debug-only package is `com.whispercppdemo.pttlab`. It has its own model directory, lab keyboard, recording screen and floating mic settings. Normal builds retain the regular application ID. The runner checks the APK IDs before installing. No microphone, accessibility service or keyboard permission is needed for replay or the controlled editor.

`corpus.py public` downloads and verifies three GGML files from [whisper.cpp models](https://huggingface.co/ggerganov/whisper.cpp) and [Mini LibriSpeech dev-clean-2](https://www.openslr.org/31/). It keeps the archive, source IDs, speaker IDs, segment lengths, original transcripts and attribution. Long clips concatenate adjacent complete utterances by one reader. No source utterance is reused. Check the audio against `.ptt-lab/public.json` before formal scoring, especially across joins. For example, use `ffplay -nodisp -autoexit -f s16le -ar 16000 -ac 1 .ptt-lab/audio/public-6-1.pcm`.

The default working directory is the ignored `.ptt-lab/`. Set `PTT_DIR` to use another private directory. Personal files and transcripts stay in this folder and in app-private storage on the selected Android device. The debug app is accessible through authorized adb. Keep raw recordings, prompts, CSVs and logs out of source control and shared folders. Use synthetic content and consenting staged voices. Preserve original recordings before clearing app data.

## Run the public comparison

With the lab APKs built and the existing samples cached, start a fresh comparison with one command. Use a new run name for a new build. This works directly after setup or without a separate smoke test.

```sh
python3 bench/run.py A --serial "$NOTE" --install --run study
```

The runner checks all local model and PCM hashes, sample counts, clip IDs, duration groups and source utterance reuse before installation. It reuses matching files on the device. Without `--serial`, `python3 bench/run.py A` checks the inputs and schedule offline. The optional `pilot` stage uses one clip per duration for each model.

A compares `base`, `base.en` and `tiny.en-q5_1` over nine blocks of 24 clips. Each block starts a fresh process, checks an unscored JFK transcription and keeps the model loaded. The model order rotates across the three passes. The default seed is 1729. Each completed invocation writes `summary.md`, `public-models.csv` and the review files under `.ptt-lab/runs/study/`. For a shorter first session use `--blocks 1` and resume without that option. A partial report shows coverage. Speed numbers measure accelerated decoder work. Release timing requires a paced replay.

To audit a finished run offline, use its original name, seed, and any model filter. Verification reads the original inputs and completed blocks, checks their plans, model identities, warmups, ordered trial IDs, audio consumption and decoder call timings, and prints the comparison. It leaves the run and reviewer entries untouched.

```sh
python3 bench/run.py A --run study --verify
```

For a quick controlled editor check or to reproduce the repetition observed in the [Note pilot](PILOT.md), run these separate checks.

```sh
python3 bench/run.py editor_smoke --serial "$NOTE" --run editor-check
python3 bench/report.py editor-check
python3 bench/run.py diagnostic --clip public-3-1 --model tiny.en-q5_1 --serial "$NOTE" --run repeat-check
python3 bench/report.py repeat-check
```

### Interruptions and cooling

Keep power and display settings consistent. Each block requests a partial wake lock for up to two hours. Keep the screen awake and unlocked for editor tests. Avoid competing commands on the same device.

- On Android 10 or later, the lab pauses before a trial if thermal status reaches moderate or higher. It rechecks every 15 seconds and stops the block after 15 minutes of persistent heat. Cooldown is logged outside trial timings. Use `--cooldown 60` to raise the gap between blocks from 10 to 60 seconds.
- If ADB drops during instrumentation or result transfer, the runner waits up to 120 seconds for the same serial. It waits for running instrumentation and retrieves the finished records if the attempt ID matches. If disconnected longer, reconnect and run `python3 bench/run.py A --serial "$NOTE" --run study` before launching another test. The device holds the latest block only.
- On resume, the runner validates completed blocks, recovers matching finished work, and archives partial data under the block’s `attempts/` before retrying. Only complete blocks enter the report. Failed trials remain in the attempt count. A changed device, build, seed or block plan requires a fresh run name.
- Use the new app and test APKs together for recovery. Offline verification needs the original manifest, cached inputs, matching schedule and logs with per-call prompt flags and sample counts. Older pilot logs and custom block names can still be read with `bench/report.py`.

## Collect the personal recordings

### Short set for one pass on the Note

This option uses the first five duration groups in the [recording script](PHASE3.md). It has **25 takes** and about **6 minutes 50 seconds of audio** at the suggested pace. Record 20 at home, then five at the office. Each group includes four spoken messages and one empty hold. The short set omits all takes over 60 seconds, background tracks and vocabulary slots.

After [building the lab APKs](#set-up-once), connect the unlocked Note and open the recorder. This updates the lab in place and leaves recording stopped.

```sh
python3 bench/device.py record --set short --serial "$NOTE" --install
```

Check that **Short set** is selected. Follow the on-screen wording and the [recording instructions](PHASE3.md#before-the-first-take). A take saved in either checklist is available in both. The recorder remembers the setting and resumes at the first unfinished slot.

Once the counter reads **25 / 25 saved**, keep the Note awake and run the following commands. Use a fresh run name for a new set of recordings.

```sh
python3 bench/device.py pull --set short --serial "$NOTE"
python3 bench/corpus.py short
python3 bench/run.py short --serial "$NOTE" --run note-short
python3 bench/run.py short --verify --run note-short
```

The single shuffled block uses the [Note base settings](BASE.md) with LIVE, RMS 128, normal fallback, no previews or prompt, a 5 s release deadline for holds under 5 s and a 10 s limit per call. Each clip runs once in the floating path of the controlled Android editor (stage F), including quiet and empty holds. Check `.ptt-lab/runs/note-short/summary.md` for missed speech, false text and release-to-editor timing. Use `review.csv` to mark corrections and meaning changes. Visible insertion in email remains a separate live check.

The short set preserves Whisper’s original spaces, punctuation and line breaks at insertion. Rebuild both lab APKs before running this profile. The historical comparison stages keep their original formatting. Test the floating gestures, Undo and hands-free silence limit separately with the regular app.

### Full recording set

Open **PTT Lab recordings** on the Note. The [Phase 3 script](PHASE3.md) is built in. The recorder starts at the first unfinished slot and shows 24 home takes followed by six office takes. Use **Next** or the slot menu to move between them.

Tap **Record**, allow microphone access and tap again if prompted. Read the displayed email, then tap **Stop** and **Listen**. If you said the words as shown, tap **Save recording**. Otherwise edit the reference to match the audio before saving. A saved clip changes only when you explicitly replace it. Use **Save wording** to correct a saved reference without replacing the audio. Switching apps while recording discards the current take. Retry any take outside its duration range.

Each new soft take uses the corresponding saved ordinary wording when available. Previously saved references take priority over the script. Empty holds show a background cue with no reference. The later vocabulary trials use your own examples. The script supplies scoring references only and is never used as a Whisper prompt.

| Group | Measured length | Aim for |
|---|---|---:|
| 1 | Under 2 s | 1.5 s |
| 2 | 2 to under 5 s | 3.5 s |
| 3 | 5 to under 15 s | 10 s |
| 4 | 15 to under 30 s | 22 s |
| 5 | 30 through 60 s | 45 s |
| 6 | Over 60 s | 90 s |

In every group record **ordinary** email wording at home, a **term** or name in a distinct sentence, the same ordinary wording spoken softly in the **soft** slot, a natural **office** reply, and one **empty** hold. Rotate room silence, fan, typing and staged conversation for the empty holds. Reuse potentially troublesome terms across different messages. The recorder also has four background slots for D. Record room tone, fan, typing and staged voices separately without dictation. Short backgrounds loop. Vocal levels are preserved.

```sh
python3 bench/device.py pull --serial "$NOTE" --set personal
python3 bench/corpus.py personal
python3 bench/run.py B --serial "$NOTE" --run study
python3 bench/report.py study
python3 bench/run.py C --serial "$NOTE" --run study
python3 bench/corpus.py noise
python3 bench/run.py D --serial "$NOTE" --run study
python3 bench/report.py study
```

Alternatively run `python3 bench/corpus.py personal` to create the reference template and supply `1-ordinary.wav` through `6-empty.wav` beside it. Use mono 16 kHz signed 16-bit PCM WAV. The background tracks are `room.wav`, `fan.wav`, `typing.wav` and `voices.wav`. The pull command refuses conflicting files. Move an older take and its reference aside first.

A, B, D and E run accelerated 100 ms frames. C paces audio independently of inference, so the simulated release can occur during an active call. C takes about 2 h 18 min of audio at the listed targets, plus final processing. F adds about 46 min per finalist. For each hold, Whisper runs in English with greedy decoding, translation and token streaming disabled, previous context cleared and the native live profile fixed.

| Policy | Behavior |
|---|---|
| `LIVE` | First preview around 2 s, then every 1.5 s. Confirm after 0.5 s quiet or near 8 s. |
| `RELEASE` | Drain the frame queue continuously. Decode one retained speech buffer on release. |
| `AFTER_2S`, `AFTER_5S` | Delay both preview and pause triggers. Reuse confirmed segments and finish the unconfirmed tail. |

The regular floating mic skips optional previews. Lab runs compute the same previews across display modes to isolate placement. D compares RMS 64, 128 and 256. It keeps clean and soft clips, mixes three backgrounds at +10 dB voice-to-noise over active frames, and adds four no-dictation controls. The corresponding noise-only tracks use the same gain and peak scaling. Inspect `noise.json` for actual levels.

### Optional vocabulary comparison

Fill the blinded review first. Put intended spellings separated by commas in `missed_terms` on B rows. Rerun the report. `recurring.csv` counts distinct clip IDs across models, so repeated decodes of one message count once. With no recurring errors, skip E. Otherwise confirm up to six spellings and freeze one comma-separated line in `.ptt-lab/terms.txt` before collecting fresh audio.

For every duration record a new **target** example, a **similar** sounding word and an **unrelated** reply. Keep reference casing exact. E adds B’s six empty controls and alternates prompt order. Review changes to unrelated words and unspoken terms. Consider training only if errors still recur after comparing the prompt.

```sh
python3 bench/device.py pull --serial "$NOTE" --set vocabulary
python3 bench/corpus.py vocabulary
python3 bench/run.py E --serial "$NOTE" --run study --prompt .ptt-lab/terms.txt
python3 bench/report.py study
```

## Review before choosing a finalist

Open `.ptt-lab/runs/study/review.csv` before looking at the model labels. Score the first output for each clip and configuration. Use 1 for yes, 0 for no and a blank for unreviewed. Mark edits or retries once per message. Flag wrong people, numbers, dates, negations or intent as meaning changes, including unnoticed errors. Use the other columns for clipping, background words, duplicates, lost endings and stale commits. Rerun the report to apply annotations. It appends new review keys and preserves existing answers.

| File in the run directory | Interpretation |
|---|---|
| `public-models.csv` | Stage A model totals, pooled WER, mean of the six group WERs, exact matches, repetitions, decode timing and thermal pauses. Equal-duration WER requires four successful first-pass clips per group. |
| `summary.md`, `groups.csv` | Per-duration and per-condition medians, nearest-rank p95, maxima, failures, edits and error counts. Under 20 timings p95 equals the maximum. |
| `trials.csv` | All attempts, separate first-pass and repeat flags, calls, queue depth, thermal state and missing results. |
| `pairs.csv` | Candidate minus matched control on the same clip and pass. A/B use base, C uses LIVE, D uses 128, E uses prompt off, F uses floating. Check both improvements and regressions. |
| `device.json`, `startups.csv` | Build fingerprints, load and first-decode times, device, thread count, model hashes and sizes. Startup includes verification overhead. |
| Each block | `plan.json` holds references and order. `events.jsonl` holds timing and individual calls. `outputs.jsonl` holds raw text separately. |

Word error rate divides word edits by reference words after lowercasing and punctuation normalization. Digits and spelled numbers stay distinct. Unwanted text on empty controls has its own denominator. Consecutive repeated phrases of four or more words are flagged for inspection. A rate over 100% is possible with extra words. Compare the six groups equally. Keep call time, correction effort, meaning errors, timing tails and failures separate. Record which settings advance and why. Include a live policy if testing previews.

## Run the floating mic first, then the keyboard

Use one fresh run name per finalist. The example below uses base, a 2-second gate and RMS 128. Substitute the chosen settings, including the same optional `--prompt` on configure and F. Disable unused dictation services. Configure only when the lab is idle because it stops the lab process to switch the cached model.

```sh
python3 bench/device.py configure --serial "$NOTE" --model base --policy AFTER_2S --rms 128
python3 bench/run.py F --serial "$NOTE" --run finalist1 --interface floating --model base --policy AFTER_2S --rms 128
python3 bench/device.py G --serial "$NOTE" --run finalist1 --interface floating
python3 bench/report.py finalist1 --email
```

F uses the same paced frames and a real Android EditText in the test process. It times the commit request and verifies final text and composition. The floating and background controls both use a local input connection. G drives scripted callbacks with simulated audio, focus changes and permission decisions. It tests silence, quiet edges, busy release, selected text cancellation, cursor movement, field changes, returning to the app, another press, password fields and denied access. F and G do not exercise the system accessibility or keyboard IPC path. Visible e-ink refresh and the actual service behavior require H and I.

**Complete the floating rows in H and I first.** On Android 13 or later, open **Whisper PTT Lab**, allow microphone access and enable **PTT Lab floating mic** in Accessibility for the live test. Keep your normal keyboard. Then turn off the floating mic before the keyboard runs.

```sh
python3 bench/run.py F --serial "$NOTE" --run finalist1 --interface keyboard --model base --policy AFTER_2S --rms 128
python3 bench/device.py G --serial "$NOTE" --run finalist1 --interface keyboard
python3 bench/report.py finalist1 --email
```

For the remaining live tests, enable and select **PTT Lab dictation** in Android keyboard settings. The mode button cycles Background, Separate and Inline. Inline uses composing text and falls back to a separate preview for an existing selection. Use Cancel to discard a hold and Keyboards to return to the usual keyboard. Restore the previous keyboard after testing. The keyboard has no send action.

### Live email worksheet

Use only unsent, recipient-free test drafts. Preserve an untouched copy of each starting draft. Fill `email.csv` in the supplied order. H repeats six fresh scripts across paths with consistent room and microphone distance. I checks a subject followed by switching fields mid-result, replacing a selected phrase, and replying above a signature and quote. Check spacing, punctuation, line breaks, focus, cursor and surrounding text. Retain out-of-range attempts and append replacements with unique IDs.

Record the email app version, device settings, refresh mode, microphone position and environment in `setup`. Use frame numbers from a single external recording of the test area, with its `fps`. Mark `verified=1` only when the stable final text is observable. An unchanged inline preview may require a separate completion signal. Mark abandoned drafts and leave missing times blank. Record the actual spoken wording, first result, edit time, retries, preview usefulness and meaning changes after checking the draft. Rerun `python3 bench/report.py finalist1` to compute `email_results.csv`. Never combine camera times with app clock values. A logged insertion request alone cannot establish a visible insertion.
