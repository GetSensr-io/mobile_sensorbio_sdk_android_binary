# SensorBio Android SDK — binary distribution

This repository is a **Maven repository** (served via GitHub Pages) for the SensorBio
Android SDK. Add one repository URL and one dependency coordinate to integrate.

This repository contains:

- **`com/sensorbio/sensorbio-sdk/`** — the published `.aar` + `.pom` + `maven-metadata.xml` (the Maven tree).
- **[`SDK_INTERFACE.md`](./SDK_INTERFACE.md)** — the public API reference (the surface a customer app calls).
- **[`ExampleApp/`](./ExampleApp)** — a reference Jetpack Compose integration you can build + run.

> The `com/…` tree + `SDK_INTERFACE.md` are **generated** by the SDK's release script
> (`scripts/release.sh` in `mobile_sensorbio_sdk_android`). Do not hand-edit them.

## Integration

Maven URL:

```
https://getsensr-io.github.io/mobile_sensorbio_sdk_android_binary/
```

### Kotlin DSL (`settings.gradle.kts`)

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://getsensr-io.github.io/mobile_sensorbio_sdk_android_binary/") }
    }
}
```

### App module (`app/build.gradle.kts`)

```kotlin
dependencies {
    implementation("com.sensorbio:sensorbio-sdk:8.0.1")
}
```

(Groovy DSL is equivalent: `maven { url '…' }` + `implementation 'com.sensorbio:sensorbio-sdk:8.0.1'`.)

## What you get

- A single self-contained `.aar` — the embedded BLE + edge-algorithm binaries (incl. native
  `.so` for `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) are bundled inside; no extra
  repositories or coordinates are required.
- gRPC, protobuf-javalite and Guava are bundled too, relocated under
  `com.sensorbio.sdk.shaded.*`, so they never collide with your app's own copies and you can
  use any version of them. Their versions are listed inside the `.aar` at
  `META-INF/com.sensorbio.sdk/THIRD_PARTY_NOTICES.txt`; the SDK ships its own R8 rules for them.
- The remaining open-source dependencies (OkHttp, Gson, joda-time, Paho MQTT, DiskLruCache,
  Room, AndroidX lifecycle/WorkManager, coroutines, …) are declared in the published POM and
  resolved automatically from `google()` / `mavenCentral()`.
- The public SDK surface only: integrate against the `SensorBioSDK` entry point.

## Requirements

- `minSdk` 29+.
- The SDK declares the Bluetooth + location + foreground-service permissions it needs; they
  merge into your app's manifest. You are responsible for requesting the runtime permissions.

## Use the SDK

`SensorBioSDK` is the single entry point. Initialize once, then call it.

**Authentication needs one endpoint on your own server.** Your organization
SDK Key (`sbsk_…`) is long-lived and org-wide, so it stays on your server;
your server exchanges it for a single-use `sdk_token` that is worth one
register-or-login, for one user, for a few minutes. Your app never sees the
key.

```kotlin
// Application.onCreate
SensorBioSDK.initialize(this)
SensorBioSDK.environment = SB_Environment.PRODUCTION

// 1. Your backend calls POST /sdk/v1/token with `Authorization: SDKKey sbsk_…`
//    and returns the organization_id + the single-use sdk_token.
val minted = yourBackend.mintSensorBioToken()

// 2. Hand both to the SDK.
SensorBioSDK.sdkCredentials = SB_SDKCredentials(
    organizationId = minted.organizationId,
    sdkToken = minted.sdkToken,
)

// 3. Register or log in. The first call for a given userId registers;
//    later calls log the same user back in. There is no email/password
//    sign-in on the customer surface.
val outcome = SensorBioSDK.registerUser(userId = yourUserId)

// Observe device + read metrics
SensorBioSDK.connected.collect { isConnected -> /* … */ }
val dashboard = SensorBioSDK.fetchDashboardData(date = Instant.now(), tzOffset = tz)
```

Get a fresh token for every registration and never cache one — a spent token
fails inside `registerUser` as an authentication error, far from its cause.

The SDK Key never reaches the device, and there is nothing else to configure:
the organization is remembered for you, so an app relaunching into a restored
session sets nothing.

See **[`SDK_INTERFACE.md`](./SDK_INTERFACE.md)** for the full public surface, and **[`ExampleApp/`](./ExampleApp)**
for a complete reference integration (token exchange → `registerUser` → pair → dashboard with metric
detail views, insights, profile).

