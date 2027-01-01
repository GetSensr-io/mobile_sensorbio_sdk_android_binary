# SensorBioSDK — Android Integration & Interface Reference

This document describes the **public** customer-facing surface of the SensorBio Android SDK
(`com.sensorbio:sensorbio-sdk`). The SDK ships as a single `.aar` consumed from a Maven repository
(see [README.md](./README.md) for integration); `SensorBioSDK` is the only type a customer app calls.

> **Source of truth.** This file lives on `mobile_sensorbio_sdk_android` `main` and tracks the latest
> public surface. A copy is synced into the
> [binary repo](https://github.com/GetSensr-io/mobile_sensorbio_sdk_android_binary) at each tagged
> release; customers pinning a binary version should read the copy in the binary repo for the surface
> that matches their pin. The SDK-repo version may include symbols not yet in the most recent binary.

> **Visibility note.** This covers the customer-facing API only. SDK-internal symbols and first-party
> (`internal`-flavor) API are not part of the published binary and are not documented in the customer
> copy. SDK `version = "8.0.1"`.

> **Backend guide.** Registration needs one endpoint on your own server, which mints the single-use
> SDK token your app hands to the SDK. [§6](#6-minting-sdk-tokens--your-backend) is the guide for
> whoever builds it: the exchange contract, reference implementations, error handling, and key
> rotation.

> **Google Play Data safety.** [§10](#10-data-safety-google-play) lists the data the SDK sends off the
> device, so you can declare it in Play Console.

The design rule: **the app integrates with ONLY the `SensorBioSDK` object.** Everything else the host
needs is either a domain type it receives (`SB_*`) or a **hook** it supplies (§4).

---

## 1. Adding the SDK

The SDK is distributed as a binary `.aar` from a Maven repository served over GitHub Pages. Add the
repository and the coordinate:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://getsensr-io.github.io/mobile_sensorbio_sdk_android_binary/") }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.sensorbio:sensorbio-sdk:8.0.1")
}
```

The single coordinate brings everything: the SDK plus the embedded BLE + edge-algorithm binaries
(including native `.so` for `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) are bundled inside the one
`.aar`. **gRPC, protobuf-javalite and Guava are bundled too, relocated under
`com.sensorbio.sdk.shaded.*`**, so they never collide with your app's own copies (e.g. Firebase
Firestore's protobuf) and you can use any version of them you like. The remaining open-source
dependencies (OkHttp, Gson, joda-time, Paho MQTT, DiskLruCache, Room, SQLCipher
(`net.zetetic:sqlcipher-android`), AndroidX lifecycle/WorkManager, coroutines, …) are declared in the POM and resolved automatically from `google()` / `mavenCentral()`.
The bundled libraries and their versions are listed in the binary repo's README and inside the `.aar`
at `META-INF/com.sensorbio.sdk/THIRD_PARTY_NOTICES.txt`. The SDK ships its own R8/ProGuard rules for
them; no keep rules are needed in your app.

> **Upgrading from 3.2.0 or earlier:** if your build has
> `exclude(group = "com.google.guava", module = "listenablefuture")` (earlier SDKs needed it to avoid a
> duplicate `ListenableFuture`), remove it. The SDK no longer ships Guava's copy of that class, so the
> exclude now removes it entirely and WorkManager fails at runtime unless your app also depends on
> full Guava.


**Platform:** `compileSdk 36`, `minSdk 29`, Java 17.

### 1.1 Permissions (host responsibility)

The **host app requests Bluetooth runtime permissions** before any BLE operation (`beginPairing` /
`connect` / `syncDeviceData` / firmware update / …). The SDK does **not** check or request
permissions — a BLE call made without permission throws `SecurityException`. (Mirrors iOS, where the
integrator supplies the usage strings and drives the prompt.)

Request at runtime:

- **Android 12+ (API 31+):** `BLUETOOTH_SCAN` and `BLUETOOTH_CONNECT`. No location.
- **API < 31:** `ACCESS_FINE_LOCATION`. (`BLUETOOTH` / `BLUETOOTH_ADMIN` are install-time permissions
  there, granted from the manifest — never requested at runtime.)

**Location is only needed below Android 12.** The SDK declares `BLUETOOTH_SCAN` with
`usesPermissionFlags="neverForLocation"` (SB-1250), so on 12+ scan results are delivered without a
location grant and with Location Services off. Below 12 there is no such flag: Android treats every BLE
scan as location-deriving, so scans come back empty unless fine-location is granted **and Location
Services is turned on** on the device. The SDK's manifest declares the BLE permissions; the **grant** is
the host's to obtain. See `ExampleApp/`'s `MainActivity`/`PairDeviceScreen` for the request pattern.

---

## 2. Lifecycle & configuration

### 2.1 Startup — one entry point

```kotlin
SensorBioSDK.initialize(context)                                             // once, top of Application.onCreate
```

`initialize` stands up the encrypted `sdk_prefs` store, runs the one-time legacy-prefs migrator (no
re-login on upgrade), and wires the subsystems. `SensorBioSDK.isInitialized: Boolean` reports whether
it has run.

### 2.1.1 Keeping the session current — `hydrateSession()` ⚠️ interface change (SB-2974)

Call `hydrateSession()` when your app launches and every time it comes to the foreground. Together
with `registerUser` (§5.1) it is the whole session integration:

```kotlin
suspend fun reRegister() {
    SensorBioSDK.sdkCredentials = myBackend.mintSensorBioToken()   // SB_SDKCredentials
    SensorBioSDK.registerUser(userId = myUserId)
}

// On launch and every foreground:
if (SensorBioSDK.hydrateSession() is SB_HydrateSessionResult.NeedsRegistration) reRegister()

// Once, at startup — a session that dies later, mid-use:
SensorBioSDK.reauthenticationRequired.collect { reRegister() }
```

`hydrateSession()` asks the server whether the stored session is still good, using the white-label
settings fetch as the check, and returns:

| result | meaning |
| -- | -- |
| `SB_HydrateSessionResult.SignedIn(session)` | the server has not rejected this session. Online, it accepted the token during this call and the white-label settings were just loaded. Offline, the session is the stored one and the settings are the copy last loaded for this user, if any. |
| `SB_HydrateSessionResult.NeedsRegistration` | there is no session, or the server said it is dead. The SDK has already dropped the dead credential and `session` is `null`. Register again (§5.1). |

* Offline is `SignedIn`, not a third case: registering needs the network too, so there is nothing
  different for your app to do. The SDK never drops a session without the server saying so.
* There is no retry for you to run. The next authenticated call that gets through loads any missing
  settings, and one that finds the session dead emits `reauthenticationRequired` (§3.2.2).
* Until the white-label settings have loaded for the signed-in user, the firmware decision
  (`updateRequired` / `updateSuggested` / `latestFirmwareVersion`) reports no update, rather than
  falling back to the SDK's built-in firmware baseline.
* Overlapping calls share one check.

**Migrating:** `hydrateSession()` was a non-suspending `Unit` function that only re-read the stored
profile. It is now `suspend` and returns `SB_HydrateSessionResult`. Call it from a coroutine, and
replace any "is `session` non-null?" launch check with its result.

### 2.2 Static configuration knobs

Plain `var`s the host sets once after `initialize`:

| Property | Type | Controls |
|---|---|---|
| `environment` | `SB_Environment` | gRPC target (dev/prod). **Prefer `SB_AppConfig.environment`** — see below. This setter is for switching at runtime |
| `sdkCredentials` | `SB_SDKCredentials?` | the organization id + single-use `sdk_token` your backend's exchange returned. Set immediately before `registerUser` — see §5.1 |
| `logHandler` | `((SB_LogLevel, String?, Array<out Any?>) -> Unit)?` | sink for SDK logs (unset = silent) |

App identity is set-once config passed into `initialize(context)`; every field of `SB_AppConfig` is defaulted, so a customer passes nothing but the context.

**Set `SB_AppConfig.environment` if you target anything but production.** `initialize` starts authenticated network activity of its own — the foreground credential check, the connectivity drain, the stale-submission sweep, and the white-label fetch — so the environment has to be known *before* it runs, not assigned afterwards. Assigning `SensorBioSDK.environment` after `initialize` returns leaves those first calls pointed at the default (`PRODUCTION`); against a staging session the server rejects the token and the 401 path ends the session (SB-2179). The `SensorBioSDK.environment` setter remains for hosts that switch at runtime, and rebuilds the channel when it does. `SB_AppType`/`appFlavor` are gone (SB-2095) — every value was a Sensr-Bio brand, so a third-party integration had no correct one to pass, and it had no effect on one either. App version + build are self-read from the `PackageManager` at init. Firmware needs no configuration: `updateFirmware` fetches the image through the Sensr API on the user's own session.


---

## 3. The `SensorBioSDK` facade

`SensorBioSDK` is a Kotlin `object` (the single entry point). It exposes observable state, one-shot
event streams, recording control, device & BLE control (§3.4), and the flat server-API methods (§5).

#### Threading (SB-3174) ⚠️ behaviour change

**Reading is safe from any thread.** Every `StateFlow` and `SharedFlow` on the facade (§3.1, §3.2) is
thread-safe. Read `.value`, or `collect` it, from any thread or dispatcher. Android has no
equivalent of the iOS rule that SDK properties must be read on the main thread. On iOS, Combine's
`@Published` can crash when read off main; Kotlin flows can't.

**The control calls that change recording or paired-device state run on the main thread.** The SDK
moves them there itself, so you can call them from any thread:

- recording: `pauseRecording()`, `resumeRecording()`, `cancelCurrentRecording()`,
  `finishCurrentRecording()`, `endCoherence()`, `resumeActiveRecording()`, and the `suspend` starters
  `recordDetailedBiometrics(…)`, `recordActivity(…)`, `recordMeditation(…)` and `startCoherence(…)`;
- paired device: `removeDeviceFromPairedDevices(id)` and `migrateDeviceTypeAfterFlash()`.

This is the same set iOS makes `@MainActor` for SB-3174. Called from the main thread, nothing changes.
The non-`suspend` calls run inline, and their effects (for example `isRecordingPaused`, `pairedDevice`
and `haveDevice`) are visible as soon as the call returns. Called from another thread, a non-`suspend`
call now **posts** its work to the main thread and returns at once, so the matching flow updates a
moment later. Collect the flow rather than reading `.value` straight after the call. The `suspend`
calls switch to `Dispatchers.Main.immediate` internally, so you can call them from any dispatcher.

Before this change these calls ran on the caller's thread. Called from a background dispatcher, they
raced the recording engine's main-thread timer, which could throw `ConcurrentModificationException`
or leave the countdown wakelock held. Remove could also race a sync batch and write the removed band
back to disk. The SDK's own background writers (the sync-progress model behind `percentSynced` and
the paired-device record behind `pairedDevice` / `haveDevice` / `lastSyncd`) are now serialized
internally too. That fixes a brief stale `percentSynced` after a disconnect.

### 3.1 Observable state — `StateFlow` (collect from a ViewModel)

| Flow | Element | Meaning |
|---|---|---|
| `pairedDevice` | `SB_PairedDeviceState?` | the single paired device's slim identity (macAddress/name/type); null when none paired |
| `haveDevice` | `StateFlow<Boolean>` | a device is paired (derived from `pairedDevice`) |
| `pairingState` | `SB_PairingState?` | where the open pairing transaction stands; null when none is open (§3.4 *Pairing*) |
| `updateRequired` | `StateFlow<Boolean>` | a firmware update is **required** (current firmware outside the min/max window); SDK-owned decision. Firmware **above** the max is required only when the server allows the downgrade to the max; until the SDK has asked, and when the server refuses, it stays `false` (and `latestFirmwareVersion` is the band's current version). Never `true` for a device emulator (serial `EMULATR…`) on firmware `99.99.99` |
| `updateSuggested` | `StateFlow<Boolean>` | a firmware update is **suggested** (newer baseline exists, not mandatory). Never `true` for a device emulator on firmware `99.99.99` |
| `latestFirmwareVersion` | `StateFlow<String?>` | the version the host would flash to; null when no device/firmware or upgrades disabled |
| `deviceSyncing` | `StateFlow<Boolean>` | a device sync is in progress |
| `isCoherenceAvailable` | `StateFlow<Boolean>` | the org runs `cardiac_coherence` on the phone, so offer a coherence session (§3.3.1) |
| `coherenceHistory` | `StateFlow<List<Double?>>` | the running coherence session's alignment, one per second; null = no reading (§3.3.1) |
| `percentSynced` | `StateFlow<Int>` | connected device's sync progress 0–100 (**100 = up to date**); resets to 100 on disconnect |
| `recordingState` | `SB_RecordingState` | recording FSM (Idle / Recording(elapsed,target) / Finalizing(phase)) |
| `canFinalize` | `Boolean` | whether the active recording may be finished early |
| `isRecordingPaused` | `StateFlow<Boolean>` | whether the active recording is paused (drives the Pause/Resume button); `false` off-session |
| `recordingHRSeries` | `StateFlow<List<SB_TimeValuePoint>>` | the recording's HR, complete — live samples merged with the rows synced from the band, anchored at the recording's start, paused spans excluded, ascending. **Bind a chart to this rather than accumulating `hr`**: `hr` is a live BLE passthrough, so a chart fed from it has a hole the width of any disconnect. Current *or most recent* recording; reset by the next recording's start, not by finalize |
| `recordingPauseSegments` | `StateFlow<List<SB_TimeSegment>>` | the recording's completed pause windows, in `recordingHRSeries`' timebase. Band these on the chart — since the series back-fills, a gap that isn't listed here is missing data, not a pause. Completed windows only; a pause in progress appears on resume (`isRecordingPaused` covers the live state) |
| `lastSyncedTemp` | `SB_LiveMetric?` | latest skin-temp reading from sync as a dashboard live-metric (value/unit in the user's °C/°F units); null until first |
| `exerciseZoneAttributes` | `SB_ExerciseZoneAttributes?` | HR effort-zone config; null when unconfigured, auto-clears on logout. Normally the server's, or computed on device when your org runs the **HR Zone algorithm** — see below |
| `buttonTaps` | `StateFlow<Int?>` | latest device button-tap count. Pairing no longer needs this — the SDK consumes it internally to detect the confirmation press (§3.4 *Pairing*); null until first tap |
| `connected` | `StateFlow<Boolean>` | BLE connection is up |
| `bluetoothAvailable` | `StateFlow<Boolean>` | phone BLE availability |
| `charging` | `StateFlow<Boolean>` | device is on its charger |
| `batteryLevel` | `StateFlow<Int?>` | device battery 0–100; null until first |
| `lastSyncStartEpoch` / `lastSyncEndEpoch` | `StateFlow<Long?>` | bulk-sync window endpoints (epoch ms); null until first sync |
| `lastSyncd` | `StateFlow<Long?>` | wall-clock epoch (ms) of the last completed sync; survives disconnect; null until first |
| `networkStatus` | `StateFlow<SB_NetworkStatus>` | phone reachability (UNREACHABLE/WIFI/CELLULAR/OTHER) |
| `haveUnuploadedPackets` | `StateFlow<Boolean>` | synced packets buffered on disk awaiting upload |
| `inflightSubmissions` | `StateFlow<List<SB_RecordingSubmissionInfo>>` | finished recordings the server hasn't ingested yet (newest first); host pins them atop the timeline as Uploading…/Processing…/Couldn't-sync cards. Reconcile with `reconcileSubmissions(...)` after each timeline fetch. A submit the server rejects (a non-`OK` response code — `INVALID_TIMESTAMPS` / `MISSING_METADATA` / `INVALID_METADATA`) goes straight to `FAILED` with the reason on `lastErrorMessage`, never `UPLOADED`; a rejected spot check also emits `biometricRecordResult` with `error` set (SB-1851). A recording stays `PENDING_UPLOAD` until all of its data has uploaded, offline for hours included. There is no time cap: a row goes `FAILED` only once the server has answered its submit with failures (SB-3105 — see "When a recording submits") |
| `webAppCookie` | `StateFlow<String?>` | web-dashboard auth cookie from the login response; set on sign-in, cleared on sign-out, persisted |
| `userProfileFlow` | `StateFlow<SB_UserProfile?>` | reactive signed-in profile; emits on sign-in / profile / photo / goals / globals refresh / sign-out |
| `userAppSettings` | `StateFlow<SB_UserAppSettings>` | reactive app-settings (units/preferences); never null — holds the defaults until the server globals load (and again after sign-out), manual refresh via `refreshUserAppSettings()` |
| `session` | `StateFlow<SB_Session?>` | reactive auth-session identity, derived from the profile; null when signed out |
| `organization` | `StateFlow<SB_OrganizationMembership?>` | reactive org membership; null when signed out |
| `featureFlags` | `StateFlow<List<String>>` | reactive feature flags; set at login + globals refresh, cleared on sign-out |
| `forceUserToUpdatePassword` / `forceUserToUpdateProfile` | `StateFlow<Boolean>` | forced-on-login flags; set at login, cleared on sign-out |

> **An absent birthday is null, not a sentinel.** `SB_UserProfile.birthday` is
> `SB_CalendarDate?` — null when the server has no birthday for the user — and
> `SB_UserProfile.age` is `Int?` for the same reason. Neither is ever the zero
> calendar date. Before SB-1837 both platforms represented "no birthday" as that
> zero date, which no type check could distinguish from a real one: iOS computed an
> age around 2025 from it (a max HR of roughly -912), and Android threw
> `IllegalFieldValueException` out of `age`, `BMR` and `CFF`. Host code that has to
> produce a number should substitute `SB_UserProfile.DEFAULT_AGE_YEARS`, which is
> what the SDK's own internal compute uses and is the same on both platforms.
>
> Since SB-3027 a birthday must also be a real calendar date that is not in the
> future. A stored Feb 30 used to pass and throw out of Joda inside the band-sync
> step job (a crash loop), and a future year gave a negative age. Either now reads
> as no birthday: `birthday` and `age` are null, and `age` is never negative.

> **A body metric of zero means "unset", and `BMR` now reports that.** Profile
> scalars arrive from the server as proto3 floats, where "not set" *is* `0` —
> there is no null — so `SB_UserProfile.weightKG` / `heightCM` are `0f`, never
> `null`, for a user who never entered one. A plain null check does not catch
> that. As of SB-2004 `SB_UserProfile.BMR` returns `null` when weight or height
> is zero (or non-finite), not just when it is absent; previously it returned a
> BMR computed from 0 kg, which fed wrong resting calories downstream. Host code
> reading `weightKG` / `heightCM` directly should apply the same `> 0` test — the
> value being present is not the same as it being real. iOS has the matching
> behaviour in its `currentUserBMR` (SB-2002).

> **`BMR` and `CFF` come from the shared C, the same as iOS.** As of SB-2733 both
> are computed by mobile_edge_algorithms' `calories.h`, the code iOS uses, and the
> step calories the SDK uploads come from there too. Two visible changes on
> Android: a user whose sex is `UNDISCLOSED` gets the female Harris-Benedict BMR,
> as on iOS, where `BMR` used to be `0f`; and both values are computed in double
> precision before narrowing to `Float`, so they can differ from earlier releases
> in the last digit.

> **Where `exerciseZoneAttributes` comes from.** Normally the server's: `maxHr`, `rhr` and
> `zoneWeights` are whatever the last successful goals fetch returned. If your organization has the
> **HR Zone algorithm** enabled in the Algo Store, the SDK computes them on device instead, this flow
> publishes those values, and `SB_ExerciseZoneAttributes.deviceComputed` is `true`.
>
> The device-computed form follows the published *How Heart Rate Zones Work* methodology: `maxHr` is
> **always** estimated from the user's age and sex — a max stored on `SB_UserProfile` (`maxHr` /
> `computedMaxHr`) is deliberately **not** consulted, because estimating is what the algorithm is,
> and preferring the stored value makes it reproduce the server's own zones. `rhr` is the user's own
> resting heart rate — today's if last night was scored, otherwise the mean of the last 30 days,
> otherwise a nominal 65 bpm — and `zoneWeights` are `[0.5, 0.6, 0.7, 0.8, 0.9]`. Zone *n* therefore
> opens at `rhr + weight[n] × (maxHr − rhr)`.
>
> **If you derive your own max HR, stand it down when `deviceComputed` is `true`.** A host that
> prefers a user-entered maximum over the SDK's — reasonable when the SDK's is a population estimate
> — reproduces the server's zones exactly if it applies that override here, which silently undoes the
> algorithm.
>
> This drives the **live recording** zone bands. It does not retro-score stored workouts — see
> *HR zones on a stored workout* in §5.9. The shape of the value does not change, so no consumer needs
> updating; the numbers do. Zone boundaries become personal to the wearer and move as their resting
> heart rate does, which means they are **not** comparable between two users.
>
> When the algorithm is enabled the SDK also **uploads** a per-workout zone breakdown as the
> algorithm's stored result, which briefly gates the recording's submit — see *The zone breakdown the
> SDK uploads* in §5.9.

### 3.2 Event streams — `SharedFlow` (one-shot)

| Flow | Payload | Purpose |
|---|---|---|
| `deviceReset` | `SB_DeviceResetResult(id, successful)` | device-reset outcome: the device id and whether the band confirmed the reset |
| `analyticsEvents` | `SB_AnalyticsEvent` | SDK telemetry events (name + string properties) for the host to forward to its analytics provider; the full, iOS-identical event set is in §3.2.3 |
| `latestBookend` | `SB_LatestBookend(startTs, endTs)` | activity window (epoch ms) resolved by a sync from the band's activity bookends (spot-check confirm) |
| `deviceLinkFailed` | `SB_DeviceLinkFailure` | a device-link (serial-enforcement) rejection; host alerts "wrong device" / retry |
| `firmwareProgress` | `Float` | raw firmware-flash progress percent (0–100); pairs with the suspend `updateFirmware()` (§3.4) |
| `firmwareDownloadProgress` | `Float` | 0–100 progress of the image download `updateFirmware()` runs before the flash (0 at start, 100 once the image is on disk); `firmwareProgress` takes over when the flash begins |
| `syncCompleted` | `SB_SyncResult?` | a device sync drained; non-null on detailed completion, null on short-circuit. Fires once per sync, after the final batch — never between intermediate batches |
| `biometricRecordResult` | `SB_BiometricRecordResult` | spot-check submit outcome (recording id on success / error on terminal failure). Can arrive hours after the scan when the phone was offline — the submit waits for the scan's data to upload (SB-3105); show the report from `spotCheckReport`, never wait on this |
| `spotCheckReport` | `SB_SpotCheckDetails` | the spot check's report, built from local data at finalize — **before** the submit and without waiting on it (see below) |
| `activityReport` | `SB_WorkoutDetail` | a finished activity's report, built from local data at finalize — before the submit and without waiting on it (see below) |
| `meditationReport` | `SB_MeditationGraph` | a finished meditation's report, built from local data at finalize (see below) |
| `coherence` | `SB_CoherenceReading` | live readings during a coherence session: one per beat and one a second (§3.3.1) |
| `coherenceReport` | `SB_CoherenceReport` | a coherence session's results, once at finalize — after its package is queued, before the activity submits (§3.3.1) |
| `biometricRecordProcessed` | `Unit` | spot-check data synced + submit dispatched; host resets post-biometric UI |
| `hr` / `hrv` / `rr` / `snr` / `bbi` / `ppg` | `SB_HeartRateSample` / `SB_HrvSample` / `SB_RespiratoryRateSample` / `SB_SnrSample` / `SB_BbiSample` / `SB_PpgSample` | high-frequency per-sample biometric streams during a live/manual session (buffered + `DROP_OLDEST`) |
| `ecg` | `SB_EcgSample` | ECG waveform samples (V3 hardware) |
| `spo2` | `SB_Spo2Sample` | live SpO2 readings (%), fed from the band's PPG metrics results — the band streams no SpO2 packet — so one arrives whenever a result carries a valid SpO2 (70–100 %), stamped on arrival |
| `sleepStored` | `Unit` | a sleep session was decoded + stored on-device |
| `sleepUploaded` | `Unit` | a sleep session finished uploading; host refreshes affected UI (e.g. dashboard) |
| `sleepDetected` | `SB_DetectedSleep` | a valid auto-detected on-device sleep session was finalized (start/end epoch ms); host prompts the post-sleep survey |
| `deviceConnected` | `Unit` | raw BLE link came up (signal only; read identity from the facade) |
| `deviceFullyConfigured` | `Unit` | the device finished full configuration and is usable (rising edge of `isFullyConfigured`) |
| `deviceDisconnected` | `String` | the device disconnected; payload = macAddress |
| `hrSyncFinishedForActivity` | `Unit` | a recorded activity's HR/data finished syncing+uploading |
| `signOutComplete` | `Unit` | **deprecated, never emitted** — the SDK no longer signs out on its own; collect `reauthenticationRequired` instead |
| `subscriptionLost` | `Unit` | the server rejected an authenticated call for no active device subscription; host signs the user out + explains why (see §3.2.1) |
| `reauthenticationRequired` | `Unit` | the session is over — no usable credential, or the server rejected the one there was; host ends the session and routes to sign-in (see §3.2.2) |

#### 3.2.1 `subscriptionLost` and the subscription block

When the server rejects an authenticated call because the account has no active device subscription,
the SDK does two things: it emits `subscriptionLost`, and it enters a **subscription block** — it
drops the BLE link and refuses to auto-connect or sync until the block lifts. The block is a
data-exfil guard, not a UI state: BLE sync pulls data off the band with no server round-trip, so the
gate is persisted and deliberately survives relaunch.

What a host needs to know:

- **The band is inert while blocked.** No auto-connect on launch, no reconnect after a drop. The
  paired record stays, and pairing a *new* band still works, so "paired but never connects" is the
  shape the user sees.
- **It can arrive in any app state, and not only after a call you made.** Background uploads and the
  SDK's own foreground re-verification both reach the server, so this can land mid-session, while
  backgrounded, or moments after launch. Act on it without needing a screen to present on: sign the
  user out first and explain afterwards. Gating the sign-out behind a dialog is what left iOS users
  signed in with a dead band and no explanation (SB-1884) — MySensr signs out immediately, states the
  reason on the onboarding landing, and adds a local notification when the app was not in front of the
  user.
- **It lifts by itself when the subscription is genuinely fine.** Any successful authenticated RPC
  clears the block and reconnects the band — the server gates its whole authenticated surface on the
  subscription, so a `200` is proof. A block armed by a transient server condition therefore heals on
  the next successful call or the next foreground, with no alert and no user action.
- **Inconclusive is not "cleared".** Offline or a transport failure leaves the block standing and
  re-checks next foreground, rather than freeing the band on no evidence.

So the host's job is only the sign-out plus the explanation. Do not build a local mirror of the
blocked state, and do not treat one emission as permanent — the SDK owns the lifecycle and stops
emitting once the server stops rejecting.

#### `spotCheckReport` — the report, before the upload

A spot check's report is **not** a server calculation. bioedge derives it on the phone from the recording's beat-to-beat intervals, the submit ships those numbers up as its `SpotCheckData`, the server persists them, and `fetchSpotCheckDetails(id)` hands the same values back. A host that waits for the round trip is holding the user on a spinner to retrieve numbers the device already produced.

`spotCheckReport` fires once per finalized spot check, at the end of finalize — before the submit, and independent of whether it ever succeeds. Every field the server would return is populated, including the HR graph (read from the same `continuous_hr` rows the upload sends) and the HRV baseline (read from the persisted user). There is no server-only field to wait for, so the report needs no refresh once the submit lands.

The two outcomes that produce **no** report instead throw out of `recordDetailedBiometrics`, which is where this platform already reports finalize verdicts:

| outcome | channel | meaning | host should |
|---|---|---|---|
| the report | `spotCheckReport` | built from the data being uploaded | show it now — no wait, works offline |
| `SB_RecordingError.NotEnoughData` | throw | the window is empty *after a settled sync*: nothing was captured, so no report exists and none will | tell the user there wasn't enough data |
| `SB_RecordingError.StillSyncing` | throw | the window is empty because the post-stop sync never settled — the data may still be on the band | tell the user the band hasn't finished handing the scan over |

Neither error submits: a dataless submit leaves an in-flight card nothing can ever reconcile away (SB-1745). All three are terminal for the scan — none is followed by another.

> **iOS divergence.** iOS publishes the same three verdicts as one `SB_SpotCheckReportEvent` enum (`.ready` / `.unscoreable` / `.deferred`) on its equivalent subject, because its finalize cannot throw. The information is identical; only the channel differs. iOS's `.ready` also omits `pdfReportURL` — Android's `SB_SpotCheckDetails` has no such field, so this report is complete.

#### `activityReport` / `meditationReport` — the same idea for the other two types

Every recording type now derives its report on the phone at finalize and keeps it, instead of the user waiting on a round trip, read-replica lag the server pads with sleeps, and a timeline refetch — for numbers the device already had. Both fire **exactly once per finalized recording**, on the fresh path and the restore-after-kill path alike.

**There is no "not enough data" verdict on these two.** An activity or a meditation is a real event with a duration, a name and a time whether or not biometrics came through: if we have data we plot it, if we don't we don't. A window that captured no heart rate simply yields a `SB_WorkoutDetail` with a **null** `hrmData`, and the host leaves that chart out rather than rendering an empty axis. Spot check is the exception and keeps its three-way verdict, because its entire content *is* its biometrics and the server genuinely declines to score it.

The reports are also **persisted** against their submission row, so a host that misses the emit — a relaunch, a recreated view model, the user backing out and returning — reads it back with `localWorkoutDetail` / `localMeditationGraph` (§5). `fetchWorkoutDetail` and `fetchMeditationGraph` already fall back to them automatically.

**Two parity caveats, and they are the honest difference from spot check.** A spot check agrees with the server *by construction* — the phone derives the numbers, the submit ships them, the server stores them verbatim. These two do not:

| report | what the server does differently | effect |
|---|---|---|
| `activityReport` | recomputes calories from its own copy of the HR series and its own 30-day resting-HR baseline, and picks between two calorie formulas with a deployment env flag (`CALORIE_FORMULA_VO2MAX`) the client cannot observe. The SDK implements the documented default (HR-only Keytel). | the headline calorie figure can settle slightly when the timeline entry lands |
| `meditationReport` | rates the HR / HRV trend lines (`hrLinearFit` / `hrvLinearFit`) against baselines drawn from the whole account; the SDK's come from local sleep history (sleep-gated, five-day minimum, median, "0 means not established"). | a device with less history than the account can colour a trend line differently, or leave it unrated where the server would rate it |


#### Header tiles are composed, not mirrored (SB-2892)

The report's `headerMetrics` no longer pass through whatever the server sent. They are built to a fixed shape on this side — for a local report and for one fetched back from the server alike — so a workout's header does not change the moment its submission is processed:

| | |
|---|---|
| **`Session Time`** | the session's wall clock, `endTimestamp - timestamp`. Renamed from the server's `Session`; the value is unchanged, and it still agrees with the server and with the timeline row's duration chip. |
| **`Active Time`** | that, less the spans the user paused — what the counter on the recording screen read at End. **Always present**, so the first row of the header is the same three tiles on every activity; with no pauses it simply equals `Session Time`. |
| **`Calories`**, then `Miles`/`KMs` + `Avg mph`/`Avg kph` for step-based workouts | unchanged. Hosts should wrap the list rather than assume one row — a walking workout now carries five tiles. |

Two notes on where the numbers come from. The server has no active-duration field, but it does send the `pause_segments` it computed at ingest, so the figure is derived rather than absent. And the server emits a tile **also called `Active Time`** with an unrelated meaning — a percentage, `(activeTime / duration) * 100`, which is always exactly `"100%"` because the ingest assigns `Duration = ActiveTime`; it is dropped, so only one tile of that name ever reaches a host.

`SB_MeditationGraph` gets the same split: `duration` stays the wall clock, and **`activeDuration`** (new) is the paused-span-adjusted figure, equal to `duration` when nothing was paused. It is **derived, not stored** — computed from `sessionStart` / `sessionEnd` / `pauseSegments` — so it costs no new key in the persisted report envelope and is correct for meditations recorded before it existed.

The same composition runs on a report read back off a submission row, not only on one fetched from the server. That envelope is a snapshot of how the SDK rendered at the moment the recording finished, and on iOS tapping a timeline row seeds the detail straight from it and skips the fetch — so without this, a report stored before a header change would open with the old tiles forever. Composing on the way out fixes those in place; the rewrite is idempotent and leaves a report it does not recognise alone.

Nothing here asks the server to change. The one number still wholly its own is the timeline row's duration chip, which is the session time on both sides — `WorkoutEntry` carries neither pause segments nor an end timestamp, so it could not be recomputed locally even if we wanted it to be.


**The HR series on both is the band's continuous-HR channel.** The band emits two independent HR signals — the per-second `continuous_hr` stream and the PPG algorithm's own `hrResult` — on different cadences. Activity and meditation graphs take the continuous stream as the series and admit an algorithm sample only where the continuous stream has nothing within 5 s, so the two are never interleaved. Continuous HR is primary because it is what the live-measures upload sends, which keeps the on-device graph and the server's graph the same graph. Earlier builds merged the two on exact timestamp equality; because their cadences differ the merge never collided and both survived, drawing two series as one (SB-2134). HRV and respiration still merge by equality — their two sources are the same `ppg_metrics` packet recorded twice at one epoch, so every point collides by design. The HR series is clamped to 20–220 bpm on all three report types; meditation alone had previously skipped that.

Note that this makes the graph *coherent*, not automatically *correct*: if the continuous-HR channel itself is wrong for a span, the graph shows that wrong value smoothly rather than fighting with the algorithm's.

Hosts should refresh an on-screen report in place when the server entry lands rather than re-navigating.

> **There is no meditation score** (SB-2154). `SB_MeditationGraph` carries the series, the aggregates, the survey, the trend lines and the pause segments; the `score` / `scoreFactors` / `scorePenalty` fields and the `SB_MeditationScore` / `SB_MeditationScoreFactor` / `SB_MeditationScorePenalty` / `SB_MeditationProcessState` types were removed, as was the local scoring model, because no host rendered them. **Breaking:** a host reading those fields no longer compiles.

#### 3.2.2 `reauthenticationRequired` — the session is over

Emitted when an **authenticated** call cannot succeed for a credential reason that no retry will
fix: either the SDK holds no usable credential, or it held one and the server rejected it with the
single-flight refresh unable to replace it.

**The SDK does not sign the user out — you do.** It can tell that a session is dead; it cannot
get a new one. Rebuilding an SDK session needs a freshly minted single-use `sdk_token`, which only
your backend can produce (§5.1), so ending the session is your decision. Tearing down local state —
the paired band included — is not the SDK's to make on your behalf. This matches iOS, which
surfaces `SB_AuthError.refreshTokenExpired` for the same reason.

**Handle it.** Ignore it and your app stays on an authenticated screen where every call fails and
the user has no way back. When the server rejected the credential, the SDK has already dropped it
and `session` is `null` (SB-2974), so the simplest handler is the one `hydrateSession()` uses: mint
fresh credentials and call `registerUser` again (§2.1.1). If you would rather start over, `signOut()`
+ `clearPrefsOnLogout()` and route to your own sign-in; see `ExampleApp`'s `AppRoot`.

It is a one-shot per episode: a dead session 401s every in-flight call at once, and they collapse
into a single emission. The next call that gets a response re-arms it.

Distinct from its neighbours, and the distinction is the point:

| signal | what happened | who rejected |
| -- | -- | -- |
| `subscriptionLost` | live session, no active subscription | server |
| `reauthenticationRequired` | no credential to send, or the credential was rejected past recovery | the SDK before the wire, or the server |
| `signOutComplete` | *deprecated* — fired when the SDK signed the user out itself; it no longer does | — |

The SDK now refuses to dispatch such a call rather than sending it with no auth header. The
server's authentication gatekeeper rejects a request carrying neither `auth` nor `access_token`
every time, the persistent upload queue retries it indefinitely, and none of it is visible to the
user: in SB-2105 that meant on the order of 78,000 rejected uploads per affected device while the
app rendered a normal dashboard for three days.

What a host can rely on:

* Emitted **at most once per episode**, re-arming after the next authenticated call that succeeds —
  a draining upload queue produces one emission, not one per job.
* The blocked call closes locally with `UNAUTHENTICATED`.
* Queued uploads stop retrying. Nothing carrying user data is discarded: the packet, biometrics,
  temperature, engine-result and sleep paths mark rows uploaded only on success, so the rows stay
  put and re-queue once the user has signed back in.
* It can arrive in any app state, background included.
* Only emitted when a session is actually persisted — session on disk plus no readable credential is
  the state this reports, and nothing else is. An app that is merely signed out has no session to
  re-authenticate, so it never sees this.
* The pre-auth calls are never affected, and not because of the rule above: they are exempt by name.
  `SB_APIClient.UNAUTHENTICATED_METHODS` mirrors the server's own exemption list
  (`api/mobile/mobile.go`) and carries all thirteen RPCs the server serves without a credential —
  login, account creation, activation-code and e-mail validation, and the whole forgotten-password
  family. Membership there is what decides an RPC's auth contract, on this platform and on iOS
  (`SB_APIClient.unauthenticatedMethods`, SB-2135).

#### 3.2.3 Analytics events — `analyticsEvents` / `SB_AnalyticsEvent`

`analyticsEvents: SharedFlow<SB_AnalyticsEvent>` publishes SDK telemetry for you to forward to your
own analytics provider. `SB_AnalyticsEvent` is `data class SB_AnalyticsEvent(val name: String, val
properties: Map<String, String> = emptyMap())`. The SDK sends nothing to any analytics service itself;
if nobody collects the flow, the events are dropped (buffer of 8, no replay).

**The set is identical on iOS and Android (SB-2440)** — same names, property keys and value formats.
Every property value is a `String`; numbers are formatted locale-independently (`.` decimal
separator, no grouping). Add your own context (device metadata, app state, user) before forwarding.

**Every event carries `phone_epoch`** — the phone's wall-clock time, epoch **seconds**. The SDK stamps
it with the emission time unless the event sets its own (listed in its row below: the removal, pairing
and failure times, and the phone clock `device epoch updated` compared the band against).

| Event | When | Properties |
|---|---|---|
| `device epoch updated` | the configure step found the band clock ≥ 5 s off the phone and rewrote it | `device_epoch` — band epoch before correction, **seconds** · `phone_epoch` — phone epoch, **seconds** · `delta_seconds` — `phone_epoch − device_epoch`, signed integer |
| `device errored` | once per error type found in a synced chunk's diagnostic packets (at most one per `reason` per chunk) | `reason` — the error: `BLE Error` · `Watchdog Timer Error` · `PPG Error` · `IMU Overflow Error` · `Algorithm NaN in Accel Buffer Error` · `packet_bytes` — that type's error packets as uppercase space-separated hex bytes, packets joined by `", "` (e.g. `87 0B 07 0C 01, 87 0B 07 0C 02`) · `epoch` — band timestamp of the latest packet in the batch, **seconds** |
| `device data key` | once per data-key diagnostic record (`87 0A 07 3D`) in a synced chunk, in chunk order. A band that fails to make its storage data key logs a record at boot (round 0) and on each retry, every 10 minutes; a record with stage `0` means it recovered | `round` — `0` for the try at boot, `n` for the n-th retry · `stage` — the stage number, `0`–`5` · `stage_name` — `made` (0, key made — recovered) · `kek` (1, key derivation failed) · `entropy` (2, entropy collection failed) · `health` (3, entropy rejected by the health test) · `wrap` (4, key wrap failed) · `store` (5, key could not be stored) · `unknown` (any other stage) · `epoch` — band timestamp of the record, **seconds**. Round 0 is logged at boot, often before the band's clock is set, so it can be only a few seconds |
| `device sync failed` | the SDK NAKs a sync batch (intermediate or final) | `reason` — always present, see below · `intermediate` — `true` / `false` · `number_of_packets_recorded` — packets the band reported for this sync · `number_of_packets_synced` — packets received so far · `expected_sequence_number`, `received_wrong_sequence_number` — only when `reason = out_of_sequence` |
| `device sync overlap` | a sync tried to fetch while the previous fetch still held the sync slot. The SDK refuses the second fetch (it would make the band drop the link), so the sync request is dropped; nothing is required from the host app. iOS sends the same event with `sent = true` | `sent` — always `false` on Android · `trigger` — the code path that asked for this fetch, see below · `forced` — `true` if that request was forced · `previous_trigger` — the code path that asked for the fetch holding the slot · `previous_forced` — `true` if that request was forced · `phase` — where the outstanding fetch was: `waiting_for_data` · `receiving_data` · `committing_batch` · `previous_packets_received` — packets the outstanding fetch had delivered so far · `ms_since_previous_fetch` — milliseconds since the outstanding fetch started · `firmware_revision` — the band's firmware (`unknown` if not read yet) |
| `device license fetch failed` | the configure step tried to fetch a Philips sleep-algorithm license key for a band whose license isn't valid, and failed. Configuration carries on without it — the band records no Philips sleep data, so sleep is scored from motion — and the next connect tries again. At most once per connect | `reason` — see below |
| `device synced` | after a successful sync drain, throttled: only if more than 5 min have passed since the last emission's anchor. Counters accumulate between emissions and reset after each one; the anchor only advances on a non-intermediate sync. In-memory (not persisted) | `packet_count` — packets synced since the last emission · `number_of_syncs` — syncs since the last emission · `sync_duration` — accumulated seconds, exactly 2 decimals (e.g. `12.34`) |
| `device removed` | the host removed the paired band through the SDK (`removeDeviceFromPairedDevices`); captured before the teardown | `serial_number` — the removed band's serial (`""` if never read) · `phone_epoch` — time of the removal, **seconds** |
| `device paired` | once per new pairing through the SDK's pairing flow (`pairingState` → `Paired`) — never on a reconnect of an already-paired band. Sent once the band's serial and firmware version are both known (normally at once, since pairing configures the band; otherwise on the first configuration after it). In-memory: a pair whose report is still waiting when the app is killed is not reported | `serial_number` — band serial · `firmware_version` — as `firmwareVersion` publishes it · `phone_epoch` — when the pairing completed, **seconds** |
| `device firmware update failed` | an `updateFirmware` call failed — once per call, just before it throws `SB_FirmwareUpdateError` (§3.2.4) | `reason` — see below · `current_version` — band firmware when the update started (`""` if unknown) · `attempted_version` — the version being installed (`latestFirmwareVersion`; `""` when there was none) · `phase` — `download` if it failed before the flash began (the checks, the version list, the image download), `flash` once flashing had started · `progress` — the last flash progress `firmwareProgress` reported before the failure, as a whole percent `0`–`100` (`0` in the `download` phase; after the SDK's reset-and-retry of an incomplete OTA, the retry's progress) · `elapsed_seconds` — whole seconds from the start of the `updateFirmware` call to the failure, download included · `frame_size` / `frame_delay` — the frame size and inter-frame delay the flash used, the caller's `size`/`delay` or the SDK's adaptive defaults (`""` in the `download` phase) · `phone_epoch` — time of the failure, **seconds** |
| `device firmware update successful` | an `updateFirmware` call succeeded — once per call. Sent after the band reboots and reconnects, so `new_version` is what the band itself reports; if it isn't back within 5 minutes, sent then with the installed version | `old_version` — band firmware before the update · `new_version` — the version the band reports after its reboot, else the installed version (`""` if the SDK didn't know it) |
| `sleep recording uploaded to server successful` | the sleep upload RPC returned OK (including when the server flagged the sleep spurious) | `sleep_end_epoch` — sleep end, **milliseconds** |
| `sleep recording upload failed` | the server permanently rejected a sleep upload, so the SDK dropped the sleep and will not retry it — once per sleep. Transient failures (no internet, timeouts, server errors) send nothing: the sleep stays queued and is retried | `reason` — see below · `sleep_end_epoch` — sleep end, **milliseconds** |

