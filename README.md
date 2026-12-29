# Vosk Assistant (Android Kotlin — CLI Gradle)

Lightweight Android Kotlin project (`minSdk 26`, `targetSdk 34`) that runs offline speech recognition with `com.alphacephei:vosk-android:0.3.47` inside a persistent foreground service.

## Structure

- `app/build.gradle.kts` — Dependencies for `vosk-android:0.3.47` and `kotlinx-coroutines-android`.
- `app/src/main/AndroidManifest.xml` — Declares `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `WAKE_LOCK`, and `POST_NOTIFICATIONS`.
- `app/src/main/java/com/example/voskassistant/MainActivity.kt` — Minimal UI with a single "Start / Stop Assistant" toggle button that requests microphone permission at runtime and starts/stops the service.
- `app/src/main/java/com/example/voskassistant/VoskForegroundService.kt` — Foreground service (`microphone` type) that unpacks `assets/model-en-in` on a background coroutine, initializes the Vosk `Model` / `Recognizer` / `SpeechService` at 16 kHz, and listens continuously off the UI thread.
- `app/src/main/assets/model-en-in/` — Place the extracted offline Vosk Indian English model contents here.

## Setup Vosk Model

1. Download `vosk-model-small-en-in-0.4.zip` from https://alphacephei.com/vosk/models.
2. Extract its contents **directly** into `app/src/main/assets/model-en-in/` so `app/src/main/assets/model-en-in/uuid` exists (alongside `am/`, `conf/`, `graph/`, `ivector/`).

## Build from Command Line

```bash
./gradlew assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

Install on a connected device/emulator:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