## Documentation

- **[`SDK_INTERFACE.md`](./SDK_INTERFACE.md)** — public API reference (synced from the SDK repo at each release).
- **[`ExampleApp/README.md`](./ExampleApp/README.md)** — building + running the reference app.

## Available versions

See [`com/sensorbio/sensorbio-sdk/maven-metadata.xml`](com/sensorbio/sensorbio-sdk/maven-metadata.xml).

## Updating

1. Raise the version in your `implementation(...)` line.
2. Sync Gradle and rebuild.

`SDK_INTERFACE.md` documents the public surface as of each release.

## Release notes

### v8.0.1 — December 31, 2026

This release covers 8.0.0 and 8.0.1. **Update promptly: it restores REM sleep.** It also
removes four methods, so an integration that calls them needs the edits below.

**Important fix**

- **REM sleep works again.** In releases 3.3.0 to 7.2.1, the sleep library stopped
  accepting data on December 25, 2026 (UTC), so nights after that have no REM. Update
  to 8.0.1 to get REM on new nights.

**Breaking changes**

- **`requestPasswordReset` and `SB_RequestPasswordResetOutcome` are removed.** Users
  created with `registerUser` have no Sensor Bio password to reset. Delete the call.
- **`submitInsightsFeedback` is removed.** There is no replacement.
  `SB_InsightFeedback` stays as a field on insights.
- **`fetchRangeSpO2`, `rangeSpO2Updates`, `SB_SpO2RangeTrending` and
  `SB_SpO2RangeGraph` are removed.** Use `fetchDailySpO2`, `dailySpO2Updates` or
  `getSpO2(date)`.
- **`fetchTrainedActivities` is removed.** Use `fetchActivityList()`.
  `SB_TrainedActivity` is deprecated.

**Behavior changes**

- **Recording and unpairing calls now run on the main thread.** You can still call
  them from any thread. Off the main thread, non-`suspend` calls such as
  `pauseRecording()` return before the change lands, so collect the flow instead of
  reading `.value` straight after.
- **Sleep detection rules changed.** A night with no valid HR or HRV is now kept, and
  a merged sleep replaces every stored sleep it overlaps.

**New**

- **The `spo2` stream now delivers readings** when the band reports a valid SpO2
  (70–100%). It was declared before but never sent anything.

**Fixes**

- Nights that open with deep sleep are no longer trimmed by mistake.
- Cached data for today appears at once instead of waiting for the server.

### v7.2.1 — December 10, 2026

> Nights after December 25, 2026 have no REM in this release. Use 8.0.1 or later.

This release covers 7.1.0, 7.2.0 and 7.2.1. Nothing in an existing integration has to
change, but check the `getDevicePackets` and `reset()` notes below.

**Behavior changes that need handling**

- **`getDevicePackets` works in online and offline mode.** It used to deliver
  data only in offline mode. Online, the data is still uploaded as before and
  is now also available to you. Data you don't take is kept for 48 hours
  instead of indefinitely, and turning offline mode off no longer ends the
  streams.
- **`reset()` is a factory reset.** The band deletes its settings and any
  unsynced data, then reboots. The docs used to call it a plain reset. Don't
  call it after a failed firmware update: the SDK handles that.

**New**

- **Signal Studio notifications.** `fetchSignalStudioNotifications(date)`
  returns the user's fired signals for a day, and
  `submitSignalStudioFeedback(eventId, action)` records their response,
  including muting a signal for a while.
- **The SDK's database is encrypted at rest** with SQLCipher. An existing
  database is converted in place on first open, so data that hasn't uploaded
  yet survives the update. SQLCipher arrives as a POM dependency; nothing to
  declare.

**Fixes and improvements**

- **Failed firmware updates on band firmware before 2.8.0** now send the
  band's reset themselves. `DEVICE_RESET_REQUIRED` is now retryable.
- **Detected activities stay until they're answered**, including past
  midnight.
- **Countdowns never record past their target.**
- **Recordings submit only after their data has uploaded**, and the SDK
  reconnects promptly when the network comes back.
- New analytics: refused sync fetches are reported with their triggers, and
  `device firmware update failed` carries how far the update got.

### v7.0.0 — December 3, 2026

This release changes how a stored session is restored, so an existing
integration needs the edit below before it builds against 7.0.0.

**Behavior changes that need handling**

