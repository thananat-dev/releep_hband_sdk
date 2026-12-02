import Foundation
import VeepooBleSDK

/// One-shot commands on the connected watch:
///
///  - Find watch: the watch rings / vibrates (`finding`), `found` when the user
///    stops it on the watch.
///  - Restart (data kept), power off and factory reset. All three drop the BLE
///    link; the guard reconnects once the watch is back on. The SDK gives no
///    acknowledgement for them.
final class DeviceControl {
    static let shared = DeviceControl()

    private var manager: HBandManager { HBandManager.shared }
    private var peripheral: VPPeripheralBaseManage? { manager.ble.peripheralManage }

    func findWatch(_ done: @escaping (String?, String?) -> Void) {
        if let error = precheck() { return done(nil, error) }
        guard let peripheral = peripheral else { return done(nil, "NOT_READY") }
        var answered = false
        let finish: (String?, String?) -> Void = { status, error in
            DispatchQueue.main.async {
                guard !answered else { return }
                answered = true
                done(status, error)
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 10) { finish(nil, "TIMEOUT") }
        peripheral.veepooSDK_searchDeviceFuntion(withState: true) { _, state in
            switch state {
            case .enter: finish("finding", nil)
            case .exit: finish("found", nil)
            case .timeout: finish(nil, "NOT_FOUND")
            case .unsupported: finish(nil, "UNSUPPORTED")
            @unknown default: finish(nil, "FAILED")
            }
        }
    }

    func stopFindWatch(_ done: @escaping (Any?, String?) -> Void) {
        guard manager.isReady, let peripheral = peripheral else { return done(nil, nil) }
        var answered = false
        let finish = {
            DispatchQueue.main.async {
                guard !answered else { return }
                answered = true
                done(nil, nil)
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 3) { finish() }
        peripheral.veepooSDK_searchDeviceFuntion(withState: false) { _, _ in finish() }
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
                        _ command: (VPPeripheralBaseManage) -> Void) {
        if let error = precheck() { return done(nil, error) }
        guard let peripheral = peripheral else { return done(nil, "NOT_READY") }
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
