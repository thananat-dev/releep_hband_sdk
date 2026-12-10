/// Switches stored on the watch itself (fall detection, automatic health
/// detection, auto-measure schedule).
library;

/// Keys of [HBandDeviceSettings.switches] / [HBandSdk.setDeviceSettings].
abstract final class HBandDeviceSettingKey {
  // Emergency
  static const fallDetection = 'fallDetection';
  static const sos = 'sos';
  static const disconnectRemind = 'disconnectRemind';

  // Automatic health detection
  static const autoHeartDetect = 'autoHeartDetect';
  static const autoBpDetect = 'autoBpDetect';
  static const lowSpo2hRemain = 'lowSpo2hRemain';

  /// SpO2 measured by the watch itself (night slot set on the watch). Without it
  /// SpO2 is only measured on demand, so a health sync returns no SpO2 records.
  static const spo2AutoDetect = 'spo2AutoDetect';
  static const autoHrv = 'autoHrv';
  static const autoTemperatureDetect = 'autoTemperatureDetect';
  static const bloodGlucoseDetection = 'bloodGlucoseDetection';
  static const stressDetect = 'stressDetect';
  static const metDetect = 'metDetect';
  static const bloodComponentDetect = 'bloodComponentDetect';

  /// Precise (scientific) sleep.
  static const ppg = 'ppg';
  static const sportOverRemain = 'sportOverRemain';

  // Other watch features (not turned on by default)
  static const ecgAlwaysOpen = 'ecgAlwaysOpen';
  static const voiceBpHeart = 'voiceBpHeart';
  static const autoIncall = 'autoIncall';
  static const findPhoneUi = 'findPhoneUi';
  static const secondsWatch = 'secondsWatch';
  static const musicControl = 'musicControl';
  static const longClickLockScreen = 'longClickLockScreen';
  static const messageScreenLight = 'messageScreenLight';
  static const skin = 'skin';
  static const metricSystem = 'metricSystem';

  /// Turned on by the plugin itself, once per paired watch: emergency detection only.
  static const autoEnabled = [fallDetection, sos];

  /// Turned on by [HBandSdk.enableDefaultDeviceSettings] (with every auto-measure entry).
  /// Not turned on by itself: the automatic health detections cost battery.
  static const defaults = [
    fallDetection,
    sos,
    autoHeartDetect,
    autoBpDetect,
    lowSpo2hRemain,
    spo2AutoDetect,
    autoHrv,
    autoTemperatureDetect,
    bloodGlucoseDetection,
    stressDetect,
    metDetect,
    bloodComponentDetect,
    ppg,
    sportOverRemain,
    disconnectRemind,
  ];
}

/// State of one watch switch.
enum HBandSwitchState {
  on,
  off,

  /// Supported, but the watch did not report whether it is on.
  supported,
  unsupported,
  unknown;

  bool get isSupported => this == on || this == off || this == supported;
  bool get isOn => this == on;

  static HBandSwitchState parse(Object? value) =>
      HBandSwitchState.values.firstWhere((e) => e.name == value, orElse: () => HBandSwitchState.unknown);
}

/// Result of [HBandSdk.getDeviceSettings] / [HBandSdk.setDeviceSettings].
class HBandDeviceSettings {
  const HBandDeviceSettings({
    required this.switches,
    this.is24Hour = true,
    this.temperatureUnit,
    this.skipped = const [],
  });

  /// Every switch (see [HBandDeviceSettingKey]) → its state.
  final Map<String, HBandSwitchState> switches;
  final bool is24Hour;

  /// `CELSIUS`, `FAHRENHEIT` or `NONE`.
  final String? temperatureUnit;

  /// Keys of the last [HBandSdk.setDeviceSettings] that this watch does not support.
  final List<String> skipped;

  HBandSwitchState operator [](String key) => switches[key] ?? HBandSwitchState.unknown;

  bool isOn(String key) => this[key].isOn;
  bool isSupported(String key) => this[key].isSupported;

  /// Supported keys, in the watch's order.
  List<String> get supportedKeys => [
    for (final e in switches.entries)
      if (e.value.isSupported) e.key,
  ];

  factory HBandDeviceSettings.fromMap(Map<dynamic, dynamic>? map) {
    final raw = map?['switches'] as Map? ?? const {};
    return HBandDeviceSettings(
      switches: {for (final e in raw.entries) e.key.toString(): HBandSwitchState.parse(e.value)},
      is24Hour: map?['is24Hour'] as bool? ?? true,
      temperatureUnit: map?['temperatureUnit'] as String?,
      skipped: (map?['skipped'] as List?)?.cast<String>() ?? const [],
    );
  }
}

