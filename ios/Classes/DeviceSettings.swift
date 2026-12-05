import Foundation
import VeepooBleSDK

/// Switches stored on the watch itself (same API as Android's DeviceSettings):
///
///  - **Base function switches** (`veepooSDKSettingBaseFunctionType`): on/off of watch features,
///    incl. fall detection and the automatic health detections. iOS reads / writes one switch
///    per command, so they are run one after the other.
///  - **Auto measure** (`veepooSDKReadAutoMonitSwitchInfo` / `veepooSDKSetAutoMonitSwitchWithModel`):
///    per health type, whether the watch measures by itself, in which time slot and how often.
///
/// A newly paired watch gets [autoOn] (fall detection + SOS) turned on once by itself
/// (see [applyDefaults]); what the user changes afterwards is kept. [defaultOn] and the
/// auto-measure schedule are only turned on when the app asks (`enableDefaultDeviceSettings`).
///
/// All callbacks are delivered on the main thread.
final class DeviceSettings {

    static let shared = DeviceSettings()

    private static let opTimeout: TimeInterval = 15
    private static let switchTimeout: TimeInterval = 6

    private(set) var isRunning = false

    private init() {}

    private var manager: HBandManager { HBandManager.shared }
    private var peripheral: VPPeripheralBaseManage? { manager.ble.peripheralManage }

    // MARK: - Switch table: Dart key → VPSettingBaseFunctionSwitchType raw value

    /// Same keys and order as Android. Raw values from VPPublicDefine.h (VeepooBleSDK 2.2.x).
    static let switches: [(key: String, raw: Int)] = [
        ("fallDetection", 34),          // VPSettingFallDetection
        ("sos", 16),                    // VPSettingSOSRemind
        ("autoHeartDetect", 5),         // VPSettingAutomaticHRTest
        ("autoBpDetect", 6),            // VPSettingAutomaticBPTest
        ("lowSpo2hRemain", 11),         // VPSettingOxygenLowerRemind
        ("spo2AutoDetect", 1000),       // VPSettingAutomaticOxygenTest (SpO2 auto detection, night)
        ("autoHrv", 13),                // VPSettingAutomaticHRVTest
        ("autoTemperatureDetect", 24),  // VPSettingAutomaticTemperatureTest
        ("bloodGlucoseDetection", 27),  // VPSettingAutomaticBloodGlucoseTest
        ("stressDetect", 29),           // VPSettingStress
        ("metDetect", 28),              // VPSettingMet
        ("bloodComponentDetect", 31),   // VPSettingAutomaticBloodCompTest
        ("ppg", 17),                    // VPSettingAutomaticPPGTest (also controls precise sleep)
        ("sportOverRemain", 7),         // VPSettingExercise
        ("disconnectRemind", 15),       // VPSettingDisconnectRemind
        ("ecgAlwaysOpen", 26),          // VPSettingECGNormallyOpen
        ("voiceBpHeart", 8),            // VPSettingVoiceAnnouncements
        ("autoIncall", 14),             // VPSettingAutoAnswer
        ("findPhoneUi", 9),             // VPSettingSearchPhoneInterFace
        ("secondsWatch", 10),           // VPSettingStopwatchInterFace
        ("musicControl", 19),           // VPSettingMusicControl
        ("longClickLockScreen", 22),    // VPSettingLongpressUnlock
        ("messageScreenLight", 23),     // VPSettingMessageScreenLight
        ("skin", 12),                   // VPSettingLedGrade
        ("metricSystem", 3),            // VPSettingMetric
    ]

    private static let rawByKey: [String: Int] = Dictionary(uniqueKeysWithValues: switches.map { ($0.key, $0.raw) })

    /// Turned on by itself, once per paired watch: emergency detection only.
    static let autoOn = ["fallDetection", "sos"]