- **`hydrateSession()` is now `suspend` and checks the session with the
  server.** It returns `SB_HydrateSessionResult`: `SignedIn(session)` or
  `NeedsRegistration`. Call it from a coroutine on launch and every time the
  app comes to the foreground. On `NeedsRegistration`, mint fresh credentials
  and call `registerUser` again, the same thing you do for
  `reauthenticationRequired`. Replace any launch check of "is `session`
  non-null?" with this result. Until now a session the server had already
  rejected still showed as signed in.

**New**

- **`isRecordingNotificationTap(intent)`** tells you when your launcher
  activity was opened by a tap on the SDK's recording notification. Check it
  in `onCreate` and `onNewIntent` to send the user to your recording screen,
  whether or not the app was already running.
- **Play Data safety guide.** `SDK_INTERFACE.md` § 10 lists what to declare in
  Google Play's Data safety form for data the SDK collects.

**Behavior changes**

- Numbers out of range no longer crash the SDK. Step totals stop at the
  largest `Int` value instead of wrapping to negative numbers.
- Until the org's settings have loaded, firmware checks report no update. They
  no longer fall back to the SDK's built-in baseline.
- Workout summaries for every activity now include sessions that are still
  uploading, not just meditations.

### v6.0.0 — December 1, 2026

**Behavior changes that need handling**

- **`createActivitySession` now throws `SB_ManualActivityError` for inputs the
  server would refuse:** `NonPositiveDuration`, `StartsBeforeEarliest`
  (carries `earliestEpochMs`) and `StartsInFuture` (more than a minute ahead).
  Nothing is queued, so these never turn into an upload that can't sync. Catch
  it, and bound your start-date picker to the new
  `earliestManualActivityStartMs` so the date cases can't be reached.
- **`signOut()` discards any recording in flight without submitting it.** A
  pending `recordActivity` / `recordMeditation` /
  `awaitActiveRecordingCompletion` resolves as a cancellation.

**New**

- **Active time on workout reports.** `headerMetrics` now always opens with
  `Session Time` (the wall clock, renamed from `Session`) and `Active Time`
  (the session less paused spans), then `Calories`. Step-based workouts carry
  five tiles, so wrap the list rather than assume one row.
  `SB_MeditationGraph.activeDuration` gives the same figure for meditations.
- **Analytics:** new `device data key` and `device license fetch failed` events.

**Behavior changes**

- A profile save no longer clears a photo the user has just uploaded.
- Meditation summaries include sessions that are still uploading.
- Deleting a workout removes it from the cached timeline right away.
- Connecting no longer stalls on the sleep-algorithm license fetch: it gives up
  after 8 seconds and tries again on the next connect.

### v5.0.0 — November 20, 2026

This release changes the firmware update and activity list calls, so an
existing integration needs the edits below before it builds against 5.0.0.

**Breaking changes**

- **`updateFirmware` now downloads the firmware itself.** Call
  `updateFirmware(delay, size)` with no image: the SDK fetches
  `latestFirmwareVersion` through the Sensor Bio API for the signed-in user and
  flashes it. The `url` and `data` overloads are removed. Download progress is
  reported on the new `firmwareDownloadProgress` event before
  `firmwareProgress` takes over for the flash.
- **`SB_FirmwareUpdateError` now carries a `code`.** Choose the message you
  show from `code` (`NO_DEVICE`, `NO_UPDATE_AVAILABLE`, `NOT_AVAILABLE`,
  `DOWNLOAD_FAILED`, `FLASH_FAILED`, `RETRIES_EXHAUSTED`,
  `DEVICE_RESET_REQUIRED`, `FACTORY_RESET_REQUIRED`); `canRetry` is still
  there. The `device firmware update failed` analytics event gains the
  `no_update_available`, `firmware_not_available` and `download_failed`
  reasons.
- **`fetchActivityList(force:)` is now `fetchActivityList(forceRemote:)`.**
  The list is now fetched network-first, so `recent` reflects the latest
  workouts; it falls back to the last cached list when offline. Calls that
  pass the argument by name must be renamed.
- **The `device errored` analytics event is sent once per error type.** Its
  `error_type` property is replaced by `reason` (`BLE Error`,
  `Watchdog Timer Error`, `PPG Error`, `IMU Overflow Error`,
  `Algorithm NaN in Accel Buffer Error`), and `packet_bytes` holds only that
  type's packets.

**New**

