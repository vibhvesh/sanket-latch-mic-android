# Sanket Latch Mic (Android)

## v2.0.0: WebView wrapper around the web Latch Mic page

v2 shows the existing web page **https://vibhvesh.github.io/sanket-latch-mic/** full-screen inside a WebView, so the interface, latch behaviour, live audio to listeners, in-page playback and live transcripts are exactly the web version. Native code only keeps the page, its microphone and playback running while the phone is locked.

The v1 native UI and protocol code (`ui/TranscriptAdapter`, `service/LatchForegroundService`, `audio/`, `storage/`, `:core-protocol`) is still in the repo but is not used or declared in the manifest.

### Modules (`app/src/main/java/com/sanketptt/latchmic/`)

- `ui/MainActivity`: full-screen WebView host. Never calls `webView.onPause()` / `pauseTimers()`. Back goes back in WebView history or moves the task to the back. Starts the keep-alive service while visible.
- `web/WebConfig`: page URL constant, allowed hosts, bridge name.
- `web/WebViewSetup`: WebView settings (JS, DOM storage, autoplay without gesture, no mixed content), renderer priority IMPORTANT and not waived, cookies, `AUDIO_CAPTURE` permission grant for the page once RECORD_AUDIO is granted, document-start injection.
- `web/PageScripts`: JavaScript injected by the app (the web repo is unchanged):
  - harmless dummy Screen Wake Lock for the page,
  - login persistence: the page keeps its token in sessionStorage, mirrored to localStorage and restored on the next app start; cleared on Sign out,
  - state watcher that calls the bridge.
- `web/NativeBridge`: `window.SanketNative` with `latchState(boolean)` and `status(json)`.
- `service/KeepAliveService`: foreground service `microphone|mediaPlayback`, persistent notification with a **Stop** action that releases the latch inside the page.
- `power/KeepAliveLocks`: PARTIAL_WAKE_LOCK + WifiLock while the service runs.
- `permissions/AppPermissions`: runtime mic/notification permissions and a one-time battery-optimisation exemption request.

Same package id (`com.sanketptt.latchmic`) and signing key as v1, so v2 installs as an update.

## Build

```bash
./gradlew :app:assembleRelease   # needs keystore.properties + release.jks (not committed)
```
