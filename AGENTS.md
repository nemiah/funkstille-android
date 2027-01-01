# AGENTS.md — Funkstille Android (Kid App)

Guidance for coding agents working in this repo. This app is the
enforcement endpoint of a parental-control system — regressions here are
visible to a real child and a real parent within seconds. Read first.

## Stack and rules

- Kotlin, **plain Views** (no Compose), minSdk 26, targetSdk 36,
  AGP 9.x with built-in Kotlin (there is **no** `kotlin-android` plugin —
  don't add one)
- OkHttp for REST/SSE; coroutines for loops
- **No Firebase, no Google Play Services, no GMS dependencies** — platform
  APIs only (LocationManager, MediaSession, AccessibilityService, …)
- Language follows the system automatically: `res/values/strings.xml` holds
  the **English base** (fallback for every non-German locale) and
  `res/values-de/strings.xml` the German translation. Android picks the
  match by itself — no manual locale check in code. Android 13+ per-app
  language selection (Settings → Apps → Funkstille → Sprache) still
  overrides the system locale; `res/xml/locales_config.xml` declares
  `de` + `en`. Event-feed messages sent to the parent console
  (`PbApi.postEvent`) stay German on purpose — the parent reads them, not
  the kid, so they must NOT follow the device locale. Never hardcode
  German/English UI text in Kotlin (extract to both string files instead).

## Build

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Backend URL: `BuildConfig.FUNKSTILLE_URL`, sourced from `local.properties`
(`funkstilleUrl=https://…`, gitignored) with default `https://funkstille.app`
— see `app/build.gradle`. Never hardcode a server URL in Kotlin.

## Component map

| File | Role |
|---|---|
| `MainActivity.kt` | pairing, status view, parent PIN gate (`showGateDialog`), gate menu, admin activation |
| `SyncService.kt` | foreground service: OkHttp SSE client, watcher loop (block overlays), command processing + 5-min fallback poll, heartbeat, window overlay |
| `PolicyEngine.kt` (`Engine`) | **the decision machine** — see below |
| `Policy.kt` / `Store.kt` | policy cache (persisted JSON) / prefs-backed state |
| `FgWatchService.kt` | AccessibilityService: foreground detection + settings-open tamper events |
| `MediaWatchService.kt` | NotificationListener: finds playing MediaSession (token from MediaStyle extras `"android.mediaSession"`), pause enforcement, music budget ticking |
| `BlockOverlayActivity.kt` | full-screen block (reasons: block/budgets/app/remote_lock/protected with PIN row) |
| `BudgetTileService.kt` | Quick-settings tile: remaining screen time in the shade (no permission; watcher nudges it every 30 s) |
| `BudgetWidget.kt` | Home-screen widget: both budget blocks on any launcher (RemoteViews, per-instance bg color, watcher pushes on minute flips) |
| `WidgetConfigActivity.kt` | widget placement config (background color, stored per AppWidgetId in the "widgets" prefs) |
| `GateLockActivity.kt` | PIN wall over admin-disable flows |
| `KidDeviceAdminReceiver.kt` / `BackupAdminReceiver.kt` | two independent device admins (uninstall protection) |
| `OwnerProvisioner.kt` | device-owner tier detection/apply |
| `CounterReporter.kt`, `UsageReporter.kt`, `Locator.kt`, `PbApi.kt` | counters → server, usage events, on-demand location, REST |

## The decision machine — order matters

`Engine.decide(context, pkg)` evaluates in this exact order:

1. `remoteLocked` → block (critical packages still allowed)
2. `paused()` (Store.pauseUntilMs or server `paused_until`) → allow all
3. critical system surfaces (launcher, dialer, systemui) → allow
4. **protected surfaces** (`com.android.settings`, `com.android.packageinstaller`,
   `com.google.android.packageinstaller`) → block unless
   `Store.settingsGraceUntil` is in the future (10-min window after a
   correct PIN, or a global pause) → reason `"protected"`
5. policy `app_rules` (`blocked`/`available`/`restricted`/`music`/`screen`/`both`)
6. time blocks (`Zeitfenster`, with `include_available`/`music_allowed`)
7. budgets (`screen_budget`, `music_budget`)

Anything that changes enforcement must go through `decide()` — the block
overlay, the media pause loop, and the PiP silencing all share it.

## Enforcement invariants

- **Media silencing**: every 2 s the media watcher pauses ANY app whose
  `decide()` is blocked — foreground, background, PiP, notification
  play-button replays included. Only apps with rule `music`/`both`
  (`Engine.isMusicManaged`) tick the music budget.
- **Counters**: `screenUsedMs`/`musicUsedMs` reset at local midnight via
  the `counterDay` key; reported to the server on minute-flip via
  `CounterReporter.maybeReport`. Two hard rules: (1) `tickScreen` may only
  run while the display is interactive (`PowerManager.isInteractive`) — the
  a11y service keeps reporting the last foreground app after the screen goes
  off, so an unattended music app (`rule both`) would otherwise drain the
  screen budget all night; `tickMusic` stays playback-gated and
  display-independent. (2) `tickScreen`/`tickMusic` call
  `Engine.ensureCountersLoaded()` first — `persistCounters()` writes BOTH
  counters, and MediaWatch can tick in a process where nothing ever loaded
  the persisted state (fresh process after `install -r`), silently
  overwriting the screen counter with 0.
- **PIN gate**: ALL PIN surfaces share `Gate.registerFail()` / `Gate.reset()`
  and `Store.gateFails`/`gateLockedUntil` (escalating 5 s → 15 min cap,
  persisted, survives force-stop). Never implement a second lockout.
- **FGS trap (shipped once, don't reintroduce)**: `SyncService.onStartCommand`
  must try/catch `startForeground(...location|specialUse...)` and fall back
  to `specialUse`-only on `SecurityException` — background restarts (after
  force-stop) are not an "eligible state" for location FGS on Android 14+.
  Without the fallback the app crash-loops via the WorkManager watchdog.
- **OEM reality**: `DeviceAdminReceiver.onDisableRequested` is NOT
  guaranteed to fire (Nothing OS' "Deactivate & uninstall" bypasses the
  dialog entirely). That is why *protected surfaces* exist — never make
  uninstall protection depend solely on receiver callbacks.
- **Tablet layout**: `layout-sw600dp/activity_main.xml` is a FULL variant of
  the phone layout (left half = wordmark with the lotus at 80% column width,
  right half = buttons, budget bars, sync, setup checklist). Keep BOTH layout
  files in sync when touching `activity_main.xml`. Button lookups must use
  activity-wide `findViewById`, never container-scoped ones — the gate
  button lives outside `statusBox` on tablets (a scoped lookup crashed the
  app in a launch loop once).
  **plus** the instant SAW cover (`ProtectWall`, driven by the a11y event
  stream). The wall carries a PIN row (parent unlocks a 10-min grace,
  `Store.settingsGraceUntil`) with three hard-won rules: (1) BACK is
  swallowed — Nothing OS never calls legacy `onBackPressed`, only the
  `OnBackInvokedCallback` counts; (2) the re-check loop ignores the
  keyboard/other windows (the IME opening looked like "foreground became
  allowed" and self-dismissed the wall once); (3) the lockout ticker must
  run for the WALL's lifetime — locks begin at any time (wrong PIN typed
  later), a once-at-onCreate ticker never sees them and the input stays
  disabled forever. Wrong PINs use the shared Gate escalation; the
  keyboard's action key (`imeOptions=actionDone` → `setOnEditorActionListener`)
  is the reliable confirm path during adb tests. Relaunch guards check
  `BlockOverlayActivity.protectedWallVisible`, never "instance exists".
- **Realtime**: SSE via POST `/api/realtime`, `subscriptions` is an array
  of topic strings with urlencoded filters; plus 5-min fallback polling.
- Device token lives in plain SharedPreferences (known limitation).

## Device testing quirks (Nothing OS / CMF Phone 1)

- Settings deep links differ from AOSP: device admin lives at
  `com.android.settings/.applications.specialaccess.deviceadmin.DeviceAdminAdd`;
  starting it for an already-active admin instantly finishes.
- Scripted UI tests must wake + unlock first (`input keyevent KEYCODE_WAKEUP`,
  `input keyevent 82`) — activities silently vanish behind the keyguard.
- **Soft keyboard vs. the wall**: on this device (edge-to-edge Android 15)
  neither `adjustResize` nor `adjustPan` rescues a TALL centered layout —
  the PIN row must sit ABOVE the budget bars in `activity_block.xml` so it
  is constructively above the keyboard zone. `applyImeInsetPadding` (Ui.kt)
  adds the IME height as bottom padding on top of that. Keep the PIN row
  in the upper half, whatever else the layout changes.
- `uiautomator dump` + `adb pull` is the reliable way to assert UI state;
  check `dumpsys device_policy` for admin state, `dumpsys window` for focus.
- After a reinstall, re-grant everything (see README adb block) and re-activate
  BOTH admins (`dpm set-active-admin`). A package update also STOPS
  `SyncService` (BootReceiver does not fire on updates) — `scripts/setup-phone.sh`
  starts and verifies it via a MainActivity launch + HOME since the watcher
  loop is the only thing that keeps the counters ticking and apps blocked.

## License

MIT.
