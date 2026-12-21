# Funkstille Android (Kid App)

The kid-side app of [Funkstille](https://funkstille.app), a self-hosted
parental-control system. Kotlin, plain Views, OkHttp — **no Firebase, no
Google Play Services, no tracking SDKs**. Talks to exactly one server:
your own [funkstille-backend](https://github.com/nemiah/funkstille-backend)
(PocketBase).

Companion repo for the parent side:
[funkstille-console](https://github.com/nemiah/funkstille-console).

## Features

- Pairing via one-time code (15 min TTL) from the parent console
- Policy sync over SSE (realtime) with periodic fallback polling
- Screen-time budget + music budget (playback detected via MediaSession /
  notification listener — no root, no usage of proprietary APIs)
- Zeitfenster (time blocks) with `music_allowed` / `include_available` flags
- Time grants from parents (+/− minutes), remote pause, remote lock
- Block overlay over disallowed apps: `SYSTEM_ALERT_WINDOW` window
  (immune to background-activity limits) + full-screen activity fallback
- Foreground detection: AccessibilityService primary, UsageStats fallback
- **Media pause enforcement**: a blocked app gets silenced within 2 s —
  foreground, background *and* picture-in-picture (play button spam
  included)
- Find-my-phone ringer (alarm stream, 30 s), on-demand location via the
  platform `LocationManager`
- App catalog sync (names + icons) shown in the console
- Parent PIN gate, hash-synced with the console
  (`sha256("funkstille:v1:" + pin)`), escalating lockout (5 s → 15 min)
- Tamper events to the parent feed: wrong PIN (with attempt count),
  Settings opened, admin-disable attempts
- Two independent device-admin components block plain uninstalls;
  Settings & uninstaller are PIN-walled as *protected surfaces*
- WorkManager watchdog revives the sync service after force-stops

## Build

Point the app at your backend in `local.properties` (gitignored):

```properties
sdk.dir=/path/to/Android/Sdk
funkstilleUrl=https://your-funkstille-host:8443
```

Default if unset: `https://funkstille.app`.

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Languages

English is the string base (`res/values/` — the fallback for every
non-German locale), German ships via `res/values-de/`; Android picks the
match automatically. Android 13+ per-app language selection is declared in
`res/xml/locales_config.xml` — parents can switch the app's language in
system settings (Apps → Funkstille → Sprache) without touching the rest of
the phone. Console-feed events stay German by design (the parent reads
them; the kid's locale must not change the feed).

# Setup on the kid phone

1. Generate a pairing code in the parent console ("Gerät koppeln"),
   enter it in the app.
2. Grant the app its runtime pieces (the setup card links each one):
   - **Nutzungszugriff** (usage access) — screen-time reporting
   - **Medienzugriff** (notification listener) — music budget via MediaSession
   - **Über anderen Apps** (display over other apps) — block overlay
   - **Bedienungshilfen** (accessibility, `FgWatchService`) — reliable
     foreground detection
   - **Akku-Ausnahme** — survive Doze
   - **Geräteschutz** (device admin) — uninstall protection
3. If location should be on-demand-queryable, grant it (e.g. via adb):
   ```bash
   adb shell pm grant de.nemiah.funkstille android.permission.ACCESS_FINE_LOCATION
   adb shell pm grant de.nemiah.funkstille android.permission.ACCESS_COARSE_LOCATION
   ```

Via adb the whole permission set can be granted non-interactively:

```bash
adb shell appops set de.nemiah.funkstille GET_USAGE_STATS allow
adb shell appops set de.nemiah.funkstille SYSTEM_ALERT_WINDOW allow
# Android 13+ "restricted settings": shell-enabled accessibility stays
# bound but delivers NO events unless this appop is allowed first —
# without it FgWatchService ran blind and only the 2-s usage-stats
# fallback was active (that race is how an uninstall slipped through once).
adb shell appops set de.nemiah.funkstille ACCESS_RESTRICTED_SETTINGS allow
adb shell settings put secure enabled_accessibility_services de.nemiah.funkstille/.FgWatchService
adb shell settings put secure accessibility_enabled 1
adb shell cmd notification allow_listener de.nemiah.funkstille/.MediaWatchService
adb shell dpm set-active-admin de.nemiah.funkstille/.KidDeviceAdminReceiver
adb shell dpm set-active-admin de.nemiah.funkstille/.BackupAdminReceiver
```

Nothing-OS quirks learned the hard way (CMF Phone 1):

- **Force-stop via adb wipes `enabled_accessibility_services`** — the
  a11y service must be re-enabled afterwards (see the block above). While
  both device admins are active the kid cannot force-stop from App-Info,
  so in practice only the parent hits this.
- The WorkManager watchdog runs as a foreground worker; its
  `SystemForegroundService` needs the `foregroundServiceType=specialUse`
  merge override in our manifest (already applied) or the process
  crash-loops every 15 min with a 30-min system restart backoff — a
  completely unprotected phone during that window.

## Protection model (honest version)

| Threat | Standard tier (this build) |
|---|---|
| Uninstall from launcher / app info | blocked by device admin |
| Settings → deactivate admin → uninstall | Settings & uninstaller are **completely walled** (passive PIN-less wall + instant a11y-driven SAW cover; BACK swallowed; parents can grant a 10-min window via the gate menu); every open posts a tamper event |
| Force-stop from app info | greyed out while device admins are active; watchdog revives the service otherwise |
| Play-button re-play of a blocked app | media watcher re-pauses within 2 s |
| Safe mode / determined attacker with physical access | ⚠️ not fully closed — needs the **device-owner tier** |

The device-owner tier (one-time `adb shell dpm set-device-owner …` after a
factory reset) closes the remaining gaps at the OS level. See the backend
README for the trade-offs.

## Notes

- The device auth token lives in plain SharedPreferences for now
  (moving it behind Keystore-encrypted storage is planned; the token only
  authorizes the device's own data rows by server-side rules anyway).
- All user-facing strings are German.
- minSdk 26, targetSdk 36.

## License

MIT — see [LICENSE](LICENSE).