/// `type` values of [HBandAutoMeasureSetting].
abstract final class HBandAutoMeasureType {
  static const heartRate = 'PULSE_RATE';
  static const bloodPressure = 'BLOOD_PRESSURE';
  static const bloodGlucose = 'BLOOD_GLUCOSE';
  static const stress = 'STRESS';
  static const spo2 = 'BLOOD_OXYGEN';
  static const bodyTemp = 'BODY_TEMPERATURE';
  static const lorenz = 'LORENZ';
  static const hrv = 'HRV';
  static const bloodComponent = 'BLOOD_COMPOSITION';
}

/// One entry of the watch's automatic measurement schedule.
class HBandAutoMeasureSetting {
  const HBandAutoMeasureSetting({
    required this.type,
    required this.enabled,
    required this.startMinute,
    required this.endMinute,
    required this.interval,
    required this.supportStartMinute,
    required this.supportEndMinute,
    required this.stepUnit,
    required this.slotModifiable,
    required this.intervalModifiable,
  });

  /// See [HBandAutoMeasureType].
  final String type;
  final bool enabled;

  /// Measuring time slot, minutes of the day.
  final int startMinute;
  final int endMinute;

  /// Minutes between two measurements.
  final int interval;

  /// Allowed slot range / interval step.
  final int supportStartMinute;
  final int supportEndMinute;
  final int stepUnit;
  final bool slotModifiable;
  final bool intervalModifiable;

  factory HBandAutoMeasureSetting.fromMap(Map<dynamic, dynamic> map) {
    int i(String key) => (map[key] as num?)?.toInt() ?? 0;
    return HBandAutoMeasureSetting(
      type: map['type'] as String? ?? '',
      enabled: map['enabled'] as bool? ?? false,
      startMinute: i('startMinute'),
      endMinute: i('endMinute'),
      interval: i('interval'),
      supportStartMinute: i('supportStartMinute'),
      supportEndMinute: i('supportEndMinute'),
      stepUnit: i('stepUnit'),
      slotModifiable: map['slotModifiable'] as bool? ?? false,
      intervalModifiable: map['intervalModifiable'] as bool? ?? false,
    );
  }

  static List<HBandAutoMeasureSetting> listFrom(List<dynamic>? list) => [
    for (final item in list ?? const []) HBandAutoMeasureSetting.fromMap(item as Map<dynamic, dynamic>),
  ];
}

/// The watch's heart rate alarm: it vibrates when the heart rate goes above
/// [high] or below [low] (bpm). Needs automatic heart rate measuring on.
class HBandHeartAlarm {
  const HBandHeartAlarm({required this.enabled, required this.high, required this.low});

  final bool enabled;
  final int high;
  final int low;

  factory HBandHeartAlarm.fromMap(Map<dynamic, dynamic> map) => HBandHeartAlarm(
        enabled: map['enabled'] as bool? ?? false,
        high: (map['high'] as num?)?.toInt() ?? 0,
        low: (map['low'] as num?)?.toInt() ?? 0,
      );

  @override
  String toString() => 'HBandHeartAlarm(enabled: $enabled, high: $high, low: $low)';
}

/// The watch's sedentary reminder: it vibrates after [threshold] minutes
/// without moving, between [startMinute] and [endMinute] (minutes of the day).
class HBandLongSeatAlarm {
  const HBandLongSeatAlarm({
    required this.enabled,
    required this.startMinute,
    required this.endMinute,
    required this.threshold,
  });

  /// Range the watch accepts for [threshold], in minutes.
  static const minThreshold = 30;
  static const maxThreshold = 240;

  final bool enabled;
  final int startMinute;
  final int endMinute;
  final int threshold;

  factory HBandLongSeatAlarm.fromMap(Map<dynamic, dynamic> map) {
    int i(String key) => (map[key] as num?)?.toInt() ?? 0;
    return HBandLongSeatAlarm(
      enabled: map['enabled'] as bool? ?? false,
      startMinute: i('startMinute'),
      endMinute: i('endMinute'),
      threshold: i('threshold'),
    );
  }

  @override
  String toString() =>
      'HBandLongSeatAlarm(enabled: $enabled, $startMinute-$endMinute, threshold: $threshold)';
}