`device sync failed` `reason` values:

| `reason` | Meaning | Platforms |
|---|---|---|
| `out_of_sequence` | a batch's sequence number wasn't the previous one + 1 (skipped, duplicated or replayed); the band re-sends from its last ack | both |
| `store_write_failed` | persisting the batch failed, so it was NAK'd to keep it on the band | both |
| `store_in_memory` | the SwiftData store fell back to in-memory | iOS only |
| `unknown` | any other NAK | reserved — Android never NAKs for another cause today |

`device sync overlap` `trigger` / `previous_trigger` values. iOS reports the requesting call site
(`#fileID:#function:#line`) instead, plus `intermediate_continuation` and `deferred:<trigger>`; see its
`SDK_INTERFACE.md`.

| Trigger | The sync was asked for by |
|---|---|
| `host_sync_request` | the host app's `syncDeviceData` |
| `recording_pause` | pausing a recording, to drain what the band buffered |
| `recording_stop` | stopping a recording |
| `recording_stop_while_paused` | stopping a recording that was paused, to fetch the pause bookend |
| `spot_check_finalize` | finishing a spot check |
| `heartbeat_backlog` | a heartbeat reporting enough pending packets |
| `end_sleep_status` | the band's end-of-sleep status |
| `background_connect` | connecting while the app is in the background |
| `final_batch_recheck` | the packet re-count after a sync's final batch |
| `intermediate_continuation` | the next batch of a sync that has more to send |
| `nak_resync` | the re-sync after a NAK'd batch |
| `none` | (`previous_trigger` only) no fetch has claimed the slot yet in this process |

`device license fetch failed` `reason` values (the same on iOS):

| `reason` | Meaning |
|---|---|
| `timeout` | no key within 8 s — the license server took the request and never answered |
| `connection_failed` | the license server couldn't be reached (no internet, host down) or refused the login |
| `connection_lost` | the connection to the license server dropped before a key arrived |
| `bad_response` | a reply arrived but held no usable key |

`sleep recording upload failed` `reason` values (the same on iOS):

| `reason` | Meaning |
|---|---|
| `invalid` | the upload response's status was `STATUS_CODE_INVALID` |
| `bad_sleep_request` | … `STATUS_CODE_BAD_SLEEP_REQUEST` |
| `sleep_stages_timeseries_data_issue` | … `STATUS_CODE_SLEEP_STAGES_TIMESERIES_DATA_ISSUE` |
| `unrecognized_status` | … a status code the SDK doesn't recognise |
| `invalid_argument` | the RPC itself failed with gRPC `INVALID_ARGUMENT` — the server validated the payload and refused it |

`device firmware update failed` `reason` values. When the band / Bluetooth layer reported an OTA status,
`reason` is that status's name, lowercased (the same list on iOS):

| `reason` | Meaning |
|---|---|
| `crc_error` | the band rejected the image's CRC |
| `invalid_header_info` | the band rejected the image header |
| `invalid_packet_length` | the band rejected a packet's length |
| `insufficient_buffer` | the band ran out of buffer |
| `insufficient_flash` | the image doesn't fit in the band's update area |
| `unknown_error` | the band reported an unknown error. Also what it sends when it refuses the finished image at the verify step (not a valid firmware image, or not a known Philips PSP) |
| `flash_write_error` | the band failed to write the image to flash |
| `unrecognized_status` | the band sent a status code the Bluetooth layer doesn't know (the raw reply is logged) |
| `app_cancel` | the transfer was cancelled — on Android this is also what a link lost mid-flash and the transfer's 5 s no-response watchdog report |
| `app_not_enough_data` | the image file is too short to be a firmware image |
| `app_missing_objects` | the phone's Bluetooth objects for the transfer were missing |
| `app_missing_file` | the image file couldn't be opened |
| `app_missing_device` | no device to transfer to |
| `app_existing_ota` | the band holds an incomplete earlier update (the SDK resets the band and retries once before reporting this) |

Otherwise an SDK-level code:

| `reason` | Meaning | Platforms |
|---|---|---|
| `not_connected` | no band connected when `updateFirmware` was called | both |
| `not_configured` | the band reported it isn't configured | both |
| `no_update_available` | neither `updateRequired` nor `updateSuggested` was set, so there was nothing to install | both |
| `firmware_not_available` | the server won't provide the version for this band (not published, not allowed by the organization's firmware gate, or no single OTA image) | both |
| `download_failed` | the image download failed (network, or an expired link) | both |
| `unknown` | any other error, including a cancelled calling coroutine | both |

`progress` tells the `app_cancel` cases apart (SB-3113): at `0` the flash failed before any firmware
moved, partway through it lost the link mid-flash, and at or near `100` it most likely dropped on the
band's completing reboot — which reports as a failure even though the band may come back on the new
firmware.

**Not emitted (removed in SB-2440):** `recording started` / `recording ended` (the host knows when it
starts and ends a recording — fire your own), `user consent given` (fire your own when the user
accepts), `device in foreground connected`, and the old name `device sync failed due to missing
sequence number` (now `device sync failed`).

Related domain signals are separate flows, not analytics events: `syncCompleted`,
`hrSyncFinishedForActivity`, `sleepUploaded`, `deviceReset` and `latestBookend`
(§3.2 table).

#### 3.2.4 Firmware update failures — `SB_FirmwareUpdateError.code`

`updateFirmware` throws `SB_FirmwareUpdateError`. Its `code` names what the user can do about the failure, so the host chooses its message from the code alone — it never has to look at the band's firmware version or parse `message`.

| `code` | When | `canRetry` | Tell the user |
|---|---|---|---|
| `NO_DEVICE` | no band is paired and connected | false | connect the band |
| `NO_UPDATE_AVAILABLE` | neither `updateRequired` nor `updateSuggested` is set | false | nothing to do |
| `NOT_AVAILABLE` | the server won't provide that version for this band (not published, or outside the organization's firmware gate) | false | try again later / contact support |
| `DOWNLOAD_FAILED` | listing, link or download failed in transit | **true** | try again |
| `FLASH_FAILED` | the flash failed and the frame-size backoff has a smaller size left | **true** | try again |
| `RETRIES_EXHAUSTED` | the flash failed at every frame size | false | contact support |
| `DEVICE_RESET_REQUIRED` | the band (firmware before 2.8.0) tried to resume an earlier, interrupted flash and the SDK's own reset-and-retry didn't clear it. The SDK has sent the reset again | **true** | try again once the band has reconnected |
| `FACTORY_RESET_REQUIRED` | the band was in recovery mode (firmware `0.x.x`) and the flash failed. Recovery firmware refuses the reset command, so the SDK doesn't send one | false | factory reset the band with its side button, then update again |

A failed download in recovery mode is still `DOWNLOAD_FAILED`: the band wasn't touched, so retrying can work. Cancelling the calling coroutine is never one of these — the `CancellationException` propagates.

The host never resets the band after a failed update; it just retries. On firmware before 2.8.0 a failed flash leaves the band trying to resume the transfer, which can't succeed, so `updateFirmware` sends the band its reset itself before it throws (or on the next connection, if the band dropped). From 2.8.0 a retried update starts from the beginning, so the SDK sends nothing: the reset is a factory reset and would wipe the band's unsynced data. A band in recovery mode refuses the reset command and gets `FACTORY_RESET_REQUIRED` instead.

### 3.3 Recording control (suspend, on the facade)

