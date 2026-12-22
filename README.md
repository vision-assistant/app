# Vision Assistant (Android)

An offline-first Vietnamese visual assistance app for Android ARM64 (`minSdk 28`). It combines on-device vision-language reasoning, specialized object/sign/currency detectors, offline speech recognition, and Vietnamese speech synthesis.

## Features

- **Scene Description** — describes visible surroundings in Vietnamese.
- **Read Text (OCR)** — extracts printed text while keeping original language.
- **Visual Q&A** — answers follow-up questions anchored to a captured image via voice or keyboard.
- **Traffic Signs** — recognizes 82 Vietnamese road signs with out-of-distribution fallback and safety blocks on traffic signals.
- **Object Finder** — continuously guides users toward requested objects across left, center, and right regions.
- **Currency Tally** — detects and sums VND banknotes deterministically with non-VND rejection.
- **Accessibility** — TalkBack traversal, 95%–200% font scaling, high-contrast theme, haptic/earcon cues, replay/stop audio button, and optional volume-button shortcuts.

## Screenshots

| Scene Description | Read Text (OCR) | Visual Q&A | Traffic Sign (VN-82) | Sign Fallback (OOD) |
| :---: | :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/scene.png" width="170" alt="Scene Description"> | <img src="docs/screenshots/ocr.png" width="170" alt="Read Text OCR"> | <img src="docs/screenshots/vqa.png" width="170" alt="Visual Q&A"> | <img src="docs/screenshots/sign_vn82.png" width="170" alt="Traffic Sign VN-82"> | <img src="docs/screenshots/sign_ood.png" width="170" alt="Traffic Sign OOD"> |

## Architecture

| Module | Responsibility |
| --- | --- |
| `:app` | Activity entry points, permissions, composition root |
| `:presentation` | Jetpack Compose UI, TalkBack semantics, camera preview |
| `:application` | Session lifecycle, task orchestration, ports |
| `:domain` | Pure Kotlin types and deterministic business rules |
| `:infrastructure-android` | CameraX, audio, OTA provisioning, inference routing |
| `:infrastructure-native` | JNI bridge and C++17 runtime (`libva_native.so`) |

Runtime models and engines are downloaded on first launch from the pinned public release channel configured in [`gradle/release.json`](gradle/release.json) and [`gradle/engines.json`](gradle/engines.json), verified with Ed25519 signatures and SHA-256 checksums.

## Prerequisites

- JDK 17+ (`JAVA_HOME`)
- Android SDK 37, NDK `30.0.16248370`, CMake `4.1.2`
- Python 3.12+
- `sdk.dir` set in `local.properties`

## Build & Test

Run from the repository root:

```bash
# Architecture boundary check + JVM/Robolectric unit tests across all modules
./gradlew :verifyArchitecture :domain:test :application:test :presentation:testDebugUnitTest :infrastructure-android:testDebugUnitTest :infrastructure-native:testDebugUnitTest

# Build debug / release APKs
./gradlew :app:assembleDebug :app:assembleRelease
```

On Windows PowerShell, replace `./gradlew` with `.\gradlew.bat`.

### Native C++ Host Tests

Requires CMake, Ninja, `g++`, and Python packages `numpy`, `onnx`, and `onnxruntime`:

```bash
cmake -S infrastructure-native/src/test/cpp -B build/host -G Ninja -DCMAKE_BUILD_TYPE=Debug
cmake --build build/host -j 2
ctest --test-dir build/host --output-on-failure --no-tests=error
```

### Release Signing

Provide `VA_KEYSTORE_PATH`, `VA_KEYSTORE_PASSWORD`, `VA_KEY_ALIAS`, and `VA_KEY_PASSWORD` via environment variables or `local.properties`. Without them, the release APK is unsigned. Never commit keystores, tokens, or model weights.
