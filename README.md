# Framing Assistant POC (Android 11 / API 30)

Complete Gradle project (no wrapper needed for the GitHub build).

## Option A - GitHub builds the APK
1. Upload everything in this folder to your repo (including the hidden `.github` folder).
2. Open the repo > Actions tab > "Build debug APK" > wait for the green tick (3-6 min).
3. Click the finished run > Artifacts > download `framing-assistant-debug-apk` (zip) > unzip > `app-debug.apk`.
4. Copy the APK to the phone, open it, allow "install unknown apps" for your file manager/browser.

## Option B - Android Studio
File > Open this folder > Sync > connect phone with USB debugging > Run.

## Test
Tap a white detection box to lock. Follow the HUD. Hold perfect framing for 1.5 s to auto-capture
(saved in Pictures/FramingAssistant). "Unlock" clears the lock.
Tuning constants: CompositionAnalyzer.companion.
