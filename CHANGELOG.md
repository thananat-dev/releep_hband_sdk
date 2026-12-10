## 0.0.12

* Heart rate alarm (Android + iOS): `getHeartAlarm` / `setHeartAlarm(enabled, high, low)` —
  the watch vibrates when the heart rate goes above / below the limits.
* Sedentary reminder (Android + iOS): `getLongSeatAlarm` / `setLongSeatAlarm(enabled,
  startMinute, endMinute, threshold)`.
* Android answers `UNSUPPORTED` right away for a watch without the feature (the SDK
  dropped the command silently, so the call used to time out).

## 0.0.11

* Add `moveContact(contact, target)` on Android and iOS to explicitly reorder watch contacts. Adding or marking SOS contacts alone does not enforce form order.

## 0.0.10

* Several Flutter engines at once (Android + iOS): every attached engine gets the connection,
  scan, guard-event and call-Bluetooth callbacks. Before, the last engine to attach took them
  over — a background isolate (e.g. WorkManager / BGAppRefresh syncing health data) left the
  app without connection and SOS events once it finished.
* iOS podspec version follows the package version (it still said 0.0.8).

## 0.0.9

* iOS: `HBandSession.peripheralId` — the watch's CoreBluetooth id on this phone. Save it to find
  the watch again while iOS holds its link (e.g. connected for calls) and it does not advertise.
* iOS: `startScan(watchId: <MAC>)` also offers the watch iOS holds when neither the peripheral id
  nor the name matches, as long as it is the only Veepoo watch linked — e.g. after a logout (the
  saved session is gone) or for a watch registered from another phone. `connectById` checks its
  MAC once the password is verified and fails with "Another watch (...) is linked to this phone"
  when it is not the watch asked for.

## 0.0.8

* `getCapturedFrames` / `clearCapturedFrames` (diagnostics, Android + iOS): every notification
  the watch sends, on every characteristic — including the JieLi (RCSP, AE02) channel, which the
  SDK log behind `getRawFrames` skips on Android. Each frame is also logged (Logcat tag
  `HBandFrameTap`, iOS console `[HBandFrameTap]`). iOS captures while the guard is monitoring.
  The example's "Raw BLE frames" page shows them, JieLi rows highlighted.
* Call-based SOS (Android) no longer counts calls dialled on the phone itself:
  * When the app declares and grants `PROCESS_OUTGOING_CALLS` (not declared by the plugin:
    it is a Play-restricted call-log permission), a call to a number that is not one of the
    watch's SOS contacts is ignored. The SOS numbers are read from the watch once per session
    and on every contact read.
  * On JieLi watches (VANTA) the plugin turns on the JieLi BLE channel (AE02); the watch's
    call signal there arrives before the phone reports a watch-dialled call (≥ 300 ms) and
    around / after a phone-dialled one. This settles calls to the SOS number itself.
  * Tested on VANTA fw 00.91.01 + Android 16 (Realme): 10/10 calls classified correctly.
* `debugSubscribeAllChannels` (diagnostics, Android): listens on every extra notify
  characteristic so `getCapturedFrames` shows all the watch sends.

## 0.0.7

* SpO2 auto detection switch `HBandDeviceSettingKey.spo2AutoDetect` (Android + iOS). It is the
  watch's own SpO2 measurement (night slot); without it SpO2 is only measured on demand and a
  health sync returns no SpO2 records. Android: `readSpo2hAutoDetect` / `settingSpo2hAutoDetect`
  (keeps the slot on the watch, 22:00–08:00 when none is set). iOS: base function switch 1000
  (`VPSettingAutomaticOxygenTest`). Part of `HBandDeviceSettingKey.defaults`, so
  `enableDefaultDeviceSettings` turns it on.
* Android health sync: SpO2 is now read on watches whose daily data does not carry it (origin
  protocol < 3, `readSpo2hOriginBySetting`), and the auto-measured SpO2 kept in the 5-minute
  data (`OriginData3.oxygens`) is returned too.
* iOS `startScan(watchPeripheralId:)`: finds a watch whose link iOS holds (connected for
  calls, not advertising) by its CoreBluetooth id when no saved session identifies it, e.g.
  after `forgetWatch` or logging in on a phone that registered the watch before. Before, only an
  exact match of its Bluetooth name worked there.
* iOS: a watch whose link iOS holds is now matched by its peripheral id first and then by its
  Bluetooth name, also when a saved session has a peripheral id that no longer matches.

## 0.0.6

* Native emergency report (Android): `setEmergencyReport` stores one or more HTTP requests
  (URL, method, headers, query, JSON body with `{{placeholders}}`). When the guard detects
  SOS / a fall they are sent natively, in order, also while the app is swiped away. Retried
  with back-off (10 s – 2 min); unfinished reports resume after a restart (30 min).
  `HBandEvent.reportStatus` / `isReported` / `isReporting` let the app skip its own send.
  `getEmergencyReport` shows the configuration without headers or body. iOS: not supported.
* Emergency location: a last-known fix under 2 min old is used at once; else GPS and network
  (Wi-Fi / cell, works indoors) are asked together and the first fix within 5 s wins; else the
  newest last-known fix of the last 24 h. New placeholders `{{locationSource}}` (gps / network
  / last) and `{{locationAgeSec}}`.
* Guard service location type (Android, opt-in): when the app declares
  `FOREGROUND_SERVICE_LOCATION` and has location permission, the guard service also runs with
  the `location` type so a swiped-away app can still read the location. Started from the
  background (Android 14+), it falls back to `connectedDevice` and is upgraded when the app
  is opened.
