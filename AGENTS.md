# AGENTS.md

## Project shape
- The shipped Android app is a WebView shell around `web/`: `WebMainActivity` loads `https://appassets.androidplatform.net/assets/index.html`, and `app/build.gradle.kts` bundles `web/` into APK assets.
- `MainActivity`, `GeofenceReceiver`, and the Room `events` agenda are **not** declared/wired in `AndroidManifest.xml` (only `WebMainActivity` and `VisitFirebaseMessagingService` are). Treat the Compose/geofence path as dead unless you add the manifest entries.
- `functions/` is Firebase Functions v2 (Node 20) for scheduled FCM/email. The Android client syncs by writing Firestore directly (`PushBackendSynchronizer.kt`, `web/store.js`), not through the `onCall` functions; do not put client-sync fixes only in `functions/index.js`.

## Build and verification
- Windows: `gradlew.bat assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`; `gradlew.bat assembleRelease`. Needs JDK 17+, Android SDK Platform 35, build-tools, and `local.properties`/`ANDROID_HOME`.
- There is no Unix `gradlew` script (only `gradlew.bat`); on Linux/macOS use Gradle 8.9+ directly or add the wrapper.
- `sourceSets` uses the Windows path `..\\web`. If a Linux/macOS build produces an APK without `index.html`/`store.js`, change it to `../web` and check `app/build/intermediates/assets/*/merge*Assets`.
- `app/build/` and `.gradle/` are generated (current artifacts came from a Windows build); never edit them.
- Functions: `cd functions && npm install`; `npm run check` is syntax-only; `npm run serve` runs the Functions+Firestore emulators; `npm run deploy` deploys functions+rules (needs Firebase CLI and Blaze).
- Rules only: `firebase deploy --only firestore:rules --project visitas-e4bb4`.
- No automated tests, lint, or CI. Verify with a build plus the README section "Verificación rápida" on a device/emulator.

## Core wiring
- Recurrence/occurrence generation is duplicated in four places and must stay consistent: `web/schedule.js`, `web/index.html`, `NativeVisitReminder.kt`, and `functions/index.js` (`scheduledSlots`). Occurrence IDs are `visitId:epochMillis:slot`; changing the format breaks occurrence states, native overrides, and push delivery.
- Web state lives in IndexedDB `agenda-visitas-gps` (v4). Android mirrors `web_visits`, `occurrence_states`, `pending_sync`, and `owner_uid` into SharedPreferences `agenda_web_data` for WorkManager reminders; per-account snapshots use `agenda_account_<hash>`.
- Local reminders run via WorkManager every 15 minutes (`NativeVisitReminder`). Remote FCM/email only works when `functions` is deployed and `app/google-services.json` exists.
- `BuildConfig.FCM_CONFIGURED` is true only when `app/google-services.json` exists. Without it accounts/cloud sync are disabled but local reminders still work. The file is gitignored (present locally); never commit it.
- `web/index.html` creates visits with `notifyByEmail: false`; email reminders are off for new visits even though `functions/index.js` defaults missing values to true.
- Sync is last-write-wins by `lastModified` with tombstones. Keep the merge logic in `web/store.js` and `PushBackendSynchronizer.kt` aligned; device clock skew decides who wins.
- Firestore rules: visits/states/devices require a verified email; `users/{uid}` is owner-only; `deliveries` is read-only to the owner; `mail` and `usernameLookups` are server-only. `onCall` functions enforce App Check. Add rules for any new collection.
- Release signing comes from the file path in env `AGENDA_RELEASE_PROPERTIES`; `GOOGLE_MAPS_API_KEY` is an optional Gradle property. Never commit keystores or signing properties.

## Conventions and gotchas
- UI copy, docs, and most comments are Spanish; keep new user-facing strings in Spanish.
- `store.js` and `schedule.js` are imported by `sw.js` via `importScripts` and expose globals through `self.VisitsStore`/`self.VisitsSchedule`; keep them service-worker-safe.
- When adding or renaming web shell files, update `web/sw.js` `APP_FILES` and bump `CACHE_NAME` so cached assets refresh.
- `app/src/main/assets/map.html` is a separate native map page (CDN Leaflet), not part of `web/`; `web/index.html` uses local `web/vendor/leaflet`.
- Keep the README in sync when Firebase setup, deploy commands, or notification limitations change.
