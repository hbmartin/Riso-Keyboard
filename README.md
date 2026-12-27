# Riso Keyboard for Android

Tap or hold the floating microphone to dictate English with your usual keyboard. Whisper runs locally. The regular app uses the multilingual `base` model with English decoding. The optional [PTT Lab](bench/README.md) installs alongside it and retains the three-model comparison, recorder and editor experiments.

## Build the regular app

Keep this Android project inside the full whisper.cpp source tree. Use the [lab prerequisites](bench/README.md#set-up-once). Put [ggml-base.bin](https://huggingface.co/ggerganov/whisper.cpp/blob/main/ggml-base.bin) in `.ptt-lab/models/` or pass `-PwhisperBaseModel=/absolute/path/to/ggml-base.bin`. The build also honors `PTT_DIR`. Gradle checks the model SHA-256 and packages just that model and the JFK demo sample.

```sh
./gradlew -Pandroid.injected.build.abi=arm64-v8a -Pandroid.injected.testOnly=false \
  :app:assembleRelease :app:testDebugUnitTest
```

This project's release variant uses the local debug signing key for device testing. See the [Note Air4 C results](bench/NOTE_BASE.md) for the speed and accuracy tradeoffs and [Base tuning and recovery](bench/BASE.md) for the remaining personal and email checks.

## Floating push to talk

On Android 13 or newer, turn on **Floating push to talk** in Whisper and enable **Whisper push to talk** in Android Accessibility. Focus an editable text field. The mic stays hidden for password fields. Your regular keyboard stays active.

| Action | Result |
|---|---|
| Tap the mic | Start hands-free dictation. Tap the stop icon to insert or × to discard. |
| Hold the mic | Speak immediately. Release to insert. Slide toward the center and release to discard. Slide back before releasing to keep the take. |
| Drag vertically as you touch the mic | Move it along the edge. The app remembers the height and discards any audio from the drag. |
| Tap Undo | Revert the last verified insertion, including text it replaced. |

**Floating mic settings** lets you choose the left or right edge. The default is right in normal portrait on the Note Air4 C. The touch target stays at the edge as the recording timer expands inward. A press lasting 300 ms or more counts as a hold. Hands-free recording finishes after 10 seconds of continuous silence by default. You can choose 5, 10, 15, 30 or 60 seconds. A held press stays under your control.

The mic inserts Whisper’s text without adding spaces or rewriting punctuation. Moving the cursor, changing fields or locking the screen cancels the take. The screen stays on until the take ends. A short timeout offers a retry. A longer interruption can insert the completed beginning once and warn that the ending is missing.

Undo appears for up to five seconds when the editor confirms the exact insertion. The mic temporarily keeps a small window of nearby text and any replaced text in memory. It checks the same text and selection again before undoing. A new take, a cursor or field change, or expiry clears the offer. Editors that withhold the necessary context and replacements or insertions over 2,048 UTF-16 units skip Undo.

For diagnostics, reproduce the issue and collect the setup, microphone, decode, and insertion events with:

```sh
adb logcat -v threadtime -s WhisperPushToTalk WhisperAudio
```

Match a hold, its frame counts, and its release-to-commit-request and release-to-ready times using the `capture` number. These tags log session metadata and timings. Speech and transcript text stay out of those logs.

<img width="300" alt="image" src="https://user-images.githubusercontent.com/1670775/221613663-a17bf770-27ef-45ab-9a46-a5f99ba65d2a.jpg">