* Guard notification (Android) shows the watch name, connection status and watch battery.
  `setGuardNotification` sets its texts (translations, `{{watchName}}`, `{{status}}`,
  `{{battery}}`, `{{percent}}`). The battery is read every 30 min while connected.
* Android: manual body temperature measurement no longer fails with "Watch is busy" on watches
  that report `deviceState` 7 while measuring (e.g. VIGOR) — a watch that sends progress or a
  value is treated as measuring, as on iOS.

## 0.0.5

* `findWatch` / `stopFindWatch` (Android + iOS).
* `restartWatch`, `powerOffWatch`, `factoryResetWatch` (Android + iOS).
* Android: watch switches no longer vary between reads — the read waits for every reply
  packet, and a write keeps every switch it sent when the watch answers with a partial copy.
* Android: contact SOS on/off is applied; a "same CRC" contact read returns the last list
  instead of an empty one.
* Android: the daily (5-minute) health read is no longer cut off while day data is still
  arriving (data callbacks count as activity, 60 s idle limit).
* Android: when pairing call Bluetooth gets no answer (watch still tied to a previous phone),
  the watch's call Bluetooth is switched off and on, then paired again.
* Android: a phone bond with the watch that lists no call/audio profiles (e.g. made over BLE
  only) is removed before pairing call Bluetooth again — Android refuses every connect on it.
* Android: call Bluetooth auto-pair waits 8 s after the BLE session is ready (a bonded watch
  reconnects by itself), ignores reports from a dropped link, and no longer stays blocked on a
  connect that never reported back (45 s).
* `forgetWatch` also disconnects call Bluetooth and removes the phone's Classic bond (Android).
* Phone Bluetooth off/on (Android + iOS): the session is marked disconnected while Bluetooth is
  off and restored automatically 2 s after it is back on. Android: a restore that stalls is
  dropped and retried after 30 s instead of blocking the watchdog.

## 0.0.4

* Switches stored on the watch (Android + iOS). `getDeviceSettings` / `setDeviceSettings` /
  `setDeviceSetting` / `setFallDetection` read and write the watch's custom setting (fall
  detection, SOS, automatic heart rate / blood pressure / HRV / temperature / blood glucose /
  stress / MET / blood component detection, low SpO2 alert, precise sleep, ...).
  `getAutoMeasureSettings` / `setAutoMeasureSetting` read and change the automatic measurement
  schedule (on/off, time slot, interval).
* Fall detection and SOS (`HBandDeviceSettingKey.autoEnabled`) are turned on once per paired
  watch, shortly after the first connection (retried when the watch is busy); later changes are
  kept. Watches paired before this version get them too, at their next connection.
  `enableDefaultDeviceSettings` turns on `HBandDeviceSettingKey.defaults` (automatic health
  detections) and every auto-measure entry on demand; the plugin never does this by itself.
* iOS sets one switch per command (`veepooSDKSettingBaseFunctionType`): `getDeviceSettings(keys:)`
  reads only the given keys there, and the auto-measure schedule uses
  `veepooSDKReadAutoMonitSwitchInfo` / `veepooSDKSetAutoMonitSwitchWithModel`.

## 0.0.3

* Body temperature measurement (Android + iOS): when the watch is busy, stops the pending test
  before retrying, up to 5 times 3 s apart. iOS no longer treats `enable == false` as busy while
  the watch reports progress or a value, and finishes with the last value when the watch closes
  the test.
* iOS connect: a connect to the watch already paired that stalls after JieLi auth is dropped and
  retried automatically (15 s per attempt, 2 retries); a stalled silent auto-reconnect is retried
  by the watchdog instead of blocking it until the app is relaunched.

## 0.0.2

* Sleep: precise sleep segments linked by `lastType` / `nextType` (iOS) or `laster` / `next`
  (Android) are joined into one record per night (start of the first segment, end of the last,
  durations for the whole night, scores of the last segment, new `segments` field).
  `awakeShort` = `getUpDuration`, `rem` = REM minutes of the curve.
* Sleep: `sleep_line` is one digit per minute on both platforms; corrupt segments (longer than
  24 h or in the future) are skipped.
* Body temperature measurement (Android + iOS): retries up to 3 times when the watch is busy and
  keeps `base_temp` from earlier callbacks.
* History sync: a step is given up after 30 s without progress instead of its full timeout.
* RR interval only reads blocks not read before. New `HBandSdk.confirmHealthUpload()`: call it
  after the sync's records reached the backend; until then the same blocks are read again.

## 0.0.1

* On-demand measurement: added `hrv`, `respiratory`, `bloodcomponent`, `bodycomposition`, `gsr`,
  `met`, `emotion`, `checkup` (Android + iOS), one `HBandSdk.measureXxx()` call per value,
  `HBandCapabilities.measurements` / `canMeasure`, `HBandMeasureResult.records` /
  `toInsertRequests`, `HBandMeasureUpdate.leadOff`.
* SOS call count defaults to 1: set once per paired watch after its first session (Android + iOS);
  a count changed later with `setSosCallTimes` is kept, forget + re-pair applies it again.
* `setEmergencyNotification(bool)` (Android + iOS): turns off the plugin's own "Emergency from
  watch" notification for apps that show their own SOS alert. Saved, kept across `forgetWatch`,
  on by default; detection, events, the saved feed and the webhook are unchanged.
* iOS: a watch whose link iOS already holds (connected for calls) no longer advertises; scans now
  also report it from the system. `startScan` takes optional `watchId` / `watchName` to find it
  when no saved session identifies it.
* iOS: the session id and `getImei()` are always the watch MAC (as on Android), never the
  CoreBluetooth UUID. A watch found through the system link is listed by its UUID until it is
  connected; its MAC is then read from the chip and saved.

## 0.0.1

* TODO: Describe initial release.