- **Cardiac coherence sessions.** `startCoherence` runs a guided coherence
  recording with live readings on `coherence`, a per-second chart on
  `coherenceHistory`, and the results on `coherenceReport` (also readable
  later with `coherenceReport(startTsMillis)`). `isCoherenceAvailable` says
  whether your organization runs coherence on the phone, and
  `SB_PersistedRecording.isCoherence` restores a session after an app kill.

**Behavior changes**

- **A band on firmware above the maximum is only flagged `updateRequired`
  when the server allows the downgrade.**
- **Detected workouts are published as soon as the band has synced them**,
  without waiting for their uploads, so a "workout detected" notification can
  fire while the app is in the background.
- Bluetooth connects and syncs that stall during setup now recover on their
  own.

### v4.3.1 — November 12, 2026

Includes 4.3.0, which was not published on its own.

**Behavior changes**

- **Workouts with missing or sparse heart rate now report calories.** A minute
  with no usable HR is costed from the activity's MET value, and a workout whose
  HR covers less than half its minutes is costed from MET throughout, so an
  activity recorded without HR no longer reports 0 calories. This applies to
  the activity report and to the day's calorie intervals.
- **`SB_UserProfile.BMR` is no longer `0f` for an undisclosed sex.** A user
  whose sex is `UNDISCLOSED` now gets the female Harris-Benedict BMR, matching
  iOS. `BMR` and `CFF` are also computed in double precision, so they can
  differ from earlier releases in the last digit.
- A workout's first and last minutes are now charged by the share of the
  minute the session actually covers, and workout calorie totals no longer
  vary slightly from run to run.

No API changes.

### v4.2.1 — November 4, 2026

Includes 4.2.0, which was not published on its own.

**Behavior changes**

- **The stress index tile now gates the row.** The dashboard's
  `STRESS_INDEX_DASH_METRIC` tile is present whenever the stress index runs
  for your organization, and carries `0` for a day with no readings (show
  "--"). Earlier versions left the tile out for a day with no readings, so
  if you treat a missing tile as "no data", also treat `0` that way.
- **The dashboard now includes a skin temperature tile.** `fetchDashboardData`
  and `dashboardUpdates` add a `TEMPERATURE_DASH_METRIC` tile with the day's
  mean skin temperature in °C. If you add your own tile from
  `getSkinTemperature`, remove it.
- **`dashboardUpdates` is the only read a dashboard needs for a day.** Each
  value is a complete `SB_DashboardData`. A past day already assembled is
  served from the device without a network call, emitted once, and the flow
  completes.
- **Offline mode: the dashboard reads no longer throw.** `fetchDashboardData`
  and `dashboardUpdates` return the day assembled on the device
  (`getDashboardData`) instead of throwing `SB_OfflineModeException`.
- **Offline mode now keeps raw device data on the phone** for you to collect
  with `getDevicePackets`, instead of discarding it. Raw sensor logging
  follows your organization's setting in offline mode too.
- **`syncCompleted` fires once per sync**, after the final batch, never
  between intermediate batches.

**New**

- **`getDevicePackets(handler)`** (offline mode): delivers the band's stored
  raw data as per-stream CSV, a page at a time, deleting each page once your
  handler returns. New types `SB_DevicePacketBatch` and `SB_DeviceDataStream`.
- **`getBiometricBaselines(date)`**: the day's resting HR, HRV, respiratory
  rate and SpO2 against their 30-day baselines, computed on the device.
  `getDashboardData` now fills those tiles' improvement-vs-baseline footers.
- **Population insights carry numeric fields.** `SB_PopulationInsightsHistogram`
  adds `insightValue`, `insightUnit` and `insightPercentage`, so you can build
  and localize the insight sentence yourself. `insightText` is deprecated;
  fall back to it when `insightValue` is `0`.
- **Location is only needed for BLE scans below Android 12.** On 12 and
  later, `BLUETOOTH_SCAN` and `BLUETOOTH_CONNECT` are enough.

**Improvements**

- On-device sleep, recovery and activity scores, and resting HR and HRV, now
  use the same shared calculation as the iOS SDK and match the server. Days
  missing from the device are filled from the server's raw data once per
  session, so the first score read on a new device can make extra network
  calls; offline mode never fetches.
- The dashboard's daily trends load much faster, and past days' on-device
  scores stay cached on disk.

### v4.1.0 — October 27, 2026

**Breaking changes**

