# Android Services (Call Log Keeper) — Workflow & Function Structure

This document describes the complete application workflow, background capture pipelines, storage schema, and module/function structure on branch `dev_phase_v8`.

---

## 1. High-Level App Navigation & Security Workflow

```text
App Launch (main.dart -> RootGatekeeper)
   │
   ▼
[DeviceMonitorScreen]  (Camouflage System Monitor)
   │  • Shows live Wi-Fi / Cellular network & speed, Battery %, Storage %, RAM %, Uptime
   │  • Top-right Lock Icon tapped
   ▼
[PinLockScreen]
   │  • First launch: Set 4-digit PIN (PinScreenMode.setup)
   │  • Subsequent launches: Enter 4-digit PIN (PinScreenMode.unlock)
   │  • Forgot Password: Enter 6-digit Admin Code (234567) to reset PIN
   ▼
[PermissionScreen] (if core permissions not yet granted)
   │  • Phone (READ_PHONE_STATE / READ_CALL_LOG), Contacts, Notifications, Microphone, Audio, Location
   ▼
[HomeScreen] (Call Records Dashboard)
   ├── Tap record       ──▶ [CallDetailScreen] (Call metadata, Coordinates, Audio player, Share)
   ├── Tap Settings     ──▶ [SettingsScreen] (Monitoring toggle, Accessibility, All Files Access, Change PIN, CSV, .zip Export, Clear DB)
   └── Tap Lock Icon    ──▶ Returns to [DeviceMonitorScreen]
```

---

## 2. Background Call Capture & Recording Workflow

Even when the app is closed or swiped from Recents, Android delivers `PHONE_STATE` and `NEW_OUTGOING_CALL` broadcasts to `CallStateReceiver` (and `CallMonitorService` stays alive as a foreground service with `BootReceiver` restart on reboot).

```text
1. Call Starts / Rings / Dials (RINGING or NEW_OUTGOING_CALL)
   └─▶ CallStateReceiver / CallMonitorService
       └─▶ NativeDatabaseHelper.recordCallStart() inserts placeholder row (duration = 0)

2. Call Connects (OFFHOOK)
   ├─▶ CallLocationHelper.captureLocationForCall()
   │      ├─ Priority 1: Device Location ON & permitted -> GPS / Fused GPS / Network (±Xm)
   │      └─ Priority 2: Device Location OFF -> Wi-Fi IP -> Mobile Data IP fallback
   └─▶ Audio Recording Start:
          ├─ If CallAccessibilityService is enabled -> CallAudioRecorder.startRecording() from Accessibility context
          └─ Else -> CallMonitorService foreground service starts CallAudioRecorder.startRecording()

3. Call Ends (IDLE)
   ├─▶ CallAudioRecorder.stopRecording() (stops MediaRecorder; discards if peakAmplitude < 200)
   ├─▶ Step 2 Sync: Rapid-poll CallLog.Calls (200ms intervals) -> NativeDatabaseHelper.syncRecentCallFromSystem()
   │      └─ Fallback: updateFallbackDuration() if CallLog was deleted/unavailable
   └─▶ Step 3 Audio Attachment:
          ├─ Priority 1: NativeAudioScanner.scanAndAttachRecording() (multi-stage retry: 1.5s, 2.5s, 3.5s, 4.5s)
          │      • Scans OEM folders + MediaStore within strict call window [start - 10s, end + 120s]
          │      • Copies 2-way system recording to /Android/data/com.example.call_logger/files/recordings/
          │      • Deletes mic-only fallback .mp3 if 2-way system recording was found
          ├─ Priority 2: If no system recording found, attaches mic fallback .mp3 (renamed with real number)
          └─ Continuous Watcher: CallRecordingWatcher (FileObserver + MediaStore ContentObserver)
                 • Catches delayed OEM recordings (e.g. 15–30s after call end) and upgrades audio_path
```

---

## 3. Recording Storage, Naming & Privacy

- **Storage Directory**: `/storage/emulated/0/Android/data/com.example.call_logger/files/recordings/`
- **Music Player Hiding**: A `.nomedia` file is automatically created inside `recordings/` so Android `MediaStore` and music players never index or display call recordings.
- **Standardized Filename Format**:
  `r_cal_YYYY-MM-DD-HH-mm-ss_<mobileNumber>.<ext>`
  *(Example: `r_cal_2026-12-09-17-22-45_+918983587710.mp3`)*
- **Google Dialer Share Import**: `MainActivity` registers `ACTION_SEND` (`audio/*`) so tapping **Share -> Android Services** in Google Dialer copies the `.wav` file into `recordings/` and attaches it to the call record.

---

