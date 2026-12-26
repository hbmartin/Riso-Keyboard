A sample Android app using [whisper.cpp](https://github.com/ggerganov/whisper.cpp/) to do voice-to-text transcriptions.

For the English push-to-talk comparison on the Note, use the [PTT Lab test guide](bench/README.md).
The optional debug build installs alongside the regular app and includes the recorder, replay runner,
editor tests and three keyboard display modes.

To use:

1. Select a model from the [whisper.cpp repository](https://github.com/ggerganov/whisper.cpp/tree/master/models).[^1]
2. Copy the model to the "app/src/main/assets/models" folder.
3. Select a sample audio file (for example, [jfk.wav](https://github.com/ggerganov/whisper.cpp/raw/master/samples/jfk.wav)).
4. Copy the sample to the "app/src/main/assets/samples" folder.
5. Select the "release" active build variant, and use Android Studio to run and deploy to your device.
[^1]: I recommend the tiny or base models for running on an Android device.

(PS: Do not move this android project folder individually to other folders, because this android project folder depends on the files of the whole project.)

## Floating push to talk

On Android 13 or newer, turn on **Floating push to talk** in Whisper and enable **Whisper push to talk** in Android Accessibility. Focus a text field, hold **Hold to talk**, and release to insert the transcript at the cursor. Your regular keyboard stays active.

For diagnostics, reproduce the issue and collect the setup, microphone, decode, and insertion events with:

```sh
adb logcat -v threadtime -s WhisperPushToTalk WhisperAudio
```

Match a hold, its frame counts, and its release-to-insert time using the `capture` number. These tags log session metadata and timings. Speech and transcript text stay out of those logs.

<img width="300" alt="image" src="https://user-images.githubusercontent.com/1670775/221613663-a17bf770-27ef-45ab-9a46-a5f99ba65d2a.jpg">
