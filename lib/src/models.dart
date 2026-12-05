/// Data models shared by the Android and iOS implementations.
library;

/// A watch found while scanning.
class HBandDevice {
  const HBandDevice({required this.deviceId, required this.name, required this.rssi});

  /// Android: the BLE MAC address. iOS: the SDK's `deviceAddress`.
  /// Treat it as an opaque id and pass it back to [HBandSdk.connect].
  final String deviceId;
  final String name;
  final int rssi;

  factory HBandDevice.fromMap(Map<dynamic, dynamic> map) => HBandDevice(
    deviceId: map['deviceId'] as String? ?? '',
    name: map['name'] as String? ?? 'Unknown',
    rssi: (map['rssi'] as num?)?.toInt() ?? -100,
  );

  @override
  bool operator ==(Object other) => other is HBandDevice && other.deviceId == deviceId;

  @override
  int get hashCode => deviceId.hashCode;
}

/// Connection lifecycle of the paired watch.
enum HBandConnectionStatus {
  disconnected,
  connecting,

  /// BLE link is up, the password / protocol sync is running.
  verifying,

  /// Password accepted and synced — the watch is usable.
  ready,
  passwordFailed,
  failed;

  static HBandConnectionStatus parse(String? value) => HBandConnectionStatus.values.firstWhere(
    (e) => e.name == value,
    orElse: () => HBandConnectionStatus.disconnected,
  );
}

class HBandConnectionState {
  const HBandConnectionState({
    required this.status,
    this.deviceId,
    this.name,
    this.message,
    this.guardRunning = false,
  });

  final HBandConnectionStatus status;
  final String? deviceId;
  final String? name;
  final String? message;
  final bool guardRunning;

  bool get isReady => status == HBandConnectionStatus.ready;

  bool get isBusy => status == HBandConnectionStatus.connecting || status == HBandConnectionStatus.verifying;

  static const initial = HBandConnectionState(status: HBandConnectionStatus.disconnected);

  factory HBandConnectionState.fromMap(Map<dynamic, dynamic> map) => HBandConnectionState(
    status: HBandConnectionStatus.parse(map['state'] as String?),
    deviceId: map['deviceId'] as String?,
    name: map['name'] as String?,
    message: map['message'] as String?,
    guardRunning: map['guardRunning'] as bool? ?? false,
  );
}

/// Outcome of [HBandSdk.connect].
class HBandConnectResult {
  const HBandConnectResult({required this.success, required this.status, this.message});

  final bool success;
  final HBandConnectionStatus status;
  final String? message;

  factory HBandConnectResult.fromMap(Map<dynamic, dynamic> map) => HBandConnectResult(
    success: map['success'] as bool? ?? false,
    status: HBandConnectionStatus.parse(map['state'] as String?),
    message: map['message'] as String?,
  );
}

/// The saved (paired) watch. Survives app restarts until [HBandSdk.forgetWatch].
class HBandSession {
  const HBandSession({
    required this.deviceId,
    required this.name,
    this.deviceNumber,
    this.firmware,
    this.firmwareTest,
    this.guardEnabled = true,
    this.callSosDetection = true,
    this.peripheralId,
  });

  final String deviceId;
  final String name;

  /// Device number reported by the watch (used as "SN" in webhook payloads).
  final int? deviceNumber;
  final String? firmware;
  final String? firmwareTest;
  final bool guardEnabled;

  /// Android: outgoing calls through the watch count as SOS ([HBandSdk.setCallSosDetection]).
  final bool callSosDetection;

  /// iOS: CoreBluetooth id of the watch on this phone (null on Android). It
  /// differs per phone, but lets this phone find the watch again while iOS
  /// holds its link (connected for calls) and it does not advertise.
  final String? peripheralId;

  String get serial => (deviceNumber ?? 0) > 0 ? '$deviceNumber' : 'unknown';