## 4. SQLite Database Schema (`call_log_keeper.db`)

Shared between native Kotlin (`NativeDatabaseHelper.kt`) and Flutter (`database_helper.dart`):

| Column | Type | Description |
| :--- | :--- | :--- |
| `id` | `INTEGER PRIMARY KEY AUTOINCREMENT` | Unique row ID |
| `number` | `TEXT NOT NULL` | Caller/dialed phone number |
| `name` | `TEXT` | Resolved contact name |
| `type` | `INTEGER NOT NULL` | `1` Incoming, `2` Outgoing, `3` Missed, `5` Rejected, `6` Blocked |
| `date` | `INTEGER NOT NULL` | Call start epoch timestamp (ms) |
| `duration` | `INTEGER NOT NULL` | Call duration (seconds) |
| `audio_path` | `TEXT` | Path to copied/recorded audio file in app storage |
| `latitude` | `REAL` | Captured latitude |
| `longitude` | `REAL` | Captured longitude |
| `location_name` | `TEXT` | Reverse-geocoded area or city/region/country |
| `location_source` | `TEXT` | `GPS (±Xm)`, `Fused GPS (±Xm)`, `Device Network (±Xm)`, `Wi-Fi IP`, or `Mobile IP` |

*Unique constraint*: `UNIQUE(number, date) ON CONFLICT REPLACE`

---

## 5. Complete Project Structure & Key Functions

### A. Android Native Layer (`android/app/src/main/kotlin/com/example/call_logger/`)

| File | Purpose & Key Functions |
| :--- | :--- |
| `MainActivity.kt` | Flutter `MethodChannel` (`com.example.call_logger/monitor`) bridge, audio playback (`playAudio`, `pauseAudio`, `resumeAudio`, `stopAudio`, `seekAudio`, `getAudioDuration`), system diagnostics (`getSystemDiagnostics`), `.zip` archiver (`createRecordingsZip`), permissions checks (`checkAllFilesAccess`, `openAllFilesAccessSettings`, `isAccessibilityServiceEnabled`, `openAccessibilitySettings`), and dialer share handler (`handleSendIntent`). |
| `CallStateReceiver.kt` | Static `BroadcastReceiver` for `PHONE_STATE` and `NEW_OUTGOING_CALL`. Captures outgoing/ringing numbers immediately, triggers `CallLocationHelper`, starts/stops recording, polls `CallLog`, and invokes `NativeAudioScanner`. |
| `CallMonitorService.kt` | Persistent foreground service (`phoneCall \| dataSync \| microphone \| location`). Registers `TelephonyCallback`/`PhoneStateListener`, `CallLog` `ContentObserver`, and `CallRecordingWatcher`. Restarts via `AlarmManager` in `onTaskRemoved`. |
| `BootReceiver.kt` | Restarts `CallMonitorService` after device reboot (`BOOT_COMPLETED`) if monitoring is enabled. |
| `CallAccessibilityService.kt` | Optional `AccessibilityService` (`BIND_ACCESSIBILITY_SERVICE`) providing Android 10–14 background microphone capture exemption (`startCallRecording`, `stopCallRecording`). |
| `CallAudioRecorder.kt` | Synchronized `MediaRecorder` wrapper (`MPEG_4` + `AAC` saved as `.mp3`). Probes `AudioSource` (`VOICE_RECOGNITION` → `VOICE_COMMUNICATION` → `MIC` → `CAMCORDER`) and discards silent files (`peakAmplitude < 200`). |
| `NativeAudioScanner.kt` | Scans OEM recording directories and `MediaStore.Audio.Media` within strict per-call time windows (`[start - 10s, end + 120s]`), matches by number variants or contact name, copies files safely (`copyUriToAppStorage`, `backupFileToAppStorage`), builds standardized names (`buildRecordingFileName`, `renameRecordingWithNumber`), and links unattached calls (`attachRecordingsToUnattachedCalls`). |
| `CallRecordingWatcher.kt` | Real-time `FileObserver` (`CLOSE_WRITE \| MOVED_TO`) on OEM recording directories + `MediaStore.Audio` `ContentObserver` to catch delayed system recordings. |
| `CallLocationHelper.kt` | Captures call coordinates on `OFFHOOK`: `tryGetDeviceLocation` (fresh GPS/Fused/Network fix) → `detectInternetTransport` (`Wi-Fi IP` / `Mobile IP`) → `fetchIpGeolocation` + `reverseGeocode`. |
| `NativeDatabaseHelper.kt` | Native `SQLiteOpenHelper` for `call_log_keeper.db`: `recordCallStart`, `recordCallEndOrUpdate`, `updateFallbackDuration`, `syncRecentCallFromSystem`, `syncHistoricalCalls`, `updateAudioPath`, `updateCallLocation`, `getUnattachedCalls`, `getLatestCall`. |

