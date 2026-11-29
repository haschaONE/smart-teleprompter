# Smart Teleprompter: Android fork

Fork of [Voumellis/smart-teleprompter](https://github.com/Voumellis/smart-teleprompter)
(web teleprompter with voice tracking), turned into an Android APK with Capacitor.

- `origin` = github.com/haschaONE/smart-teleprompter (our fork)
- `upstream` = github.com/Voumellis/smart-teleprompter (original web app)
- Machine-specific notes (phone, adb, signing backup, toolchain paths) are in
  `CLAUDE.local.md`. That file is gitignored, so read it if it exists.

## Goal and user priorities

- The app should work like the web version, but run on an older Xiaomi phone (HyperOS).
- Videos are recorded in **English**. Optimize recognition for en-US; German is not a priority.
- Tracking must be fast and continuous: no mic toggling or beeps, and no need to repeat words.
- The phone has one mic: a **DJI Mic 2** USB-C receiver. The app records the audio
  itself while prompting, so the audio for the video comes out of the app.
- At startup the user picks the mic in a picker and sees that it is detected.

## Architecture (what we added on top of upstream)

| Area | Files |
|---|---|
| Capacitor shell | `capacitor.config.json` (appId `app.smartteleprompter.android`, webDir `dist-android`), `android/` |
| Native speech plugin | `android/app/src/main/java/app/smartteleprompter/android/SpeechPlugin.java` (`NativeSpeech`) |
| Offline recognizer | `VoskEngine.java`. Vosk small en-us 0.15 model in assets, grammar limited to script words plus `[unk]`. AudioRecord VOICE_RECOGNITION at 48 kHz, downsampled to 16 kHz |
| Recording | `TakeWriter.java`. 16-bit mono WAV, 48 kHz, published to `Music/Smart Teleprompter`. Crash leftovers are recovered at startup |
| Mic selection | `MicDevices.java`. Device key is `type:productName:address`. Auto preference: USB > wired > BLE > SCO > built-in |
| JS bridge | `src/native/nativeSpeech.js`, `recorder.js`, `speechRecognitionShim.js` (Web Speech API replacement), `MicPicker.jsx` |
| App changes | `src/App.jsx`: REC button and badge, MicPicker in the toolbar, watchdog disabled on native, look-ahead bounded pair search. `src/main.jsx`: shim import, no service worker on native |
| Build scripts | `scripts/fetch-vosk-model.mjs` (model download, gitignored), `scripts/prepare-android-web.mjs` |

Plugin API:

- **Methods:** `start`, `stop`, `startRecording`, `stopRecording`, `listMicrophones`, `selectMicrophone({key})`, `setMicTest({on})`
- **Events:** `start`, `result`, `error`, `end`, `modelProgress`, `recordingStopped`, `micLevel`, `micRouted`, `micDevicesChanged`

## Design decisions and why

- **Vosk over Android SpeechRecognizer:** the system recognizer restarts every utterance, which causes the beep, the gap and the lag. Vosk streams continuously and offline. Android SpeechRecognizer is only the fallback for non-English languages.
- **Script grammar:** recognition is limited to the words in the script. This gives much better accuracy for reading a known text.
- **`deliveredCount` in the shim:** each word is emitted only once per utterance, with up to 2 words of context and marked final. Re-emitting revised words made the tracker jump ahead to a later repeat of the same phrase.
- **Pair search bounded by `lookaheadWindow`:** this stops jumps to later repeats of a phrase (for example "earn screen time").
- **HyperOS quirks:**
  - `AudioManager.getDevices()` returns nothing on threads without a Looper, so mic resolution runs on the main thread.
  - `getRoutedDevice()` is null for USB, so the code falls back to the preferred device.
- **Native recording, not WebView MediaRecorder:** there is only one mic. The recognizer and the take writer share the same AudioRecord.
- **ABIs:** only arm64-v8a and armeabi-v7a are built. JNA 5.18.1 aar plus vosk-android 0.3.75 give 16 KB page support.

## Build and install

```bash
npm install
npm run build:android            # model fetch + vite build + cap sync
cd android && ./gradlew assembleRelease   # needs JAVA_HOME = JDK 21
adb install -r app/build/outputs/apk/release/app-release.apk
```

- **Release signing:** reads `android/keystore.properties` plus `android/release.jks`. Both are gitignored and must never be committed. Lose them and future APKs can't update the installed app; you'd have to uninstall first, which deletes the app's data but not the recordings in Music.
- **Version:** bump `versionCode`/`versionName` in `android/app/build.gradle` for every install. The current release is 2.5.0, versionCode 4.
- **Emulator:** AVD `tp_test` must run with `-no-audio`, because the host mic crashes it.

## Status / open ideas

- Done and tested on the phone: voice tracking, WAV recording, mic picker with DJI detection.
- Possible next steps:
  - Gain or normalization option for takes (the DJI signal comes in around −31 dBFS RMS).
  - Pull upstream updates now and then: `git fetch upstream && git merge upstream/main`.
