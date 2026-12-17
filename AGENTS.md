# AGENTS.md — Hush

Android Kotlin single-module app (`:app`, `com.sktr.hush`, minSdk 26 / compile+target 36, Java 17, viewBinding). English strings in default `values/`, Japanese in `values-ja/`; any non-Japanese locale falls back to English.

## Architecture (autoplay blocker)

- `app/src/main/java/com/sktr/hush/BluetoothMonitorService.kt` — foreground service. `ACL_CONNECTED`/A2DP-connected → `suppressAutoplay()`: mute `STREAM_MUSIC` → steal transient audio focus → send `MEDIA_STOP` broadcast + `STOP`/`PAUSE` dispatch while `isMusicActive`, full ~15s window (`POLL_INTERVAL_MS` 1s × `POLL_MAX_ATTEMPTS` 15, no early restore) → release focus first, stay muted and re-stop any resume (`SETTLE_*`), then restore volume; `onDestroy` restores synchronously. Guard stays armed until the first playback start of the connection is handled: the 15s window owns the connect-time start, and `AudioManager.AudioPlaybackCallback` suppresses a later first start (`guardAction`) then disarms, so every later start counts as manual until disconnect. A start while disarmed cancels any active suppression (`RELEASE`) so a manual retry plays immediately. Saved volume adopts upward only (early trigger reads pre-A2DP 0; system per-device volume adopted later). A2DP bypasses the 3s connection dedupe.
- `PlaybackBlocker.kt` — pure logic only (`pauseKeyEvents()`, `stopKeyEvents()`, `shouldContinuePolling()`, `shouldAdoptVolume()`, `settleCountdown()`, `guardAction()`). Keep it Android-framework-free so unit tests stay JVM-only.
- `DebugLog.kt` + `LogStore.kt` — persistent in-app debug log (logcat tag `Hush`, file `hush-debug.log`, 300 entries / 64KB cap). Service writes key events there; `MainActivity` shows it with share/clear. While a device is connected the service logs external `STREAM_MUSIC` volume changes (car absolute volume), connection and guard events; a line identical to the previous one is dropped even though its timestamp differs.
- `MainActivity.kt` — device selection prefs (`PREF_SELECTED_DEVICES`, `PREF_ANY_DEVICE`) + `shouldMonitor()` gating, debug-log dialog, battery-exemption row. Nothing else belongs there.
- Unit tests: `app/src/test/java/com/sktr/hush/`. E2E/screenshots under `app/src/androidTest/` need an emulator — don't run locally by default.

## Do not re-add

- Companion-device association: removed on purpose (its system dialog asks for call/contact sync). Battery exemption (`Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` row) is the replacement reliability path.
- `POST_NOTIFICATIONS`: removed on purpose. The FGS notice stays hidden while denied and blocking still works; the channel is `IMPORTANCE_MIN`. Never request it.
- Extra locales: Japanese strings live in `values-ja/`, English in default `values/` (aapt requires a default, and non-Japanese locales fall back to it). Do not add locales beyond `ja` without user request.
- Upstream history: squashed to a single commit so contributors stay `sktr`-only. Do not push old `BeatBridge` history/tags back.

## Commands

```bash
./gradlew :app:testDebugUnitTest --tests "com.sktr.hush.PlaybackBlockerTest"  # single test class
./gradlew :app:testDebugUnitTest      # all unit tests (fast, run first)
./gradlew :app:lintDebug              # lint (must be clean before commit)
./gradlew :app:assembleDebug          # debug APKs
```

- CI (`main.yml`): unit tests + `assembleDebug` (+ E2E) on push/PR to `main`. CI artifacts are not the delivery path — releases are.
- `version.properties` is the single source for `versionName`/`versionCode`. Don't hardcode versions in `build.gradle.kts`. The `playStore` Gradle property remaps versionCode (`base * 100 + 51`); default builds use ABI-split codes.
- Fresh shells need `export ANDROID_HOME=$HOME/Library/Android/sdk` before any `./gradlew` invocation, otherwise the build fails with "SDK location not found".
- `scripts/` holds shell guards (`test_bluetooth_permission_guard.sh`, `test_lint_fixes.sh`, `test_reproducible_build_config.sh`) — check CI usage before trusting them blindly.

## APK / release gotchas

- ABI splits are on (`isUniversalApk = false`) → `assembleDebug` emits **4 APKs**, no universal: `app/build/outputs/apk/debug/app-{arm64-v8a,armeabi-v7a,x86_64,x86}-debug.apk`. For real-device testing use **arm64-v8a**. CI's artifact path (`app-debug.apk`) does not match split output — don't rely on it.
- **Cut a release on every push, without being asked.** After `git push origin main`: rebuild `./gradlew :app:assembleDebug` at HEAD, then `gh release create hush-preview<N> --prerelease --title "Hush Preview <N>" --notes "<what changed>" app/build/outputs/apk/debug/app-arm64-v8a-debug.apk app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk app/build/outputs/apk/debug/app-x86_64-debug.apk app/build/outputs/apk/debug/app-x86-debug.apk`. `<N>` = highest existing tag + 1 (`gh release list`). Work lands directly on `main`; verify APKs match HEAD before cutting (`aapt2 dump badging` shows `com.sktr.hush` + label `Hush`).
- Launcher icon: keep the glyph inside the adaptive-icon safe zone (content scaled ~0.7 centered in `ic_launcher_foreground.xml`, mirrored in `docs/app-icon.svg`). Full-bleed vectors get cropped by the launcher mask.
- Plan docs live in `docs/superpowers/plans/` — read the matching plan before touching blocker logic.
