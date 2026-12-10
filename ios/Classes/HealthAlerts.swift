import Foundation
import VeepooBleSDK

/// Alerts the watch raises by itself (it vibrates, the phone is not needed):
///
///  - Heart rate alarm: heart rate above `high` or below `low` bpm.
///  - Sedentary reminder: no movement for `threshold` minutes between the
///    start and end time of day.
///
/// Both are read back from the watch after a change. Errors: `NOT_READY`,
/// `BUSY`, `TIMEOUT`, `FAILED` (the SDK does not tell "unsupported" apart from
/// a failed read). Callbacks are delivered on the main thread.
final class HealthAlerts {
    static let shared = HealthAlerts()

    private var manager: HBandManager { HBandManager.shared }

    /// settingMode for both SDK calls: 0 off, 1 on, 2 read.
    private static let read: UInt = 2

    // MARK: heart rate alarm

    func readHeartAlarm(_ done: @escaping ([String: Any]?, String?) -> Void) {
        heartAlarm(VPDeviceHeartAlarmModel(), mode: Self.read, done)
    }

    func setHeartAlarm(enabled: Bool, high: Int, low: Int, _ done: @escaping ([String: Any]?, String?) -> Void) {
        guard let model = VPDeviceHeartAlarmModel(heartMaxValue: UInt(high), heartMinValue: UInt(low), openState: enabled) else {
            return done(nil, "FAILED")
        }
        heartAlarm(model, mode: enabled ? 1 : 0, done)
    }

    private func heartAlarm(_ model: VPDeviceHeartAlarmModel, mode: UInt,
                            _ done: @escaping ([String: Any]?, String?) -> Void) {
        run(done) { peripheral, finish in
            peripheral.veepooSDKSettingDeviceHeartAlarm(with: model, settingMode: mode, successResult: { result in
                guard let result = result else { return finish(nil, "FAILED") }
                finish(["enabled": result.isOpen, "high": Int(result.heartMaxValue), "low": Int(result.heartMinValue)], nil)
            }, failureResult: { finish(nil, "FAILED") })
        }
    }

    // MARK: sedentary reminder

    func readLongSeat(_ done: @escaping ([String: Any]?, String?) -> Void) {
        longSeat(VPDeviceLongSeatModel(), mode: Self.read, done)
    }

    /// Times are minutes of the day; `threshold` is in minutes (the watch takes 30–240).
    func setLongSeat(enabled: Bool, startMinute: Int, endMinute: Int, threshold: Int,
                     _ done: @escaping ([String: Any]?, String?) -> Void) {
        guard let model = VPDeviceLongSeatModel(
            longSeatStartHour: UInt(startMinute / 60), longSeatStartMinute: UInt(startMinute % 60),
            longSeatEndHour: UInt(endMinute / 60), longSeatEndMinute: UInt(endMinute % 60),
            longSeatGateValue: UInt(threshold), longSeatState: enabled ? 1 : 0) else {
            return done(nil, "FAILED")
        }
        longSeat(model, mode: enabled ? 1 : 0, done)
    }

    private func longSeat(_ model: VPDeviceLongSeatModel, mode: UInt,
                          _ done: @escaping ([String: Any]?, String?) -> Void) {
        run(done) { peripheral, finish in
            peripheral.veepooSDKSettingDeviceLongSeat(with: model, settingMode: mode, successResult: { result in
                guard let r = result else { return finish(nil, "FAILED") }
                finish([
                    "enabled": r.longSeatState == 1,
                    "startMinute": Int(r.longSeatStartHour) * 60 + Int(r.longSeatStartMinute),
                    "endMinute": Int(r.longSeatEndHour) * 60 + Int(r.longSeatEndMinute),
                    "threshold": Int(r.longSeatGateValue),
                ], nil)
            }, failureResult: { finish(nil, "FAILED") })
        }
    }

    // MARK: plumbing

    private func run(_ done: @escaping ([String: Any]?, String?) -> Void,
                     _ command: (VPPeripheralBaseManage, @escaping ([String: Any]?, String?) -> Void) -> Void) {
        guard manager.isReady else { return done(nil, "NOT_READY") }
        if manager.isBusy { return done(nil, "BUSY") }
        guard let peripheral = manager.ble.peripheralManage else { return done(nil, "NOT_READY") }
        var answered = false
        let finish: ([String: Any]?, String?) -> Void = { value, error in
            DispatchQueue.main.async {
                guard !answered else { return }
                answered = true
                done(value, error)
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 8) { finish(nil, "TIMEOUT") }
        command(peripheral, finish)
    }
}
