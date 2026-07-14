# CCB PostMessage Repro (crbug.com/533785362)

Minimal Android app reproducing a Custom Tabs `postMessage` regression on **Chrome 150**:
after a **full same-origin document reload**, `CustomTabsSession.postMessage(...)` returns
**-3 (RESULT_FAILURE_MESSAGING_ERROR)** on every attempt and the reloaded page never receives
messages — even though `requestPostMessageChannel()` returns `true` and `onMessageChannelReady()`
fires again. Worked on **Chrome 149** (returned `0`).

Web side (re-registers its `message` listener on every load):
- https://venkata-twa-ccb.onrender.com/  (source: https://github.com/venata1234345/twa-ccb/blob/main/index.html)

## What the app does
`warmup()` → `newSession(callback)` → launch Custom Tab on the verified origin →
on `NAVIGATION_FINISHED` calls `requestPostMessageChannel(origin, origin)` →
on `onMessageChannelReady()` calls `postMessage(...)` and logs the result code
(also shown on screen).

## Build / run
1. Open in Android Studio (or `./gradlew :app:installDebug`).
2. Install on a device with **Chrome 150** (repro) and, for comparison, **Chrome 149** (works).
3. Watch logcat tag `CCBRepro` or the on-screen log.

## Digital Asset Links (required for postMessage)
`requestPostMessageChannel` only works for a **verified** origin. Either:
- Host `/.well-known/assetlinks.json` on the origin containing this app's package name +
  signing SHA-256 (relation `delegate_permission/common.use_as_origin`), **or**
- Launch Chrome once with the verification disabled for the origin:
  ```
  adb shell am set-debug-app --persistent com.android.chrome
  adb shell "echo '_ --disable-digital-asset-link-verification-for-url=https://venkata-twa-ccb.onrender.com' > /data/local/tmp/chrome-command-line"
  ```
  (or use the equivalent Chrome flags for local testing).

## Reproduction steps
1. App launches the tab → `onMessageChannelReady #1 -> postMessage result=0 SUCCESS`.
2. In the page, trigger a **full document reload**: pull-to-refresh (swipe down at top) or `location.reload()`.
3. Observe: `requestPostMessageChannel -> true`, `onMessageChannelReady #2`, but
   `postMessage result=-3 FAILURE_MESSAGING_ERROR` on every subsequent attempt.
4. Only a brand-new `CustomTabsSession` + tab relaunch (tap **Launch tab / new session**) restores messaging.

## Expected vs actual
- **Chrome 149:** `postMessage` returns `0` after the reload; messaging continues.
- **Chrome 150:** `postMessage` returns `-3` after the reload; the web-side port is never
  re-entangled for the reloaded document.