    /// Turned on by `enableDefaultDeviceSettings`: emergencies + every automatic health detection.
    /// Not included on purpose: auto-answer calls, ECG always on (battery), voice read-out
    /// and UI / unit switches.
    static let defaultOn = [
        "fallDetection", "sos", "autoHeartDetect", "autoBpDetect", "lowSpo2hRemain", "spo2AutoDetect", "autoHrv",
        "autoTemperatureDetect", "bloodGlucoseDetection", "stressDetect", "metDetect",
        "bloodComponentDetect", "ppg", "sportOverRemain", "disconnectRemind",
    ]

    // MARK: - Session hooks (called by HBandManager)

    func onSessionReady() {
        defaultAttempts = 0
        // A reconnect replaces the pending run: retry chains must not pile up.
        defaultsGeneration += 1
        // After the SOS-call-count default (5 s) and the first app commands.
        scheduleDefaults(after: Self.defaultFirstDelay)
    }

    func reset() {
        defaultAttempts = 0
        defaultsGeneration += 1
    }

    // MARK: - Base function switches

    /// Reads [keys] (default: every switch). Result: `{"switches": {key: on|off|unsupported|unknown}}`.
    func read(keys: [String]?, _ done: @escaping ([String: Any]?, String?) -> Void) {
        let wanted = keys?.filter { Self.rawByKey[$0] != nil } ?? Self.switches.map { $0.key }
        if wanted.isEmpty { return done(nil, "INVALID_ARGUMENT") }
        if let error = precheck() { return done(nil, error) }
        let finish = begin(done)
        var states: [String: String] = [:]
        var answered = 0
        func next(_ index: Int) {
            guard index < wanted.count else {
                // Nothing answered at all → the watch is not talking to us.
                if answered == 0 { return finish(nil, "TIMEOUT") }
                return finish(["switches": self.ordered(states)], nil)
            }
            let key = wanted[index]
            runSwitch(key, state: 0) { state in
                if let state = state {
                    answered += 1
                    states[key] = Self.stateName(state)
                } else {
                    states[key] = "unknown"
                }
                next(index + 1)
            }
        }
        next(0)
    }

    /// Sets [changes] (key → on), one command per switch. Switches the watch does not support
    /// are listed under `skipped`; when none is supported the result is `UNSUPPORTED`.
    /// Result: the new state of the keys involved (iOS has no single "read all").
    func update(_ changes: [String: Bool], _ done: @escaping ([String: Any]?, String?) -> Void) {
        if changes.isEmpty || changes.keys.contains(where: { Self.rawByKey[$0] == nil }) {
            return done(nil, "INVALID_ARGUMENT")
        }
        if let error = precheck() { return done(nil, error) }
        let finish = begin(done)
        let keys = Self.switches.map { $0.key }.filter { changes[$0] != nil }
        var states: [String: String] = [:]
        var skipped: [String] = []
        var failed: [String] = []
        func next(_ index: Int) {
            guard index < keys.count else {
                if skipped.count == keys.count { return finish(nil, "UNSUPPORTED") }
                if !failed.isEmpty && failed.count + skipped.count == keys.count {
                    return finish(nil, "FAILED")
                }
                return finish(["switches": self.ordered(states), "skipped": skipped, "failed": failed], nil)
            }
            let key = keys[index]
            runSwitch(key, state: changes[key]! ? 1 : 2) { state in
                switch state {
                case 1?, 2?: states[key] = Self.stateName(state!)
                case 0?: skipped.append(key); states[key] = "unsupported"
                default: failed.append(key); states[key] = "unknown"
                }
                next(index + 1)
            }
        }
        next(0)
    }

    /// One base-function command. `state` 0 = read, 1 = open, 2 = close.
    /// Calls back with the complete state raw value (0 unsupported, 1 on, 2 off, 3 failed, 4 done)
    /// or nil on timeout.
    /// SpO2 auto detection: the watch reports it in the peripheral model, not through
    /// a read command (as in the SDK demo). oxygenType 0 = no SpO2 function.
    private static let spo2AutoRaw = 1000

