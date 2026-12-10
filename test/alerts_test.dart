import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:releep_hband_sdk/releep_hband_sdk.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('releep_hband_sdk/method');
  final calls = <MethodCall>[];

  setUp(() {
    calls.clear();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      switch (call.method) {
        case 'getHeartAlarm':
          return {'enabled': true, 'high': 120, 'low': 50};
        case 'setHeartAlarm':
          return Map<String, Object?>.from(call.arguments as Map);
        case 'getLongSeatAlarm':
          return {'enabled': false, 'startMinute': 480, 'endMinute': 1080, 'threshold': 60};
        case 'setLongSeatAlarm':
          return Map<String, Object?>.from(call.arguments as Map);
      }
      return null;
    });
  });

  tearDown(() => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
      .setMockMethodCallHandler(channel, null));

  test('heart alarm reads and writes high / low', () async {
    final read = await HBandSdk.getHeartAlarm();
    expect([read.enabled, read.high, read.low], [true, 120, 50]);

    final saved = await HBandSdk.setHeartAlarm(enabled: false, high: 130, low: 45);
    expect(calls.last.arguments, {'enabled': false, 'high': 130, 'low': 45});
    expect([saved.enabled, saved.high, saved.low], [false, 130, 45]);
  });

  test('heart alarm rejects high not above low', () {
    expect(() => HBandSdk.setHeartAlarm(enabled: true, high: 50, low: 50), throwsArgumentError);
    expect(calls, isEmpty);
  });

  test('sedentary reminder reads and writes the window', () async {
    final read = await HBandSdk.getLongSeatAlarm();
    expect([read.enabled, read.startMinute, read.endMinute, read.threshold], [false, 480, 1080, 60]);

    await HBandSdk.setLongSeatAlarm(enabled: true, startMinute: 540, endMinute: 1020, threshold: 90);
    expect(calls.last.arguments,
        {'enabled': true, 'startMinute': 540, 'endMinute': 1020, 'threshold': 90});
  });

  test('sedentary reminder validates threshold and window', () {
    expect(() => HBandSdk.setLongSeatAlarm(enabled: true, startMinute: 480, endMinute: 1080, threshold: 20),
        throwsArgumentError);
    expect(() => HBandSdk.setLongSeatAlarm(enabled: true, startMinute: 480, endMinute: 520, threshold: 60),
        throwsArgumentError);
    expect(calls, isEmpty);
  });
}
