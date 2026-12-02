import Foundation
import VeepooBleSDK

/// One-shot commands on the connected watch: restart (data kept), power off and
/// factory reset. All three drop the BLE link; the guard reconnects once the
/// watch is back on. The SDK gives no acknowledgement for them.
///
/// "Find watch" is Android-only: VeepooBleSDK for iOS does not expose the
/// find-device-by-phone command, so it answers `UNSUPPORTED`.
final class DeviceControl {
    static let shared = DeviceControl()

    private var manager: HBandManager { HBandManager.shared }

    func findWatch(_ done: @escaping (String?, String?) -> Void) {
        if let error = precheck() { return done(nil, error) }
        done(nil, "UNSUPPORTED")
    }

    func stopFindWatch(_ done: @escaping (Any?, String?) -> Void) {
        done(nil, nil)
    }

    func restart(_ done: @escaping (Any?, String?) -> Void) {
        system(done) { $0.veepooSDKResetDeviceData() }
    }

    func powerOff(_ done: @escaping (Any?, String?) -> Void) {
        system(done) { $0.veepooSDKPowerOffDevice() }
    }

    func factoryReset(_ done: @escaping (Any?, String?) -> Void) {
        system(done) { $0.veepooSDKClearDeviceData() }
    }

    private func system(_ done: @escaping (Any?, String?) -> Void,
                        _ command: (VPPeripheralManage) -> Void) {
        if let error = precheck() { return done(nil, error) }
        guard let peripheral = manager.ble.peripheralManage else { return done(nil, "NOT_READY") }
        command(peripheral)
        // No acknowledgement: give the write a moment before reporting success.
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { done(nil, nil) }
    }

    private func precheck() -> String? {
        guard manager.isReady else { return "NOT_READY" }
        if manager.isBusy { return "BUSY" }
        return nil
    }
}
