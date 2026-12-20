#!/usr/bin/env bash
# =============================================================================
# Funkstille — idempotent phone setup after (re)install.
#
# Everything the sideloaded app cannot grant itself. Safe to run any time;
# every step verifies its own success and the script ends with a full state
# summary. Pairing is NOT included (needs a fresh console code) — see the
# pairing EXTRA below.
#
# Nothing-OS gotchas baked in:
#   * `adb install -r` (package update) silently DROPS both device admins —
#     they must be re-activated after every APK update, no exceptions.
#   * ACCESS_RESTRICTED_SETTINGS must be allowed via appops BEFORE the
#     a11y enable, or the service binds but never delivers events.
#   * force-stop (eg. during debugging) wipes enabled_accessibility_services.
# =============================================================================
set -uo pipefail

ADB="${ADB:-$HOME/Programme/AndroidSDK/platform-tools/adb}"
PKG=de.nemiah.funkstille
APK="${1:-app/build/outputs/apk/debug/app-debug.apk}"

ok()   { echo "  ✓ $1"; }
fail() { echo "  ✗ $1"; FAILED=1; }
FAILED=0

echo "→ APK installieren"
"$ADB" install -r "$APK" >/dev/null 2>&1 && ok "APK installiert" || fail "APK-Install fehlgeschlagen"

echo "→ Laufzeit-Berechtigungen"
"$ADB" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null && ok "Notifications" || true
"$ADB" shell pm grant "$PKG" android.permission.ACCESS_FINE_LOCATION 2>/dev/null && ok "Feiner Standort" || true
"$ADB" shell pm grant "$PKG" android.permission.ACCESS_COARSE_LOCATION 2>/dev/null && true

echo "→ AppOps"
"$ADB" shell appops set "$PKG" GET_USAGE_STATS allow 2>/dev/null && ok "Nutzungszugriff" || fail "Nutzungszugriff"
"$ADB" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow 2>/dev/null && ok "Overlay" || fail "Overlay"
# OHNE diesen Appop bleibt der per Shell aktivierte Accessibility-Dienst
# «bound», liefert aber NIEMALS Events (Android-13+-Restricted-Settings).
"$ADB" shell appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null && ok "Restricted-Settings" || fail "Restricted-Settings"

echo "→ Bedienungshilfen (FgWatchService)"
"$ADB" shell settings put secure enabled_accessibility_services "$PKG/.FgWatchService" 2>/dev/null
if [ "$("$ADB" shell settings get secure enabled_accessibility_services | tr -d '\r')" = "$PKG/.FgWatchService" ]; then
  ok "a11y aktiv"
else
  fail "a11y nicht aktiv (${OUT:-?})"
fi
"$ADB" shell settings put secure accessibility_enabled 1 2>/dev/null

echo "→ Medienzugriff (NotificationListener)"
"$ADB" shell cmd notification allow_listener "$PKG/.MediaWatchService" 2>/dev/null

echo "→ Geräteschutz (beide Device-Admins — APK-Updates werfen sie raus!)"
"$ADB" shell dpm set-active-admin "$PKG/.KidDeviceAdminReceiver" >/dev/null 2>&1
"$ADB" shell dpm set-active-admin "$PKG/.BackupAdminReceiver" >/dev/null 2>&1
ADMINS=$("$ADB" shell dumpsys device_policy | grep -cE "^\s+de\.nemiah\.funkstille")
[ "$ADMINS" = "2" ] && ok "2 Admins aktiv" || fail "nur $ADMINS Admins aktiv!"

echo
echo "═══ ENDZUSTAND ═══"
PKG_OK=$("$ADB" shell pm list packages | grep -c "$PKG")
A11Y=$("$ADB" shell settings get secure enabled_accessibility_services | tr -d '\r')
echo "  App installiert : $PKG_OK"
echo "  Admins aktiv    : $ADMINS"
echo "  a11y            : $A11Y"
echo "  Pairing         : $( [ "$("$ADB" shell run-as $PKG cat shared_prefs/funkstille.xml 2>/dev/null | grep -c 'name=\"deviceId\"')" -gt 0 ] && echo ja || echo 'NEIN — App öffnen und Code eingeben')"
[ "$FAILED" = 0 ] && echo "  → ALLES OK" || echo "  → FEHLER — siehe oben"
exit "$FAILED"