- **The meditation score is removed.** `SB_MeditationGraph` no longer has
  `score`, `scoreFactors` or `scorePenalty`, and the `SB_MeditationScore`,
  `SB_MeditationScoreFactor`, `SB_MeditationScorePenalty` and
  `SB_MeditationProcessState` types are gone. Delete any code that reads
  them. The HR and HRV trend lines are unchanged.
- **`SB_SkinTemperature.Point` has a required `type`.** Skin-temperature and
  SpO2 points now carry an `SB_HRPointType` `ASLEEP` / `AWAKE` tag. If you
  build `SB_SkinTemperature.Point` yourself, pass `type`. Skin temperature's
  day now runs midnight to midnight plus any sleep that ended that day, so
  its min, max and average can include last night's sleep.

**New**

- **On-device SpO2.** `getSpO2(date)` returns the day's SpO2 from the
  device, or `null` for a day with none. `getDashboardData` now fills the
  SpO2 tile.
- **Temperature trending.** `fetchDailyTemperature(date)` returns a day's
  temperature from the server, and `fetchRangeTemperature(date, granularity)`
  returns the week, month or year as nightly sleep and whole-day series.
- **`getSkinTemperature(date)` fills in missing days.** When the device has
  no temperature for a day, it now fetches that day from the server, stores
  it and returns it. The signature is unchanged.
- **New analytics event `sleep recording upload failed`**, with a `reason`,
  sent when a sleep recording is dropped.
- **Local data older than 90 days is removed** from the device, at most
  once a day. The first run also compacts the database.

**Fixes**

- A recording the server rejects is now marked failed, with the reason,
  instead of uploaded. A rejected spot check emits `biometricRecordResult`
  with the error set.
- A finished recording is submitted once, so the user gets one
  "processing complete" notification instead of several.
- Ending a recording while paused finishes straight away instead of after
  60 seconds.
- Band data is confirmed to the band only after it is stored, so a crash
  can no longer lose it.
- Stress index for past days now loads from the server and is tagged
  against that day's sleep.
- Editing a synced activity's calories or duration now updates its stored
  report.
- Packet uploads keep their pending flag after a failed upload, and a batch
  that crosses midnight is filed under the right days.
- Heart-rate zones are ordered by the server's zone number.

### v4.0.0 — October 14, 2026

This release breaks the integration in several places. An app built against
3.3.0 may not compile against it without the changes below. It also contains
everything from 3.4.0, which was not published separately.

- **Heart-rate zones are identified by `SB_HRZone`, with no display text.** `SB_HRMExerciseZone.zone` says which zone a row is (`BASELINE`, `ZONE_1` … `ZONE_5`), and rows are built with `zone = …`. `SB_HREffortZone` and `SB_HRMExerciseZone.description` are deprecated and will be removed in the next release. They carry the server's English names, so show your own localized zone names instead.
- **A workout's zone list now adds up to the whole workout.** A last `BASELINE` row holds the time below zone 1 plus any time with no heart-rate reading. Its `yAxisLimitChartValue` is `0`, so skip it when you draw chart limit lines or work out the y-axis range. `hexadecimalColor` is now the bar colour, matching the heart-rate chart, not the zone's floor colour. If you colour a chart gradient from it, use your own floor colours.
- **`userAppSettings` is never null.** It is now `StateFlow<SB_UserAppSettings>` and holds the defaults until the settings load, and again after sign-out. Remove your null handling.
- **Exhaustive `when` expressions need new cases.** `SB_PairingFailure.BluetoothOff` is reported straight away from `beginPairing()` when Bluetooth is off, instead of `ScanTimeout` after the scan window. Ask the user to turn Bluetooth on, call `endPairing()`, then `beginPairing()` again. `SB_SleepWriteError` gains `NeverAsleep`, `TimeInFuture`, `WakeUpNotAfterOnset`, `InvalidTimes` and `SessionNotFound`, and `addSleepSession` and `modifySleepSession` now name each refusal. `modifySleepSession` throws `ModifyFailed` only for a refusal the SDK doesn't recognize, so catching `ModifyFailed` alone no longer sees the known ones.
- **Analytics events are now the same on iOS and Android.** Same names, property keys and value formats, every value a `String`, and every event carries `phone_epoch`. `recording started`, `recording ended`, `user consent given` and `device in foreground connected` are no longer sent, so fire your own. `device sync failed due to missing sequence number` is now `device sync failed`, with a `reason`. The full set is in `SDK_INTERFACE.md` §3.2.3.
- **Continuous stress index.** When your organization enables the algorithm, the SDK calculates a stress index on the device and uploads it. The new `getStressIndex(date)` and `fetchStressIndex(date)` return an `SB_StressIndexDay`. Dashboard reads add a `STRESS_INDEX_DASH_METRIC` tile, a new `SB_DashboardMetricType` value, when the day has readings.
- **Offline mode.** An organization can turn on offline mode in its white-label settings. Nothing is uploaded, and server reads throw `SB_OfflineModeException`, while the on-device `get…` reads keep working. Read the setting with `isOfflineMode` or `offlineModeFlow`. The new `getDashboardData(date)` builds the dashboard on the device.
- **A night the band recorded in pieces is one sleep.** Sleeps that overlap or sit less than 60 minutes apart are merged in the on-device reads, the same way the server merges them.
- **`signOut()` returns once the user's local data is gone**, so the next user to sign in can never see it. It now cancels only the SDK's own background jobs, not your app's WorkManager work.
- **Fixes:** a crash on Samsung Android 10 devices, "No firmware image" for every Sensr V1 band, and a crash when the band dropped mid-sync. Band data recorded before the account was created is no longer uploaded, yesterday's detected activities clear at midnight, and the push device ID survives sign-out.

