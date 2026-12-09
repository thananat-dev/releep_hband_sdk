import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:releep_hband_sdk/releep_hband_sdk.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('call Bluetooth state parses native maps', () {
    final waiting = HBandCallBluetoothState.fromMap({
      'supported': true,
      'status': 'broadcasting',
      'btOpen': true,
      'link': 'timeout',
    });
    expect(waiting.status, HBandCallBtStatus.broadcasting);
    expect(waiting.canPlaceSosCalls, isFalse);
    expect(waiting.link, 'timeout');

    final connected = HBandCallBluetoothState.fromMap({'supported': true, 'status': 'connected'});
    expect(connected.canPlaceSosCalls, isTrue);

    expect(HBandCallBluetoothState.fromMap(null).status, HBandCallBtStatus.unknown);
  });

  test('contact methods send ids and parse lists', () async {
    const channel = MethodChannel('releep_hband_sdk/method');
    final calls = <MethodCall>[];
    final list = [
      {'id': 3, 'name': 'Mom', 'phone': '0812345678', 'sos': true},
    ];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      calls.add(call);
      return switch (call.method) {
        'getSosCallTimes' => {'times': 2, 'min': 1, 'max': 3},
        'getContactSupport' => {'contacts': true, 'sosContacts': true, 'contactType': 2},
        _ => list,
      };
    });

    final added = await HBandSdk.addContact(name: 'Mom', phone: '0812345678', sos: true);
    expect(calls.last.arguments, {'name': 'Mom', 'phone': '0812345678', 'sos': true});
    expect(added.single.sos, isTrue);
    expect(added.single.id, 3);

    await HBandSdk.setSosContact(added.single, false);
    expect(calls.last.method, 'setSosContact');
    expect(calls.last.arguments, {'id': 3, 'enabled': false});

    await HBandSdk.deleteContact(added.single);
    expect(calls.last.arguments, {'id': 3});

    final times = await HBandSdk.getSosCallTimes();
    expect((times.times, times.min, times.max), (2, 1, 3));

    expect((await HBandSdk.getContactSupport()).sosContacts, isTrue);
  });

  group('moveContact', () {
    const channel = MethodChannel('releep_hband_sdk/method');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final first = HBandContact.fromMap({'id': 42, 'name': 'First', 'phone': '0811111111', 'sos': true});
    final second = HBandContact.fromMap({'id': 7, 'name': 'Second', 'phone': '0822222222', 'sos': true});

    tearDown(() => messenger.setMockMethodCallHandler(channel, null));

    test('uses watch IDs, preserves read-back order and updated IDs', () async {
      messenger.setMockMethodCallHandler(channel, (call) async {
        expect(call.method, 'moveContact');
        expect(call.arguments, {'id': 42, 'toId': 7});
        return [
          {'id': 7, 'name': 'First', 'phone': first.phone, 'sos': true},
          {'id': 42, 'name': 'Second', 'phone': second.phone, 'sos': true},
        ];
      });
      final result = await HBandSdk.moveContact(first, second);
      expect(result.map((c) => c.phone), [first.phone, second.phone]);
      expect(result.map((c) => c.id), [7, 42]);
      expect(result.every((c) => c.sos), isTrue);
    });

    test('does not mask missing contacts or device errors', () async {
      for (final code in ['NOT_FOUND', 'BUSY', 'UNSUPPORTED', 'TIMEOUT', 'FAILED']) {
        messenger.setMockMethodCallHandler(channel, (_) async => throw PlatformException(code: code));
        await expectLater(
          HBandSdk.moveContact(first, second),
          throwsA(isA<PlatformException>().having((e) => e.code, 'code', code)),
        );
      }
    });

    test('same ID still reads native state rather than returning stale input', () async {
      messenger.setMockMethodCallHandler(channel, (call) async {
        expect(call.arguments, {'id': 42, 'toId': 42});
        throw PlatformException(code: 'NOT_FOUND');
      });
      await expectLater(HBandSdk.moveContact(first, first), throwsA(isA<PlatformException>()));
    });

    test('rejects negative IDs before invoking native code', () async {
      var invoked = false;
      messenger.setMockMethodCallHandler(channel, (_) async {
        invoked = true;
        return [];
      });
      final invalid = HBandContact.fromMap({'id': -1});
      await expectLater(HBandSdk.moveContact(invalid, second), throwsArgumentError);
      await expectLater(HBandSdk.moveContact(first, invalid), throwsArgumentError);
      expect(invoked, isFalse);
    });
  });
}
