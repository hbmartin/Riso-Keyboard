# Note Air4 C · First push-to-talk measurements

**Keep the three candidates in the comparison.** The small model inserted faster on both short clips. Only `base.en` chose the intended spelling of “dear.” A separate 10-second example exposed a repeatable problem when the small model decoded in chunks.

These are preliminary checks using public English audiobook speech, Android 13 and six decoder threads. The 24-clip, three-pass benchmark and personal email trials remain open. The [run guide](README.md) explains how to reproduce the checks.

## Two short clips in the controlled editor

| Clip | `base` | `base.en` | `tiny.en-q5_1` |
|---|---:|---:|---:|
| 1.505 s · simulated release to confirmed text | 743 ms | 730 ms | 262 ms |
| Last word of the first clip | deer | dear ✓ | deer |
| 3.500 s · simulated release to confirmed text | 891 ms | 883 ms | 330 ms |
| Word errors on the second clip | 0 | 0 | 0 |

One observation per cell. Each trial used the two-second gate, RMS 128, no prompt and the floating control in a local Android EditText. The first clip decoded once. The second ran one preview and one segment call. All six inserted exactly once with no remaining composition. The clock stops when the editor contains the final text. Real touch, microphone capture, accessibility delivery, physical display refresh and correction time still need live measurement.

## Why the hold policy matters

On `public-3-1`, a 10.02-second clip with a 31-word reference, the small model generated 13 consecutive copies of the opening phrase. I repeated the test on the Note with the same loaded model and the same PCM in live, release, release, live order.

| Policy | Decoder time in the two runs | Calls per run | Copies of opening phrase | First-pass word edits |
|---|---:|---:|---:|---:|
| Live | 16,980 and 17,009 ms | 7 | 13 | 159 / 31 |
| Release only | 882 and 867 ms | 1 | 1 | 1 / 31 |

Both passes produced identical text within each policy. Extra words can drive word error rate above 100%. One small-model failure on a selected example cannot establish how often this happens. Keep the clip as a regression check. The decoder times above sum all calls during accelerated replay. They cannot predict how long a user waits after letting go.

## Six-duration public pilot

Each cell gives total decoder time in seconds and normalized word error rate for a single accelerated replay with the live policy, RMS 128 and no prompt. The pilot preceded the addition of sleep tracking. Treat the long-call timing outliers as provisional.

| Actual hold | `base` | `base.en` | `tiny.en-q5_1` |
|---:|---:|---:|---:|
| 1.505 s | 0.75 s · 50% | 0.74 s · 0% | 0.28 s · 50% |
| 3.500 s | 2.30 s · 0% | 1.76 s · 0% | 0.69 s · 0% |
| 10.020 s | 7.17 s · 9.68% | 8.19 s · 3.23% | 16.84 s · 512.90% |
| 22.330 s | 17.78 s · 9.84% | 17.95 s · 8.20% | 33.30 s · 14.75% |
| 31.700 s | 21.85 s · 7.95% | 20.46 s · 4.55% | 10.03 s · 4.55% |
| 91.660 s | 95.63 s · 8.19% | 134.82 s · 16.38% | 47.49 s · 14.22% |

All 18 attempts finished. Each duration has only one independent message. Short clips amplify individual word errors. Spelled numbers and digits remain distinct. Review the raw text before interpreting a word error as a change of meaning.

The local evidence is under `.ptt-lab/runs/` in `note-pilot`, `note-repetition`, `note-editor-smoke` and `note-final`. Each run has its own summary, call traces, references, output text and APK fingerprints. The public recordings are from [Mini LibriSpeech](https://www.openslr.org/31/), V. Panayotov et al., [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The local corpus manifest identifies the source utterances and joins.