### v3.3.0 — September 24, 2026

- **gRPC, protobuf-javalite and Guava are now bundled inside the SDK, relocated under `com.sensorbio.sdk.shaded.*`.** They no longer collide with your app's own copies (for example Firebase Firestore's protobuf), and you can use any version of them you like. **If your build has `exclude(group = "com.google.guava", module = "listenablefuture")`, remove it.** Earlier SDKs needed it. With this release it removes WorkManager's `ListenableFuture` entirely, and WorkManager fails at runtime. The bundled libraries and their versions are listed inside the `.aar` at `META-INF/com.sensorbio.sdk/THIRD_PARTY_NOTICES.txt`.
- **Heart-rate zones can be computed on the device.** When your organization enables the HR Zone algorithm, `exerciseZoneAttributes` carries zones computed from the wearer's age, sex and resting heart rate, and the new `SB_ExerciseZoneAttributes.deviceComputed` is `true`. If you apply your own max-HR override, skip it when `deviceComputed` is `true`. With the algorithm on, a finished activity's zone breakdown is uploaded first, so its submit can wait up to 90 seconds.
- **Editing or deleting a workout that hasn't uploaded yet now works.** `modifyWorkout` keeps its signature. An edit made before the recording reaches the server is stored, shown on every read right away, and sent once the recording lands. `REMOVE` works on those rows too, so you no longer need to hide delete on a locally built row. A non-`Ok` outcome now means the server rejected the values themselves.
- **`cancelCurrentRecording` really discards the session.** Nothing is stored, reported or uploaded, and a later launch can't bring the session back. `recordingState` goes straight from `Recording` to `Idle`.
- **Countdown recordings end exactly on their target.** A 30-minute meditation stores exactly 30:00, and the auto-stop fires on time with the screen off. The SDK merges the `WAKE_LOCK` permission for you.
- **Auto-detected activities only appear for organizations with activity detection enabled.** For every other organization, `detectedActivities` stays empty whatever the band's firmware sends.
- **Fixes:** a band in recovery mode can now pair and take a firmware update. Zero and invalid PPG metrics are no longer stored or uploaded. Signing out during a cache write no longer crashes.

### v3.2.0 — September 20, 2026

- **Brief surveys no longer wait on the network, and are no longer lost if the
  recording hasn't reached the server yet.** `submitBriefSurvey` keeps its
  signature, but it now returns as soon as the answers are stored on the device,
  so your survey sheet can dismiss the moment the user taps Submit. There is
  nothing to wait on and no spinner to show. The SDK sends the survey once the
  recording it belongs to is known to have landed, retries on failure, and
  survives backgrounding and relaunch. Previously a survey sent before its
  recording arrived had nothing to attach to: the server accepted it, returned an
  empty id, and the answers were orphaned with nothing on screen to say so.
- **A survey shows up in your UI before it is sent.** Every read that returns a
  survey — `fetchWorkoutDetail`, `fetchMeditationGraph`, `fetchSleepDetail` /
  `sleepDetailUpdates`, and the local workout / meditation replays — merges in
  what this device holds, so there is nothing to refetch after a submit. You no
  longer need the returned id either: passing `survey.id = null` every time is
  correct and cannot create a duplicate.