    private func runSwitch(_ key: String, state: Int, _ done: @escaping (Int?) -> Void) {
        if Self.rawByKey[key] == Self.spo2AutoRaw, let model = manager.ble.peripheralModel {
            if model.oxygenType == 0 { return DispatchQueue.main.async { done(0) } }
            if state == 0 { return DispatchQueue.main.async { done(model.oxygenAutoDetectType == 1 ? 1 : 2) } }
        }
        guard let raw = Self.rawByKey[key],
              let type = VPSettingBaseFunctionSwitchType(rawValue: raw),
              let setting = VPSettingFunctionState(rawValue: state),
              let peripheral = peripheral else { return done(nil) }
        var called = false
        let once: (Int?) -> Void = { value in
            DispatchQueue.main.async {
                guard !called else { return }
                called = true
                done(value)
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.switchTimeout) { once(nil) }
        peripheral.veepooSDKSettingBaseFunctionType(type, settingState: setting) { complete in
            var value = complete.rawValue
            // "Done" without a state after a write → the requested state.
            if value == 4 && state != 0 { value = state }
            if raw == Self.spo2AutoRaw, value == 1 || value == 2 {
                self.manager.ble.peripheralModel?.oxygenAutoDetectType = value == 1 ? 1 : 0
            }
            once(value == 3 ? nil : value)
        }
    }

    private static func stateName(_ raw: Int) -> String {
        switch raw {
        case 1: return "on"
        case 2: return "off"
        case 0: return "unsupported"
        case 4: return "supported"
        default: return "unknown"
        }
    }

    private func ordered(_ states: [String: String]) -> [String: String] {
        // Dictionaries are unordered on the Dart side anyway; keep only known keys.
        states.filter { Self.rawByKey[$0.key] != nil }
    }

    // MARK: - Auto measure

    /// VPAutoMonitTestType raw value → Android `EAutoMeasureType` name (shared Dart contract).
    private static let autoTypeNames = [
        0: "PULSE_RATE", 1: "BLOOD_PRESSURE", 2: "BLOOD_GLUCOSE", 3: "STRESS", 4: "BLOOD_OXYGEN",
        5: "BODY_TEMPERATURE", 6: "LORENZ", 7: "HRV", 8: "BLOOD_COMPOSITION", 9: "FALL_DETECTION",
    ]

    private var autoMeasureSupported: Bool {
        (manager.ble.peripheralModel?.autoMonitSwitchType ?? 0) != 0
    }

    func readAutoMeasure(_ done: @escaping ([[String: Any]]?, String?) -> Void) {
        if let error = precheck() { return done(nil, error) }
        guard autoMeasureSupported else { return done(nil, "UNSUPPORTED") }
        let finish = begin(done)
        readAutoMeasureRaw { list in
            guard let list = list else { return finish(nil, "TIMEOUT") }
            finish(list.map(Self.autoToMap), nil)
        }
    }

    /// Changes one auto-measure entry; nil keeps the current value. Returns the whole schedule.
    func updateAutoMeasure(type: String, enabled: Bool?, startMinute: Int?, endMinute: Int?, interval: Int?,
                           _ done: @escaping ([[String: Any]]?, String?) -> Void) {
        if let error = precheck() { return done(nil, error) }
        guard autoMeasureSupported else { return done(nil, "UNSUPPORTED") }
        let finish = begin(done)
        readAutoMeasureRaw { list in
            guard let list = list else { return finish(nil, "TIMEOUT") }
            guard let item = list.first(where: { Self.autoTypeNames[Int($0.type.rawValue)] == type }) else {
                return finish(nil, "UNSUPPORTED")
            }
            guard Self.apply(item, enabled: enabled, start: startMinute, end: endMinute, interval: interval) else {
                return finish(list.map(Self.autoToMap), nil)
            }
            self.writeAutoMeasureRaw(item) { success in
                success ? finish(list.map(Self.autoToMap), nil) : finish(nil, "FAILED")
            }
        }
    }

    /// Returns true when something changed.
    private static func apply(_ item: VPAutoMonitTestModel, enabled: Bool?, start: Int?, end: Int?, interval: Int?) -> Bool {
        var changed = false
        if let enabled = enabled, item.on != enabled {
            item.on = enabled
            changed = true
        }
        if item.supportRangeTime {
            let low = Int(item.startHourRef) * 60 + Int(item.startMinuteRef)
            let high = max(Int(item.endHourRef) * 60 + Int(item.endMinuteRef), low)
            if let start = start {
                let v = min(max(start, low), high)
                if v != Int(item.startHour) * 60 + Int(item.startMinute) {
                    item.startHour = UInt8(v / 60); item.startMinute = UInt8(v % 60); changed = true
                }
            }
            if let end = end {
                let v = min(max(end, low), high)
                if v != Int(item.endHour) * 60 + Int(item.endMinute) {
                    item.endHour = UInt8(v / 60); item.endMinute = UInt8(v % 60); changed = true
                }
            }
        }
        if let interval = interval, item.minStepValue > 0 {
            let step = Int(item.minStepValue)
            let rounded = max(step, (interval / step) * step)
            if rounded != Int(item.timeInterval) {
                item.timeInterval = UInt16(min(rounded, Int(UInt16.max)))
                changed = true
            }
        }
        return changed
    }

    private static func autoToMap(_ m: VPAutoMonitTestModel) -> [String: Any] {
        [
            "type": autoTypeNames[Int(m.type.rawValue)] ?? "TYPE_\(m.type.rawValue)",
            "enabled": m.on,
            "startMinute": Int(m.startHour) * 60 + Int(m.startMinute),
            "endMinute": Int(m.endHour) * 60 + Int(m.endMinute),
            "interval": Int(m.timeInterval),
            "supportStartMinute": Int(m.startHourRef) * 60 + Int(m.startMinuteRef),
            "supportEndMinute": Int(m.endHourRef) * 60 + Int(m.endMinuteRef),
            "stepUnit": Int(m.minStepValue),
            "slotModifiable": m.supportRangeTime,
            "intervalModifiable": m.minStepValue > 0,
        ]
    }

    private func readAutoMeasureRaw(_ done: @escaping ([VPAutoMonitTestModel]?) -> Void) {
        guard let peripheral = peripheral else { return done(nil) }
        var called = false
        let once: ([VPAutoMonitTestModel]?) -> Void = { value in
            DispatchQueue.main.async {
                guard !called else { return }
                called = true
                done(value)
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.switchTimeout * 2) { once(nil) }
        peripheral.veepooSDKReadAutoMonitSwitchInfo { models in once(models) }
    }

    private func writeAutoMeasureRaw(_ item: VPAutoMonitTestModel, _ done: @escaping (Bool) -> Void) {
        guard let peripheral = peripheral else { return done(false) }
        var called = false
        let once: (Bool) -> Void = { value in
            DispatchQueue.main.async {
                guard !called else { return }
                called = true
                done(value)
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.switchTimeout) { once(false) }
        peripheral.veepooSDKSetAutoMonitSwitch(with: item) { success, _ in once(success) }
    }

    // MARK: - Defaults for a newly paired watch

    private static let defaultFirstDelay: TimeInterval = 8
    private static let defaultRetryDelay: TimeInterval = 20
    private static let defaultBusyRetryDelay: TimeInterval = 15
    private static let defaultMaxAttempts = 6
    private var defaultAttempts = 0
    private var defaultsGeneration = 0

    private func scheduleDefaults(after delay: TimeInterval) {
        let generation = defaultsGeneration
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self = self, generation == self.defaultsGeneration else { return }
            self.applyDefaults(force: false) { _, _ in }
        }
    }

    /// [force] = false: turns on [autoOn] (fall detection + SOS), once per paired watch.
    /// [force] = true: turns on [defaultOn] and every auto-measure entry now.
    /// Result: `{"settings": .., "autoMeasure": [..]}`.
    func applyDefaults(force: Bool, _ done: @escaping ([String: Any]?, String?) -> Void) {
        let watch = HBandSession.scanId ?? ""
        if !force && (watch.isEmpty || HBandSession.deviceDefaultsAppliedFor == watch) { return done(nil, nil) }
        if !force { defaultAttempts += 1 }
        let keys = force ? Self.defaultOn : Self.autoOn
        update(Dictionary(uniqueKeysWithValues: keys.map { ($0, true) })) { [weak self] settings, error in
            guard let self = self else { return }
            if settings == nil && error != "UNSUPPORTED" {
                if !force { self.defaultsFailed(error) }
                return done(nil, error)
            }
            if !force {
                // Automatic run: emergency switches only, the health detections are the app's call.
                HBandSession.deviceDefaultsAppliedFor = watch
                self.manager.note("Watch fall detection & SOS turned on")
                NSLog("HBand settings auto defaults applied: %@", String(describing: settings?["switches"]))
                var result: [String: Any] = ["autoMeasure": [[String: Any]]()]
                if let settings = settings { result["settings"] = settings }
                return done(result, nil)
            }
            self.enableAllAutoMeasure { autoMeasure, autoError in
                if let autoError = autoError, autoError != "UNSUPPORTED" {
                    return done(nil, autoError)
                }
                NSLog("HBand settings defaults applied: %@", String(describing: settings?["switches"]))
                var result: [String: Any] = [:]
                if let settings = settings { result["settings"] = settings }
                result["autoMeasure"] = autoMeasure ?? []
                done(result, nil)
            }
        }
    }

    private func defaultsFailed(_ error: String?) {
        NSLog("HBand settings defaults failed: %@ (attempt %d)", error ?? "nil", defaultAttempts)
        switch error {
        case "BUSY":
            // A health sync can own the watch for minutes after connecting: wait for it,
            // without using up the attempts kept for real failures.
            defaultAttempts -= 1
            scheduleDefaults(after: Self.defaultBusyRetryDelay)
        case "TIMEOUT", "FAILED":
            if defaultAttempts < Self.defaultMaxAttempts { scheduleDefaults(after: Self.defaultRetryDelay) }
        default:
            break // NOT_READY → tried again at the next session ready
        }
    }

    /// Opens every auto-measure entry that is off, one write per entry.
    private func enableAllAutoMeasure(_ done: @escaping ([[String: Any]]?, String?) -> Void) {
        guard autoMeasureSupported else { return done(nil, "UNSUPPORTED") }
        if let error = precheck() { return done(nil, error) }
        let finish = begin(done)
        readAutoMeasureRaw { [weak self] list in
            guard let self = self else { return }
            guard let list = list else { return finish(nil, "TIMEOUT") }
            let closed = list.filter { !$0.on }
            func next(_ index: Int) {
                guard index < closed.count else { return finish(list.map(Self.autoToMap), nil) }
                let item = closed[index]
                item.on = true
                self.writeAutoMeasureRaw(item) { success in
                    if !success {
                        item.on = false
                        NSLog("HBand auto measure %d on failed", Int(item.type.rawValue))
                    }
                    next(index + 1)
                }
            }
            next(0)
        }
    }

    // MARK: - Plumbing

    private func precheck() -> String? {
        guard manager.isReady else { return "NOT_READY" }
        if isRunning || manager.isBusy || PhoneFeatures.shared.isOpRunning { return "BUSY" }
        return nil
    }

    /// Marks a command as running and returns a one-shot completion guarded by a timeout.
    /// Reading every switch takes one command each, so the timeout grows with the work.
    private func begin<T>(_ done: @escaping (T?, String?) -> Void) -> (T?, String?) -> Void {
        isRunning = true
        var called = false
        let finish: (T?, String?) -> Void = { [weak self] value, error in
            DispatchQueue.main.async {
                guard !called else { return }
                called = true
                self?.isRunning = false
                done(value, error)
            }
        }
        let budget = Self.opTimeout + Self.switchTimeout * Double(Self.switches.count)
        DispatchQueue.main.asyncAfter(deadline: .now() + budget) { finish(nil, "TIMEOUT") }
        return finish
    }
}
