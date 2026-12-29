# Sanket Latch Mic (Android)

Standalone native Kotlin Android app for **Sanket PTT** that keeps capturing the phone's microphone and transmitting to a relay channel (default: `VIRTUAL`) even while the phone screen is **locked**.

Built specifically so audio playing on the same phone (for example YouTube Premium playing while locked) is captured and transmitted continuously without Android suspending the mic.

## Architecture (Modular)

- `:core-protocol` (pure Kotlin/JVM library, unit-tested without Android):
  - `RelayConfig` — relay URL, channel defaults, 57 s segment margin, retry timings
  - `RelayApiClient` — REST client (`/api/auth/login`, `/api/rooms`, `/api/rooms/{id}/join`, `/api/transcription`, `/api/rooms/{id}/clips`)
  - `RelaySocketClient` — Socket.IO v4 client (`room:join`, `ptt:request`, `ptt:release`, speaker/clip events)
  - `LatchEngine` — transmit state machine (PTT hold + Latch toggle, 57 s auto-resegment, configurable auto-release, busy retry backoff)
  - `WavEncoder` — 16 kHz mono 16-bit PCM -> WAV + Base64
  - `TranscriptFilter` — hides duplicate same-script translations
- `:app` (Android application, minSdk 26, targetSdk 34):
  - `storage/AuthStore` — encrypted token & preferences storage
  - `audio/AudioCaptureEngine` — native `AudioRecord` (`UNPROCESSED` -> `VOICE_RECOGNITION` -> `MIC`) with AEC/NS/AGC explicitly disabled in Latch mode
  - `service/LatchForegroundService` — `foregroundServiceType="microphone"` service owning the socket, mic, `PARTIAL_WAKE_LOCK`, `WifiLock`, and persistent notification with a **Stop Latch** button
  - `service/TranscriptPoller` — polls room clips every 4 s + instant refresh on `clip:saved`
  - `ui/MainActivity` + `ui/TranscriptAdapter` — login, channel picker, big Hold-to-Talk PTT button + Latch Mic toggle beside it, VU meter, battery optimization exemption prompt, live transcripts, and debug log

## Build

```bash
./gradlew :core-protocol:test
./gradlew :app:assembleDebug
```