- **You can set the environment before the SDK starts using one.** New
  `SB_AppConfig.environment` is applied at the top of `initialize`, before any
  network activity. `initialize` makes authenticated calls of its own, and
  `SensorBioSDK.environment` could only be assigned after it returned, so on a
  non-production build those first calls went to production with the wrong token
  and could end the session. The `environment` setter still works for switching
  at runtime.
- **A token refresh that can't finish no longer ends the session.** A refresh
  response with no recognised status was treated as a dead refresh token. Only the
  server's four real rejections are final now; anything else is retried on the
  next call.
- **Activity and meditation heart-rate charts no longer draw a comb.** Two of the
  band's heart-rate channels were merged side by side and drawn as one line
  wherever they disagreed. The band's continuous heart-rate channel is now the
  series, and the algorithm's samples only fill its gaps. Meditation also drops
  implausible heart-rate readings, as activity and spot check already did.
- **Sleep stages stay aligned with their timestamps.** Trimming the start of a
  night shortened the stage list but not the timestamp list, so the night could be
  stored with its wake-up before its onset and rejected by the server, or uploaded
  with no stage data at all. A backwards sleep window is now discarded instead of
  stored and uploaded.
- **A sleep the server has permanently rejected is no longer retried forever.**
  The SDK used to retry it every 10 seconds for as long as the app ran. A
  temporary failure no longer discards a sleep either: it backs off, up to every
  30 minutes, and keeps the night.
- **Organization settings survive a cold, offline launch.** A signed-in app that
  launched with no connection used to come up on stock defaults — a spot check
  used the built-in five minutes instead of your configured duration, for
  example. The last fetched settings are now restored during `initialize`.

### v3.1.1 — September 14, 2026

- **Fixes a crash at launch on a fresh, signed-out install.** 3.1.0 refused a
  startup call that needs a session in a way that crashed the process on the main
  thread within seconds of launch, before any sign-in screen appeared. Signed-in
  users were unaffected. **If you are on 3.1.0, upgrade.**

### v3.1.0 — September 14, 2026

> Crashes on launch on a fresh, signed-out install. Use 3.1.1 or later.

- **Which calls need a session now matches the server's own list exactly.** An
  authenticated call with no credential is refused on the device instead of being
  sent for the server to reject.
- **`reauthenticationRequired` is only sent when there was a session to lose.**
  It no longer fires at a user who is signed out or part-way through registering,
  so a host that turns the event into a sign-out can't sign out someone who was
  never signed in.

### v3.0.0 — September 11, 2026

This release breaks the integration in several places. An app built against
2.3.0 does not compile against it without the changes below.

- **`initialize` takes only a `Context`.** `SB_AppType` is gone, and so are
  `SB_AppConfig.appType` and `appFlavor`. Neither meant anything to an
  integration, and the old README snippet's `BuildConfig.FLAVOR` didn't compile
  in an app without product flavors. `SensorBioSDK.initialize(this)` is the whole
  call.
- **Credentials are one object, and the SDK Key never reaches the device.** Set
  `SensorBioSDK.sdkCredentials = SB_SDKCredentials(organizationId, sdkToken)`
  with the pair your backend's token exchange returns, then call
  `registerUser(userId)`. The SDK previously sent the raw organization key on
  every authenticated call after registering, so your app had to hold it, which
  defeated the token exchange. Remove `sdkKeyCredentials`, `sdkTokenProvider` and
  the `sdkToken` argument to `registerUser`; all three are gone. The organization
  id is remembered for you, so a relaunch into a restored session sets nothing.
- **The SDK no longer signs the user out when a session can't be recovered.** It
  emits `reauthenticationRequired` and leaves the decision to you: only your
  backend can mint a fresh token, and a sign-out also deletes local data,
  including the paired band. Collect `reauthenticationRequired` and route the user
  from there. `signOutComplete` is deprecated and is never emitted.
- **Expired sessions are actually refreshed now.** In 2.x the refresh-and-retry
  path never ran on a device, so an expired access token left the dashboard empty
  indefinitely, with the session neither recovered nor ended.
- **Signing out now fully clears the user.** The profile could reappear
  immediately after a sign-out, leaving the user's name and details on screen.
- **Firmware activity auto-detection follows your organization's setting**
  instead of always being off.

## Support

For integration help, contact support@sensorbio.com.
