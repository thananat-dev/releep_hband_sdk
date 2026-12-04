## Unreleased

* `getCapturedFrames` / `clearCapturedFrames` (diagnostics, Android + iOS): every notification
  the watch sends, on every characteristic — including the JieLi (RCSP, AE02) channel, which the
  SDK log behind `getRawFrames` skips on Android. Each frame is also logged (Logcat tag
  `HBandFrameTap`, iOS console `[HBandFrameTap]`). iOS captures while the guard is monitoring.
  The example's "Raw BLE frames" page shows them, JieLi rows highlighted.
* Call-based SOS (Android) no longer counts calls dialled on the phone itself:
  * With the optional `PROCESS_OUTGOING_CALLS` permission (asked with the others by
    `requestPermissions`), a call to a number that is not one of the watch's SOS contacts is
    ignored. The SOS numbers are read from the watch once per session and on every contact read.
  * On JieLi watches (VANTA) the plugin turns on the JieLi BLE channel (AE02); the watch's
    call signal there arrives before the phone reports a watch-dialled call (≥ 300 ms) and
    around / after a phone-dialled one. This settles calls to the SOS number itself.
  * Tested on VANTA fw 00.91.01 + Android 16 (Realme): 10/10 calls classified correctly.
* `debugSubscribeAllChannels` (diagnostics, Android): listens on every extra notify
  characteristic so `getCapturedFrames` shows all the watch sends.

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