  static HBandSession? fromMap(Map<dynamic, dynamic>? map) {
    if (map == null) return null;
    final number = (map['deviceNumber'] as num?)?.toInt();
    return HBandSession(
      deviceId: map['deviceId'] as String? ?? '',
      name: map['name'] as String? ?? '',
      deviceNumber: number != null && number > 0 ? number : null,
      firmware: _nonEmpty(map['firmware']),
      firmwareTest: _nonEmpty(map['firmwareTest']),
      guardEnabled: map['guardEnabled'] as bool? ?? true,
      callSosDetection: map['callSosDetection'] as bool? ?? true,
      peripheralId: _nonEmpty(map['peripheralId']),
    );
  }
}

class HBandBattery {
  const HBandBattery({
    required this.isPercent,
    required this.percent,
    required this.level,
    required this.isLow,
    required this.charging,
  });

  /// When false the watch only reports bars ([level], 0-4).
  final bool isPercent;
  final int percent;
  final int level;
  final bool isLow;
  final bool charging;

  /// Best-effort 0-100 value.
  int get displayPercent => isPercent ? percent : (level.clamp(0, 4) * 25);

  static HBandBattery? fromMap(Map<dynamic, dynamic>? map) {
    if (map == null) return null;
    return HBandBattery(
      isPercent: map['isPercent'] as bool? ?? false,
      percent: (map['percent'] as num?)?.toInt() ?? 0,
      level: (map['level'] as num?)?.toInt() ?? 0,
      isLow: map['isLow'] as bool? ?? false,
      charging: map['charging'] as bool? ?? false,
    );
  }
}

/// Event types produced by the guard.
abstract final class HBandEventType {
  /// SOS press or fall — the tested firmware sends the same frame for both.
  static const emergencyAlarm = 'EMERGENCY_ALARM';
  static const sosPressed = 'SOS_PRESSED';
  static const fallDetected = 'FALL_DETECTED';
  static const sedentary = 'SEDENTARY_REMIND';

  /// Informational log line (connection restored, monitoring started, ...).
  static const status = 'STATUS';
}

/// One entry of the guard's event feed.
class HBandEvent {
  const HBandEvent({
    required this.id,
    required this.type,
    required this.timestamp,
    required this.detail,
    this.webhookStatus,
    this.reportStatus,
    this.acknowledged = true,
    this.data = const {},
  });

  final String id;
  final String type;
  final DateTime timestamp;
  final String detail;
  final String? webhookStatus;

  /// Native emergency report ([HBandSdk.setEmergencyReport], Android): `off`,
  /// `sending`, `sent`, or `failed: <reason>` (`... — retrying` while it retries).
  final String? reportStatus;

  /// The native emergency report delivered this event.
  bool get isReported => reportStatus == 'sent';

  /// The native emergency report is still working on this event.
  bool get isReporting =>
      reportStatus == 'sending' || (reportStatus?.endsWith('retrying') ?? false);

  /// False for emergencies the user has not dismissed yet.
  final bool acknowledged;

  /// Extra payload (detection channel, raw frame, watch info, ...).
  final Map<String, dynamic> data;

  bool get isEmergency =>
      type == HBandEventType.emergencyAlarm ||
      type == HBandEventType.sosPressed ||
      type == HBandEventType.fallDetected;

  bool get isStatus => type == HBandEventType.status;

  bool get isSimulated => data['simulated'] == true;

  String? get detection => data['detection'] as String?;

  factory HBandEvent.fromMap(Map<dynamic, dynamic> map) => HBandEvent(
    id: map['id'] as String? ?? '',
    type: map['type'] as String? ?? HBandEventType.status,
    timestamp: DateTime.fromMillisecondsSinceEpoch((map['timestamp'] as num?)?.toInt() ?? 0),
    detail: map['detail'] as String? ?? '',
    webhookStatus: map['webhookStatus'] as String?,
    reportStatus: map['reportStatus'] as String?,
    acknowledged: map['acknowledged'] as bool? ?? true,
    data: _deepCast(map['data']),
  );
}

/// Texts of the guard notification ([HBandSdk.setGuardNotification]).
///
/// Placeholders: `{{watchName}}`, `{{status}}` (one of the status texts),
/// `{{battery}}` ([battery] or [charging], empty while the battery is unknown or
/// older than 6 h) and, in [battery] / [charging], `{{percent}}`. Empty parts
/// joined with ` · ` are dropped. Null fields keep the default.
class HBandGuardNotificationTexts {
  const HBandGuardNotificationTexts({
    this.title,
    this.text,
    this.battery,
    this.charging,
    this.connected,
    this.connecting,
    this.disconnected,
    this.bluetoothOff,
  });