---

### B. Flutter / Dart Layer (`lib/`)

| File | Purpose & Key Classes / Functions |
| :--- | :--- |
| `lib/main.dart` | App entry point (`AndroidServicesApp`), non-lazy `MultiProvider` setup (`AuthProvider`, `PermissionProvider`, `SettingsProvider`, `CallRecordProvider`), and `RootGatekeeper` launching `DeviceMonitorScreen`. |
| `lib/models/call_record.dart` | `CallRecord` data model with `fromMap`, `toMap`, call type/duration formatters, `audioPath`, `latitude`, `longitude`, `locationName`, `locationSource`, `hasLocation`, and `formattedCoordinates`. |
| `lib/providers/auth_provider.dart` | `AuthProvider` managing PIN configuration, unlock state, 6-digit admin password verification, and session locking. |
| `lib/providers/call_record_provider.dart` | `CallRecordProvider` managing search, type/date filters, statistics (`totalCalls`, `incomingCount`, `outgoingCount`, `missedCount`), historical sync (`syncHistoricalCallLogs`), and native event streams. |
| `lib/providers/permission_provider.dart` | `PermissionProvider` tracking status of phone, contacts, notifications, microphone, audio/storage, and location permissions. |
| `lib/providers/settings_provider.dart` | `SettingsProvider` managing foreground monitoring toggle and initial sync flag in `SharedPreferences`. |
| `lib/services/auth_service.dart` | `AuthService` persisting the 4-digit PIN and verifying hardcoded 6-digit admin password (`234567`). |
| `lib/services/call_log_service.dart` | `CallLogService` Flutter-side fallback sync using the `call_log` package. |
| `lib/services/database_helper.dart` | `DatabaseHelper` Flutter `sqflite` access to `call_log_keeper.db` (`getAll`, `insert`, `insertBatch`, `updateAudioPath`, `deleteById`, `clearAll`). |
| `lib/services/export_service.dart` | `ExportService` (`buildCsvContent`, `exportAndShareCsv`) generating CSV exports including audio path and location columns. |
| `lib/services/native_call_service.dart` | `NativeCallService` `MethodChannel` client for monitoring control, audio playback, recording scan/copy, `.zip` creation, accessibility/storage permission checks, and system diagnostics. |
| `lib/services/permission_service.dart` | `PermissionService` defining `corePermissions` and `mediaPermissions` (`audio`, `storage`, `locationWhenInUse`). |
| `lib/screens/device_monitor_screen.dart` | `DeviceMonitorScreen` camouflage dashboard displaying network, battery, storage, RAM, and device specs with top-right lock button to access `PinLockScreen`. |
| `lib/screens/pin_lock_screen.dart` | `PinLockScreen` handling 4-digit PIN setup, unlock, change password, and Forgot Password admin reset (`234567`). |
| `lib/screens/permission_screen.dart` | `PermissionScreen` onboarding UI explaining and requesting required runtime permissions. |
| `lib/screens/home_screen.dart` | `HomeScreen` displaying call statistics, search/filter controls, permission banners (Accessibility & All Files Access), and call record list. |
| `lib/screens/call_detail_screen.dart` | `CallDetailScreen` showing call details, interactive audio player, device recording picker/scanner, audio share, and GPS/IP coordinates with copy action. |
| `lib/screens/settings_screen.dart` | `SettingsScreen` providing foreground monitoring switch, manual sync, Accessibility & All Files Access shortcuts, Change PIN, CSV export, `.zip` export + share prompt, and Clear Local Database. |
| `lib/widgets/call_record_tile.dart` | `CallRecordTile` list item with swipe-to-delete, call type badge, Audio badge, and Location source badge. |
| `lib/widgets/call_type_badge.dart` | `CallTypeBadge` color-coded icon and label for Incoming, Outgoing, Missed, Rejected, and Blocked calls. |
| `lib/widgets/filter_sheet.dart` | `FilterSheet` bottom sheet for filtering by call type and date range. |
| `lib/widgets/search_bar_widget.dart` | `SearchBarWidget` live search input for phone numbers and contact names. |

---

### C. Root Utility Scripts

| File | Purpose |
| :--- | :--- |
| `download_db.py` | Python ADB utility to pull `call_log_keeper.db` (`-wal` / `-shm`), print call statistics/table, export CSV (`--csv`), and pull recordings (`--audio`). |
| `download_db.sh` | Shell script to pull `call_log_keeper.db` via `adb exec-out run-as` and print summary stats if `sqlite3` is installed. |