Every call below can be made from any thread; the SDK runs them on the main thread (see
[Threading](#threading-sb-3174--behaviour-change) under §3).

| Member | Signature | Notes |
|---|---|---|
| `recordDetailedBiometrics` | `suspend (duration, minDuration) -> Unit` | spot-check, **awaits the whole session end-to-end**; auto-finalizes on the countdown or via `finishCurrentRecording()`. The report arrives earlier, on `spotCheckReport` (§3.2). Throws `NonPositiveDuration` (a `duration` ≤ 0, before the band is touched — SB-3027; it used to crash)/`NoPairedDevice`/`BleStartFailed`/`TooShort`/`BleStopFailed`/`NotEnoughData`/`StillSyncing`; cancel the coroutine to abort |
| `recordActivity` | `suspend (activityName, minDuration) -> Unit` | activity (count-up). **Awaits the whole session end-to-end** — returns on the successful submit (host then runs its survey), throws `NoPairedDevice`/`BleStartFailed`/`TooShort`/`NotEnoughData` |
| `recordMeditation` | `suspend (duration, minDuration, sessionName?, sessionNameAlreadyExists, surveyUrl?) -> Unit` | meditation (always a `duration`-sec countdown). **Awaits end-to-end**; same return/throw contract as `recordActivity` |
| `startCoherence` | `suspend (activityName, settings = SB_CoherenceSettings.DEFAULT, duration = 300, minDuration) -> Unit` | cardiac coherence: an activity recording counting down from `duration` sec, with live coherence readings. **Awaits end-to-end**; same contract as `recordActivity`, plus `AlreadyRecording` (§3.3.1) |
| `endCoherence` | `suspend () -> Unit` | end the coherence session early; the same as `finishCurrentRecording()` |
| `awaitActiveRecordingCompletion` | `suspend () -> Unit` | await a recording the host did **not** start via `record*()` (a process-kill resume) so it can run the survey + surface errors identically; no-op when idle |
| `finishCurrentRecording` | `suspend () -> Unit` | signal stop + window-sync + schedule submit; outcome surfaces in the in-flight `record*()` await |
| `cancelCurrentRecording` | `() -> Unit` | abort without submit — the session is discarded outright: nothing is stored, no report is published, nothing is queued for upload, and the persisted envelope is cleared so a later launch can't resurrect it. The band is stopped (or the stop armed for the next configure) and `recordingState` goes straight from `Recording` to `Idle` with no `Finalizing` phase; an in-flight `record*()`/`awaitActiveRecordingCompletion()` await resolves as a cancellation |
| `pauseRecording` | `() -> Unit` | pause the running activity/meditation: freeze the elapsed clock + stop the device PPG stream (no biometrics accrue). No-op if not recording / already paused / spot-check |
| `resumeRecording` | `() -> Unit` | resume a paused recording: record the pause window + restart the device stream. Each paused span is excluded from the session's `active_workout_segments` |
| `resumeActiveRecording` | `() -> Unit` | resume a recording persisted across a process kill (crash-restore / app launch). Since SB-1745 this is *restore*, not blindly *resume*: if the persisted envelope carries a stop intent (the user had already tapped End before the process died) it re-enters finalize at the persisted stop instant instead of resuming the count-up; if the envelope is older than 24h with no stop intent it is discarded rather than resurrected. Only a genuinely still-running session resumes live |
| `activeRecording` | `val SB_PersistedRecording?` | crash-restore: a recording persisted across process death. `isCoherence` marks a coherence session (§3.3.1) |
| `isRecordingNotificationTap` | `(Intent?) -> Boolean` | `true` when the intent is a tap on the SDK's ongoing-recording notification (SB-2946). The tap opens your launcher activity, so on a warm tap it is otherwise indistinguishable from an app-icon tap — check it in your launcher activity (`onCreate` and `onNewIntent`) to route to your recording screen whether or not the app was already running |
| `activeRecordingState` | `val SB_ActiveRecordingInfo?` | flat snapshot of the live activity/meditation recording the engine is driving (for the live screen) |

**Tick cadence vs. publish cadence (SB-1949, SB-2243).** Activity/meditation and spot check each tick
once per elapsed second, aligned to the second boundary, and `recordingState` is published **only when
the whole second changes** — at most once per second — with `elapsedMs` floored to that whole second.
Hosts driving a `MM:SS` display or a `targetMs - elapsedMs` countdown see no difference; hosts that were
relying on sub-second `elapsedMs` resolution see whole seconds. Countdown expiry is not tied to this
tick (see below). (Publishing raw milliseconds made every emission a distinct value
that no `StateFlow` collector could dedupe: four to five recompositions a second, per collector, for
the length of a recording. Measured on a Pixel 10 Pro over matched 20-minute screen-on activity
recordings, coalescing plus the host-side chart and animation fixes was worth ~13% of app CPU and ~12%
of battery drain.)

**Countdowns end on their target (SB-2243).** For a countdown (`targetMs != null`) the published
`elapsedMs` never exceeds `targetMs`, and the session is stored ending **no later than its target**
(start + target + completed pauses) however it ends — the auto-stop, `finishCurrentRecording()` after
the display reached the target, or a finalize after a process restore. A 30-minute meditation therefore
records exactly 30:00 even when the phone wakes late or the user taps End on a display sitting at 30:00.
Ending earlier than the target is unaffected.

The auto-stop (and its end cue) fires on the first wake after the target from any of: a one-shot timer
to the deadline, each band HR sample (about once a second while the band streams), or the app returning
to the foreground. The SDK also holds a best-effort partial wakelock while a countdown runs (released on
pause and at the end, bounded by a timeout). Some OEM battery managers ignore it; the stored duration
doesn't depend on it, only the timing of the cue. The `WAKE_LOCK` permission merges in from the SDK
manifest; the host doesn't declare it.

#### 3.3.1 Cardiac coherence (SB-2673) ⚠️ interface change

A coherence session is an **activity recording** with the coherence library running on its live
beat-to-beat intervals. It runs like `recordActivity`: same band stream, `canFinalize` gate,
pause/resume, post-stop sync, `activityReport` and submit. Unlike `recordActivity`, it has a fixed
length (five minutes by default): `recordingState` counts down as `Recording(elapsedMs, targetMs =
duration)`, and the session finalizes itself when time runs out, the way `recordMeditation` does. It is
stored as a general-cardio activity under the name you pass. On top of that it publishes a live reading
on `coherence`, and when it finishes it uploads a session package. iOS parity: SB-2671.

```kotlin
suspend fun startCoherence(
    activityName: String,                                   // localized, e.g. "Coherence Check"
    settings: SB_CoherenceSettings = SB_CoherenceSettings.DEFAULT,
    duration: Int = SB_CoherenceSettings.DEFAULT_DURATION_SECONDS,   // 300
    minDuration: Int,
)                                                           // returns once finalized: at the target, or after endCoherence()
suspend fun endCoherence()                                  // end early; same as finishCurrentRecording()

val coherence: SharedFlow<SB_CoherenceReading>
val coherenceHistory: StateFlow<List<Double?>>              // one alignment per second since the start; null = no reading
val isCoherenceAvailable: StateFlow<Boolean>
```

**Only offer it when it's available.** Show a coherence entry point only while `isCoherenceAvailable`
is `true`. That means your org has `cardiac_coherence` enabled with `execution_location = mobile_sdk`.
The flag follows the Algo Store list, including the copy restored at launch, so it is correct offline
too. `startCoherence` does not check it: a session started without the algorithm still runs and
publishes readings, but uploads no package.

`startCoherence` throws `SB_RecordingError.AlreadyRecording` if a recording or another coherence session
is already running, and otherwise whatever `recordActivity` throws. `cancelCurrentRecording()` cancels
the session: nothing is submitted and no package is built.

**Readings.** `coherence` emits whenever a beat arrives, and also once a second. The per-second emission
matters because the library only notices that beats have stopped when it is asked.

```kotlin
data class SB_CoherenceReading(
    val elapsedSeconds: Double,
    val isReady: Boolean,
    val stage: SB_CoherenceStage,          // COLLECTING / PROVISIONAL / ESTABLISHED
    val reason: SB_CoherenceReason,        // LEARNING / REBUILDING / WAITING_FRESH / HOLD_STEADY / LOW_VARIATION / EARLY / ACTIVE
    val alignment: Double?,                // 0..1, 18 s window; null unless isReady
    val referenceAlignment: Double?,       // 0..1, whole 60 s history; null until ESTABLISHED
    val breathsPerMinute: Double?,         // the wave the rhythm follows; null if none found
    val progress: Double,                  // 0..1 toward the first reading
    val maturityProgress: Double,          // 0..1 toward the 60 s reference
    val variationMs: Double,
    val artifactRatio: Double,             // 0..1 share of beats outside 300–2000 ms
    val acceptedBeats: Int,
    val historySeconds: Double,
    val lastBeatAgeMs: Int?,               // ms since the newest beat; null before the first
)
```

- **The first reading** needs 18 s and 14 beats. The 60 s reference needs 58 s and 35 beats.
- **Until then**, `alignment` is `null`. The library's 0.5 placeholder is never passed through.
- **Gaps:** a gap of more than 2.5 s between beats starts the history again (`REBUILDING`).
- **Stale readings:** when beats stop, a ready reading keeps its last value for up to 8 s before going
  to `WAITING_FRESH`. Use `lastBeatAgeMs` to tell when a ready reading is going stale.
- **The band's clock.** The band stamps each beat about 6.5 s before the phone receives it. The SDK
  measures that lag from the live beats and asks the library on the band's clock, so the history spans
  the full 60 s and the reference establishes on time (about a minute in).
- **Display is the app's job:** score scale, bands, smoothing, and wording for each `reason`. The
  library's own wording was written for a fingertip sensor; `HOLD_STEADY` in particular needs wording
  that suits a wrist band.

```kotlin
data class SB_CoherenceSettings(
    val inhaleSeconds: Double = 5.0,
    val exhaleSeconds: Double = 5.0,
    val highMin: Double = 0.6,             // placeholder
    val mediumMin: Double = 0.35,          // placeholder
    val displayFullScale: Double = 0.9,
) { companion object { val DEFAULT; const val DEFAULT_DURATION_SECONDS = 300 } }
```

The settings never change the readings. They are recorded in the package so a report can show what the
user saw, and `highMin` / `mediumMin` set the summary's time-in-band figures.

**Upload.** At finalize, the session package is queued for the `cardiac_coherence` algorithm, ahead of
the activity's own submit, the same way the HR Zone result travels with a workout:
- **Contents:** one reading per second, every beat, events, and a summary (`coherenceSession` schema
  2.0.0, readings and beats stored column-wise: about 31 KB for five minutes).
- **Delivery:** it retries while offline. Nothing is needed from the host.
- **Refusals are final.** The server caps one algorithm result at 64 KB. A package over that is refused
  before it is sent, and a gRPC `INVALID_ARGUMENT` from the server is treated as final too, so neither
  holds the activity's submit back on every retry.
- **When it is skipped:** if your org doesn't have `cardiac_coherence` enabled with
  `execution_location = mobile_sdk`, nothing is uploaded and the activity submits as normal.

**Results.** At finalize, after the package is queued and before the activity is submitted, the SDK
publishes the session's results once on `coherenceReport`. It also keeps them on the phone, so you can
open the same results from your timeline later:

```kotlin
val coherenceReport: SharedFlow<SB_CoherenceReport>
fun coherenceReport(startTsMillis: Long): SB_CoherenceReport?   // null: not a coherence session from this phone

data class SB_CoherenceReport(
    val startTsMillis: Long,               // the activity's start, as the timeline files it
    val endTsMillis: Long,
    val durationSeconds: Int,
    val settings: SB_CoherenceSettings,
    val alignments: List<Double?>,         // one per second of the whole session; null = no reading
    val meanAlignment: Double?,            // over the seconds with a reading
    val breathsPerMinute: Double?,         // mean
    val timeInHighSeconds: Int,            // alignment >= settings.highMin
    val percentInHigh: Double,             // 0..100, from the first reading on (start-up excluded)
    val finalReferenceAlignment: Double?,
)
```

Results are kept whether or not `cardiac_coherence` is enabled, because the report belongs to the user
and the upload belongs to the org. They are deleted on sign-out. The server has no way to read a
session back, so the lookup only works for sessions recorded on this phone.

**Session chart.** `coherenceHistory` is the running session's per-second alignment. Bind your chart to
it rather than accumulating `coherence` yourself. It is replaced in full when the SDK back-fills (see
below), and it is cleared when a new session starts.

**After an app kill.** The persisted recording says whether it is a coherence session:

```kotlin
data class SB_PersistedRecording(
    // …
    val coherenceSettings: SB_CoherenceSettings? = null,   // null for every other recording
) { val isCoherence: Boolean }
```

On relaunch, check `activeRecording?.isCoherence`. If it is `true`, bring the user back to your
coherence screen rather than the activity screen, and await `awaitActiveRecordingCompletion()` as you
would for any restored recording.
- **Live readings:** the SDK starts a new library instance on the session's original clock, so
  `coherence` resumes and `elapsedSeconds` keeps counting from the real start.
- **The gap:** the band keeps recording to flash through the kill. Each `syncCompleted` while the
  session runs replays the synced beats, and `coherenceHistory` fills in the stretch the app missed.
- **At finalize:** the post-stop sync has brought in the whole window, so the package and report are
  rebuilt from the stored beats in full.

### 3.4 Device & BLE control (on the facade)

Pairing, connection, device commands, and sync are driven through the facade. (Device-telemetry
observation is the §3.1 `connected` / `charging` / `batteryLevel` / `bluetoothAvailable` / `buttonTaps`
flows + the §3.2 `deviceConnected` / `deviceFullyConfigured` / `deviceDisconnected` events, plus the
connected-device identity below.)

**Pairing — one SDK-owned transaction**

Pairing is **one transaction owned by the SDK**, not a sequence of host calls. Three methods open,
advance, and close it; everything in between is reported on the `pairingState` flow (§3.1).

| Member | Signature | Notes |
|---|---|---|
| `beginPairing` | `() -> Unit` | open a transaction and start scanning. Calling it again restarts one already open |
| `selectDevice` | `(id: String) -> Unit` | pair with one of the bands from the current `Scanning` payload; `id` is the band's `macAddress`, the same identifier `connect`/`disconnect` take |
| `endPairing` | `() -> Unit` | cancel a running transaction, or dismiss a terminal one. Idempotent, safe from any state |
| `pairingState` | `StateFlow<SB_PairingState?>` | the transaction's state; `null` when none is open |

```kotlin
sealed interface SB_PairingState {
    data class Scanning(val devices: List<SB_DiscoveredDevice>) : SB_PairingState  // cumulative, de-duplicated
    data class Connecting(val device: SB_DiscoveredDevice) : SB_PairingState
    data class AwaitingConfirmation(val device: SB_DiscoveredDevice) : SB_PairingState  // band blinking; press its button
    data class Paired(val device: SB_PairedDeviceState) : SB_PairingState          // terminal
    data class Failed(val reason: SB_PairingFailure) : SB_PairingState             // terminal
}

enum class SB_PairingFailure {
    ScanTimeout, ConnectTimeout, ConnectionLost, NotConfirmed, DeviceUnavailable, BluetoothOff
}
```

| `SB_PairingFailure` | Meaning |
|---|---|
| `ScanTimeout` | no pair-eligible band was found within the scan window |
| `ConnectTimeout` | the BLE link to the selected band never came up |
| `ConnectionLost` | the band disconnected after connect, before the pair completed |
| `NotConfirmed` | the band connected, but the user never pressed its button within the confirmation window |
| `DeviceUnavailable` | `selectDevice` was called with an id that isn't in the current `Scanning` payload |
| `BluetoothOff` | the phone's Bluetooth adapter is off, so no scan was started. Reported **immediately** from `beginPairing()`, not after the scan window |

Render the state; make three calls:

```kotlin
lifecycleScope.launch {
    SensorBioSDK.pairingState.collect { state ->
        when (state) {
            is SB_PairingState.Scanning             -> showList(state.devices)   // tap → selectDevice(device.macAddress)
            is SB_PairingState.Connecting           -> showConnecting()
            is SB_PairingState.AwaitingConfirmation -> showPressTheButton()
            is SB_PairingState.Paired               -> showAllSet(state.device)   // dismiss → endPairing()
            is SB_PairingState.Failed               -> showCantReachBand(state.reason)  // dismiss → endPairing()
            null                                    -> showStartScreen()
        }
    }
}
SensorBioSDK.beginPairing()
```

**What the SDK does inside the transaction**, so the host doesn't: scanning and discovery
de-duplication; re-issuing the scan once Bluetooth becomes available (a scan issued while the adapter is
still coming up is refused, which is what happens on a first-run pair with the permission prompt still on
screen); connecting; the on-band confirmation choreography (blink + buzz, listening for the button,
acknowledging the press, and refusing a late press once the window closes); persistence; server
registration including the device-type wire mapping; configuring the band over the link that is already
up; suppressing BLE auto-reconnect so a previously-paired band can't steal the link mid-pair; and every
timeout — scan, connect, confirm, and a configure backstop.

**Handling Bluetooth off.** `beginPairing()` checks the real adapter state before it scans. With the
adapter off it starts no scan and publishes `Failed(BluetoothOff)` straight away, instead of scanning an
empty list for the whole scan window and then reporting `ScanTimeout`. The SDK never shows a dialog or
turns Bluetooth on itself; the host asks the user, then opens a fresh transaction:

```kotlin
private val enableBluetooth =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) SensorBioSDK.beginPairing()
    }

// in the pairingState collector:
is SB_PairingState.Failed -> if (state.reason == SB_PairingFailure.BluetoothOff) {
    SensorBioSDK.endPairing()
    enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))  // needs BLUETOOTH_CONNECT on API 31+
} else {
    showCantReachBand(state.reason)
}
```

Close the failed transaction with `endPairing()` before retrying, as above. `pairingState` is a
`StateFlow`, so a `beginPairing()` over a still-published `Failed(BluetoothOff)` while Bluetooth is still
off publishes an equal value, and a collector never sees it: the retry looks like it did nothing.

The host keeps what is genuinely host-side: the **runtime Bluetooth permissions** (§1.1 — the SDK scans,
it never asks for the grant), which screen to show, analytics, and any cosmetic hold or countdown.

> **Nothing is persisted, registered, or reported to the server until the user confirms on the band.** A
> transaction that ends any way other than `Paired` — cancelled, timed out, dropped — leaves **no trace**:
> no persisted device, no BLE registration, no server-side link event. There is nothing for the host to
> undo, which is why no un-pair or reset call is needed on the failure paths.

`Paired` means the band is ready: persisted, registered, reported, and **configured** — no reconnect
required. A band that pairs but fails to *configure* (firmware too old to answer some setup commands)
still reports `Paired`, because the pair is real and configuration retries on the next reconnect;
unpairing it would put the forced-firmware-update flow that fixes it out of reach. The two terminal
states persist until `endPairing()`, so a host showing an "all set" or "can't reach the band" screen
keeps the transaction open until that screen is dismissed — and the SDK keeps the forced-firmware prompt
(`updateRequired`) suppressed for that whole window. A required update is raised on the *reconnect* after
pairing, so a host that wants it raised promptly drops the link (`disconnect()`) when it dismisses the
all-set screen.

**Connection, unpair & device commands**

| Member | Signature | Notes |
|---|---|---|
| `connect` | `(id: String) -> Unit` | manual reconnect of the paired device; **not** used for pairing |
| `disconnect` | `(id: String? = null) -> Unit` | drop the connection (null = current device) |
| `removeDeviceFromPairedDevices` | `(id: String) -> Unit` | unpair. Any thread; runs on the main thread, so from elsewhere `pairedDevice` / `haveDevice` clear just after it returns (SB-3174) |
| `reset` | `() -> Unit` | send the connected band its reset command. This is a **factory reset**: the band deletes its storage pointers, every setting and its data key, then reboots, so unsynced data is lost. The outcome arrives on `deviceReset` (§3.2). Don't call it after a failed update: `updateFirmware` sends it itself when the band needs it (§3.2.4) |
| `userLED` | `suspend (red=…, green=…, blue=…, blink=…, seconds: Int)` | LED control (awaits the BLE write) |
| `hapticMotor` | `suspend (pulse: Boolean = false, intensity: Int, seconds: Int)` | run the haptic motor (awaits the BLE write). `pulse` = pulse vs. solid (haptic analogue of `blink`); `intensity` is 0..100% |
| `updateFirmware` / `setFirmwareUpdateDeviceId` | `suspend (delay?, size?)` *(throws `SB_FirmwareUpdateError(code)`)* / `(deviceId: String?)` | update the band to `latestFirmwareVersion`: the SDK downloads the image through the Sensr API (`ListFirmwareVersions` → `GetFirmwareDownloadURL`) and flashes it — the host supplies no image. Download progress on `firmwareDownloadProgress`, flash progress on `firmwareProgress` (§3.2). On failure it throws `SB_FirmwareUpdateError`, whose `code` (`SB_FirmwareUpdateError.Code`) says what the user can do — pick the message from the code; `message` is diagnostic text. `canRetry` is true for `DOWNLOAD_FAILED`, `FLASH_FAILED` and `DEVICE_RESET_REQUIRED`; the host never resets the band before retrying. See §3.2.4 for the codes. Cancelling the calling coroutine is not reported as an `SB_FirmwareUpdateError` (and no failure event is sent): the `CancellationException` propagates unchanged. `delay`/`size` override the adaptive frame defaults. Each call reports `device firmware update failed` or `device firmware update successful` on `analyticsEvents` (§3.2.3). `setFirmwareUpdateDeviceId` is the session-guard seam |
| `updateConnectedDeviceFirmware` | `(packet: SB_FirmwareVersionPacket) -> Unit` | apply a resolved firmware-version packet to the connected device |
| `migrateDeviceTypeAfterFlash` | `() -> Unit` | call after a flash completes: if the device was an Alter/AlterV2 migrated onto Sensr firmware, rewrite its stored type to the Sensr equivalent + re-register so the forced-update gate stops re-firing on reconnect. No-op for a same-type flash. Any thread; runs on the main thread (SB-3174) |
| `setAskForDeviceResponse` | `(enable: Boolean) -> Unit` | device button-tap prompting. **Not needed for pairing** — `beginPairing` runs the LED/haptic confirmation and the button listening itself; reach for this (and `userLED` / `hapticMotor`) only for your own device interactions outside a pair |
| `syncDeviceData` | `suspend (force: Boolean = false) -> …` | trigger a packet-count sync |
| `airplaneMode` | `suspend () -> Unit` | put the connected device into airplane mode; persists + publishes `deviceAirplaneModeOn`, cleared on next connect |
| `performBackgroundTasks` | `suspend () -> …` | run queued background work (WorkManager entry) |

**Connected-device identity (on the facade; populated after connect, cleared on disconnect):**

| Member | Type | Notes |
|---|---|---|
| `serialNumber` | `StateFlow<String?>` | connected device serial, null until read |
| `firmwareVersion` | `StateFlow<String?>` | connected device firmware revision, null until read |
| `hardwareRevision` | `StateFlow<String?>` | connected device hardware revision string, null until read |
| `type` | `StateFlow<SB_BluetoothDeviceType?>` | resolved device model (hardware-revision aware), null when disconnected |
| `isConnectedDeviceSensr` | `val Boolean` | connected device is a "sensr"-family device (vs "alter") |
| `isFullyConfigured` | `StateFlow<Boolean>` | connected device has reported its hardware revision |
| `modelNumber` / `manufacturerName` | `StateFlow<String?>` | device-info strings, null until read |
| `bluetoothSoftwareRevision` / `algorithmsSoftwareRevision` / `sleepSoftwareRevision` | `StateFlow<String?>` | per-component software revisions, null until read |
| `worn` | `StateFlow<Boolean?>` | whether the device is currently worn; null until reported |
| `deviceAirplaneModeOn` | `StateFlow<Boolean>` | device put into airplane mode via `airplaneMode()`; hydrated from prefs, cleared on connect |
| `isAirplaneModeActive` | `val Boolean` | convenience snapshot of `deviceAirplaneModeOn` |

**Remote config / globals + lifecycle (also on the facade):**

| Member | Type | Notes |
|---|---|---|
| `remoteGlobals` | `SB_RemoteGlobals` | goals/branding globals |
| `rawDataEnabled` | `val Boolean` | whether raw sensor logging is active (sensor-config raw channel or legacy `rawSensorDataLogging`); raw logging fills device storage faster, so the host shortens its "haven't synced" reminder (armed off §3.2 `syncCompleted`) when true |
| `attachRemoteGlobals(owner)` / `refreshGlobalState()` | — / `suspend (): SB_OrgMembership` | globals lifecycle auto-refresh / manual refresh returning org membership |
| `deviceId` | `val String` | SDK-owned stable per-install id (generated + persisted in `sdk_prefs`; survives `clearPrefsOnLogout`, changes only on reinstall / data clear); read-only — the host reads it only to tag its own analytics with the same id |
| `clearLocalRecordingState()` | — | recording-state lifecycle |
| `refreshUserAppSettings()` | `suspend (): SB_UserAppSettings` | force-refresh the app-settings backing the `userAppSettings` flow (§3.1) |


---

## 4. Host seams (the legitimate public extension points)

The public binary exposes a **single host-supplied hook**: `logHandler` (§2.2) — the sink the SDK
writes its logs to (unset = silent). App identity is supplied once as configuration via `SB_AppConfig`
(`appType` / `appFlavor` / `appDisplayName` / `enableCrashlytics`) passed to `initialize` (§2.1).

Everything a host previously wired as a supplied callback or implemented interface is now delivered
through the observable event streams (§3.2) — the host **observes**, it does not implement a seam:

- **Sync notifications** — observe `syncCompleted` and arm your own "haven't synced" reminder from it
  (it fires on both the detailed drain and the nothing-to-fetch short-circuit, so either way the band
  was reached). Removed in favour of this: a `syncNotificationActions` stream of explicit
  SCHEDULE/CANCEL requests, which armed off *connection* events rather than off a sync.
- **A session that ended without the user asking** — observe `reauthenticationRequired`, run teardown, and route to login (§3.2.2). (`signOutComplete` was the old signal and is no longer emitted.)
- **Lapsed device subscription** — observe `subscriptionLost`, sign out, and explain why (§3.2.1).
- **Analytics** — observe `analyticsEvents` and forward them to your analytics provider (event set: §3.2.3).

---

## 5. Server APIs (flat on the facade)

Called directly on `SensorBioSDK.<method>(…)`. One-shot reads are `suspend fun … : SB_…` (pull-to-refresh / single fetch). The cache-backed reads additionally expose an **`…Updates(…): Flow<SB_…>`** sibling (iOS-parity `…Updates` → `AsyncThrowingStream`): a stale-while-revalidate stream that emits the last-known cached value immediately, then the authoritative value (fresh server value, or the final/stale cache per the cache policy — final-past served from disk, today always fetched, `forceRemote` bypass, stale-on-failure fallback). `collect { … }` one of these from a ViewModel instead of pairing a cache peek with a fetch. The `suspend cachedX(…)` peeks were removed in favour of the streams.

| Domain | Methods (flat on `SensorBioSDK`) |
|---|---|
| Dashboard | `fetchDashboardData(date: Instant, tzOffset, forceRemote)`, `dashboardUpdates(date: Instant, tzOffset, forceRemote): Flow<SB_DashboardData>` *(the one read a dashboard makes per day — see "One read per day" below)*, `clearDashboardData(date: Instant)` *(`metricsList` also carries the SDK's own `TEMPERATURE_DASH_METRIC` and `STRESS_INDEX_DASH_METRIC` tiles — see below and §5.9.1)* |
| Skin temperature | `getSkinTemperature(date: Instant) -> SB_SkinTemperature?` *(local-first read — aggregates the local `temperature_data` rows for the day into min/max/average + ascending points, all Celsius, with no network when the day has points on device; a day with none falls back to the server, backfills the points locally as already-uploaded rows and re-reads — §5.13. Never throws; null when the day has no points anywhere or the fallback fails. The day is the HR / HRV / RR reads' — midnight to midnight plus every sleep that ended on it — and each point carries an `SB_HRPointType` ASLEEP / AWAKE tag (SB-1433). App applies °C/°F for display.)* |
| Skin temperature trending | `fetchDailyTemperature(date: Instant, forceRemote: Boolean = false) -> SB_DailyTemperatureTrending`, `fetchRangeTemperature(date: Instant, granularity: SB_ViewGranularity, forceRemote: Boolean = false) -> SB_TemperatureRangeTrending` *(server reads, disk-cached like the other trending reads; Celsius. Range takes WEEK / MONTH / YEAR only — §5.13.)* |
| SpO2 | `getSpO2(date: Instant) -> SB_SpO2?` *(SB-1433 — on-device read: aggregates the valid, non-zero SpO2 slots of the local `ppg_data_results` rows for the day into min/max/average + ascending points, in percent, each tagged `SB_HRPointType` ASLEEP / AWAKE (same day window as the HR / HRV / RR reads); no network; null when the day has no valid readings. Day only — `fetchRangeSpO2` is the server week/month/year read.)* |
| Local-first dashboard | `getDashboardData(date: Instant) -> SB_DashboardData` *(SB-2422 — the same payload as `fetchDashboardData`, assembled on the device: rings from the local sleep / recovery / activity scores, tiles from the `get…Points` reads, plus the skin temperature and stress index tiles `fetchDashboardData` adds (§5.9.1); the respiratory-rate and SpO2 tiles as the server's take them — the day's longest sleep, or the whole day when it has no sleep, with SpO2 falling back to `getSpO2`'s day mean. The resting HR, HRV, respiratory-rate and SpO2 tiles carry `IMPROVEMENT_VS_BASELINE` footers from `getBiometricBaselines` (§5.8.1) when the metric has a baseline; the rest are `VALUE_NOT_SET`. Never throws; a part it can't read is absent. No insights or sleep recommendation.)* |
| Biometric baselines | `getBiometricBaselines(date: Instant) -> SB_BiometricBaselines` *(the day's resting HR / HRV / respiratory rate / SpO2 against their 30-day baselines, computed on the device — see §5.8.1)* |
| Continuous stress index | `getStressIndex(date: Instant) -> SB_StressIndexDay?`, `fetchStressIndex(date: Instant) -> SB_StressIndexDay?` *(SB-2229 — on-device and server reads of a day's stress index — see §5.9.1)* |
| Device data export | `getDevicePackets(handler: suspend (SB_DevicePacketBatch) -> Unit) -> Int` *(SB-2630, SB-3162 — online and offline mode: parses the stored raw device packets to CSV on the device and hands them over a page at a time, each page taken once `handler` returns; untaken data is kept 48 h — see [Device data export](#device-data-export-sb-2630--interface-change))* |
| Local-first HR points | `getHRPoints(date: Instant) -> SB_HRDataPoints` *(local-first read — see §5.2)* |
| Local-first HRV points | `getHRVPoints(date: Instant) -> SB_HRVDataPoints` *(local-first read — see §5.3)* |
| Local-first RR points | `getRRPoints(date: Instant) -> SB_RRDataPoints` *(local-first read — see §5.4)* |
| Local-first steps | `getStepsPoints(date: Instant) -> SB_StepsDataPoints` *(local-first read — see §5.5)* |
| Local-first calories | `getCaloriesPoints(date: Instant) -> SB_CaloriesDataPoints` *(local-first read — see §5.6)* |
| Local-first sleep | `getSleepDetail(date: Instant) -> SB_SleepDetailDay?` *(local-first read — same shape as the server `fetchSleepDetail`, rebuilt from the on-device `sleep_sessions` row; see §5.7)* |
| Local-first sleep graphs | `getSleepHR(sessionEndTimestamp: Long)`, `getSleepHRV(…)`, `getSleepRR(…)` — each `-> List<SB_TimeValuePoint>` *(the session's HR / HRV / RR timeseries for the sleep biometric graphs; local-first with server-detail fallback; see §5.7)* |
| Local-first sleep disturbances | `getSleepArmDisturbances(sessionEndTimestamp: Long) -> List<SB_SleepDisturbancePoint>` *(the session's arm-restlessness severity timeline, bucketed from on-device `activity_packets`; colour-free `SB_SleepDisturbanceLevel` per epoch; fully local, no fallback; see §5.7)* |
| Trending | `fetchRangeHR`/`fetchDailyHR`, `fetchRangeHRV`/`fetchDailyHRV`, `fetchRangeRR`/`fetchDailyRR`, `fetchDailySpO2` *(daily only — the range SpO2 read was removed, see "Removed public methods" below)*, `fetchCalories`, `fetchSteps`, `fetchDailyActivityDetail`, `fetchRangeRecovery`/`fetchDailyRecovery` *(all take `date: Instant`; `forceRemote` optional)*. **All four daily biometric reads return the same `SB_BiometricDailyTrending` — see §5.10.** Stale-then-fresh `Flow` siblings: `rangeHRUpdates`/`dailyHRUpdates`, `rangeHRVUpdates`/`dailyHRVUpdates`, `rangeRRUpdates`/`dailyRRUpdates`, `dailySpO2Updates`, `caloriesUpdates`, `stepsUpdates`, `dailyActivityDetailUpdates`, `rangeRecoveryUpdates`/`dailyRecoveryUpdates`. *(`fetchDailyRecovery`/`dailyRecoveryUpdates` are computed on-device where possible — see §5.8; `fetchDailyActivityDetail`/`dailyActivityDetailUpdates` likewise for `DAY` — see §5.9)* |
| Sleep | `fetchSleepDetail(endDate: Instant, endTimestamp, forceRemote?)`, `fetchSleepAggregation(date: Instant, …, forceRemote?)` *(+ `sleepDetailUpdates(endDate: Instant, endTimestamp, forceRemote?): Flow<SB_SleepDetailDay>` / `sleepAggregationUpdates(date: Instant, …, forceRemote?): Flow<SB_SleepDetailAggregated>` stale-then-fresh streams)*, `fetchSleepSessions(date: Instant)`, `deleteSleepSession(endTimestamp, date: Instant)`, `modifySleepSession(onset: Instant, wakeUp: Instant, endTimestamp, date: Instant) -> String`, `addSleepSession(onset: Instant, wakeUp: Instant)` *(writes throw `SB_SleepWriteError`)* |
| Workouts | `fetchWorkoutDetail(workoutTime: Instant)` *(falls back to the locally-built report — §5.11)*, `modifyWorkout(action, date: Instant, timestamp: Instant, …)`, `fetchWorkoutSummary(date: Instant, granularity: SB_SummaryGranularity, workoutName, workoutTime: Instant)`, `fetchWorkoutTimeline(…, direction: SB_PageFetchDirection) -> SB_WorkoutTimelineResult`, `workoutTimelineUpdates() -> Flow<SB_WorkoutTimelineResult>` *(stale→fresh first page — §5.12)*, `fetchWorkoutRecordingInfo` |
| In-flight submissions | `reconcileSubmissions(entries: List<SB_WorkoutEntry>)` *(flip matched in-flight cards → processed; call after each `fetchWorkoutTimeline` with `result.items.flatMap { it.entries }`; no network)*, `retrySubmission(startTimestamp)` *(re-drive a FAILED submission)* — observe via `inflightSubmissions` (§3.1) |
| Local-first reports | `localRecordingEntries() -> List<SB_LocalRecordingEntry>` *(suspend; real timeline rows for recordings the server hasn't returned — §5.11)*, `localWorkoutDetail(startTimestamp)`, `localMeditationGraph(startTimestamp)`, `localSpotCheckDetails(startTimestamp)` *(all suspend; the stored report, or null)* |
| Activities | `fetchActivityList(forceRemote: Boolean = false) -> SB_ActivityRecordingList` *(network-first, so `recent` reflects the latest workouts; `forceRemote = false` falls back to the last cached list when offline)* |
| Spot-check | `fetchSpotCheckDetails(recordingId)` *(one-shot suspend read; throws on RPC error)* |
| Recording meta | `fetchRecordingMetaInfo(type) -> List<SB_RecordingSessionMetaItem>`, `deleteRecordingMeta(id, name, type)` |
| Insights | `fetchNewInsights`, `fetchPopulationInsightsMetricList`, `fetchPopulationInsights` |
| Signal Studio | `fetchSignalStudioNotifications(date: SB_CalendarDate? = null) -> SB_SignalStudioNotificationFeed`, `submitSignalStudioFeedback(eventId, action: SB_SignalStudioFeedbackAction) -> SB_SignalStudioFeedback` *(suspend; network-only; refused in offline mode — see below)* |
| Meditation | `fetchMeditationGraph(date: Instant, sessionTimestamp)` *(falls back to the locally-built report — §5.11)* |
| Surveys | `submitBriefSurvey(survey)` *(suspend; returns once the answers are durable — the SDK owns when they go on the wire, see below)* |
| Goals | `fetchGoals()`; `updateGoals(steps, calories, sleep)` *(suspend → `SB_UpdateGoalsOutcome`)* |
| Stats | `fetchDailyStats(startDate, days, includeBiometrics, includeSleep, includeSteps)` |
| Agreements | `shouldRequestAgreement`, `acceptAgreements(tosVersion, healthDataVersion)`, `acceptCurrentAgreements` *(suspend)* |
| Account | `updateUserProfile(SB_UserProfileUpdate)`, `changePassword(currentPassword, newPassword)`, `checkEmailAvailability`, `validateAccountRequirements(SB_ValidateAccountRequirementsRequest) -> SB_ValidateAccountRequirementsResult`, `refreshUser`, `hydrateSession`, `generateTemporaryAuthToken() -> String?`, `registerApp(deviceId)` *(`hydrateSession` is `suspend` and returns `SB_HydrateSessionResult` — see §2.1.1)* |
| Recording submit | `createActivitySession(activityName, startEpochMs, durationSecs)` *(suspend; manual after-the-fact log. Inputs the server would refuse throw `SB_ManualActivityError` — `StartsBeforeEarliest(earliestEpochMs)`, `StartsInFuture` (more than a minute ahead), `NonPositiveDuration` — and nothing is queued, so they never become a "Couldn't sync" card; SB-2866)*, `earliestManualActivityStartMs: Long` *(the earliest start it accepts: the account's creation time rounded up to the next minute, never earlier than the server's 2001-09-09 floor, which is also the value when the creation time is unknown — bound the start-date picker to it)* |
| Session | `registerUser(userId, email?, sex?, birthdayYear?, birthdayMonth?, birthdayDay?, heightCm?, weightKg?, imperialUnits, activationCode?) -> SB_RegisterUserOutcome` *(SDK-key register-or-login; org creds come from `sdkCredentials` — see §5.1; this is the SDK's **only** registration path)*, `signOut()`, `persistUser`, `deleteAccount`, `clearSession`, `clearPrefsOnLogout` *(`signOut`/`clearSession` cancel only the SDK's own WorkManager jobs; the host app's WorkManager work is left running; SB-2402)* *(signed-in identity is observable — see §3.1 `session`/`userProfileFlow`)* |


#### Removed public methods (SB-3167) ⚠️ breaking

No first-party app called these, so they were removed from the public surface. iOS removes the same calls.

| Removed | Server RPC | Instead |
|---|---|---|
| `requestPasswordReset(email): SB_RequestPasswordResetOutcome` | `ForgetPassword` | None needed. Users an SDK integration creates (`registerUser`) have no Sensor Bio email or password, so there is nothing to reset. |
| `submitInsightsFeedback(insightId, feedback)` | `ProvideNewInsightsFeedback` | None. `SB_InsightFeedback` stays, as the `feedback` field on `SB_NewInsights` items. |
| `fetchRangeSpO2(date, granularity, forceRemote)`, `rangeSpO2Updates(date, granularity, forceRemote)` | `GetSPO2TrendingGraph` | `fetchDailySpO2` / `dailySpO2Updates` for a day's trending, or `getSpO2(date)` for the on-device read. |
| `fetchTrainedActivities(): List<SB_TrainedActivity>` | `ListActivities` | `fetchActivityList()` for the recordable-activity list. |

Types removed with them: `SB_RequestPasswordResetOutcome`, `SB_SpO2RangeTrending`, `SB_SpO2RangeGraph`. `SB_TrainedActivity` is now `@Deprecated`: nothing returns it, and it will be removed in a later release.

Code that called any of these no longer compiles against this version; delete the call or move to the replacement above.

#### One read per day ⚠️ behavior change

`dashboardUpdates` is the only read a dashboard needs for a day: every value it emits is a whole `SB_DashboardData` — the server's payload plus the tiles the SDK adds from the device (skin temperature below, stress index §5.9.1) — so a dashboard renders each value as it arrives and makes no `getSkinTemperature` or stress-gating read of its own. `fetchDashboardData` returns the same payload once.

- **A past day it has already assembled** is one cached entry, served from the device's storage without a network call; the flow emits it and completes. The entry is replaced when data lands on the day — a sync or backfill of its HR / HRV / RR, activity, steps, sleeps, skin temperature or stress points — and on `forceRemote = true`, which emits the entry and then refetches. It is only kept once the server's payload for the day is final (fetched after the day ended).
- **Otherwise** it emits the last cached payload first (its device tiles read from the device only, so the first paint never waits on the network), then the fresh value, as before.
- **Offline mode:** both reads return the day assembled on the device (`getDashboardData`) instead of throwing `SB_OfflineModeException`.

**Skin temperature tile.** The SDK appends a `TEMPERATURE_DASH_METRIC` tile: the day's mean skin temperature, as `getSkinTemperature`'s `average` — `valueFloat` in Celsius, `value` that rounded, `title` `"SKIN TEMPERATURE"`, `valueUnit` `"°C"`, footer `VALUE_NOT_SET`. It is absent for a day with no temperature reading. It is read from the device (falling back to the server when the device has nothing for the day), alongside the server's request, and never fails the read; the cached first paint reads the device only.

#### Offline mode (SB-2422)

An organization can turn on **offline mode** in its white-label settings when it does not want Sensor Bio holding its users' data. The SDK picks the setting up on its own, and while it is on:

- **Nothing is uploaded.** Metrics from the band are still decoded and stored exactly as before, pending, but no upload work is enqueued: biometrics, activity, steps, temperature, sleep, recording submissions, surveys, workout edits, algorithm results, battery and last-sync telemetry. Upload jobs that carry a request file are kept on disk and held. When the organization turns offline mode off, the held jobs are re-enqueued and every upload type is flushed, so the backlog uploads.
- **Raw device data packets are not uploaded.** They stay on the device for up to 48 hours, for your app to collect as CSV with `getDevicePackets` — which works the same in both modes (see [Device data export](#device-data-export-sb-2630--interface-change) below); offline mode only stops the upload. Turning offline mode off uploads whatever is still stored. Raw sensor logging follows the organization's setting in offline mode too (`rawDataEnabled`). With it off, what is kept is the summary data the band always syncs (steps, events, activity, skin temperature, BBI, PPG results, …); with it on, the raw waveforms (PPG, accelerometer, gyroscope, ECG) are kept alongside it. The band is still acked.
- **Server reads fail.** Every `fetch…` method and every `…Updates` flow throws `SB_OfflineModeException`, even when a cached copy exists — except the configuration reads still allowed below (`fetchGoals`), and the dashboard (`fetchDashboardData` / `dashboardUpdates`), which returns the day assembled on the device (`getDashboardData`). The on-device `get…` reads keep working, and never fall back to the server; `getDashboardData` builds the dashboard from them. Writes that go to the server (`addSleepSession`, `updateGoals`, profile updates, …) fail the same way.
- **Still allowed:** sign-in and sign-up, token refresh, sign-out, account deletion, password change, agreements, the white-label settings fetch itself, reading goals, the enabled-algorithm list, and device linking.

```kotlin
class SB_OfflineModeException : Exception("Unavailable in offline mode")
```

#### Device data export (SB-2630) ⚠️ interface change

The band's raw device data is kept on the phone for up to 48 hours. `getDevicePackets` parses it on the device into CSV — the same rows, byte for byte, that the web device-data download produces — and hands it to your app a page at a time. Where the CSV goes (a file, your own server, another app) is up to you. iOS parity: `getDevicePackets(_:)` (SB-2629, SB-3161).

⚠️ **Behavior change (SB-3162):** `getDevicePackets` used to deliver data only in offline mode. It now works the same in online and offline mode — online, the data is also uploaded, as before — and keeps data you don't take for 48 hours instead of indefinitely. Turning offline mode off no longer ends the streams.

```kotlin
suspend fun getDevicePackets(handler: suspend (SB_DevicePacketBatch) -> Unit): Int   // pages delivered

data class SB_DevicePacketBatch(
    val serialNumber: String,                       // the band the data came from
    val csv: Map<SB_DeviceDataStream, String>,      // data rows per stream, each ending "\n", no header line
    val isEndOfStream: Boolean,                     // this band's stream ended (the band was removed, or a gap: data aged out before you took it)
)

enum class SB_DeviceDataStream(val streamName: String) {
    PPG("ppg"), IMU("imu"), GYRO("gyro"), ECG("ecg"), EVENTS("events"), STEPS("steps"), ACTIVITY("activity"),
    SKIN_TEMPERATURE("skin_temperature"), BATTERY("battery"), AFE_SETTINGS("afe_settings"), WORN("worn"),
    MOTION("motion"), CONTINUOUS_HR("continuous_hr"), SLEEP_WAKE("sleep_wake"), BBI("bbi"), BOOKENDS("bookends"),
    PPG_RESULTS("ppg_results");

    val csvHeader: String   // the stream's CSV header line, no trailing "\n"
}
```

```kotlin
sensorBio.getDevicePackets { batch ->
    for ((stream, rows) in batch.csv) {
        val file = File(folderFor(batch.serialNumber), "${stream.streamName}.csv")
        appendCreatingWithHeader(file, header = stream.csvHeader, rows = rows)   // throw if the write fails
    }
}
```

- **Nothing is taken until your handler returns.** The SDK counts a page as taken — never to be delivered again — only after `handler` returns without throwing. If it throws — or the app is killed mid-page — the call stops (and rethrows your exception), and that page comes back on the next call. Make the handler's write durable (flush and `fd.sync()`) before it returns.
- **Call it whenever you like.** With nothing new it returns `0` without calling `handler`. Calls don't overlap: a second call waits for the first to finish.
- **Pages, not one blob.** Each call delivers everything not yet taken, one page and one band at a time (a page is about 1 MB of raw data, typically 4–14 MB of CSV). `csv` has no header lines, so pages append straight onto one file per stream: write `stream.csvHeader` once, when you create the file. A stream with no rows in a page has no entry.
- **The rows.** The first column of every stream is `ts(ns)`, nanoseconds since the Unix epoch. Rows of a stream arrive in the order the band recorded them, which is almost always — but not strictly — time order; sort on `ts(ns)` if you need it. Different streams are not in step with each other. `PPG` always carries all five channel columns (an absent channel is an empty field).
- **The newest samples arrive with the next sync.** Each sensor's last second or two of samples is held until the band's next sync, when its timing becomes known. Nothing is lost; it is in a later page.
- **Both modes; offline mode only decides uploading.** Online, each row is uploaded as before and also stays available to `getDevicePackets`; offline, it is never uploaded. Data you have taken but that has not uploaded yet still uploads (online), and is never handed to you again. Your streams carry on unchanged when offline mode is turned on or off.
- **48-hour retention.** Data you don't take is deleted 48 hours after its sync — online, only once it has also uploaded; data the server doesn't have yet waits for its upload, however long. Taken data is deleted as soon as it is done: online once it has also uploaded, offline straight away. The limit is time rather than size because a band's flash holds about 3 hours of data with raw logging on but about 7 days without; 48 hours without raw logging is about 4 MB. Call at least every 48 hours to get every sample — after each sync (`syncCompleted`), say.
- **Gaps end a stream.** If data you had not taken yet is deleted at 48 hours, the band's stream can't continue across the hole: the next call ends it with a page whose `isEndOfStream == true` (when there are held-back samples to flush) and starts a new stream at the band's next sync.
- **Sign-out** deletes the stored data with every other on-device record.
- **Removing the band** (`removeDeviceFromPairedDevices`) ends its stream. The next call delivers what the band left — the data stored before the removal, then the samples held back for its next sync — and ends with a page whose `isEndOfStream == true`. A band added afterwards, even the same one, starts a new stream.
- **A new stream starts at the beginning of a sync.** Stored data from the middle of a sync whose start is gone — deleted at 48 hours, or taken by a stream that has since ended — can't be parsed reliably, so it is dropped rather than delivered.
- **Cost.** Parsing is CPU-bound — on a desktop core, roughly 0.5–1 s per MB of raw sensor data — and runs on a background thread, where `handler` is called too. Avoid starting a large backlog from a time-limited background job.

**Server reads land in the database (SB-2422, all orgs).** Separately from offline mode, every daily server read now also saves what it returns into the tables the `get…` reads use — not just the response cache — filling only what the phone is missing, any day including today: HR / HRV / RR per point, steps / calories per hour (only hours with no band rows), and sleep per night including its stage timeline. Band data is never overwritten or marked uploaded. A day viewed online is therefore readable — and scorable — on the device later, offline mode included.

#### Sleep-write errors (SB-2424, SB-2427)

`addSleepSession` and `modifySleepSession` throw `SB_SleepWriteError`:

```kotlin
sealed class SB_SleepWriteError(message: String) : Exception(message) {
    object InsufficientData : SB_SleepWriteError(…)     // not enough band data in the window
    object NeverAsleep : SB_SleepWriteError(…)          // band data, but none of it scored as sleep
    object TimeInFuture : SB_SleepWriteError(…)         // onset or wake-up is in the future
    object WakeUpNotAfterOnset : SB_SleepWriteError(…)  // wake-up is not after onset
    object InvalidTimes : SB_SleepWriteError(…)         // onset or wake-up is missing (modify: or not ordered)
    object SessionNotFound : SB_SleepWriteError(…)      // modify: no session at the given end coordinates
    class ModifyFailed(val serverMessage: String) : SB_SleepWriteError(serverMessage) // modify: unrecognized code
}
```

`addSleepSession` names each refusal separately. Before that it threw `InsufficientData` for all of
them, and it still does for a refusal code the SDK doesn't recognize, so an existing
`catch (e: SB_SleepWriteError.InsufficientData)` keeps working. A `when` over `SB_SleepWriteError`
must cover the new subclasses. Same cases as iOS (SB-2423).

`modifySleepSession` maps the server's refusal codes the same way (SB-2427): not enough data →
`InsufficientData`, invalid times → `InvalidTimes`, no such session → `SessionNotFound`.
`ModifyFailed` is now only the fallback for a code the SDK doesn't recognize; before SB-2427 it was
thrown for every refusal, so a `catch (e: SB_SleepWriteError.ModifyFailed)` alone no longer sees the
known codes. `serverMessage` is the server's unlocalized text — log it, don't show it. The `String`
returned on success is the server's unlocalized status text too; show your own copy. None of the
subclasses carry user-facing text: map each to your own localized string. Same cases as iOS (SB-2426).

#### Brief surveys (SB-2177)

`submitBriefSurvey` keeps its signature; what it does underneath changed, and the change is meant to
be invisible. There is one way to submit a survey and this is it.

**It no longer waits for the network.** The answers are written to the SDK's store first and the call
returns as soon as they are durable. Dismiss your sheet immediately — do not gate a spinner on it,
and do not disable the way off the screen. (iOS did exactly that until SB-2177, awaiting the RPC with
Submit *and* Skip disabled; a 30s deadline plus retries and a token refresh add up to minutes of a
screen the user cannot leave.)

**The SDK decides when it goes on the wire, and "now" is often wrong.** A survey carries its
recording's start timestamp — a sleep's end timestamp — as its only link to that record.
Post-recording reports are built on the device and appear the instant a recording finalizes, so a
user can answer within seconds, while the recording itself is still being uploaded. Sent then, the
server has nothing to attach the survey to: it answers with an empty id, the survey is orphaned, and
nothing on screen says so. The SDK holds the survey until the record is known to have landed, sends
it then, retries on failure, and survives backgrounding and relaunch.

**The answers are readable before they are sent.** Every read that produces a survey merges in what
this device holds — `fetchWorkoutDetail`, `fetchMeditationGraph`, `fetchSleepDetail` /
`sleepDetailUpdates`, and the `localWorkoutDetail` / `localMeditationGraph` replays — so there is
nothing to refetch and nothing to stamp onto your model. A survey that has not landed wins over the
server's copy; once it lands the server's wins, so a survey edited elsewhere is not shadowed by this
device forever.

**You no longer need the returned id.** It is the id the survey will be submitted under: the
server's once one is known (an edit), empty before that. The SDK keeps the id on its own row and
stamps it onto every later submit, so passing `survey.id = null` every time is now correct and
cannot duplicate.


#### Signal Studio notifications (SB-3095)

The user's fired Signal Studio signals, pulled rather than pushed: everything the org's signals sent
to this user on one local day, whether or not a push or email reached them. Fetch it on the same
cadence as the dashboard.

```kotlin
suspend fun fetchSignalStudioNotifications(date: SB_CalendarDate? = null): SB_SignalStudioNotificationFeed
suspend fun submitSignalStudioFeedback(
    eventId: String,
    action: SB_SignalStudioFeedbackAction,
): SB_SignalStudioFeedback
```

- **`date = null` means today in the user's timezone**, resolved by the server from the offset of
  the user's last sync. The feed echoes the day it used (`date`) and the offset (`tzOffsetMinutes`).
- **One notification per fire.** A fire sent on push and email is one entry with two `deliveries`.
  The list is ordered by `firedAtMillis`, oldest first.
- **`deliveries[].channel` and `.status` are open strings.** Today's statuses are `enqueued`, `sent`,
  `delivered`, `opened` and `failed`; render anything else as unknown, not as an error. Skipped fires
  are not in the feed today, and may arrive later with a skipped status.
- **Text follows the signal's current config.** `metricName`, `title`, `body` and `ctaUrl` are read
  from the signal as it is now, so editing a signal changes its older fires too.
- **Late data.** `isLate` means the data arrived after the evaluation window closed; show
  `dataTimeMillis` (when the judged data is from) on such an item, as its push and email do.
- **Feedback.** `DoNotShow(duration)` mutes the *signal* for this user — on every channel, this feed
  included — until `suppressedUntilMillis` on the returned `SB_SignalStudioFeedback`. `NoFeedback`
  sent for the same `eventId` replaces (undoes) that mute; it does not lift a mute set from another
  fire. Re-sending is safe. `NoFeedback` on its own acknowledges one fire without muting — use it
  for a "dismiss this one" action; the signal's later fires still arrive. The feed returns acted-on
  fires too, with their `feedback`, so hiding is the app's job: skip fires whose `feedback.type` is
  `NO_FEEDBACK` or `DO_NOT_SHOW`, plus any fire whose `metricId` has a `DO_NOT_SHOW` fire with
  `suppressedUntilMillis` still ahead (a mute is recorded on the one fire it was sent for).
- **Errors.** `SB_SignalStudioError.NotificationNotFound` (unknown `eventId`) and `InvalidRequest`
  (bad date, mute duration out of range: `Hours` 1–8760, `Days` 1–365). Other transport errors
  propagate as for every server call. While offline mode is on, both calls throw `SB_OfflineModeException` (see "Offline mode (SB-2422)" above).

```kotlin
data class SB_SignalStudioNotificationFeed(
    val date: SB_CalendarDate,           // local day the server fetched
    val tzOffsetMinutes: Int,            // UTC offset used to resolve that day
    val notifications: List<SB_SignalStudioNotification>,
)

data class SB_SignalStudioNotification(
    val eventId: String,                 // pass to submitSignalStudioFeedback
    val metricId: String,                // the signal that fired
    val metricName: String,
    val title: String,
    val body: String,
    val ctaUrl: String?,                 // null when the signal has none
    val firedAtMillis: Long,             // unix epoch ms
    val dataTimeMillis: Long?,           // when the judged data is from; null for older fires
    val isLate: Boolean,
    val deliveries: List<SB_SignalStudioDelivery>,
    val signalSnapshot: Map<String, Double>, // matched values at fire time, keyed by signal name
    val feedback: SB_SignalStudioFeedback,
)

data class SB_SignalStudioDelivery(
    val channel: String,                 // "push", "email", …
    val status: String,                  // "enqueued" | "sent" | "delivered" | "opened" | "failed" | future values
    val sentAtMillis: Long?,             // null until sent
)

data class SB_SignalStudioFeedback(
    val type: SB_SignalStudioFeedbackType,  // NONE, NO_FEEDBACK, DO_NOT_SHOW, UNRECOGNIZED
    val suppressedUntilMillis: Long?,       // DO_NOT_SHOW only
)

sealed class SB_SignalStudioFeedbackAction {
    object NoFeedback
    data class DoNotShow(val duration: SB_SignalStudioMuteDuration)
}

sealed class SB_SignalStudioMuteDuration {
    object RestOfToday                   // until local midnight
    data class Hours(val hours: Int)     // 1–8760, rolling from now
    data class Days(val days: Int)       // 1–365: rest of today + N full local days
}

sealed class SB_SignalStudioError : Exception {
    class NotificationNotFound
    class InvalidRequest
}
```

#### Workout modifications (SB-2217)

`modifyWorkout(action = UPDATE, …)` keeps its signature; what it does underneath changed, in the same
way and for the same reason as `submitBriefSurvey` above. `REMOVE` and `IGNORE` are unchanged.

**The SDK decides when it goes on the wire.** `ModifyWorkoutRequest` addresses a workout by its start
timestamp and nothing else, so it can only be applied to a workout the server already has.
Post-recording reports and timeline rows are built on the device and appear the instant a recording
finalizes (§5.11), so a user can edit a session's duration or calories within seconds of finishing it
— while the recording itself is still uploading. Sent then, the server answers `NOT_FOUND` and the
edit is simply refused. The SDK now records the edit first, holds it until the recording is known to
have landed, sends it then, retries on failure, and survives backgrounding and relaunch.

**The outcome means something narrower than it did.** For a workout the server already has — every
workout it returned in the first place — the call is the same synchronous one it always was and the
server's verdict comes back unchanged. Otherwise it returns `Ok` once the edit is durable. A
retryable failure also returns `Ok`, because the row survives and will be retried. A non-`Ok` outcome
now means the server rejected the values themselves, so it is worth showing the user; it no longer
means "this activity is too new to edit".

**The new values are readable before they are sent.** Every read that produces a workout applies a
pending edit — `fetchWorkoutDetail`, `localWorkoutDetail`, and the synthesized rows from
`localRecordingEntries` — covering the end timestamp, the calorie/distance metrics, and the header
tiles that render them. There is nothing to refetch and nothing to stamp onto your model; a plain
re-read after saving is enough. A pending edit wins over the server's copy; once it lands the
server's wins, so an edit made on the web dashboard is not shadowed by this device forever.

**A second edit before the first lands rewrites one row**, merged key by key, rather than queueing a
second modification — so a form that shows only duration cannot silently discard a queued calorie
change.

**`REMOVE` works on a workout that hasn't uploaded, too.** There is no server row to delete, so the
SDK discards the submission instead — the timeline row, the stored report, and any queued edit or
survey for it all go with it, and a submit still on the job queue notices the recording is gone and
declines to send it. A submit that was already on the wire when the delete arrived is caught on its
way back and undone server-side, so a deleted activity cannot reappear on a later fetch. Whether a
delete is local or remote is bookkeeping only the SDK can see, so it
is no longer something to ask about: call `modifyWorkout(REMOVE, …)` for any row. §5.11 used to tell
you to hide delete on a locally-rendered row; that instruction is withdrawn, and if you implemented
it you can take it out.

| Server writes | `reprocessSleep` *(suspend; user-tapped, throws on failure)*, `updateUserDeviceInfo`, `uploadUserPhoto` *(→ URL)*, `deleteUserPhoto` |

> **`location` is a full-replace field.** `SB_UserProfileUpdate.location` and `SB_UserProfile.location`
> name the same value — the user's location (city / country). It maps to a wire field historically
> named `zipcode`. `updateUserProfile` replaces the whole profile, so read the current value from
> `userProfileFlow.value?.location` and pass it back in on every update; sending `""` (or `null`)
> overwrites the stored value on the server.

> **`photoUrl` is the one exception, and it is owned by the photo calls.** `SB_UserProfileUpdate`
> has no photo field: the picture is written only by `uploadUserPhoto` / `deleteUserPhoto`, which
> update the persisted `photoUrl` in lockstep with the server. `updateUserProfile` and `refreshUser`
> therefore do *not* let their response clear a photo URL the SDK already holds — a response that
> carries one still wins (that is genuine drift, e.g. a photo set on another device), but one that
> carries none leaves the known value alone. Without that, a profile save made shortly after an
> upload could drop the photo the user had just set.

### 5.1 SDK registration (`registerUser`)

For third-party apps embedding the SDK, `registerUser` is a **register-or-login** entry point for
users your app has already authenticated by its own means (your login, SSO, OAuth — the SDK doesn't
care which). These users have **no** Sensor Bio email/password. On success the SDK persists the
returned session and publishes `session` / `userProfileFlow`. It is the **only** registration path in
the distributed SDK — there is no email/password entry point.

**Your backend mints a single-use token first.** Your organization SDK Key (`sbsk_…`) is long-lived,
org-wide, and identical for every one of your users — it must **never** ship inside your app or reach
a device. Your backend exchanges it for a single-use, minutes-long `sdk_token` (`sbst_…`) and hands
that to the app:

```
POST https://api.sensorbio.com/sdk/v1/token
Authorization: SDKKey sbsk_...
Content-Type: application/json

{}                                    # body optional; omit for the 5-minute default TTL
```

```json
{
  "sdk_token": "sbst_...",
  "organization_id": "uuid",
  "sdk_key_id": "uuid",
  "expires_at": "2026-09-08T12:34:56Z",
  "expires_in_seconds": 300
}
```

`sdk_token` and `organization_id` are the only two fields your backend has to return to your app.
Staging is `https://staging.api.sensorbio.com`. A token is good for **exactly one**
register-or-login and expires within minutes: **mint a fresh one every time, and never cache or reuse
one** — a spent token fails inside `registerUser` as an authentication error, which is confusing to
debug because the failure surfaces far from its cause. Revoking an SDK Key in the dashboard signs out
every user currently signed in through it, on every device, as well as preventing new sign-ins.

> **Building that endpoint:** [§6](#6-minting-sdk-tokens--your-backend) covers it in full — the
> contract to serve your app, Node and Go implementations, every error the exchange returns and what
> to do about it, TTL choice, and how to rotate a key without signing your users out. The example app
> in this repo mocks that backend in-process so the SDK can be run without one; it is marked as a
> stand-in everywhere, because it holds an SDK Key on a device, which is the one thing the exchange
> exists to prevent.

- **`sdkCredentials`** — set
  `SensorBioSDK.sdkCredentials = SB_SDKCredentials(organizationId = …, sdkToken = …)`
  **immediately before each `registerUser`**, from the exchange response: `organizationId` is the
  `organization_id` it returned, `sdkToken` the single-use `sbst_…` token. It is held in memory
  only, never persisted, and `registerUser` spends the token and clears it. `registerUser` reads
  this — it takes neither the org id nor the token as a parameter (iOS parity) — and fails with
  `FAILED_PRECONDITION` if `sdkCredentials` is unset. Your long-lived SDK Key (`sbsk_…`) never
  goes here and never reaches the device.
- **`userId`** — your own stable identifier for the end-user (`client_sdk_user_id`). The first call for
  a given `userId` registers; subsequent calls log in. It is also recorded as the user's **username**
  (visible in the web dashboard).
- **`email`** *(optional)* — a contact email. Omitted if null/blank; when supplied it is recorded on
  the backend as the user's contact email (never used as the login identity).
- **`sex` / `birthdayYear`+`birthdayMonth`+`birthdayDay` / `heightCm` / `weightKg` / `imperialUnits`**
  *(optional)* — demographics. **Any omitted value is filled with a dummy** before the request is sent:
  the platform requires height/weight/sex/birthday to compute higher-level metrics (recovery, calories,
  sleep scoring, …), so a user with none would break downstream processing. Pass real values when you
  have them (a partial birthday — not all of year/month/day — is treated as omitted).
- **`activationCode`** *(optional)* — redeems a device-subscription activation code during a first
  registration.

Every failure resolves to a typed `SB_RegisterUserOutcome` — it does not throw on a register error.
`Failed` carries a typed `SB_ServiceErrorCode` (e.g. `INVALID_ARGUMENT` for missing metadata,
`PERMISSION_DENIED` for an inactive SDK key), and no raw gRPC message string ever crosses the boundary.

```kotlin
// Set immediately before registering, from your backend's token exchange. The token is single use
// and this call spends it; the organization id is remembered across launches.
SensorBioSDK.sdkCredentials = SB_SDKCredentials(organizationId = orgId, sdkToken = sdkToken)

when (val outcome = SensorBioSDK.registerUser(userId = userId)) {
    is SB_RegisterUserOutcome.Success               -> routeToHome(outcome.session)
    SB_RegisterUserOutcome.ClientSdkUserIdAlreadyInUse -> showError("This user id is already in use.")
    SB_RegisterUserOutcome.DeviceSubscriptionRequired,
    SB_RegisterUserOutcome.OrgBillingPeriodInactive -> showError("No active subscription — contact your administrator.")
    is SB_RegisterUserOutcome.Failed                -> showError("Something went wrong. (${outcome.code.name})")
    else                                            -> showError("Could not register: $outcome")
}
```

#### When a session ends

If a session dies beyond recovery — refresh token past its 60-day inactivity window, revoked, or the
SDK Key it was signed under revoked — the SDK drops the dead credential and tells you:
`hydrateSession()` returns `NeedsRegistration`, or, mid-use, `reauthenticationRequired` emits
(§2.1.1). It does not sign the user out. Mint fresh credentials, set `SensorBioSDK.sdkCredentials`,
and call `registerUser` again with the same `userId`. Because `registerUser` is register-**or**-login on
`client_sdk_user_id`, that returns the same user to the same data.

The SDK deliberately does not do this for you. Rebuilding a session needs a freshly minted
single-use token; the SDK cannot mint one, and an earlier version that kept a host lambda around to
mint from is exactly what required your SDK Key to be on the device (SB-2095).

The SDK does remember your `client_sdk_user_id` so you can name the user on the way back in. It is
an identifier, not a credential — worthless without a fresh token — and `signOut()` erases it.

**`signOut()` returns once the user's local data is gone.** It awaits the SDK's on-device data
wipe, so the next user to sign in can never read the previous user's records. If that wipe fails, the
SDK retries it before the database is next read: at the next launch, or before the next sign-in.
Nothing is required from your app.

**`signOut()` unlinks the paired band from the account server-side.** The unlink is awaited before
the logout call, while the session's credentials still exist. It is best-effort: if it fails, it is
logged and sign-out still completes. Your app does **not** need to call
`updateUserDeviceInfo(…, unlinkDevice = true)` on logout; a call made after `signOut()` has no
credentials and is dropped. iOS behaves the same way.

**The SDK's database is encrypted at rest** with SQLCipher. The key is random per install and kept in
an `EncryptedSharedPreferences` file wrapped by an Android Keystore key, so it never leaves the
device. A database written by an earlier SDK version is converted in place the first time the new
version opens it, so data that hasn't uploaded yet survives the update. Nothing is required from your
app.

**`signOut()` discards any recording in flight without submitting it** — activity, meditation or
spot check, as `cancelCurrentRecording()` does. `activeRecording` is `null` and `recordingState` is
`Idle` once it returns, so the next sign-in has nothing to show or restore; a pending
`recordActivity` / `recordMeditation` / `awaitActiveRecordingCompletion` resolves as a cancellation.
Sign-out doesn't wait for the band stop: it is attempted in the background, and armed for the next
connect if the band is out of range. A recording that was already finalizing (End tapped, or the
countdown ran out) is stored and submitted only if that finishes before the cancel.

**What is transparent to your app, and what is not:**

| Event | Handled by | Your app sees |
| --- | --- | --- |
| Access token expires | SDK refreshes and replays the call | Nothing |
| Refresh token rotates | SDK | Nothing |
| Refresh chain dies (60-day inactivity, revoked, SDK Key revoked) | You | The SDK signs out; route back to your register screen with fresh credentials |

```kotlin
sealed class SB_RegisterUserOutcome {
    data class Success(val session: SB_Session) : SB_RegisterUserOutcome()
    object InvalidClientSdkUserId : SB_RegisterUserOutcome()
    object ClientSdkUserIdAlreadyInUse : SB_RegisterUserOutcome()
    object InvalidHeight : SB_RegisterUserOutcome()
    object InvalidWeight : SB_RegisterUserOutcome()
    object InvalidBirthday : SB_RegisterUserOutcome()
    object InvalidEmail : SB_RegisterUserOutcome()
    object InvalidAccessCode : SB_RegisterUserOutcome()
    object AccessCodeAlreadyInUse : SB_RegisterUserOutcome()
    object DeviceSerialNumberRequired : SB_RegisterUserOutcome()
    object DeviceSerialNumberMismatch : SB_RegisterUserOutcome()
    object DeviceSubscriptionRequired : SB_RegisterUserOutcome()
    object OrgBillingPeriodInactive : SB_RegisterUserOutcome()
    data class Failed(val code: SB_ServiceErrorCode) : SB_RegisterUserOutcome()
}
```

> SDK users authenticate with the new-auth `session_auth_token` only — there is no legacy `auth_token`
> / web-app cookie for them. The SDK stores the session's access + refresh tokens and refreshes them
> automatically, so subsequent authenticated calls (and `signOut()`) behave exactly as for a normal
> sign-in.

**Read-cache policy** (date-keyed reads — dashboard, trending, sleep, activity, etc.): a three-case
disk cache, mirroring iOS `cachedRead`.
- **Today** — always fetched fresh while online; the successful response is cached, and a fetch
  failure falls back to the last cached payload (so a cold offline open shows stale today rather
  than a blank/error).
- **Past date, final cache** — served straight from disk with no network. A cache entry is *final*
  only once it was written on a calendar day strictly *after* the date it holds.
- **Past date, provisional (or missing) cache** — an entry captured while that date was still
  "today" is provisional (the day kept accumulating data afterwards — a late device sync, a sleep
  the server scores hours later), so the first view of the day *after it has passed* refetches once
  to finalize it; on failure it falls back to the provisional snapshot. This is the SB-1112 fix.

`forceRemote = true` (pull-to-refresh) bypasses every cache shortcut and always fetches live,
falling back to cache only on failure.


### 5.2 Local-first HR points

`getHRPoints(date)` returns a day's HR samples **local-first**: it reads the day's on-device HR with **no** API round-trip when that data is already synced locally. Each point is tagged `AWAKE` / `ASLEEP` from the device's sleep sessions. Only when the day predates local sync (no local HR for the window) does it fall back to the API — one daily-HR fetch + one sleep fetch — backfill the HR + sleep locally, and rebuild, so a subsequent call for the same day is served entirely from the device. The first feature of the reusable `offlinefirst` surface (iOS-parity `getHRPoints(date:)`).

The day a sample belongs to, and whether it counts as asleep, follow the server's daily-trending contract exactly (SB-1997). A day is **local midnight→midnight plus the full `[onset, wakeUp]` span of every sleep _filed under_ that day** — and a sleep is filed under the day it **ends**, not the day it began. So for a 10pm–7am night:

* asking for the **wake** day returns samples starting at **10pm the previous evening**, all tagged `ASLEEP`;
* asking for the day that night **started** returns midnight→midnight only, and its 10pm–midnight block is tagged `AWAKE`, because the sleep covering it belongs to the next day.

A point is `ASLEEP` **iff** it falls inside one of that day's own sleeps — not merely inside any sleep. Callers that plot these points must let the x-axis start before midnight, since the first sample routinely does.

The three **resting** figures (`restingHR` / `restingHRV` / `restingRR`) follow the server's other rule: each is derived from the day's **longest sleep alone**, by that metric's own algorithm — not by averaging the day's `ASLEEP` samples. A day with a nap therefore has one set of sleeps driving the point tags and a single, narrower window driving the headline number.

```kotlin
suspend fun getHRPoints(date: Instant): SB_HRDataPoints

data class SB_HRDataPoints(val points: List<SB_HRDataPoint>, val restingHR: Int?) {
    // Computed on the fly from `points`; each is null when `points` is empty
    val averageHR: Int?   // mean value of all points
    val restingHR: Int?   // STORED, not computed: server-parity CalculateRestingBPM over the day's
                          // LONGEST sleep (mean of its 5 lowest outlier-free samples). Not a mean
                          // of the ASLEEP points, which reads several bpm high.
    val lowestHR: Int?    // min value
    val highestHR: Int?   // max value
}

data class SB_HRDataPoint(
    val epoch: Long,          // ms
    val value: Int,           // bpm, rounded from the stored Float
    val type: SB_HRPointType,
)

enum class SB_HRPointType { AWAKE, ASLEEP }
```

`getHRPoints` throws only on the server-backfill path (e.g. when signed out / the daily-HR or sleep fetch fails); the pure-local path never touches the network.

### 5.3 Local-first HRV points

`getHRVPoints(date)` is the HRV sibling of `getHRPoints` — same local-first contract: it reads the day's on-device HRV (local midnight→midnight in the device time zone) with **no** API round-trip when that data is already synced locally, tags each point `AWAKE` / `ASLEEP` from the device's sleep sessions, and falls back to the API (one daily-HRV fetch + one sleep fetch) only when the day predates local sync — then backfills and rebuilds so a later call is served entirely from the device. HRV shares the same single `ppg_data_results` row as HR (distinct columns), so the backfill updates only the HRV slot and never clobbers HR.

```kotlin
suspend fun getHRVPoints(date: Instant): SB_HRVDataPoints

data class SB_HRVDataPoints(val points: List<SB_HRVDataPoint>) {
    // Computed on the fly from `points`; each is null when its input set is empty.
    // Mirrors the HRV day view (rMSSD + daily-average / lowest / highest): `restingHRV`
    // (mean of ASLEEP/nocturnal points) is the offline proxy for the server's sleep-derived rMSSD.
    val averageHRV: Int?          // mean value of all points (daily average)
    val restingHRV: Int?          // STORED: server-parity CalculateRestingHRV over the day's LONGEST
                                  // sleep — the residual-filtered regression line read off at wake-up
    val lowestHRV: Int?           // min value
    val highestHRV: Int?          // max value
}

data class SB_HRVDataPoint(
    val epoch: Long,          // ms
    val value: Int,           // rMSSD in ms, rounded from the stored Float
    val type: SB_HRPointType, // AWAKE / ASLEEP — reused from getHRPoints
)
```

`getHRVPoints` throws only on the server-backfill path (e.g. when signed out / the daily-HRV or sleep fetch fails); the pure-local path never touches the network.

### 5.4 Local-first RR points

`getRRPoints(date)` is the RR (respiratory / breathing rate) sibling of `getHRPoints` / `getHRVPoints` — same local-first contract: it reads the day's on-device RR (local midnight→midnight in the device time zone) with **no** API round-trip when that data is already synced locally, tags each point `AWAKE` / `ASLEEP` from the device's sleep sessions, and falls back to the API (one daily-BRPM fetch + one sleep fetch) only when the day predates local sync — then backfills and rebuilds so a later call is served entirely from the device. RR shares the same single `ppg_data_results` row as HR/HRV (distinct columns), so the backfill updates only the RR slot and never clobbers HR/HRV.

```kotlin
suspend fun getRRPoints(date: Instant): SB_RRDataPoints

data class SB_RRDataPoints(val points: List<SB_RRDataPoint>) {
    // Computed on the fly from `points`; each is null when its input set is empty.
    // Mirrors the RR day view (brpm + daily-average / lowest / highest): `restingRR` is the
    // server's sleep-derived brpm.
    // Unlike HR/HRV these are Float — RR is inherently fractional (matches the API path's brpm).
    val averageRR: Float?          // mean value of all points (daily average)
    val restingRR: Float?          // STORED: the day's LONGEST sleep's own Brpm, to one decimal — the
                                   // median of its captures less resting-HR and HRV outliers, which is
                                   // the server's uncertainty-weighted mean for captures uploaded (as
                                   // the SDK uploads them) with no uncertainty
    val lowestRR: Float?           // min value
    val highestRR: Float?          // max value
}

data class SB_RRDataPoint(
    val epoch: Long,          // ms
    val value: Float,         // breaths per minute (brpm) — raw stored Float, unrounded
    val type: SB_HRPointType, // AWAKE / ASLEEP — reused from getHRPoints
)
```

`getRRPoints` throws only on the server-backfill path (e.g. when signed out / the daily-BRPM or sleep fetch fails); the pure-local path never touches the network.

### 5.5 Local-first steps

`getStepsPoints(date)` is the steps sibling of `getHRPoints` / `getHRVPoints` / `getRRPoints` — same local-first contract: it reads the day's on-device steps (local midnight→midnight in the device time zone) with **no** API round-trip when that data is already synced locally, and falls back to the API (one daily-steps fetch) only when the day predates local sync — then backfills and rebuilds so a later call is served entirely from the device.

Steps differ from the vitals in three deliberate ways:

- **Different store, no shared-row / slot model.** Steps live in their own `engine_result_requests` table (one row per interval, with step / distance / calories / active-seconds columns), not the vitals' `ppg_data_results`. The backfill is a plain keyed upsert (`REPLACE` on the ms-epoch `time`), marked `uploaded = true` so it never re-uploads.
- **No awake/asleep tag, no min/avg/max.** A step total is a count, not a distribution, so there is no `SB_HRPointType` and no lowest/average/highest — the aggregates are day **totals**.
- **Totals are non-null (default `0`).** A day with the band worn but idle legitimately totals `0` steps, so the totals never go null. Use `points.isEmpty()` to tell "no data for this day" from a genuine zero.

`totalActiveSeconds` is the day's active **duration** (SB-1662). On device it is the real per-minute `active_seconds` from the band; SB-1662 also fixed the store path (`StepsDataManager`), which previously hard-coded a flat 60 s/minute — throwing the band's duration signal away both locally and on the uploaded packet (iOS already stored the real value). On a server-backfilled day the duration comes from the server `TOTAL_DURATION` metric; distance and calories are recomputed from `(steps, activeSeconds)` via the same in-SDK formula the live store uses (the server's `DISTANCE` metric is in the user's display unit, not metres).

```kotlin
suspend fun getStepsPoints(date: Instant): SB_StepsDataPoints

data class SB_StepsDataPoints(val points: List<SB_StepsDataPoint>) {
    // Computed on the fly from `points`; day totals (non-null, default 0 — a worn-but-idle day is a genuine 0).
    // The Int totals saturate at Int.MAX_VALUE rather than wrapping negative (SB-3027).
    val totalSteps: Int             // total steps
    val totalDistanceMeters: Float  // total distance, metres
    val totalCalories: Float        // total active (step) calories, kcal
    val totalActiveSeconds: Int     // total active duration, seconds
    val hourlyBuckets: List<SB_StepsHourBucket> // points summed into local hour-of-day buckets (present hours only)
}

data class SB_StepsDataPoint(
    val epoch: Long,           // ms
    val steps: Int,
    val distanceMeters: Float, // metres
    val calories: Float,       // kcal
    val activeSeconds: Int,    // active duration in the interval, seconds
)

data class SB_StepsHourBucket(
    val hour: Int,             // 0..23 local hour of day
    val steps: Int,
    val distanceMeters: Float,
    val calories: Float,
    val activeSeconds: Int,
)
```

`getStepsPoints` throws only on the server-backfill path (e.g. when signed out / the daily-steps fetch fails); the pure-local path never touches the network. (iOS has no `getStepsPoints` yet — Android leads, as with HRV/RR.)

### 5.6 Local-first calories

`getCaloriesPoints(date)` is the calorie sibling of `getStepsPoints` (§5.5) — same local-first contract, reading the **same** `engine_result_requests` rows — and a faithful local recreation of the backend's five-metric calorie graph (**Resting, Workout, Active, Steps, Total**). No API round-trip when the day is already synced locally; otherwise a steps + calories fetch, a backfill, and a rebuild.

The model mirrors the server (`physicalstats.getCalorieVal`) exactly. Each interval's `totalStepCalories` is the **active** calories the band measured, split into a **step** and a **workout** part:

- `stepCalories   = max(0, totalStepCalories − workoutStepCalories)`
- `workoutCalories = max(0, workoutCalories)`
- `activeCalories = max(0, stepCalories + workoutCalories)` — the floor is **per point**, as the server's `getCalorieVal` applies it. Inside a workout the workout part is **recomputed from HR** (`CalculateRestingBPM`'s sibling `computeWorkoutCaloriesPerMinute`), not the band's step calories relabelled, and the model leaves a below-resting minute negative. So `totalActiveCalories` is **not** necessarily `totalStepCalories + totalWorkoutCalories` — each is floored on its own, exactly as the server's tiles are.

  **MET fallback (SB-2735).** A workout with missing, sparse or implausibly low HR is not under-counted: a minute with no HR is costed from the activity's MET, an implausibly low or half-rate HR minute is floored at it, and a workout whose HR covers under half its minutes is costed from MET outright — so an activity with no HR reports calories (here and in the finalize report's header) rather than `0`. Paused minutes stay unscored. The server ships the same fallback behind a deployment flag, off until it is turned on; until then the server's recomputation can settle a sparse-HR workout lower.

so **Active is unaffected by workouts** — only the Workout↔Steps split moves. On device the band never reports the split; it is reconstructed from the day's **activities** for locally-synced days (a minute inside an activity counts as workout, exactly as the server reclassifies it), and from the **server calories graph** for backfilled days (the unified backfill persists the server's per-hour split into the rows' workout columns). Locally-synced non-workout minutes also apply the backend's per-minute step-calorie cap (`round(steps/10)` when the stored value exceeds `steps/10`) so the local Active total matches the server's. **Resting** is a day-level value from the user's BMR (`BMR × elapsed/86400` today, full `BMR` for a past day), and **Total = Active + Resting**. Active / Total / Resting are exact regardless of the workout split.

**Activity-complete (SB-2017).** The calculation always runs **on device**. The SDK reaches the network only for *inputs* it does not hold, never for a server-computed calorie figure — which is why the number is reproducible offline once the inputs are cached. Activity windows used to come only from recordings made on *this device since the last sign-out* (`upload_activity`, whose one writer is the recording flow and which `clearAllTables()` empties on sign-out), so a workout recorded on another phone — or before a logout or reinstall — was invisible and its calories silently read as `0`. Two inputs are now fetched and cached on demand:

- **The day's activity list** — fetched once from the server and cached in `cached_activity_day`, then merged with the local recordings (the local copy wins where both describe the same activity, since only it knows the pauses). A completed past day's cached list is final; today's is refreshed at most every 15 minutes, and a recording made on this device appears immediately without any refresh.
- **The HR those activities need** — when an activity window holds no on-device HR at all (the normal case for a workout recorded elsewhere), the day's HR is pulled into `ppg_data_results` through the same backfill the HR read uses.

The derived per-minute attribution is kept in its own table (`workout_minute_attribution`) and joined against the activity rows at read time. **The band's packets are never rewritten**: sensor data is not overwritten with a derived value, which is also what keeps a server-authored split distinguishable from a computed one. The attribution is re-derived from its inputs on every read, so it can never serve a stale answer.

Two known divergences from the server on an activity that was **not** recorded on this device, both of them limits of what the phone can ask for rather than defects in the model:

- **HR density.** The server scores workout minutes from a per-second trace (`activity_biometrics`) that this app uploads but that has **no read endpoint**. The densest HR the phone can fetch back is the ~2-minute PPG trace behind the daily BPM graph, so a minute with no sample in it is left **unscored** rather than filled in from a neighbour — a synthesized sample would be a number nobody measured. A remote activity can therefore read low, in proportion to how much of its HR is missing. Adding a read endpoint for the per-second trace is what would close this.
- **Pauses.** `WorkoutDetail` carries a `pause_segments` field that the server never populates for a workout, so a remote activity's pauses are not knowable and its HR is fed to the model unfiltered. A *paused* remote activity therefore reads slightly high. An activity recorded on this device has its pauses exactly, and an activity with no pause has nothing to exclude.

The ring / progress tracks **Active** calories toward `goals.calories` (server parity). Totals are non-null (default `0`, a worn-but-idle day is a genuine `0`); no awake/asleep tag and no min/avg/max.

```kotlin
suspend fun getCaloriesPoints(date: Instant): SB_CaloriesDataPoints

data class SB_CaloriesDataPoints(
    val points: List<SB_CaloriesDataPoint>,
    val restingCalories: Float,     // day BMR calories (BMR×elapsed today, full BMR past days); 0 if no BMR
) {
    // Computed on the fly (non-null, default 0). Server metric identities: active = step + workout; total = active + resting.
    val totalStepCalories: Float    // "Steps" tile, kcal
    val totalWorkoutCalories: Float // "Workout" tile, kcal
    val totalActiveCalories: Float  // "Active" tile (drives the ring), kcal
    val totalCalories: Float        // "Total" tile = active + resting, kcal
    val hourlyBuckets: List<SB_CaloriesHourBucket> // active/step/workout summed into local hour buckets (present hours only)
}

data class SB_CaloriesDataPoint(
    val epoch: Long,             // ms
    val stepCalories: Float,     // kcal
    val workoutCalories: Float,  // kcal
) { val activeCalories: Float }  // = max(0, stepCalories + workoutCalories), floored per point

data class SB_CaloriesHourBucket(
    val hour: Int,               // 0..23 local hour of day
    val stepCalories: Float,     // kcal
    val workoutCalories: Float,  // kcal
) { val activeCalories: Float }  // = max(0, stepCalories + workoutCalories), floored per point
```

`getCaloriesPoints` throws only on the server-backfill path (e.g. when signed out / the fetch fails); the pure-local path never touches the network. (iOS has no `getCaloriesPoints` yet — Android leads, as with steps/HRV/RR.)

### 5.7 Local-first sleep detail

`getSleepDetail(date)` is the sleep member of the family — same local-first contract, but sleep is stored on-device as **sessions** (the `sleep_sessions` rows) rather than a per-epoch timeseries, so instead of a bespoke points container it returns the **same `SB_SleepDetailDay`** the server `fetchSleepDetail` returns. The sleep-detail screen renders it unchanged. The day's **longest** session (most time asleep) is surfaced. A session is attributed to the day it **wakes up** — it may start the previous evening (or be a nap fully inside the day), but a session that starts in the day and wakes the next belongs to the next day (so an overnight sleep isn't double-counted on both days). Two paths:

- **On-device day** (a device-recorded session with stages exists): the detail is **rebuilt entirely from the local row** — no API round-trip — with all the server-parity math below.
- **Old day** (no on-device sleep — it predates local sync): a **server-backed read**, like the vitals do — it fetches the day's server sleep, persists **every** session's window locally via `persistServerSleep` (marked uploaded; there may be several sleeps in a day, and the windows let the vitals reads tag against them), and returns the main session's **full server `SB_SleepDetailDay`** (server stages / score / factors / penalties / biometrics / disturbances). So old days show the real sleep rather than an empty shell.

`null` when neither the device nor the server has sleep for the day.

**A night the band recorded in pieces is one session (SB-2437).** The band often ends a sleep on a wake and starts another when the user settles again; the server joins those into one sleep, and so do the local reads, with the server's rules: sleeps that overlap or sit **less than 60 minutes apart** are merged when they end on the same date (in the sleep's own offset), and when a date's first sleep starts before 01:00 the previous date's last sleep can join it too (so a night split across midnight is one night, filed under the morning). The merged night keeps the first piece's start and onset and the last piece's wake-up; its `SB_SleepItem.end` is the last piece's end + 1 s, as on the server. Each gap between pieces counts as **awake** — in Total Awake, Awakenings, the score and the stage timeline — but, as on the server, not in the stage percentages. The resting HR / HRV, graphs and arm disturbances are read over the whole night, gaps included. This applies to every on-device sleep read — `getSleepDetail`, `getSleepSessions`, the graph and disturbance reads, `getDashboardData`, the local recovery score and the daily resting HR / HRV — and matters most in offline mode, where nothing reaches the server to be merged there. The `sleep_sessions` rows are not changed: each piece is still uploaded on its own and the server does its own merge. A `sessionEndTimestamp` that is one piece's wake-up resolves to the night containing it.

The returned `SB_SleepDetailDay` is populated with what the device stores, **recomputed to match server-first exactly** (the server re-derives its stage metrics after upload, so the entity's own stored totals — summed over the full stage list — would not match):

- **stage metrics** — the per-epoch stages are clamped to `[sleepOnset, wakeUp]` and re-counted (server `UpdateSleepDerivedMetricsUsingTimestampedStages`), so the leading sleep-latency awake and any trailing awake are excluded. Each stage's minutes are the epoch count divided by the device's epochs-per-minute with **integer truncation** (server `int32(count / multiplier)`), matching the server to the minute. This drives the four legend percentages (largest-remainder rounding), the per-stage duration tiles, `sleepTimeSec` = (light + deep + rem) × 60, and the in-window arousal count. The stage-timeline `intervals` are likewise the in-window epochs;
- **`sleepOnset` / `wakeUpTime` / `timezone`**;
- **biometrics from the on-device `ppg_data_results` over the sleep window, each reproduced the server's way**: **`restingHr`** (header — `CalculateRestingBPM`: mean of the 5 lowest lower-fence-outlier-free BPM), the **Average HR** tile (median of the same outlier-free BPM) and the **Nocturnal HRV** tile (`CalculateRestingHRV`: the residual-outlier-free OLS HRV-vs-time line evaluated at the last epoch). Each is `0`/omitted when there is too little data — the server's "too little": fewer than 5 samples, or for HRV fewer than 3 non-zero samples to fit (or more than 3,600). Resting HR and HRV are computed in the shared C library (`SB_restingHR` / `SB_restingHRV` in mobile_edge_algorithms), the same code on both platforms, checked against the server's own Go: resting HR matches it exactly, resting HRV to float32 precision (the server fits its line by a QR decomposition, the C by centred least squares);
- **`metrics`** — the locally-derivable tiles, in the server's tile order with the server's labels: **Total Time in Bed** (= wakeUp − onset + 1 min), **Total Awake**, **Light**, **Deep**, **REM Sleep** (`DURATION`), **Nocturnal HRV** (ms), **Average HR** (bpm), **Awakenings** (count), **Sleep Latency** (= onset − start), then the two editable `TimeTz` tiles **Sleep Onset** + **Wake up Time**. `SleepMetricsGrid` hides any tile whose value is `≤ 0` and full-widths the first survivor;
- **the sleep score + contributing factors + penalties** (`sleepScore` / `scoreFactors` / `scorePenalty`), computed locally to match the server's `CalculateSleepMainScore`: `score = max(1, goalAchieved×efficiency×100 − penalties)`. Factors = **Total Sleep** (vs the user's sleep goal from `GetGoal`, default 7h), **Deep** (or **Deep And REM**), **Efficiency**; penalties (points > 0 only) = **Awakenings**, **Restlessness** (from the arm disturbances), **Latency**, and **Elevated Avg Heart Rate**. Every input is on-device. The HR penalty's **30-day resting-HR baseline** is computed on the device from each of the prior 30 nights' sleep and HR, the same way as tonight's resting HR. A night this device never recorded (before its history began, or recorded on another phone) is filled first: the read pulls that day's sleep and HR from the server — raw data only, never the server's resting HR or score — stores them, and computes the night's resting HR from them. Each missing day is pulled once per signed-in session, and later reads of the same nights are local. So the first sleep-detail read on a new device may make up to 30 days' worth of server reads (about four per day: the sleep list, the sleep detail, and the day's HR and HRV, which the recovery score also uses); in offline mode nothing is pulled, and the baseline uses the nights the device has. The HR penalty is **omitted when no prior night has a resting HR** (server parity; e.g. a new account). If the night itself has no resting HR, no score is produced and the header falls back to the empty "--" ring.

**The sleep upload carries this score (SB-3146).** When a band sleep is uploaded (after its window's PPG and activity are uploaded), the SDK scores it exactly as `getSleepDetail` would for that session's wake-up: the same night (a piece resolves to the merged night containing it), the same inputs, the same calculator. The `UploadSleep` request's `SleepStats.score` is that score, and `scores_meta` is the factor map the server's `CalculateSleepMainScore` would write with it (`Goal_Achieved`, `Sleep_Efficiency`, `Deep_Sleep_Percentage` or `Deep_And_REM_Sleep_Percentage`, `Total_Awakening_Penalty`, `Movement_Penalty`, `Latency_Penalty`, and `HR_Penalty` when above 0, each with its `_Color`). `score_message` stays empty, as it does on the server for a real score. A night the phone can't score (no resting HR, no goal, no asleep minutes), or a scoring failure, uploads `score = -100` with no `scores_meta`, as before, and the server scores it itself. The score is also stored on the `sleep_sessions` row. This happens on every upload and no setting turns it off. No public API changes.

Everything else the server owns and the local row does not hold is left empty/null and simply doesn't render: **bedtime recommendations**, **accounting**, the **HR / HRV / RR / SpO2 biometric graphs** (the per-epoch charts — distinct from the single-value HRV/HR tiles above), **positions**, **apnea / breathing** and **survey**. A **server-backfilled** row (a day that predated local sync) has no stages, so the timeline + stage tiles are empty while the header + window still render.

```kotlin
suspend fun getSleepDetail(date: Instant): SB_SleepDetailDay?   // null when no local sleep for the day

// The session's biometric-graph timeseries (HR / HRV / RR) for the sleep-detail charts. The
// session is identified by its wake-up epoch (SB_SleepDetailDay.wakeUpTime from getSleepDetail).
suspend fun getSleepHR(sessionEndTimestamp: Long): List<SB_TimeValuePoint>
suspend fun getSleepHRV(sessionEndTimestamp: Long): List<SB_TimeValuePoint>
suspend fun getSleepRR(sessionEndTimestamp: Long): List<SB_TimeValuePoint>
```

`getSleepHR` / `getSleepHRV` / `getSleepRR` return the session's per-epoch metric over its `[onset, wakeUp]` window, time-ordered with **real-epoch** timestamps (the convention the sleep biometric chart bucketing expects), with each metric's server-parity outlier handling applied (HR lower-fence only; HRV two-sided residual; RR unfiltered, rounded to 1 dp). Local-first: read from the on-device `ppg_data_results`; if the day predates local sync (no on-device PPG) each falls back to the server sleep detail's matching graph — hence `suspend`. Empty when neither source has data. A host wraps each list in a graph (points + mean average) to feed the same biometric chart the server path draws; there is no local SpO2 (that card stays hidden).

`getSleepArmDisturbances` returns the session's arm-restlessness severity timeline for the disturbance chart — **fully local**, bucketed from the on-device `activity_packets` motion value over `[onset, wakeUp]` with the server's fixed thresholds (`≤250000 NONE / ≤750000 MILD / ≤1250000 MODERATE / else SEVERE`), first + last forced `NONE`. It returns a colour-free `SB_SleepDisturbanceLevel` per epoch (`NONE`/`MILD`/`MODERATE`/`SEVERE`) — the SDK deliberately does **not** return colours, so the host owns the palette (and its theming). `NONE` points are included so the host can compute the level distribution; the host typically drops them from the drawn series (server parity). No server fallback — the arm series is only ever local; empty when the session has no activity packets on device. (Leg / snoring disturbance graphs are dead on the server, so only the arm series is exposed.)

```kotlin
suspend fun getSleepArmDisturbances(sessionEndTimestamp: Long): List<SB_SleepDisturbancePoint>

enum class SB_SleepDisturbanceLevel { NONE, MILD, MODERATE, SEVERE }
data class SB_SleepDisturbancePoint(val timestamp: Long, val timezone: Int, val level: SB_SleepDisturbanceLevel)
```

`getSleepDetail` throws only on the server-backfill path (e.g. when signed out / the fetch fails); the pure-local path never touches the network. (Pairs with the iOS local-first sleep ticket.)

### 5.8 Local-first recovery score

`fetchDailyRecovery(date)` / `dailyRecoveryUpdates(date)` keep their signatures and their `SB_DailyRecoveryTrending` return, but the **score behind them is now computed on-device** whenever the night is on the device (SB-1681). Unlike §5.2–5.7 this is not a new entry point — it is the same trending read with a local source, so no caller changes.

The daily recovery score ranks tonight against the user's own recent nights (server `GenerateRecoveryScore`):

```
score = round(100 · (0.4·fracHRV + 0.4·fracBPM + 0.1·sleepGoalAchieved + 0.1·sleepEfficiency))
```

- **fracHRV / fracBPM** — the share of the prior 30 days' nights whose resting HRV was no higher than tonight's / whose resting BPM was no lower. Each night's resting values are derived from that night's on-device `ppg_data_results` with the same server-parity math the sleep detail uses (`CalculateRestingBPM` — mean of the 5 lowest outlier-free BPM; `CalculateRestingHRV` — the residual-outlier-free OLS HRV-vs-time line at the last epoch);
- **sleepGoalAchieved** — `min(1, totalSleep / goal)` against the user's sleep goal (an unset goal scores full credit);
- **sleepEfficiency** — `totalSleep / (totalSleep + excessAwake + excessLatency)`, where awake time up to 5% of total sleep and latency up to 20 minutes are free. Both sleep terms read the same clamped stage minutes the sleep detail reports.

The returned graph carries the ring score + **stage** (`REST_UP` <30 · `GO_EASY` <50 · `MEDIUM` <60 · `READY` <75 · `EXCELLENT` ≥75) and its message, the night's resting HR and total sleep, the **vs-average trend** (`variationPercentage`, measured against the mean of the last 30 days' locally-computed scores), and the four **contributing factors** in the server's order — **Nocturnal HRV**, **Resting HR**, **Sleep Efficiency**, **Total Sleep Duration** — each with its percentile and its weighted point contribution.

**Missing nights are backfilled, not skipped.** The score reads 61 nights: tonight and the 60 before it (each of the 30 days in the trend average ranks against its own 30 priors). Any prior night this device can't supply all of the inputs for — it was never recorded here (before the device's history began, or on another phone), or its window is here without its HR, its HRV or its stage minutes (the partial day a fresh login leaves behind) — would otherwise drop out of the ranking or the average, or shrink a denominator, moving the score without any signal. Such a night is filled first: the read pulls that day's sleep list and the longest sleep's detail, HR and HRV from the server — raw data only, never the server's resting values or score — stores them, and computes the night's resting HR and HRV from them, the same way as a band night's. Tonight itself is filled only when its window is already on the device; a day with no on-device night is not made scorable from the server. Each missing day is pulled once per signed-in session, shared with §5.7's sleep-score backfill, and later reads are local — so the first recovery read on a new device may make up to 60 days' worth of server reads (about four per day). In offline mode nothing is pulled and the score uses the nights the device has. A result computed while a night could not be filled (a failed read) is returned but not cached, so the next read tries that night again. The same read also fills a night whose HRV series is short of its HR series (fewer than half as many points: part of the night's HRV was never pulled), and once more a server night stored before the SDK kept the server's own stage totals. A server night is stored with the totals the server scores it with — asleep minutes from the detail's `sleepTimeSec`, the light / deep / REM split, total awake and latency from the detail's tiles — not totals summed from its stage intervals, which fall short of them.

The maths runs in the shared C library (`SB_recoveryScore` in mobile_edge_algorithms, reached through JNI), the same code iOS runs, checked bit for bit against the server's own recovery code.

The read **falls back to the server** for a day the device cannot score the server's way:

- no on-device sleep for the day, or a night with no stage minutes;
- the night has no resting BPM or HRV;
- fewer than **four prior nights** with sleep / resting BPM / resting HRV — the server's 5-nights-including-tonight gate. This window matters: the backend blends a population baseline to serve a real score on days 1–4, and that baseline is not on the device, so those days deliberately stay server-served rather than showing nothing.

`SB_DailyRecoveryTrending.isLocallyComputed` reports which source actually served the day, so a host can distinguish a genuine local score from a fallback. `preferLocal = false` (on both `fetchDailyRecovery` and `dailyRecoveryUpdates`) skips the on-device computation and reads the server's score — the comparison hatch behind the app's debug source toggle; the default `true` keeps every existing caller local-first. `dailyRecoveryUpdates` has **no stale peek**: the local computation is fast enough to be the first emission, so the stream never paints a stale server score first.

`forceRemote` applies to the fallback fetch only — it does **not** bypass the local computation, matching the rest of the offline-first family. Factor titles and stage messages are the SDK's own English strings (the server's are localized server-side), the same trade-off §5.7's sleep score makes.

### 5.8.1 Biometric baselines ⚠️ interface change

```kotlin
suspend fun getBiometricBaselines(date: Instant): SB_BiometricBaselines

data class SB_BiometricBaselines(
    val restingHR: SB_BiometricBaseline? = null,         // null: no baseline (see below)
    val restingHRV: SB_BiometricBaseline? = null,
    val respiratoryRate: SB_BiometricBaseline? = null,
    val spo2: SB_BiometricBaseline? = null,
)

data class SB_BiometricBaseline(
    val baseline: Float,                     // whole number; respiratory rate to one decimal
    val value: Float? = null,                // the day's value as its dashboard tile shows it
    val improvementVsBaseline: Float? = null, // value − baseline, positive = better; null without a value
)
```

A day's resting HR, HRV, respiratory rate and SpO2 against their 30-day baselines, computed **on the device** the way the server's dashboard computes them:

- **Baseline**: the median of the metric over the 30 days **before** `date` (the day itself is not one of them), counting only days that have a sleep and a reading. Fewer than 5 such days and that metric is `null`. The per-day values are the longest sleep's resting HR / HRV (as `getHRPoints` / `getHRVPoints` compute `restingHR` / `restingHRV`) and the **whole day's** respiratory rate / SpO2 (the median of all of that day's captures, asleep or not).
- **`value`**: resting HR and HRV of the day's longest sleep, rounded; respiratory rate (one decimal) and SpO2 (whole number) of that sleep, or of the whole day when it has no sleep. `null` when the day has none.
- **`improvementVsBaseline`**: the server's `improvement_vs_baseline` — `value − baseline` rounded at the second decimal the server's way, signed so a **positive number is an improvement** (a resting HR or respiratory rate below its baseline is positive).

Each prior day's respiratory-rate and SpO2 points are first merged from the server (once per session, for every day — a day the band also synced to another phone is only partly on this one), and a day the device is otherwise missing — before this phone's history, or recorded elsewhere — is filled from the server's **raw points** (the sleep, and that day's HR, HRV, respiratory rate and SpO2), so the first read after a fresh install can take a while; later reads are cached until one of those 30 days changes. Under offline mode nothing is fetched and the baselines come from what the device holds. The server's own baselines are never read. Never throws.

`getDashboardData` puts these in its tile footers (`footerCase = IMPROVEMENT_VS_BASELINE`, `improvementVsBaseline` the value) when the metric has a baseline and the day a value. `fetchDailySpO2` now also stores the day's points on the device, as the HR / HRV / RR daily reads already did, so a server day is readable by the baselines afterwards; `getSpO2` itself still reads the device only.

### 5.9 Local-first activity detail

`fetchDailyActivityDetail(date, granularity)` / `dailyActivityDetailUpdates(date, granularity)` keep their signatures and their `SB_ActivityDetail` return, but a **`DAY` view is now rebuilt on-device** from the day's activity rows (SB-1683) — score, baseline comparison and all four metrics. Like §5.8 this is not a new entry point, so no caller changes.

The daily activity score is a pure function of one day (server `GenerateActivityScore`) — no history, no statistical aggregation, no calibration:

```
score = round(100 · (0.8·min(1, activeCals/caloriesGoal) + 0.2·min(1, activeHours/12)))
```

- **activeCals** — the day's active calories, `max(0, Σ totalStepCalories + Σ workoutCalories − Σ workoutStepCalories)` over the day's per-minute rows, as §5.6's calories read builds them — including the backend's per-minute `round(steps/10)` step-calorie cap (which the server applies in its DB row scan, and skips for workout minutes). The minutes are summed **signed** and only the day's total is floored, as the server's score does, so a workout minute the HR model scores below resting takes calories off the day. That makes it §5.6's **Active** total except on such days, where it is lower: **Active** floors each minute, as the server's calorie graph does;
- **activeHours** — local hours with **more than 250** steps, off the same hourly buckets §5.5's steps read exposes;
- **caloriesGoal** — `remoteGlobals.goals.calories`, with the server's 500 default substituted for an unset goal. The score and the baseline comparison are computed in the shared C library (`SB_activityScore` / `SB_activityBaseline` in mobile_edge_algorithms), the same code on both platforms, checked bit for bit against the server's own Go.

The ring's **fill** is not the score: the server publishes `progressPercentage` relative to a rolling baseline, and `SB_ActivityScore.diffVsBaseline` alongside it. Both are reproduced locally — the baseline is the same score recomputed for each of the prior **30 days** and averaged, and is published only once **5** prior days exist, matching the server's gate (below that the server omits `progressPercentage` too, and a host falls back to the raw score). `progressPercentage` is `100` at or above the baseline, and the shortfall as a percentage below it. A prior day this device has no activity rows for — before its history began, or recorded on another phone — is **filled first**: the read pulls that day's steps and calories from the server (raw data only, the same reads the scored day's own backfill uses), stores them, and scores the day from them, so the average covers the same days as the server's. Each missing day is pulled at most once per signed-in session, six at a time, so the first read on a new device may make up to 30 days' worth of server reads (two per day); later reads are local. A day the server has nothing for either does not contribute, which is how the server treats a date with no stored score. In offline mode nothing is pulled and the baseline uses the days the device has. A result computed while a day could not be filled (a failed read) is returned but not cached, so the next read tries that day again.

The four **metrics** — Calories, Duration, Distance, Steps, in the server's order — carry their day total in `avgValue` and hourly `timeDatapoints` in the API's wall-clock-encoded-as-UTC convention. `DISTANCE` is emitted in the user's **display unit** (km, or miles for an imperial profile, rounded to two decimals), as the API sends it; every other metric is SI. `name` / `unit` / `barChartTitle` are left **empty** — those are localized server-side, and the SDK owns no strings, so a host that shows them supplies its own.

The read **falls back to the server** when the day has no activity rows on device even after a backfill attempt, and always for `WEEK` / `MONTH` / `YEAR` — those periods average the server's stored daily scores and aggregate from its rollup tables, which the device does not reproduce.

`SB_ActivityDetail.isLocallyComputed` reports which source actually served the day. `preferLocal = false` (on both entry points) reads the server's payload instead — the comparison hatch behind the app's debug source toggle; the default `true` keeps every existing caller local-first. As in §5.8, the `DAY` stream has **no stale peek** on the local path (the range tabs keep theirs), and `forceRemote` applies to the fallback fetch only.

Org custom / white-label activity scoring stays server-computed.

#### HR zones on a stored workout (SB-2231)

`SB_HRMData.exerciseZoneList` — the time-in-zone breakdown and the chart's zone lines — is **always
the server's**, on every read path, including when the HR Zone algorithm is enabled.

The server scores the zones at ingest and stores them, and `SubmitFinishedRecordingSession` has no
field to send zones up, so the device has no say in the stored copy. That is deliberate rather than a
gap: a report's zones are a fact about when the workout happened. Recomputing them at read time
against the wearer's *current* resting heart rate would make a stored report change every time it was
opened, and change differently after a birthday.

So the algorithm affects the **live recording chart**, where "now" is the right anchor, and not a
stored report. To move a stored report's zones, the algorithm's result has to be uploaded and stored —
at which point the report shows them because the server holds them, not because the device recomputed
them.

**One exception, and only one:** the report built on device the instant a recording stops, before the
server has ingested it (§5.11). There is no server-scored list yet, and that screen has to continue
the boundaries the user just spent the workout watching, so it uses the algorithm's, evaluated at the
session's own start. Once the recording is ingested the timeline serves the server's copy as usual.

That means **the same workout reads differently in the two places** until the algorithm's result is
uploaded: the just-finished report shows the device's zones, the timeline shows the server's. That is
a known consequence of the device having no way to tell the server which zones it used, not a bug, and
it closes when the upload lands.

#### The zone breakdown the SDK uploads (SB-2231)

When the HR Zone algorithm is enabled, a finished **activity** — not a meditation, not a spot check —
has its zone breakdown computed on device and uploaded as the algorithm's stored result, before the
activity itself is submitted. Nothing in the host's API changes: the SDK owns computing, queueing,
uploading and retrying it, and a host neither triggers nor observes it.

Two things a host *can* observe, both about timing:

* **A recording's submit is held back until its result uploads.** The result has to reach the server
  ahead of the activity, so the submit waits on it exactly as it already waits on the recording's
  biometrics — however long that takes, offline included (see "When a recording submits" below).
  During that window the recording stays in `inflightSubmissions` at `PENDING_UPLOAD`, which is what
  it does whenever an upload is outstanding — so a host that already renders those cards needs no
  change.
* **The wait is not capped** ⚠️ behavior change (SB-3105). Earlier builds submitted without the result
  after 90 seconds. A payload the server refuses outright (a `valueJson` that does not match the
  algorithm's registered schema, or one over the size limit) is marked dead rather than retried, and
  stops holding the submit, so a schema mismatch costs the zone breakdown, never the workout.

A recording the user deletes before it reaches the server takes its queued result with it: the result
describes an activity that is never going to exist server-side.

The uploaded payload's zone boundaries are the reserve-formula ones described in §3.1, and its
per-zone durations are shares of the recording's **active** time — paused spans excluded, because the
zone times come from HR samples and those already exclude them. The five shares therefore do **not**
sum to 100: zone 1 opens at 50% of heart-rate reserve and any time spent below that belongs to no
zone. iOS uploads the identical shape (SB-2230), which is the point — a result uploaded by one
platform is read back by the other.

One further difference on the locally-built report: it carries **all five zones**, including ones with
no time in them (`displayValue` `"0 min"`, `progressValue` `0`). The server drops empty zones. The list
also drives the report chart's limit lines and y-axis, so dropping them left a gentle walk with no zone
lines at all and an axis collapsed to the HR range, while the live chart for the same workout had shown
five. A host that renders the breakdown as a list will now show five rows rather than only the zones
reached.

#### When a recording submits (SB-3105)

**A recording submits only once all of its data has uploaded** ⚠️ behavior change. Every recording
type (activity, meditation, spot check, confirmed detected activity) uploads its window's live
measures (per-second HR / HRV / RR / beat-to-beat intervals, sent under the recording's own start
timestamp) and, where an algorithm ran, its algorithm result — then, and only then, the submit. A
phone that finishes a recording offline holds it in `inflightSubmissions` at `PENDING_UPLOAD` until it
is back online and those uploads land, however many hours that is.

Earlier builds force-submitted after 90 seconds with whatever had uploaded. The server scores a
workout's heart-rate calories once, at submit, so a force-submitted workout was scored from sparse
passive HR instead of its per-second HR. That fallback existed because the result screen used to wait
on the submit; it no longer does, so the fallback is gone.

What a host sees:

* **The submit-result event can arrive hours later.** `biometricRecordResult` (and the row leaving
  `PENDING_UPLOAD`) fires when the submit RPC returns, which can now be hours after the recording
  ended rather than within about 90 seconds.
* **Nothing the user sees needs to wait for it.** A spot check's report comes from `spotCheckReport`
  and an activity's or meditation's from `activityReport` / `meditationReport`, all at finalize
  (§5.11). The finalize itself still waits a bounded time for the band to hand its data to the phone,
  and that bound is unchanged; it is the phone→server submit that no longer gives up.
* **Nothing fails on a clock; only the server's answers count.** The old 24 h "still pending →
  `FAILED`" cap is gone, for recording submissions, queued surveys and queued workout edits alike. A
  recording still waiting for its own data to upload never fails, however long it waits.

#### When the SDK gives up on an upload (SB-3105)

The SDK gives up on an item only after the **server** has answered it with failures. Being offline
never counts. Every failure is sorted one of four ways:

| failure | examples | effect |
|---|---|---|
| no answer from the server | gRPC `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `CANCELLED`, no network, timeouts | never counts — retried with backoff for as long as it takes; the data stays on the phone |
| re-auth | gRPC `UNAUTHENTICATED`, a missing token | never counts — sign-in has its own re-auth path |
| a verdict on the payload | gRPC `INVALID_ARGUMENT`, or an explicit "rejected" response code (a submit's `INVALID_TIMESTAMPS` / `MISSING_METADATA` / `INVALID_METADATA`, a biometrics `*_DATAPOINTS_ISSUE`, a live-measures `DATA_TOO_BIG`, an edit's `INVALID`) | given up on at once |
| any other server answer | `INTERNAL`, `UNKNOWN`, `NOT_FOUND`, `PERMISSION_DENIED`, `RESOURCE_EXHAUSTED`, a generic non-`OK` code | one strike per answer; given up on at **10** strikes |

"Given up on" means, per item:

* **A recording's submit** goes to `FAILED` (muted "Couldn't sync" card; `retrySubmission` re-drives
  it and starts the count over). A spot check also emits `biometricRecordResult` with `error`.
* **A queued survey or workout edit** goes to `FAILED`. An edit whose workout the server does not
  have yet (`NOT_FOUND` while the recording is still landing) and a survey the server could not link
  yet are the expected waits, not strikes.
* **A page or chunk of the submit gate's data** — passive biometrics, engine/step packets, a
  recording's live measures, an algorithm result — is dropped (marked uploaded) so it stops holding
  the recording's submit. The rest of the recording still uploads and submits.

Strike counts persist across relaunches and are cleared when the item succeeds or is given up on,
and on sign-out.

#### Which zone a row is: `SB_HRZone` (SB-2355) ⚠️ interface change

The SDK identifies a heart-rate zone with an enum and **no display text**. What a zone is called, and
its localization, is the host's job.

```kotlin
enum class SB_HRZone { BASELINE, ZONE_1, ZONE_2, ZONE_3, ZONE_4, ZONE_5 }
// SB_HRZone.SCORED == listOf(ZONE_1, ZONE_2, ZONE_3, ZONE_4, ZONE_5)
```

- **Reports:** `SB_HRMExerciseZone.zone: SB_HRZone?` says which zone a time-in-zone row is. The
  below-zone-1 row is `BASELINE`. `zone` is null only when the server sent no zone number and a zone
  name this SDK doesn't recognize. That row is kept so the times still add up, but it isn't any zone and shouldn't be
  labelled or colored as one.
- **Building a row:** `SB_HRMExerciseZone(zone = …, hexadecimalColor = …, …)`.
- **Deprecated, kept for one release:** `SB_HREffortZone` and `SB_HRMExerciseZone.description`. These
  carry the server's English names ("Warm up", "Fat Burn", …). Don't display them. Switch to `zone` and
  your own strings.
- **Stored reports** written by an earlier SDK keep working: `zone` is read from the stored name, so no
  migration is needed.

The SDK reads the zone from `HRMExerciseZone.zone` in `data.proto` (SB-2543). When the server leaves
that unset (`HR_ZONE_UNSPECIFIED`, as servers that predate it do), the SDK falls back to the English
name in the deprecated `HRMExerciseZone.description`. Either way the SDK maps it to `SB_HRZone` once,
and nothing after that reads the string. iOS has the same type
(`SB_HRZone`, `.baseline` / `.zone1`…`.zone5`).

#### Below-warm-up time and the bar colours (SB-2356) ⚠️ behaviour change

Every workout detail the SDK hands out — `fetchWorkoutDetail`, `localWorkoutDetail` and
`activityReport`, whichever source built it — has its `exerciseZoneList` finished for display the same
way. This only affects a list that has zones in it: an empty list stays empty.

- **A last row, `zone == SB_HRZone.BASELINE`** (named `"Below warm up"` before SB-2355), holds the time spent under the first zone's floor, so the card adds
  up to the whole workout. It is worked out from `SB_HRMData.dataPoints` against the list's own lowest
  floor, using the same gap-to-previous rule the zones use. It also holds the workout time with no HR
  reading at all, before the first sample and after the last one (SB-2404), so the rows add up to
  `endTimestamp - timestamp`, the Session figure. That matters most for an auto-detected activity,
  where HR can start minutes after the activity does. Its **`yAxisLimitChartValue` is `0`**
  because it has no floor of its own. That is also how to tell it apart from a zone: **skip it when you
  draw chart limit lines or work out the y-axis range**, or you get a line at 0 bpm.
- **`hexadecimalColor` is the bar colour, not the zone's floor colour.** The HR chart pins each zone's
  colour to that zone's floor and blends upward, so each band looks like the next zone up. The bars now
  use that same colour: `BASELINE` `#979797`, `ZONE_1` `#00a7dc`, `ZONE_2` `#00ad67`, `ZONE_3`
  `#fd8635`, and `ZONE_4` and `ZONE_5` both `#ee3e41`. A host that colours a chart gradient from this
  field should switch to its own floor colours (`#979797` / `#00a7dc` / `#00ad67` / `#fd8635` /
  `#ee3e41` from `ZONE_1` upward). Otherwise every band moves up one colour.
- **`progressValue` is rescaled against the longest row, including Below warm up.** On an easy walk
  that row is full length and the zones are short. The zone rows' `displayValue` and boundaries keep
  their scored values; only the bar length and colour change.

The zone *boundaries* and the five times the HR Zone algorithm uploads are unchanged.


### 5.9.1 Continuous stress index (SB-2229) ⚠️ interface change

The SDK calculates a continuous stress index on the device when the org has the
`continuous_stress_index` algorithm enabled (`execution_location = mobile_sdk`): one point per PPG block
(every 5 minutes by default), from the 10 minutes of beats ending there, uploaded by the SDK itself. The
value has no unit; higher means more stress. Two new things reach the host: a dashboard tile and two
day reads. Both were `src/internal` before this change and are now in the customer AAR.

**Dashboard tile.** `SB_DashboardMetricType.STRESS_INDEX_DASH_METRIC` is new. The server's
`DashboardMetricType` has no stress value and `GetDashboard` has no stress field, so the SDK adds the tile
itself, last in `SB_DashboardData.metricsList`, on every dashboard read: `fetchDashboardData`,
`dashboardUpdates` (both emissions) and the offline `getDashboardData`.

```kotlin
val stress = data.metricsList.firstOrNull { it.metricType == SB_DashboardMetricType.STRESS_INDEX_DASH_METRIC }
// null = the org doesn't run the stress index (hide the row); else stress.valueFloat is the day's
// latest reading, 0 for a day with no readings (show "--")
```

- `valueFloat` is the day's latest reading (`SB_StressIndexDay.latest.value`); `value` is it rounded,
  `title` is `"STRESS INDEX"`, `valueUnit` is empty, and the rest is defaulted (no average, footer or
  baseline).
- **The tile is the row's gate.** It is present exactly while the algorithm runs for the org (or is
  forced in Developer Tools) — the same gate that runs the calculator — and valued 0 for a day with no
  readings. ⚠️ Earlier versions left the tile out for a day with no readings.
- **Source.** Any day, on `fetchDashboardData` and the authoritative `dashboardUpdates` emission:
  `fetchStressIndex`, falling back to `getStressIndex` when it throws or returns null (the server only
  has a point once the phone has uploaded it). Past days are fetched too, so a day the device has no
  points for — every day, right after a logout → login — still gets its tile (SB-2550). Offline mode
  (`getDashboardData`): `getStressIndex` only. The stress read runs alongside the dashboard read, and its
  failure never fails the dashboard: the tile carries 0.
- **Cache.** The tile is never stored in the dashboard response cache, which keeps the server's payload
  only; the SDK adds it after that read, on every emission. The `dashboardUpdates` cache pre-paint
  carries the tile from `getStressIndex` (on device, no network), so it shows the device's current value
  rather than a stale or missing tile, and the authoritative emission then carries the server's value.
  A past day's assembled entry (see "One read per day") holds the tile, and is replaced when stress
  points land on the day.

**Day reads.** Both return the same `SB_StressIndexDay`, null for a day with no readings.

```kotlin
suspend fun getStressIndex(date: Instant): SB_StressIndexDay?    // on device; never a network call, never throws
suspend fun fetchStressIndex(date: Instant): SB_StressIndexDay?  // the server's day (GetStressIndex); throws the gRPC error

data class SB_StressIndexDay(
    val latest: Point,           // newest reading, the dashboard value
    val min: Double,
    val max: Double,
    val sleepAverage: Double?,   // mean of ASLEEP points; null if none
    val daytimeAverage: Double?, // mean of AWAKE points; null if none
    val points: List<Point>,     // oldest first; never empty
) {
    data class Point(val epoch: Long /* unix ms */, val value: Double, val type: SB_HRPointType)
}
```

`points` are tagged `ASLEEP` / `AWAKE` against the same day window and sleeps as `getHRPoints(date)`, and the
five values are calculated by the SDK from the non-zero points (SB-2417), whichever read produced them: the
server's own stats are not used. Zeros are never readings (bioedge declining to score a window) and never
appear. `getStressIndex` uses the HR day: midnight to midnight plus the full span of every sleep that
ended on it. `fetchStressIndex` uses the calendar day in each point's own offset, so it leaves out last
night's pre-midnight points. Every fetched point is written to the local store as `UPLOADED`, so it is never
sent back up and a later `getStressIndex` of that day has it; a point already stored keeps its value.
When the device has no sleep filed under the day (a past day right after a logout → login, say),
`fetchStressIndex` fetches and stores the day's sleeps first, so its points are tagged `ASLEEP` / `AWAKE`
against them rather than all `AWAKE`; a failed sleep fetch never fails the stress fetch (SB-2550).
`fetchStressIndex` throws when signed out or when the call fails. Fall back to `getStressIndex` when it
throws or returns null. Fetch an earlier day too rather than reading only `getStressIndex`: after a logout →
login the device has no points for it until something fetches them. The dashboard tile already does this.

---

### 5.10 One daily shape for all four biometrics (SB-1738) ⚠️ breaking

All four daily biometric reads now return the same `SB_BiometricDailyTrending`; the per-metric
`SB_HRDailyTrending` / `SB_HRVDailyTrending` / `SB_RRDailyTrending` / `SB_SpO2DailyTrending` and
their four graph types are **gone**. The metric is identified by the call you made, not by the
type. Range reads keep their per-metric types — those graphs genuinely differ.

```kotlin
suspend fun fetchDailyHR(date: Instant, forceRemote: Boolean = false): SB_BiometricDailyTrending
suspend fun fetchDailyHRV(date: Instant, forceRemote: Boolean = false): SB_BiometricDailyTrending
suspend fun fetchDailyRR(date: Instant, forceRemote: Boolean = false): SB_BiometricDailyTrending
suspend fun fetchDailySpO2(date: Instant, forceRemote: Boolean = false): SB_BiometricDailyTrending
// …and the four `daily*Updates` Flow siblings, likewise.

data class SB_BiometricDailyTrending(
    val graph: SB_BiometricDailyGraph? = null,   // null when the day has no processed data
)

data class SB_BiometricDailyGraph(
    val resting: Float = 0f,                     // HR: resting HR · HRV: RMSSD · RR/SpO2: nocturnal average
    val average: Float = 0f,                     // whole-day mean, sleep included
    val lowest: Float = 0f,
    val highest: Float = 0f,
    val baseline: Float = 0f,                    // 30-day median, server-computed
    val points: List<SB_BiometricPoint> = emptyList(),   // ascending by timestamp
    val linearFit: SB_TimeValueStraightLine? = null,     // recovery-rate fit; HRV-only today
)

data class SB_BiometricPoint(
    val timestamp: Long,                         // absolute ms epoch
    val value: Float,
    val valueType: SB_BiometricValueType,        // sleep / awake / outlier / abnormal-rhythm
)
```

**Migrating:**

| was | now |
| --- | --- |
| `graph.restingBpm` / `.rMssd` / `.brpm` / `.spo2` | `graph.resting` |
| `graph.rawAvg` / `.rawLowest` / `.rawHighest` / `.rawBaseline` | `graph.average` / `.lowest` / `.highest` / `.baseline` |
| `graph.heartRateTimeseriesPoints` | `graph.points` |
| `graph.rawSleepPoints` + `graph.rawDatetimePoints` (and the `…HrvPoints` pair) | `graph.points`, split by `valueType` (`SLEEP` / `AWAKE`) |
| `graph.tzOffset`, `point.timezone` | **removed** — `timestamp` is an absolute ms epoch; render it in the viewer's own zone |
| `graph.startTimestamp` | **removed** — derive the axis start as `min(localMidnight, floorToHour(points.first()))` |
| `graph.improvementVsBaseline` | **removed** — compute `resting - baseline`, sign-flipped where lower is better (HR, RR); `0` when `baseline <= 0` |
| `graph.improvementCorrelatesDirectlyWithChange` | **removed** — it only ever said "higher is better", which is a property of the metric, not the response |
| `SB_HeartRateValueType` / `SB_HRVValueType` | `SB_BiometricValueType` (HR's case list; HRV's `HRV_OUTLIER` maps to `SLEEP_OUTLIER`) |
| `SB_HeartRateTimeValuePoint` / `SB_HRVTimeValuePoint` | `SB_BiometricPoint` |
| `line.lineColor` (`SB_LineColor`) | `line.rating` (`SB_ImprovementRating`) — pick your own colours |
| The daily HR response's `hasHeartHealthLicense` / `abnormalRhythmInfoCard` / `aeCard` / `peCard` / `arterialHealthScore` | **removed** — unread on the daily read; the *range* read (`SB_HRRangeTrending`) still carries its own card set |

`SB_TimeValuePoint` also loses `timezone`, so every graph that carries those points (sleep
biometrics, workout, activity, meditation, spot check) now hands back `(timestamp, value)` only.

Range graphs lose `improvementVsBaseline` and `improvementCorrelatesDirectlyWithChange` too, spell
`Avg` out (`averageBpm` / `average` / `averageBrpm` / `averageSpo2`, `rolling7DayAverage`), and
`SB_HRVRangeGraph.rawBaseline` is dropped as a duplicate of `baseline`.

**Two traps worth knowing about.** HRV / RR / SpO2 points are tagged by **array provenance**, never
by a raw value or ordinal: `SB_BiometricValueType`'s case list mirrors the heart-rate proto, where
`AWAKE` is ordinal 0, while the HRV proto numbers `BASIC` as 0 — an ordinal bridge would compile
clean and silently relabel every HRV *sleep* sample as awake. And the merged array is **sorted by
timestamp**: the server builds its sleep and awake arrays independently, so a plain concatenation
yields a sleep block followed by an awake block — fine for a scatter set, wrong for HRV's
`linearFit` overlay.

Cached responses from an older build fail to decode once, are deleted, and refetch — no migration
step and no cache-version bump needed.

### 5.11 Local-first recording reports (SB-1953/1955/1957)

Every recording type derives its report on the phone at finalize (§3.2) and **keeps** it, stored
against its submission row under the recording's start timestamp — the same correlator
`reconcileSubmissions` matches server entries on. Three reads follow from that.

**The detail reads fall back on their own.** `fetchWorkoutDetail(workoutTime)` and
`fetchMeditationGraph(date, sessionTimestamp)` return the stored local report when the server has no
answer — a `NOT_FOUND` for a workout minutes old and not yet ingested, or any failure at all when
offline. The server stays the authority whenever it has an answer, so a host needs no branch. There is
no equivalent fallback inside `fetchSpotCheckDetails(id)`, because it is addressed by a server-assigned
id that does not exist until the submit lands: there is no key to fall back *from*. Reach for
`localSpotCheckDetails(startTimestamp)` directly while a row's `workoutId` is empty.

**`localRecordingEntries()` returns real timeline rows**, not status placeholders. By the time a
recording is in this list the phone has a complete report for it, so rendering a passive "Processing…"
card is the app declining to show data it holds. Each entry carries a real `SB_WorkoutEntry` — the same
shape the timeline read returns — so it renders through the host's existing row view and routes through
its existing detail screens.

The entry's `metrics` follow the server's row, so nothing changes when the server's copy replaces it: an
activity carries its duration and calories and **no BPM** (SB-3105 — the server gives heart rate only to
meditation and spot check rows; earlier builds showed a BPM chip on a local activity row that vanished on
upload). The average heart rate stays on the report the row opens.

Show the entry's `status` on the row itself — "Uploading" while `PENDING_UPLOAD`, "Couldn't sync" once
`FAILED`, as iOS does. The in-flight card for the same submission is dropped in favor of the row, so the
row is the only place the user can see the recording hasn't reached the server yet.

Four merge rules, and each one is a bug if dropped:

| rule | why |
|---|---|
| **Page 1 only** | these are minutes old and belong in today's group; a cursor page encodes a server-side query that must not be second-guessed |
| **Dedup on the start timestamp at _second_ granularity** | `reconcileSubmissions` drops a row once its server entry appears, but there is a window where the entry has arrived and the submission hasn't flipped. Seconds rather than milliseconds because the spot-check server domain drops the sub-second remainder — exact-millisecond matching can never match a spot check |
| **Not while searching or filtering** | a synthesized row has not been through the server's query |
| **Group by `SB_LocalRecordingEntry.dateInt`** | supplied from the session's own timezone offset; re-deriving the day host-side is how a just-finished recording lands under yesterday's header |

**Edit and delete these rows exactly like any other** — `modifyWorkout` handles both cases itself
(SB-2217, above), so there is nothing to gate on. A submission with **no** stored report (a
manually-logged session, or a row finalized before reports were persisted) is absent from this list
and still appears in `inflightSubmissions`.

> **iOS divergence.** iOS's `SB_LocalRecordingEntry` carries a fourth field, `scoredNoResult`, for a
> spot check the server accepted but scored nothing for. Android has no such state: a spot check the
> SDK cannot score is never submitted (`SB_RecordingError.NotEnoughData` throws out of
> `recordDetailedBiometrics`), so no queue row exists for it.

### 5.11.1 Firmware-detected activities (SB-2074)

The band's firmware can decide by itself that an activity has started — from accelerometer motion,
from cadence, or from both agreeing — switch the PPG into continuous mode to capture it, and stop
when it thinks the activity is over. On the next sync that arrives as a single activity bookend with
a non-negative payload, and the SDK stores it.

**Only for organizations with the `auto_activity_detection` algorithm enabled in the Algo Store
(SB-2164).** For any other organization the SDK drops detection bookends when they arrive, whatever
the band's firmware sends, and `detectedActivities` stays empty. The check happens when a bookend
arrives, so detections already stored stay answerable if the algorithm is later disabled.
User-started recordings are unaffected.

**Nothing is uploaded on its own.** A detection is an *offer*: the SDK holds it in the durable
`detected_activity` table and publishes it, and the user either confirms it (which submits it as a
real activity) or dismisses it.

```kotlin
// READY detections, oldest first. StateFlow — collect from a ViewModel.
val detectedActivities: StateFlow<List<SB_DetectedActivityInfo>>

// Confirm one under `activityName`: submits it as a real general-cardio session and retires the
// detection. False when the detection is unknown or already answered.
suspend fun confirmDetectedActivity(startTsMillis: Long, activityName: String): Boolean

// Dismiss one. Marked ignored on-device and never published again, including when its bookend
// re-syncs (which it will). Nothing is uploaded.
suspend fun dismissDetectedActivity(startTsMillis: Long): Boolean
```

`SB_DetectedActivityInfo` carries `startTsMillis` (its identity — pass it back to either call),
`endTsMillis`, `durationMillis`, the `tzOffsetMinutes` in force when it was ingested, an
`SB_DetectedActivitySource` (`MOTION` / `CADENCE` / `MOTION_AND_CADENCE`), and `createdAt` (when the
bookend synced, not when the activity happened). Render the activity's time from `tzOffsetMinutes`,
not the phone's current zone, so one confirmed after travelling still reads at the wall-clock time it
happened.

**Everything published is answerable now — that is the whole contract.** There is no status on the
type and no state machine for a host to reproduce, because a detection is only published once:

* the band has synced past the activity's end (its data is on the phone), **and**
* it does not overlap a recording the user made themselves — the detection algorithm keeps running
  during a manual recording, so the same minutes can arrive twice, and the user's own recording wins.

A detection failing either is simply absent. Ones already answered are retired.

**An unanswered detection does not expire (SB-3115).** It stays in `detectedActivities` across
midnight, for as long as it goes unanswered (the SDK's 90-day local retention is the only bound).
The list is oldest first and can span several days, so a host that shows it on a "today" surface
should show the activity's **date** whenever it is not today's — compared in the activity's
`tzOffsetMinutes`, like the time. Before SB-3115 the SDK retired these at local midnight; the
`EXPIRED` status that recorded it is no longer written.

The sync check is needed because the bookend can arrive before the data it bookends. A detection
does **not** wait for that data to reach the server: like a recording the user started, confirming
builds the report locally and queues the upload + submit. So a detection is published straight off a
background sync — a host's "workout detected" notification can fire while the app is closed, rather
than only once the app is opened and its uploads run (SB-2781 / SB-2782).

The confirmed activity is indistinguishable from one the user recorded: same
`upload_activity` row, same upload + submit drain, same locally-built report, same
`inflightSubmissions` / `localRecordingEntries()` surfaces described in §5.11. A host already
rendering those needs no extra work for the tail of this flow — only the card that asks the question.

The session is stamped `used_hrm=true`, like every recorded activity (meditation and manually-logged
activities carry no `used_hrm`), because there genuinely are biometrics behind the window: the band
turned the PPG on for it. The per-second
continuous HR it captured uploads as **part of that submit**, attributed to the workout — which is
why it is never uploaded before confirmation: sent early, it would have no workout to attribute it
to and the activity would lose its HR graph.

`activityName` decides whether steps and distance belong on the report, so prefer a name from your
activity catalogue over free text.

> Detection is a device-side behaviour: bookends only arrive when the organisation has auto-detect
> of activities switched on — the active-mode `auto_detect_enabled` setting in the advanced sensor
> configuration, off unless an administrator turns it on. Where it is off, these calls are inert and
> the flow stays empty. A change reaches the band on the next connect after the app picks the new
> configuration up, so expect the first detection to follow a reconnect rather than the save.

### 5.11.2 Workout summary counts sessions still uploading (SB-2832, SB-2943)

`fetchWorkoutSummary`'s `DURATION` metric now includes finished sessions of `workoutName` that the
server has not ingested yet: the same sessions `localRecordingEntries()` returns. This started with
`"Meditation"` (SB-2832) and now covers every activity, matched by name (case-insensitive). Before
this, a summary read right after a recording, such as the post-recording report, came back one
session short. For the first session of an activity in the window it came back **empty**, so the
report had no "Total Duration" tile at all until it was reopened.

- **`DAY`:** the "Total Duration" value and that day's bar include them.
- **`WEEK` / `MONTH`:** the affected days' bars and the "Avg. Duration" value include them.
- **No duration metric from the server:** one is added, named as the server names it ("Total
  Duration" for `DAY`, "Avg. Duration" otherwise, unit `"Minutes"`), with zeroed datapoints over the
  server's window (7 days for `DAY` / `WEEK`, 31 for `MONTH`) plus the local sessions. The rest of the
  list is the server's.
- **`YEAR`,** and every other metric (calories, steps, HR, HRV, respiration, SpO2…), are the
  server's values unchanged until it catches up.

A session's duration is its wall-clock length, which is what the server files for it at ingest, so
the value does not change when the server catches up. `avgValue` is in fractional minutes for both
the server and the local part, so `avgValue * 60` is the duration in seconds.

When this device recorded a matching session in the last six hours, the call also reads the first
timeline page and leaves out any session whose server entry already carries a duration, so a
session the server has counted is not counted twice. A server entry with no duration yet (the
"Processing" row the timeline shows straight after a recording) does not count: the server lists a
session minutes before its summary includes it. This read does not reconcile submissions. There is
nothing to wire.

### 5.12 Cached timeline first page (SB-1959)

`workoutTimelineUpdates()` is a stale→fresh `Flow` over the timeline's **first page**: it emits the
last-known page from disk immediately — so the screen paints real rows on a cold launch instead of a
skeleton, and shows something at all when offline — then the authoritative fetch. It can therefore
deliver page 1 **twice**, so a host must *assign* rather than append when applying it.

Only the plain page-1 read is cached: no cursor, no search term, no explicit date, `DOWN`. A cursor
encodes the query server-side and is ephemeral; a searched or filtered read is a query whose answer must
come from the server. Both go through `fetchWorkoutTimeline` and are never cached.

The cached copy is delivered with its **cursor stripped**. A restored cursor would page the user into a
window the server no longer recognises, which is worse than having none — with it empty the host simply
has no cursor until the authoritative page lands a moment later, and its infinite-scroll loader is
already gated on having one.

A successful `modifyWorkout(REMOVE, …)` (outcome `Ok`, or `NotFound` — the row is gone either way)
also **takes that workout out of the cached page** (SB-2867). Without it the next
`workoutTimelineUpdates()` paint re-showed the deleted row until the fresh page replaced it. Nothing to
wire: delete as before, and the stale paint already matches.

### 5.13 Skin temperature — local-first day + server trending

`getSkinTemperature(date)` is now **local-first**, with the same contract as `getHRPoints` (§5.2) but
keeping its nullable, non-throwing signature. It reads the day's on-device temperature with **no** API
round-trip when the day has points locally. Only a day with none falls back to the server: one
daily-temperature fetch (the `fetchDailyTemperature` RPC) plus a best-effort sleep fetch so the points
can be tagged ASLEEP / AWAKE. It backfills the returned points into the local store and re-reads, so a
later call for that day is served entirely from the device. Backfilled rows are written as **already
uploaded**, so the passive uploader never sends them back to the server. A band reading already stored at
the same epoch is never overwritten. It returns null, rather than throwing, when the fallback fails
(signed out, offline) and when offline mode is on and the device has nothing.

```kotlin
suspend fun getSkinTemperature(date: Instant): SB_SkinTemperature?
suspend fun fetchDailyTemperature(date: Instant, forceRemote: Boolean = false): SB_DailyTemperatureTrending
suspend fun fetchRangeTemperature(
    date: Instant,
    granularity: SB_ViewGranularity,   // WEEK / MONTH / YEAR — the server rejects DAY and the call throws
    forceRemote: Boolean = false,
): SB_TemperatureRangeTrending

data class SB_DailyTemperatureTrending(
    val points: List<SB_SkinTemperature.Point>, // ascending; epoch ms; ASLEEP for the server's SLEEPING label
    val startTimestamp: Long,                   // local midnight of the date, ms
    val endTimestamp: Long,                     // next local midnight, clamped to now, ms
    val tzOffset: Int,                          // minutes
    val average: Float,                         // 0 when there are no points
    val lowest: Float,
    val highest: Float,
    val latest: Float,
    val baseline: Float?,                       // 30-day whole-day baseline; null until established
    val vsBaseline: Float?,                     // average − baseline; null when baseline is
    val sleepAverage: Float?,
    val awakeAverage: Float?,
)

data class SB_TemperatureRangeTrending(
    val sleep: SB_TemperatureTrendingGraph,     // nightly sleep-time temperature, one value per date
    val daily: SB_TemperatureTrendingGraph,     // whole-day average, one value per date
)

data class SB_TemperatureTrendingGraph(
    val graph: SB_WMYGraph,
    val average: Float,
    val baseline: Float?,                       // null unless established (see below)
    val improvementVsBaseline: Float?,
    val improvementCorrelatesDirectlyWithChange: Boolean, // false for temperature: a rise is not an improvement
    val changeVsPriorPeriod: Float?,            // vs the previous 7 / 30 / 365 days
)
```

All values are Celsius; the app applies °C/°F for display. The server sends a sentinel range baseline
(`-5`) until enough dates exist. The SDK only exposes `baseline` when `improvementVsBaseline` is present
and the baseline is positive, so a non-null `baseline` can always be drawn. `fetchDailyTemperature` sends
the device zone's UTC offset at `date`, which sets the day's boundaries, and fills the local temperature
store from every response, the same way the HR / HRV / RR daily reads fill theirs. Both `fetch…` reads
throw the gRPC error when the call fails.

---

## 6. Minting SDK tokens — your backend

§ 5.1 is the app side. This is the other half: the one endpoint **your server** implements, and the rules that come with it. Written for whoever runs that server, who may not be the person integrating the app.

### Why this lives on your server

Your SDK Key (`sbsk_…`) is one long-lived credential for your whole organization, identical for every one of your users. Anyone holding it can create or sign into accounts in your organization — for any user id they can obtain, and user ids are not secret (your own support staff see them in the dashboard, as does anyone who has ever had that access).

So the key must never be somewhere an attacker can reach it, and "inside your mobile app" is somewhere an attacker can always reach it: a shipped binary is not a secret, whether the key is compiled in or fetched from an endpoint of yours at runtime.

The exchange makes possession of a key insufficient. Your backend keeps the key, authenticates your own user, and mints a token worth exactly **one** sign-in for **one** user for a few minutes.

| Credential | Who holds it | Lifetime | Worth if leaked |
| --- | --- | --- | --- |
| SDK Key (`sbsk_…`) | your backend, only | until you revoke it | the ability to mint tokens; revocable, and revoking it signs out live sessions |
| SDK token (`sbst_…`) | your app, briefly | 5 min default, **single use** | one register-or-login, one user, inside that window |
| Access token | your app | 15 min | that one user's data until it expires |
| Refresh token | your app | 60 days of inactivity | that one user's session until sign-out or key revocation |

Nothing the app holds is organization-wide.

### The contract you serve to your app

Your app needs two values from you. Everything else is your choice — path, auth, shape:

```json
{
  "sdk_token": "sbst_…",
  "organization_id": "3f7c1a20-9b4e-4c11-a0d2-71f0c9a8e512"
}
```

A workable default is `POST /sdk/token` on your existing API, authenticated the way the rest of your API is (session cookie, bearer token, whatever you already use). It takes no request body: the user is whoever your own authentication says they are.

### The call you make to Sensor Bio

The request and response are the ones shown in §5.1. The request body is optional and every field in it is optional too — an empty object, or no body at all, is the common case:

| Field | Required | Notes |
| --- | --- | --- |
| `expires_in_seconds` | no | 30 to 1800. Omit for the 5-minute default. |
| `sdk_key_id` | no | Which of your SDK Keys the token is anchored to. Only meaningful on the `APIKey` path below. |

The response carries `Cache-Control: no-store`. The raw token is shown exactly once — only a hash of it is stored on our side, so there is no way to look it up again.

**Authentication.** Send exactly one of:

- `Authorization: SDKKey sbsk_…` — your SDK Key. The key you present is itself the anchor, so nothing is ambiguous. **Preferred.**
- `Authorization: APIKey sbak_…` — your organization API Key, offered so a backend that already holds one need not also deploy an SDK Key. The anchor is then resolved from your usable SDK Keys, and you must pass `sdk_key_id` if you have more than one.

**Protocol.** The API requires HTTP/2. Every modern HTTP client uses it automatically over TLS. If you get an HTTP `464`, something in your stack forced HTTP/1.x — check for an explicit version flag, a proxy, or a load balancer in front of your egress.

**Verify your key before writing any code:**

```bash
curl -sS -X POST https://staging.api.sensorbio.com/sdk/v1/token \
  -H "Authorization: SDKKey $SENSORBIO_SDK_KEY" \
  -H 'Content-Type: application/json' \
  -d '{}'
```

A token back means your credential works and the exchange is reachable. That separates "my key is wrong" from "my integration is wrong", which is worth knowing before you debug anything else.

### Four rules that actually bite

**Authenticate your own user first.** This endpoint cannot do it for you, and the token it returns is enough to create an account in your organization. Mint only after your own authentication has succeeded, and only for the user it succeeded for. An endpoint of yours that mints for any caller is the leak you just eliminated, wearing a different hat.

**One token per sign-in. Never cache one.** Tokens are single-use. A cache hands an already-spent token to the next caller, and the failure surfaces as an authentication error *inside* `registerUser` — far from the cache that caused it. Mint fresh every time, including every time the SDK asks again.

**Don't put the user id in the request.** Sensor Bio does not need to know your user. The token is anchored to your organization; your app tells the SDK which of your users it is registering.

**Prefer a random, opaque user id.** The identifier your app hands the SDK (`client_sdk_user_id`) is yours to choose. Generate a random one per user and keep the mapping on your side, and Sensor Bio never holds an identifier that means anything in your systems. Whatever you choose must be **stable for that user** — the first register for an id creates the account, and every later call with the same id signs the same person back in.

### Errors

The error body is `{"status": …, "title": …, "detail": …}`.

| Status | Meaning | What to do |
| --- | --- | --- |
| `401` | The credential was rejected. Unknown, revoked and expired keys answer **identically**, by design. | Check all three: the whole key was copied, it has not been revoked, it has not expired. |
| `403` | Your organization has no usable SDK Key. | Create one under Developer Settings. |
| `400` | An out-of-range `expires_in_seconds`, or an `sdk_key_id` that is unknown or was required and omitted. | Fix the parameter. `expires_in_seconds` must be 30–1800. |
| `464` | The request arrived over HTTP/1.x. | Enable HTTP/2 (see above). |
| `5xx` | Our problem, almost certainly not your credential. | Retry; if it persists, contact developers@sensorbio.com. |

Surface the upstream status to your app rather than collapsing everything into "token error" — a 401 from us and a failure of your own user authentication want different handling, and only your backend can tell them apart.

### Reference implementations

Both do the same three things: authenticate your user, exchange, return two fields.

**Node (Express):**

```js
app.post("/sdk/token", requireYourAuth, async (req, res) => {
  const upstream = await fetch("https://api.sensorbio.com/sdk/v1/token", {
    method: "POST",
    headers: {
      Authorization: `SDKKey ${process.env.SENSORBIO_SDK_KEY}`,
      "Content-Type": "application/json",
    },
    body: "{}",
  });

  if (!upstream.ok) {
    const detail = await upstream.text();
    return res.status(502).json({ error: "sdk_token_exchange_failed", upstream_status: upstream.status, detail });
  }

  const { sdk_token, organization_id } = await upstream.json();
  res.set("Cache-Control", "no-store").json({ sdk_token, organization_id });
});
```

**Go:**

```go
func mintSDKToken(ctx context.Context, sdkKey string) (token, orgID string, err error) {
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost,
		"https://api.sensorbio.com/sdk/v1/token", strings.NewReader("{}"))
	req.Header.Set("Authorization", "SDKKey "+sdkKey)
	req.Header.Set("Content-Type", "application/json")

	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return "", "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<10))
		return "", "", fmt.Errorf("exchange failed (HTTP %d): %s", resp.StatusCode, body)
	}

	var out struct {
		SDKToken       string `json:"sdk_token"`
		OrganizationID string `json:"organization_id"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return "", "", err
	}
	return out.SDKToken, out.OrganizationID, nil
}
```

Keep the key in your secret manager or environment, never in source control, and never log it. Log tokens by prefix only (`sbst_ABCD…`) if at all — we store that same prefix, so it is the half worth quoting in a support request.

### Choosing a lifetime

The default 300 seconds is generous, because the token should be minted at the moment it is used: your app asks, you mint, it registers, the token is spent. Seconds, not minutes.

Longer lifetimes only widen the window in which a token intercepted in transit is still worth something. Mint on demand and leave the default alone; reach for `expires_in_seconds` mainly when testing what your app does with an expired token.

### Revoking and rotating keys

Revoking an SDK Key in the dashboard **signs out every user currently signed in through it**, immediately and on every device, as well as preventing new sign-ins. Accounts and data are untouched, and people sign back in as soon as your backend is minting with a working key. That makes revocation your mass-logout lever for a suspected compromise, and it makes an unplanned revocation disruptive.

To rotate without signing everyone out at once, do it in this order:

1. Create the new SDK Key.
2. Switch your backend to it and confirm tokens mint.
3. Only then revoke the old one — the sessions anchored to it end at that moment.

Multiple keys are also how you separate environments: a "staging app" key and a "production app" key can be revoked independently.

### Evaluating before you have a backend

The **example app in this repository does the exchange in-process**, mocking the backend described here so the SDK can be run end to end without one. It is marked as a stand-in everywhere it appears — in `SdkTokenExchange.kt`, in the example app's README, and on the register screen itself — because it does the one thing this section exists to prevent: it holds an SDK Key on a device.

Read it as a worked example of the request, the response, and what the app does with the result. Do not copy it into an app you ship. If you would rather run the stand-in outside your app while you integrate, ask developers@sensorbio.com — a throwaway local server that serves exactly the contract above is available.

### Checklist

- [ ] SDK Key lives in your secret manager, is not in source control, and is never logged.
- [ ] Your minting endpoint requires your own authentication and mints only for that user.
- [ ] Nothing caches, stores, or reuses a token.
- [ ] Your app receives only `sdk_token` + `organization_id`.
- [ ] The upstream status reaches your app in a form it can act on.
- [ ] `client_sdk_user_id` is stable per user, and ideally random and opaque.
- [ ] Rotation is create → switch → revoke, and you know revocation signs out live sessions.

---

## 7. Domain types (`SB_*`)

~273 public `SB_*` types the facade returns/accepts. Grouped index:

- **User / auth** — `SB_UserProfile`, `SB_UserDemographics`, `SB_UserAppSettings`, `SB_Session`,
  `SB_SDKCredentials`,
  `SB_RegisterUserOutcome` (+`SB_ServiceErrorCode`), `SB_ChangePasswordOutcome`,
  `SB_EmailAvailabilityOutcome`, `SB_UpdateUserProfileOutcome`,
  `SB_AgreementCheck`, `SB_Gender`, `SB_UserProfileUpdate`,
  `SB_ValidateAccountRequirementsRequest`, `SB_ValidateAccountRequirementsResult`,
  `SB_OrganizationMembership`, `SB_OrganizationMemberStatus`, `SB_OrgMembership`.
- **Devices / Bluetooth** — `SB_PairedDeviceState`, `SB_DiscoveredDevice`, `SB_PairingState`, `SB_PairingFailure`,
  `SB_BSDeviceModel`, `SB_BluetoothDeviceType`,
  `SB_ConnectionStage`, `SB_BluetoothResetState`, `SB_BatteryLevel`, `SB_DeviceLinkFailure`,
  `SB_SyncResult`, `SB_FirmwareInfo`, `SB_FirmwareUpdateError`, `SB_FirmwareVersionPacket`, `SB_DeviceResetResult`, `SB_ServerDeviceName`.
- **Recording** — `SB_RecordingState`, `SB_RecordingFinalizationPhase`, `SB_RecordingMetaType`,
  `SB_RecordingSession`, `SB_RecordingInfo`, `SB_RecordingCustomization`, `SB_PersistedRecording`, `SB_ActiveRecordingInfo`,
  `SB_RecordingError`, `SB_RawSensorDataLogging`, `SB_SpotCheckDetails`,
  `SB_CoherenceReading` / `SB_CoherenceStage` / `SB_CoherenceReason` / `SB_CoherenceSettings` / `SB_CoherenceReport` (SB-2673),
  `SB_SubmitFinishedRecordingResult`, `SB_LatestBookend`, `SB_BiometricRecordResult`,
  `SB_ExerciseZoneAttributes` / `SB_HRZone` (`SB_HREffortZone` deprecated, SB-2355).
- **Sleep** — `SB_SleepItem`, `SB_SleepDetailDay`, `SB_SleepDetailAggregated`, `SB_SleepStages`,
  `SB_SleepStage`, `SB_SleepBiometrics`, `SB_SleepScore`(+factors/penalties/sections), `SB_SleepPosition`,
  `SB_SleepDisturbances`, `SB_SleepApneaInfo`, `SB_SleepAccounting`, `SB_SleepDebt*`, `SB_SleepMetric`,
  `SB_SleepWriteError`, `SB_DetectedSleep`. (~40 types)
  `SB_SleepBedtimeRecommendation` carries **no calibration block** — a recommendation only exists once
  the user is out of the calibration window, so `SB_SleepDetailDay.bedtimeRecommendation` is `null`
  while the server is still calibrating rather than a recommendation with empty times. Hosts render
  nothing for that state. `SB_CalibrationInfo` (`totalDays` / `pendingDays`) is still
  surfaced on `SB_SleepAccounting`, which *does* render a calibrating state. It carries **no
  `message`**: the server sends a pre-rendered sentence for this phase, but the SDK drops it so the
  copy — and its localization — stays the host app's to own, built from the two day counts.
- **Activity / workout / steps** — `SB_TrainedActivity` *(deprecated — SB-3167)*, `SB_ActivityRecordingList`,
  `SB_ActivitySummary`, `SB_WorkoutDetail`, `SB_WorkoutTimelineResult`, `SB_WorkoutSummaryMetric`,
  `SB_ModifyAction`, `SB_ModifyOutcome`, `SB_ExerciseZones`, `SB_StepsTrending`,
  `SB_StepMetric`, `SB_StepMetricType`, `SB_ActivityDetail`, `SB_ActivityScore`,
  `SB_SummaryGranularity`, `SB_PageFetchDirection`, `SB_LocalRecordingEntry`,
  `SB_WLSRecordingType`, `SB_WorkoutRecordingInfo`(+`SB_OngoingWorkoutProgram`).
- **Biometrics / metrics** — one shared daily family
  `SB_BiometricDailyTrending`(+`SB_BiometricDailyGraph`, `SB_BiometricPoint`, `SB_BiometricValueType`)
  for HR / HRV / RR / SpO2 (§5.10), plus the per-metric range graph & trending families
  (`SB_HRRange*`, `SB_HRVRange*`, `SB_RRRange*`); `SB_ImprovementRating`;
  live per-sample stream payloads `SB_HeartRateSample` /
  `SB_HrvSample` / `SB_RespiratoryRateSample` / `SB_SnrSample` / `SB_BbiSample` / `SB_PpgSample` /
  `SB_EcgSample` (§3.2); `SB_LiveMetric`; `SB_HRMData`(+`SB_HRMCategory`); `SB_TimeValuePoint`, `SB_DateValuePoint`,
  `SB_BarGraph`, `SB_CalorieMetric`, `SB_CaloriesTrending`, `SB_CardioStats`;
  `SB_SkinTemperature`(+`SB_SkinTemperature.Point`; reuses `SB_HRPointType`) — local-first day summary from `getSkinTemperature(date)` (§5.13), all Celsius; each point tagged ASLEEP / AWAKE.
  `SB_DailyTemperatureTrending` (reuses `SB_SkinTemperature.Point`) — the server's day from `fetchDailyTemperature(date)`; `SB_TemperatureRangeTrending`(+`SB_TemperatureTrendingGraph`; reuses `SB_WMYGraph`) — the sleep + daily W/M/Y series from `fetchRangeTemperature` (§5.13). All Celsius.
  `SB_SpO2`(+`SB_SpO2.Point`; reuses `SB_HRPointType`) — on-device day summary from `getSpO2(date)`, in percent; each point tagged ASLEEP / AWAKE (SB-1433).
  `SB_BiometricBaselines`(+`SB_BiometricBaseline`) — a day's resting HR / HRV / respiratory rate / SpO2 against their 30-day baselines, from `getBiometricBaselines(date)` (§5.8.1).
  `SB_DevicePacketBatch`, `SB_DeviceDataStream`(+`csvHeader`) — one page of a band's raw device data as per-stream CSV, from `getDevicePackets` in either mode (SB-2630, SB-3162).
  `SB_StressIndexDay`(+`SB_StressIndexDay.Point`; reuses `SB_HRPointType`) — a day's continuous stress index from `getStressIndex(date)` / `fetchStressIndex(date)` (§5.9.1): points plus SDK-calculated `latest`/`min`/`max`/`sleepAverage`/`daytimeAverage`.
  `SB_HRDataPoints`(+`SB_HRDataPoint`, `SB_HRPointType{AWAKE,ASLEEP}`) — local-first day HR from `getHRPoints(date)` (§5.2); the container computes `averageHR`/`lowestHR`/`highestHR` on the fly and carries a stored `restingHR` (all nullable, never a misleading 0).
  `SB_HRVDataPoints`(+`SB_HRVDataPoint`; reuses `SB_HRPointType`) — local-first day HRV from `getHRVPoints(date)` (§5.3); the container computes `averageHRV`/`lowestHRV`/`highestHRV` on the fly and carries a stored `restingHRV` (all nullable, never a misleading 0).
  `SB_RRDataPoints`(+`SB_RRDataPoint`; reuses `SB_HRPointType`) — local-first day RR from `getRRPoints(date)` (§5.4); the container computes `averageRR`/`lowestRR`/`highestRR` on the fly and carries a stored `restingRR` (all nullable, never a misleading 0).
  `SB_StepsDataPoints`(+`SB_StepsDataPoint`, `SB_StepsHourBucket`) — local-first day steps from `getStepsPoints(date)` (§5.5); the container computes day totals `totalSteps`/`totalDistanceMeters`/`totalCalories`/`totalActiveSeconds` (active duration) + `hourlyBuckets` on the fly. No awake/asleep tag and no min/avg/max (steps are counts); totals are non-null (default 0).
  `SB_CaloriesDataPoints`(+`SB_CaloriesDataPoint`, `SB_CaloriesHourBucket`) — local-first day calories from `getCaloriesPoints(date)` (§5.6); a faithful local recreation of the server's five calorie metrics. The container computes `totalActiveCalories` (ring) / `totalStepCalories` / `totalWorkoutCalories` / `totalCalories` (= active + resting) + `hourlyBuckets` on the fly, alongside the constructor's `restingCalories` (BMR-based). Each point splits its `totalStepCalories` into `stepCalories` + `workoutCalories`, with a workout minute's workout part recomputed from HR (server parity: `active = max(0, step + workout)`, floored per point). Shares the step rows; no awake/asleep tag, no min/avg/max; totals non-null (default 0).
  Local-first sleep reuses the server **Sleep** types above: `getSleepDetail(date)` (§5.7) returns an `SB_SleepDetailDay` rebuilt from the on-device `sleep_sessions` row (stage timeline + metric tiles populated; server-owned score/recommendations/accounting/biometric graphs/positions left empty).
- **Recovery** — `SB_RecoveryRange*`, `SB_DailyRecovery*`, `SB_RecoveryScoreFactor/Section`. Each
  `SB_RecoveryScoreFactor` reports its `percentile` (0–100) and a pre-computed `scoreValue` — the
  factor's weighted contribution under `0.4·HRV + 0.4·RHR + 0.1·Sleep Efficiency + 0.1·Sleep
  Duration`; colors are **not** returned (the app derives them from the percentile). Both
  `SB_DailyRecoveryTrending` and `SB_RecoveryRangeTrending` also carry the signed-in user's
  `joinedDate` (from the profile, not the recovery payload) so the app can describe the averaging window.
- **Dashboard** — `SB_DashboardData` + ~20 card/metric types (`SB_DashboardMetric`,
  `SB_DashboardInsight`, `SB_DashboardGradientCard`, `SB_DashboardSleepItem`, …).
- **Insights / population** — `SB_NewInsights`, `SB_InsightItem`, `SB_InsightFeedback`,
  `SB_PopulationInsights`(+filters/histogram/radar), `SB_PopulationInsightsFilterList`,
  `SB_PopulationMetricType`, `SB_PopulationAgeGroup`, `SB_PopulationGender`, `SB_DailyStatsResponse`.
  `SB_PopulationInsightsHistogram` carries the numeric insight — `insightValue: Float` in
  `insightUnit: SB_PopulationInsightUnit{NONE,MINUTES,MILLISECONDS,PERCENT}` and
  `insightPercentage: Int` (share of the population the user beats, 0–100) — so the host can build
  and localize the insight sentence itself. The server-preformatted English `insightText` is
  deprecated but still sent; fall back to it when `insightValue == 0f` (proto3 has no presence).
- **Signal Studio** — `SB_SignalStudioNotificationFeed`, `SB_SignalStudioNotification`,
  `SB_SignalStudioDelivery`, `SB_SignalStudioFeedback`, `SB_SignalStudioFeedbackType`,
  `SB_SignalStudioFeedbackAction`, `SB_SignalStudioMuteDuration` (§5, SB-3095).
- **Meditation** — `SB_MeditationGraph`.
- **Events / elements** — `SB_NotificationElement`.
- **Surveys / agreements** — `SB_BriefSurvey`(+Question/Answer/Type), `SB_AgreementType`.
- **Goals / config** — `SB_Goals`, `SB_AppConfig`, `CacheStrategy`, `SB_ViewGranularity`.
- **Errors / results** — `SB_InsightError`, `SB_SignalStudioError`, `SB_RecordStage`, `SB_UnitType`.
- **Top-level config** — `SB_Environment` (DEVELOPMENT/PRODUCTION), `SB_LogLevel` (V/D/I/W/E),
  `SB_NetworkStatus` (UNREACHABLE/WIFI/CELLULAR/OTHER).
- **Analytics** — `SB_AnalyticsEvent` (`name` + `properties: Map<String,String>`).

---

## 8. Top-level symbols

- **`SB_Environment`** (enum) — `DEVELOPMENT` (staging gRPC) / `PRODUCTION`. Set via `SB_AppConfig.environment` at `initialize`; `SensorBioSDK.environment` switches it at runtime.
- **`SB_LogLevel`** (enum) — `V/D/I/W/E`; passed to `logHandler`.

---

## 9. Minimal example

```kotlin
// Application.onCreate
SensorBioSDK.initialize(this)
SensorBioSDK.environment = SB_Environment.PRODUCTION
SensorBioSDK.logHandler = { level, msg, args -> Log.println(level.toAndroid(), "SDK", msg ?: "") }

// A session that ended without the user asking is an event, not a supplied callback (§3.2.2).
// The SDK reports it; ending the session is yours to do:
SensorBioSDK.reauthenticationRequired.onEach { logoutAndShowLogin() }.launchIn(appScope)

// Register-or-login a user your app has already authenticated by its own means. Your backend mints
// a single-use sdk_token (see § 6) and hands it to the app; set it immediately before registering.
// The first call for a given userId registers, later calls sign the same user back in.
val creds = myBackend.mintSdkToken()   // your exchange: returns organization_id + sdk_token
SensorBioSDK.sdkCredentials = SB_SDKCredentials(
    organizationId = creds.organizationId,
    sdkToken = creds.sdkToken,
)
when (val outcome = SensorBioSDK.registerUser(userId = myUserId)) {
    is SB_RegisterUserOutcome.Success -> onSignedIn(outcome.session)
    is SB_RegisterUserOutcome.Failed  -> showError(outcome.code)
}

// In a ViewModel
viewModelScope.launch {
    val dashboard = SensorBioSDK.fetchDashboardData(date = Instant.now(), tzOffset = tz, forceRemote = false)
    _state.value = dashboard
}
SensorBioSDK.deviceFullyConfigured.onEach { onDeviceReady() }.launchIn(viewModelScope)
SensorBioSDK.deviceDisconnected.onEach { mac -> onDeviceLost(mac) }.launchIn(viewModelScope)
```

See [`ExampleApp/`](https://github.com/GetSensr-io/mobile_sensorbio_sdk_android_binary/tree/main/ExampleApp)
in the binary repo for a complete reference integration (register → pair → connect → dashboard). It is
rebuilt against the published artifact as part of every release, so it always compiles against the
surface documented here.

---

## 10. Data safety (Google Play)

Google Play's **Data safety** form covers data your app collects through the SDKs it includes. Play
counts data as *collected* when the SDK sends it off the device. That applies whether it goes to your
servers or to Sensor Bio's. This section lists what the SDK sends, so you can fill in the form. Android
has no file like Apple's privacy manifest (the iOS SDK ships a `PrivacyInfo.xcprivacy`). This section
uses the same data categories as that manifest.

Declare the data your own app collects too. This section covers only what the SDK sends.

### 10.1 Where the data goes

The SDK sends user data to Sensor Bio's servers (`grpc.getsensr.io`). Sensor Bio processes it for your
organization and makes it available to you. Play treats a transfer to *"a 'service provider' that
processes it on behalf of the developer"* as not shared. So answer **Shared: No** for everything in
10.2 and 10.3.

There is one exception, the band chip ID (see 10.4). It goes to a server that Sensor Bio doesn't run.

### 10.2 Always collected

You don't call anything to make the SDK send this data. It's what the SDK and the band are for.

| Play data type | What the SDK sends | Collected | Shared | Required or optional | Purposes |
| --- | --- | --- | --- | --- | --- |
| **Health and fitness › Health info** | Biometrics the band measures: heart rate, heart rate variability, respiration rate, skin temperature, stress, sleep (stages, timing, scores), recovery and readiness scores, spot-check, meditation and coherence readings, survey answers, and the band's raw sensor data | Yes | No | Required | App functionality, Analytics, Personalization |
| **Health and fitness › Fitness info** | Activity: steps, calories, workouts and their heart-rate zones, activities the band detects, and goals | Yes | No | Required | App functionality, Analytics, Personalization |
| **Device or other IDs** | The band's MAC address and device ID. They go with the battery and last-sync uploads each time a band syncs. The band's chip ID is sent when it is set up (10.4). | Yes | No | Required | App functionality |

On the purposes:

- **App functionality** covers making the data available to your organization. Play has no "Other"
  purpose, and your organization is the developer here, so that isn't a separate purpose.
- **Analytics** and **Personalization** cover the scores, baselines and trends the SDK and Sensor Bio's
  servers compute from the readings.

### 10.3 Collected only if your app calls it

The SDK sends this data only when your app passes it to one of these calls. Declare a row only if your
app makes the call. Choose required or optional to match your own app: optional if the user can skip
the field.

| Play data type | Sent by | Purposes |
| --- | --- | --- |
| **Personal info › User IDs** | `registerUser(userId = …)`. The `userId` is your own ID for the user, and every integration calls this. | App functionality, Account management |
| **Personal info › Email address** | `registerUser(email = …)` | App functionality, Account management |
| **Personal info › Name** | `updateUserProfile` (`fullName`) | App functionality |
| **Personal info › Other info** | `registerUser` / `updateUserProfile`: date of birth and sex | App functionality |
| **Personal info › Address** | `updateUserProfile` (`location`: city / country) | App functionality |
| **Health and fitness › Health info** | `registerUser` / `updateUserProfile`: height, weight, VO2 max, max heart rate, stride length. This adds to the Health info row in 10.2. | App functionality, Personalization |
| **Photos and videos › Photos** | `uploadUserPhoto` (profile photo) | App functionality |
| **Device or other IDs** | `registerApp(pushToken)` (your app's push token) and `updateUserDeviceInfo` (band MAC). This adds to the Device IDs row in 10.2. | App functionality |

Every integration calls `registerUser`, so in practice you always declare **User IDs**.

### 10.4 Encrypted in transit: answer No

The SDK talks to Sensor Bio's servers over gRPC with TLS (port 443). Firmware images download over
HTTPS. One request is not encrypted:

> **The band chip ID is sent over plain MQTT.** When the SDK sets up a band, it sends the band's chip
> ID to the band's algorithm-license server to get a license key. That server is run by a vendor, not
> Sensor Bio, at `47.106.145.145:1883`, and the request uses plain MQTT over TCP without TLS. The
> request carries only the chip ID. It holds no user ID, account or health data. The vendor uses the
> chip ID only to issue the key, so under Play's service-provider definition this transfer is not
> sharing.

Play asks whether *all* the data your app collects is encrypted in transit. With this SDK, the answer
is **No** for now. Moving this request to TLS is planned. When a release does that, its changelog will
say so, and from that release on you can answer Yes.

### 10.5 Deleting data

**Users can request deletion: Yes**, if your app offers it. `SensorBioSDK.deleteAccount()` asks Sensor
Bio's servers to delete the signed-in user's account and its data. It returns `true` once the server
accepts the request. Then call `clearSession()`, which drops the stored session and the SDK's cached
data from the device. Play's form
also asks for a web link where users can request deletion without the app. That page is yours to
provide.

### 10.6 Health Connect

The SDK doesn't read from or write to Health Connect. It declares no `android.permission.health.*`
permissions, so it adds nothing to your Health Connect declaration. If your app uses Health Connect
itself, you declare that separately.