  /// Default `{{watchName}}`.
  final String? title;

  /// Default `{{status}} · {{battery}}`.
  final String? text;

  /// Default `Battery {{percent}}%`.
  final String? battery;

  /// Default `Charging {{percent}}%`.
  final String? charging;

  final String? connected;
  final String? connecting;
  final String? disconnected;
  final String? bluetoothOff;

  Map<String, Object?> toMap() {
    final statuses = {
      if (connected != null) 'connected': connected,
      if (connecting != null) 'connecting': connecting,
      if (disconnected != null) 'disconnected': disconnected,
      if (bluetoothOff != null) 'bluetoothOff': bluetoothOff,
    };
    return {
      if (title != null) 'title': title,
      if (text != null) 'text': text,
      if (battery != null) 'battery': battery,
      if (charging != null) 'charging': charging,
      if (statuses.isNotEmpty) 'statuses': statuses,
    };
  }
}

/// One HTTP request of [HBandSdk.setEmergencyReport].
///
/// Strings in [url], [query], [headers] and [body] may contain placeholders,
/// filled in for each emergency:
///
/// | placeholder        | value                                                    |
/// |--------------------|----------------------------------------------------------|
/// | `{{lat}}` `{{lng}}` `{{accuracy}}` | phone location ("" when unavailable)   |
/// | `{{locationTime}}` | location time, ISO-8601 UTC (event time without location)|
/// | `{{locationSource}}` | `gps` / `network` (fresh fix), `last` (last known fix, up to 24 h old), "" |
/// | `{{locationAgeSec}}` | age of the location in seconds ("" without location)   |
/// | `{{eventTime}}`    | detection time, ISO-8601 UTC                             |
/// | `{{eventTimeMs}}`  | detection time, ms since epoch                           |
/// | `{{eventId}}` `{{eventType}}` | the guard event                               |
/// | `{{mac}}` `{{watchName}}`     | the saved watch                               |
///
/// The location is a last-known fix under 2 minutes old when there is one; else a
/// fresh GPS or network (Wi-Fi / cell, works indoors) fix, whichever comes first
/// within 5 seconds; else the newest last-known fix of the last 24 hours — send
/// `{{locationTime}}` or `{{locationAgeSec}}` so the receiver can show its age.
/// A background app only gets a location with background location access (or the
/// opt-in location foreground service type); without it the fields are empty.
class HBandEmergencyReportRequest {
  const HBandEmergencyReportRequest({
    required this.url,
    this.method = 'POST',
    this.headers = const {},
    this.query = const {},
    this.body,
  });

  final String url;

  /// `POST`, `GET`, `PUT`, ...; the body is not sent with `GET`.
  final String method;

  /// E.g. `{'Authorization': 'Bearer <token>'}`. JSON content type is the default.
  final Map<String, String> headers;
  final Map<String, String> query;

  /// JSON body (map / list); placeholders in its strings are filled in.
  final Object? body;

  Map<String, Object?> toMap() => {
    'url': url,
    'method': method,
    'headers': headers,
    'query': query,
    if (body != null) 'body': body,
  };
}

/// Result of [HBandSdk.setEmergencyReport] / [HBandSdk.getEmergencyReport].
class HBandEmergencyReportInfo {
  const HBandEmergencyReportInfo({
    required this.supported,
    required this.configured,
    this.backgroundLocation = false,
    this.urls = const [],
  });

  /// Android: the guard service runs with the location type right now, so a report
  /// sent while the app is swiped away can include the location. Needs
  /// `android.permission.FOREGROUND_SERVICE_LOCATION` in the app manifest, location
  /// permission, and the app opened once after the service (re)started.
  final bool backgroundLocation;

  /// False on iOS.
  final bool supported;
  final bool configured;

  /// `METHOD url` of each configured request.
  final List<String> urls;

