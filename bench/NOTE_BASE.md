# Whisper base on the Note Air4 C

27 December 2026 · Android 13 · Six decoder threads · Clean main build `3182e7b`

**Keep LIVE with previews off and normal fallback for the next voice tests.** All three policies that could process speech during a hold produced identical text. Waiting for release improved accuracy on this sample, but the median wait across seven longer messages rose from 1.23 to 4.80 seconds. On the 91.66-second message the wait rose from 1.33 to 25.54 seconds.

## Coverage

| Test | Recorded | Included | Basis |
|---|---:|---:|---|
| Accelerated regression | 72 | 69 | 23 clips × 3 passes |
| Fallback comparison | 12 | 8 | 2 clips × 2 settings × 2 passes |
| Editor recovery | 6 | 6 | 3 forced timeouts paired with 3 follow-up replies |
| Paced timing | 57 | 44 | 11 clips × 4 policies × 1 complete pass |
| Total | 147 | 127 | 144 completed transcriptions and 3 planned timeouts recorded |

The original schedule had 186 trials. The 75.555-second recording (`public-6-4`) had run 11 times before the scope changed. Those rows are excluded and four further runs were skipped. To finish sooner, the second timing pass was stopped after nine complete repeats. The other 35 have no completed record. Android reported a process stop when the lab was deliberately terminated. All nine saved repeats matched their first-pass text and are excluded from comparisons. No other timed trial failed. The two additional native recovery tests passed outside the trial count.

## Release to final transcript

Paced replay measured simulated release to final transcript with no deadline. Each policy heard the same 11 recordings. Only the recovery tests below measured insertion in a controlled editor. The p95 equals the maximum for these small groups.

| Start policy | Median | Slowest | Slowest excluding “lectures” | Word edits / 633 | Pooled WER | Equal-duration WER |
|---|---:|---:|---:|---:|---:|---:|
| LIVE | 0.965 s | 44.04 s | 1.64 s | 61 | 9.64% | 50.26% |
| After 2 s | 0.974 s | 44.98 s | 1.77 s | 61 | 9.64% | 50.26% |
| After 5 s | 0.968 s | 44.37 s | 1.78 s | 61 | 9.64% | 50.26% |
| Release only | 4.547 s | 44.04 s | 25.54 s | 50 | 7.90% | 48.89% |

LIVE can decode at a pause or a segment boundary. The delayed policies temporarily block that behavior. All four policies decoded the four short holds in one call each. Three short messages finished within 0.91 seconds on every policy. The other one was “lectures.”

| Hold length | Clips | LIVE median | After 2 s | After 5 s | Release only | Edits, LIVE vs release |
|---|---:|---:|---:|---:|---:|---:|
| Under 2 s | 2 | 22.39 s | 22.86 s | 22.55 s | 22.39 s | 8 vs 8 |
| 2 to under 5 s | 2 | 0.88 s | 0.89 s | 0.89 s | 0.88 s | 0 vs 0 |
| 5 to under 15 s | 2 | 1.02 s | 1.01 s | 1.00 s | 2.09 s | 4 vs 1 |
| 15 to under 30 s | 2 | 1.19 s | 1.23 s | 1.20 s | 4.67 s | 15 vs 14 |
| 30 to 60 s | 2 | 1.24 s | 1.31 s | 1.30 s | 11.55 s | 15 vs 15 |
| Over 60 s | 1 | 1.33 s | 1.33 s | 1.34 s | 25.54 s | 19 vs 12 |

Seven of the 11 fewer word edits with release-only decoding came from the longest recording. With LIVE, a 10-second clip repeated “done” at a segment boundary. Waiting for release avoided that duplication. A useful next test is to check segment joins in personal dictation. The few milliseconds separating LIVE and the delayed policies do not establish a speed winner.

## Stalls and recovery

The 1.535-second clip “lectures” accounted for every LIVE wait longer than two seconds. In separate fallback trials, normal decoding took 44.76–45.77 seconds and returned eight copies. Disabling fallback reduced that to 3.57–4.04 seconds but returned 220 copies. Keep normal fallback and the provisional timeout while testing more short messages.

| Enforced deadline | Editor ready after release | Timeout commits | Next reply inserted after release |
|---|---:|---:|---:|
| 2 s | 2.032 s | 0 | 0.751 s |
| 3 s | 3.007 s | 0 | 0.746 s |
| 5 s | 5.037 s | 0 | 0.747 s |

Each timeout preserved the field. Each next reply committed exactly once, with “deer” in place of “dear.” In a separate native test, aborting early took 1.61–1.62 seconds to free the worker. Deadlines are cooperative.

With the observed unrestricted timings, 2, 3 and 5 second short-hold limits would all catch only “lectures.” These four short clips cannot distinguish which deadline best protects real speech. The 10-second per-call limit would also affect three long release-only trials, versus zero long LIVE trials. These are projections. Only the three recovery deadlines above were enforced.

## Regression and interpretation

All 69 included accelerated transcripts matched the earlier Note base run byte for byte. Total decoder work fell from 1,649.69 to 526.63 seconds (68.1%) across matched clips. The earlier run used another build with previews enabled and a modified checkout. The comparison measures decoder time across builds and cannot isolate the effect of previews.

The 23 first-pass clips had 127 word edits in 1,454 reference words (8.73% pooled WER, 25.88% averaging the six duration groups equally). Four were exact after normalization. Each group’s WER divides edits by reference words. Insertions can push WER above 100%. In the paced subset the shortest group had eight errors in three words, which explains its large effect on equal-duration WER. Excluding “lectures” changes LIVE paced WER to 8.54% pooled and 14.15% equal-duration.

All trials used English, a warm base model, RMS 128, no prompt and no optional previews. The seed was 1729. Android reported thermal status zero for every recorded attempt. Trial IDs, device and model identity, outputs, audio consumption and decoder calls were checked, with the partial second pass checked against its saved schedule prefix.

To reproduce the comparison, use the [base run commands](BASE.md#public-runs) with seed 1729. For timing, pass `--blocks 1` on a fresh run. Omit `public-6-4` from all summaries and compare the accelerated outputs to the [earlier Note run](PILOT.md#stage-a-follow-up-on-the-note) by clip and pass. The stock summaries include every completed block. The tables here apply those exclusions before scoring.

Source recordings were [Mini LibriSpeech dev-clean-2](https://www.openslr.org/31/) by V. Panayotov et al., [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), converted to mono 16 kHz PCM and joined within chapters. These results leave personal speech, home and office noise, actual corrections, meaning changes and visible insertion into email unmeasured.
