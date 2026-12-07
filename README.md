# Trance Health

Offline native Android app (Kotlin, plain Android Views, SQLite, foreground service) for tracking Noise Buds Trance battery drain and estimating runtime performance over time.

## Features
- Explicit **Background monitoring** ON/OFF switch + notification **Stop** action; `BootReceiver` restarts monitoring on boot only when enabled.
- Zero polling when earbuds are disconnected; conservative fallback polling (2m → 5m) only while connected, preferring `ACTION_BATTERY_LEVEL_CHANGED` broadcasts, `BluetoothDevice.getBatteryLevel()`, and `BluetoothDevice.getMetadata(...)` fallbacks.
- Honest **Estimated battery performance** (runtime vs. user-rated or best-observed baseline) with sample count and confidence — never claims chemical cell capacity.
- Unavailable Bluetooth readings remain unknown (`--`, `"Battery percentage unavailable"`), never fabricated as `0%`. Manual logging is always available.
- Versioned SQLite migrations (v1 → v2) preserving existing sessions/readings with composite index `idx_readings_sid_t` and bounded lifecycle `events` log.
- Fully offline (`INTERNET` absent) and local-only (`android:allowBackup="false"` with backup/data-extraction exclusions).

## Reproducible Build & Test
Requires JDK 17, Android SDK 34 (`platforms;android-34`, `build-tools;34.0.0`), and Gradle 8.7:

```bash
gradle testDebugUnitTest testReleaseUnitTest lintRelease --no-daemon
gradle assembleDebug --no-daemon
```

For a signed, non-debuggable release APK (`app/build/outputs/apk/release/app-release.apk`), provide signing properties via `keystore.properties` (gitignored) or environment variables (`KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) and run:

```bash
gradle assembleRelease --no-daemon
```