  factory HBandEmergencyReportInfo.fromMap(Map<dynamic, dynamic>? map) =>
      HBandEmergencyReportInfo(
        supported: map?['supported'] as bool? ?? false,
        configured: map?['configured'] as bool? ?? false,
        backgroundLocation: map?['backgroundLocation'] as bool? ?? false,
        urls: [
          for (final r in (map?['requests'] as List?) ?? const [])
            "${(r as Map)['method']} ${r['url']}",
        ],
      );
}

/// One notification the watch sent, captured on any GATT characteristic.
class HBandCapturedFrame {
  const HBandCapturedFrame({
    required this.time,
    required this.channel,
    required this.service,
    required this.characteristic,
    required this.hex,
  });

  final DateTime time;

  /// `JL` — JieLi (RCSP) channel, AE02; `VP` — the SDK's Veepoo channel
  /// (F0080002); otherwise the characteristic's short id (e.g. `ae42`).
  final String channel;

  /// Service UUID (empty on iOS).
  final String service;
  final String characteristic;

  /// Bytes as upper-case hex separated by commas, e.g. `8F,08,03,...`.
  final String hex;

  bool get isJieLi => channel == 'JL';

  factory HBandCapturedFrame.fromMap(Map<dynamic, dynamic> map) => HBandCapturedFrame(
    time: DateTime.fromMillisecondsSinceEpoch((map['timeMillis'] as num?)?.toInt() ?? 0),
    channel: map['channel'] as String? ?? '',
    service: map['service'] as String? ?? '',
    characteristic: map['characteristic'] as String? ?? '',
    hex: map['hex'] as String? ?? '',
  );
}

class HBandWebhookConfig {
  const HBandWebhookConfig({required this.url, required this.enabled});

  final String url;
  final bool enabled;

  factory HBandWebhookConfig.fromMap(Map<dynamic, dynamic>? map) =>
      HBandWebhookConfig(url: map?['url'] as String? ?? '', enabled: map?['enabled'] as bool? ?? false);
}

class HBandWebhookResult {
  const HBandWebhookResult({required this.success, required this.httpCode, required this.message});

  final bool success;
  final int httpCode;
  final String message;

  factory HBandWebhookResult.fromMap(Map<dynamic, dynamic>? map) => HBandWebhookResult(
    success: map?['success'] as bool? ?? false,
    httpCode: (map?['httpCode'] as num?)?.toInt() ?? -1,
    message: map?['message'] as String? ?? '',
  );
}

class HBandPermissionStatus {
  const HBandPermissionStatus({required this.bluetooth, required this.notification, this.phoneState = true});

  final bool bluetooth;
  final bool notification;

  /// Android: READ_PHONE_STATE for call-based SOS detection. Always true while
  /// that detection is off (see [HBandSdk.setCallSosDetection]).
  final bool phoneState;

  bool get allGranted => bluetooth && notification;

  factory HBandPermissionStatus.fromMap(Map<dynamic, dynamic>? map) => HBandPermissionStatus(
    bluetooth: map?['bluetooth'] as bool? ?? false,
    notification: map?['notification'] as bool? ?? false,
    phoneState: map?['phoneState'] as bool? ?? true,
  );
}

/// Result of [HBandSdk.initialize].
class HBandInitResult {
  const HBandInitResult({required this.platform, this.session, required this.connection});

  final String platform;
  final HBandSession? session;
  final HBandConnectionState connection;

  factory HBandInitResult.fromMap(Map<dynamic, dynamic>? map) => HBandInitResult(
    platform: map?['platform'] as String? ?? '',
    session: HBandSession.fromMap(map?['session'] as Map?),
    connection: map?['connection'] is Map
        ? HBandConnectionState.fromMap(map!['connection'] as Map)
        : HBandConnectionState.initial,
  );
}

String? _nonEmpty(Object? value) {
  final s = value as String?;
  return s == null || s.isEmpty ? null : s;
}

Map<String, dynamic> _deepCast(Object? value) {
  if (value is! Map) return const {};
  return value.map((k, v) => MapEntry(k.toString(), _castValue(v)));
}

Object? _castValue(Object? v) {
  if (v is Map) return _deepCast(v);
  if (v is List) return v.map(_castValue).toList();
  return v;
}
