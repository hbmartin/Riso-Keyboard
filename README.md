# Riso Keyboard for Android

Hold the floating microphone to dictate English into an editable field with your usual keyboard. Whisper runs locally. The regular app uses the multilingual `base` model with English decoding. The optional [PTT Lab](bench/README.md) installs alongside it and retains the three-model comparison, recorder and editor experiments.

## Build the regular app

Keep this Android project inside the full whisper.cpp source tree. Use the [lab prerequisites](bench/README.md#set-up-once). Put [ggml-base.bin](https://huggingface.co/ggerganov/whisper.cpp/blob/main/ggml-base.bin) in `.ptt-lab/models/` or pass `-PwhisperBaseModel=/absolute/path/to/ggml-base.bin`. The build also honors `PTT_DIR`. Gradle checks the model SHA-256 and packages just that model and the JFK demo sample.

```sh
./gradlew -Pandroid.injected.build.abi=arm64-v8a -Pandroid.injected.testOnly=false \
  :app:assembleRelease :app:testDebugUnitTest
```

This project's release variant uses the local debug signing key for device testing. See the [Note Air4 C results](bench/NOTE_BASE.md) for the speed and accuracy tradeoffs and [Base tuning and recovery](bench/BASE.md) for the remaining personal and email checks.

## Floating push to talk

On Android 13 or newer, turn on **Floating push to talk** in Whisper and enable **Whisper push to talk** in Android Accessibility. Focus a text field, hold **Hold to talk**, and release to insert the transcript at the cursor. Your regular keyboard stays active.

The mic keeps confirmed text in memory until you release it. If decoding stalls during a hold, the mic stops listening and asks you to release. A short timeout offers a retry. A longer hold can insert the completed beginning once and warn that the ending is missing. Changing fields or moving the cursor cancels the whole hold. A successful transcript keeps repeated words.

For diagnostics, reproduce the issue and collect the setup, microphone, decode, and insertion events with:

```sh
adb logcat -v threadtime -s WhisperPushToTalk WhisperAudio
```

Match a hold, its frame counts, and its release-to-commit-request and release-to-ready times using the `capture` number. These tags log session metadata and timings. Speech and transcript text stay out of those logs.

<img width="300" alt="image" src="https://user-images.githubusercontent.com/1670775/221613663-a17bf770-27ef-45ab-9a46-a5f99ba65d2a.jpg">
