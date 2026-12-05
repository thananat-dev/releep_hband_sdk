package com.releep.releep_hband_sdk.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.inuker.bluetooth.library.Code
import com.veepoo.protocol.VPOperateManager
import com.veepoo.protocol.listener.base.IBleWriteResponse
import com.veepoo.protocol.listener.data.IAllSetDataListener
import com.veepoo.protocol.listener.data.IAutoMeasureSettingDataListener
import com.veepoo.protocol.listener.data.ICustomSettingDataListener
import com.veepoo.protocol.model.datas.AllSetData
import com.veepoo.protocol.model.datas.AutoMeasureData
import com.veepoo.protocol.model.enums.EAllSetStatus
import com.veepoo.protocol.model.enums.EAllSetType
import com.veepoo.protocol.model.enums.ECustomStatus
import com.veepoo.protocol.model.enums.EFunctionStatus
import com.veepoo.protocol.model.settings.AllSetSetting
import com.veepoo.protocol.model.settings.CustomSetting
import com.veepoo.protocol.model.settings.CustomSettingData
import com.veepoo.protocol.shareprence.VpSpGetUtil

/**
 * Switches stored on the watch itself:
 *
 *  - **Custom setting** (`readCustomSetting` / `changeCustomSetting`): on/off of watch
 *    features, incl. fall detection and the automatic health detections.
 *  - **SpO2 auto detection** (`readSpo2hAutoDetect` / `settingSpo2hAutoDetect`): the watch
 *    measures SpO2 by itself in a time slot (night by default). Exposed as the switch
 *    [SPO2_AUTO] next to the custom-setting switches.
 *  - **Auto measure** (`readAutoMeasureSettingData` / `setAutoMeasureSettingData`):
 *    per health type, whether the watch measures by itself, in which time slot and how often.
 *
 * A newly paired watch gets [AUTO_ON] (fall detection + SOS) turned on once by itself
 * (see [applyDefaults]); what the user changes afterwards is kept. [DEFAULT_ON] and the
 * auto-measure schedule are only turned on when the app asks (`enableDefaultDeviceSettings`).
 *
 * All callbacks are delivered on the main thread.
 */
object DeviceSettings {

    private const val TAG = "HBandSettings"
    private const val OP_TIMEOUT_MS = 15_000L

    // Switch states sent to Dart.
    const val ON = "on"
    const val OFF = "off"
    const val SUPPORTED = "supported" // supported, state not reported
    const val UNSUPPORTED = "unsupported"
    const val UNKNOWN = "unknown"

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var running = false

    /** Last custom setting the watch reported (password sync, read or change). */
    private var lastCustom: CustomSettingData? = null

    /** A settings command owns the SDK (see [HBandManager.isBusy]). */
    fun isRunning(): Boolean = running

    // ===================================================================
    // Switch table: Dart key → CustomSettingData getter / setter
    // ===================================================================

    private class Switch(
        val get: (CustomSettingData) -> EFunctionStatus?,
        val set: (CustomSettingData, EFunctionStatus) -> Unit,
    )

    private val SWITCHES: Map<String, Switch> = linkedMapOf(
        "fallDetection" to Switch({ it.fallDetection }, { d, v -> d.fallDetection = v }),
        "sos" to Switch({ it.getSOS() }, { d, v -> d.setSOS(v) }),
        "autoHeartDetect" to Switch({ it.autoHeartDetect }, { d, v -> d.autoHeartDetect = v }),
        "autoBpDetect" to Switch({ it.autoBpDetect }, { d, v -> d.autoBpDetect = v }),
        "lowSpo2hRemain" to Switch({ it.lowSpo2hRemain }, { d, v -> d.lowSpo2hRemain = v }),
        "autoHrv" to Switch({ it.autoHrv }, { d, v -> d.autoHrv = v }),
        "autoTemperatureDetect" to Switch({ it.autoTemperatureDetect }, { d, v -> d.autoTemperatureDetect = v }),
        "bloodGlucoseDetection" to Switch({ it.bloodGlucoseDetection }, { d, v -> d.bloodGlucoseDetection = v }),
        "stressDetect" to Switch({ it.stressDetect }, { d, v -> d.stressDetect = v }),
        "metDetect" to Switch({ it.getMETDetect() }, { d, v -> d.setMETDetect(v) }),
        "bloodComponentDetect" to Switch({ it.bloodComponentDetect }, { d, v -> d.bloodComponentDetect = v }),
        "ppg" to Switch({ it.ppg }, { d, v -> d.ppg = v }),
        "sportOverRemain" to Switch({ it.sportOverRemain }, { d, v -> d.sportOverRemain = v }),
        "disconnectRemind" to Switch({ it.disconnectRemind }, { d, v -> d.disconnectRemind = v }),
        "ecgAlwaysOpen" to Switch({ it.ecgAlwaysOpen }, { d, v -> d.ecgAlwaysOpen = v }),
        "voiceBpHeart" to Switch({ it.voiceBpHeart }, { d, v -> d.voiceBpHeart = v }),
        "autoIncall" to Switch({ it.autoIncall }, { d, v -> d.autoIncall = v }),
        "findPhoneUi" to Switch({ it.findPhoneUi }, { d, v -> d.findPhoneUi = v }),
        "secondsWatch" to Switch({ it.secondsWatch }, { d, v -> d.secondsWatch = v }),
        "musicControl" to Switch({ it.musicControl }, { d, v -> d.musicControl = v }),
        "longClickLockScreen" to Switch({ it.longClickLockScreen }, { d, v -> d.longClickLockScreen = v }),
        "messageScreenLight" to Switch({ it.messageScreenLight }, { d, v -> d.messageScreenLight = v }),
        "skin" to Switch({ it.skin }, { d, v -> d.skin = v }),
        "metricSystem" to Switch({ it.metricSystem }, { d, v -> d.metricSystem = v }),
    )

    /**
     * SpO2 auto detection. Not part of the custom setting: read / written with its own
     * command (see [readSpo2Auto]). Without it the watch only measures SpO2 on demand.
     */
    const val SPO2_AUTO = "spo2AutoDetect"

    /** Turned on by itself, once per paired watch: emergency detection only. */
    val AUTO_ON: List<String> = listOf("fallDetection", "sos")

    /**
     * Turned on by `enableDefaultDeviceSettings`: emergencies + every automatic health detection.
     * Not included on purpose: auto-answer calls, ECG always on (battery), voice read-out
     * and UI / unit switches.
     */
    val DEFAULT_ON: List<String> = listOf(
        "fallDetection",
        "sos",
        "autoHeartDetect",
        "autoBpDetect",
        "lowSpo2hRemain",
        SPO2_AUTO,
        "autoHrv",
        "autoTemperatureDetect",
        "bloodGlucoseDetection",
        "stressDetect",
        "metDetect",
        "bloodComponentDetect",
        "ppg",
        "sportOverRemain",
        "disconnectRemind",
    )

    val KEYS: Set<String> get() = SWITCHES.keys + SPO2_AUTO

    // ===================================================================
    // Session hooks (called by HBandManager)
    // ===================================================================

    /** The password sync reports the custom setting as its last step. */
    fun onPasswordSyncReport(data: CustomSettingData?) {
        if (data != null && data.status != ECustomStatus.FAIL) lastCustom = data
    }

    fun onSessionReady() {
        defaultAttempts = 0
        main.removeCallbacks(defaultsRunnable)
        // After the SOS-call-count default (5 s) and the first app commands.
        main.postDelayed(defaultsRunnable, DEFAULT_FIRST_DELAY_MS)
    }

    fun reset() {
        lastCustom = null
        defaultAttempts = 0
        main.removeCallbacks(defaultsRunnable)
    }

    // ===================================================================
    // Custom setting (feature switches)
    // ===================================================================

    /** Reads every switch from the watch. Result: see [customToMap]. */
    fun read(context: Context, done: (Map<String, Any?>?, String?) -> Unit) {
        precheck()?.let { return done(null, it) }
        readRaw { data, error ->
            if (data == null) return@readRaw done(null, error)
            val map = customToMap(context, data)
            withSpo2Auto(context, map) { done(it, null) }
        }
    }

    /** Adds the [SPO2_AUTO] state to a [customToMap] result. */
    private fun withSpo2Auto(context: Context, map: Map<String, Any?>, done: (Map<String, Any?>) -> Unit) {
        fun put(state: String) {
            @Suppress("UNCHECKED_CAST")
            val switches = LinkedHashMap(map["switches"] as Map<String, String>)
            switches[SPO2_AUTO] = state
            done(map + ("switches" to switches))
        }
        if (!supportsSpo2Auto(context)) return put(UNSUPPORTED)
        readSpo2Auto { data, _ -> put(spo2AutoState(data)) }
    }

    /**
     * Sets [changes] (key → on) in one write. Switches the watch does not support are skipped
     * and listed under `skipped`; when none of them is supported the result is `UNSUPPORTED`.
     * Unknown keys → `INVALID_ARGUMENT`.
     */
    fun update(context: Context, changes: Map<String, Boolean>, done: (Map<String, Any?>?, String?) -> Unit) {
        val unknown = changes.keys - KEYS
        if (unknown.isNotEmpty() || changes.isEmpty()) return done(null, "INVALID_ARGUMENT")
        precheck()?.let { return done(null, it) }
        val custom = changes - SPO2_AUTO
        updateCustom(context, custom) { map, skipped, error ->
            if (map == null) return@updateCustom done(null, error ?: "FAILED")
            val spo2 = changes[SPO2_AUTO]
            if (spo2 == null) {
                if (skipped.size == changes.size) return@updateCustom done(null, "UNSUPPORTED")
                return@updateCustom done(map + ("skipped" to skipped), null)
            }
            updateSpo2Auto(context, spo2) { data, spo2Error ->
                val allSkipped = skipped.toMutableList()
                if (spo2Error == "UNSUPPORTED") allSkipped += SPO2_AUTO
                if (allSkipped.size == changes.size) return@updateSpo2Auto done(null, "UNSUPPORTED")
                if (spo2Error != null && spo2Error != "UNSUPPORTED" && custom.isEmpty()) {
                    return@updateSpo2Auto done(null, spo2Error)
                }
                @Suppress("UNCHECKED_CAST")
                val switches = LinkedHashMap(map["switches"] as Map<String, String>)
                switches[SPO2_AUTO] = if (spo2Error == "UNSUPPORTED") UNSUPPORTED else spo2AutoState(data)
                val result = map + ("switches" to switches) + ("skipped" to allSkipped)
                done(if (spo2Error != null && spo2Error != "UNSUPPORTED") result + ("failed" to listOf(SPO2_AUTO)) else result, null)
            }
        }
    }

    /**
     * Custom-setting part of [update]. Result: (map, skipped keys, error).
     * Always starts from a fresh read: the write sends every switch, so a stale copy
     * would undo changes made on the watch itself.
     */
    private fun updateCustom(
        context: Context,
        changes: Map<String, Boolean>,
        done: (Map<String, Any?>?, List<String>, String?) -> Unit,
    ) {
        readRaw { current, readError ->
            if (current == null) return@readRaw done(null, emptyList(), readError ?: "FAILED")
            val skipped = mutableListOf<String>()
            var changed = false
            for ((key, on) in changes) {
                val sw = SWITCHES.getValue(key)
                val status = sw.get(current)
                if (!isSupported(status)) {
                    skipped += key
                    continue
                }
                val wanted = if (on) EFunctionStatus.SUPPORT_OPEN else EFunctionStatus.SUPPORT_CLOSE
                if (status != wanted) {
                    sw.set(current, wanted)
                    changed = true
                }
            }
            if (!changed) return@readRaw done(customToMap(context, current), skipped, null)
            writeRaw(current) { written, writeError ->
                if (written == null) return@writeRaw done(null, skipped, writeError ?: "FAILED")
                done(customToMap(context, written), skipped, null)
            }
        }
    }

    private fun isSupported(status: EFunctionStatus?) =
        status == EFunctionStatus.SUPPORT || status == EFunctionStatus.SUPPORT_OPEN ||
            status == EFunctionStatus.SUPPORT_CLOSE

    private fun statusName(status: EFunctionStatus?) = when (status) {
        EFunctionStatus.SUPPORT_OPEN -> ON
        EFunctionStatus.SUPPORT_CLOSE -> OFF
        EFunctionStatus.SUPPORT -> SUPPORTED
        EFunctionStatus.UNSUPPORT -> UNSUPPORTED
        else -> UNKNOWN
    }

    private fun customToMap(context: Context, data: CustomSettingData): Map<String, Any?> {
        val switches = LinkedHashMap<String, String>()
        for ((key, sw) in SWITCHES) {
            switches[key] = statusName(try { sw.get(data) } catch (_: Throwable) { null })
        }
        // Some firmwares report fall detection only through the function package.
        if (switches["fallDetection"] == UNKNOWN && !flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportFallDetection }) {
            switches["fallDetection"] = UNSUPPORTED
        }
        return mapOf(
            "switches" to switches,
            "is24Hour" to (try { data.is24Hour() } catch (_: Throwable) { true }),
            "temperatureUnit" to (try { data.temperatureUnit?.name } catch (_: Throwable) { null }),
        )
    }

    /**
     * The watch can answer a read in several notifications, the first ones holding only
     * part of the switches. Waits [READ_SETTLE_MS] after the last one and keeps the most
     * complete copy, so the switch list does not change from one read to the next.
     */
    private fun readRaw(done: (CustomSettingData?, String?) -> Unit) {
        run(done) { finish ->
            var best: CustomSettingData? = null
            var bestCount = -1
            val settle = Runnable {
                val data = best
                if (data == null) finish(null, "FAILED") else {
                    lastCustom = data
                    finish(data, null)
                }
            }
            val listener = ICustomSettingDataListener { data ->
                main.post {
                    if (data == null || data.status == ECustomStatus.FAIL) {
                        if (best == null) {
                            main.removeCallbacks(settle)
                            finish(null, "FAILED")
                        }
                        return@post
                    }
                    val count = knownCount(data)
                    Log.d(TAG, "custom setting reply: $count/${SWITCHES.size} supported ${supportedKeys(data)}")
                    if (count >= bestCount) {
                        best = data
                        bestCount = count
                    }
                    main.removeCallbacks(settle)
                    main.postDelayed(settle, READ_SETTLE_MS)
                }
            }
            VPOperateManager.getInstance().readCustomSetting(writeResponse(finish), listener)
        }
    }

    private const val READ_SETTLE_MS = 800L

    private fun merged(sent: CustomSettingData, reported: CustomSettingData?): CustomSettingData {
        if (reported == null) return sent
        for (sw in SWITCHES.values) {
            val status = try { sw.get(reported) } catch (_: Throwable) { null }
            if (isSupported(status)) try { sw.set(sent, status!!) } catch (_: Throwable) {}
        }
        return sent
    }

    private fun supportedKeys(data: CustomSettingData): List<String> = SWITCHES.filter { (_, sw) ->
        isSupported(try { sw.get(data) } catch (_: Throwable) { null })
    }.keys.toList()

    /** Switches whose support the reply states (supported or not). */
    private fun knownCount(data: CustomSettingData): Int = SWITCHES.values.count { sw ->
        isSupported(try { sw.get(data) } catch (_: Throwable) { null })
    }

    private fun writeRaw(data: CustomSettingData, done: (CustomSettingData?, String?) -> Unit) {
        run(done) { finish ->
            val listener = ICustomSettingDataListener { reported ->
                if (reported?.status == ECustomStatus.FAIL) {
                    finish(null, "FAILED")
                } else {
                    // The answer can be partial (switches missing or reported as unsupported):
                    // start from what was sent and take only the switches the answer states.
                    val result = merged(sent = data, reported = reported)
                    Log.d(TAG, "custom setting written, supported: ${supportedKeys(result)}")
                    lastCustom = result
                    finish(result, null)
                }
            }
            VPOperateManager.getInstance().changeCustomSetting(writeResponse(finish), listener, CustomSetting(data))
        }
    }

    // ===================================================================
    // SpO2 auto detection (own command, time slot + on/off)
    // ===================================================================

    private fun supportsSpo2Auto(context: Context) =
        flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportSpo2hDetectionSwitch }

    private fun spo2AutoState(data: AllSetData?): String = when {
        data == null -> UNKNOWN
        data.oprateResult == EAllSetStatus.UNSUPPORT -> UNSUPPORTED
        else -> if (data.isOpen == 1) ON else OFF
    }

    private fun readSpo2Auto(done: (AllSetData?, String?) -> Unit) {
        run(done) { finish ->
            val listener = IAllSetDataListener { data ->
                when (data?.oprateResult) {
                    null, EAllSetStatus.READ_FAIL, EAllSetStatus.UNKONW -> finish(null, "FAILED")
                    else -> finish(data, null)
                }
            }
            VPOperateManager.getInstance().readSpo2hAutoDetect(writeResponse(finish), listener)
        }
    }

    /** Turns SpO2 auto detection on / off, keeping the time slot the watch has. */
    private fun updateSpo2Auto(context: Context, on: Boolean, done: (AllSetData?, String?) -> Unit) {
        if (!supportsSpo2Auto(context)) return done(null, "UNSUPPORTED")
        readSpo2Auto { current, readError ->
            if (current == null) return@readSpo2Auto done(null, readError ?: "FAILED")
            if (current.oprateResult == EAllSetStatus.UNSUPPORT) return@readSpo2Auto done(null, "UNSUPPORTED")
            if ((current.isOpen == 1) == on) return@readSpo2Auto done(current, null)
            // The watch reports 00:00–00:00 when no slot was ever set: use the SDK's night slot.
            val noSlot = current.startHour == current.endHour && current.startMinute == current.endMinute
            val setting = AllSetSetting(
                EAllSetType.SPO2H_NIGHT_AUTO_DETECT,
                if (noSlot) 22 else current.startHour, if (noSlot) 0 else current.startMinute,
                if (noSlot) 8 else current.endHour, if (noSlot) 0 else current.endMinute,
                0, if (on) 1 else 0,
            )
            run(done) { finish ->
                val listener = IAllSetDataListener { data ->
                    when (data?.oprateResult) {
                        EAllSetStatus.UNSUPPORT -> finish(null, "UNSUPPORTED")
                        null, EAllSetStatus.OPEN_FAIL, EAllSetStatus.CLOSE_FAIL, EAllSetStatus.SETTING_FAIL,
                        EAllSetStatus.UNKONW -> finish(null, "FAILED")
                        else -> {
                            // Some firmwares do not echo the state: keep what was sent then.
                            if (data.oprateResult == EAllSetStatus.OPEN_SUCCESS) data.isOpen = 1
                            if (data.oprateResult == EAllSetStatus.CLOSE_SUCCESS) data.isOpen = 0
                            if (data.oprateResult == EAllSetStatus.SETTING_SUCCESS) data.isOpen = if (on) 1 else 0
                            finish(data, null)
                        }
                    }
                }
                VPOperateManager.getInstance().settingSpo2hAutoDetect(writeResponse(finish), listener, setting)
            }
        }
    }

    // ===================================================================
    // Auto measure (per health type: on/off, time slot, interval)
    // ===================================================================

    fun readAutoMeasure(context: Context, done: (List<Map<String, Any?>>?, String?) -> Unit) {
        precheck()?.let { return done(null, it) }
        if (!flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportAutoMeasure }) return done(null, "UNSUPPORTED")
        readAutoMeasureRaw { list, error -> done(list?.map { it.toMap() }, error) }
    }

    /**
     * Changes one auto-measure entry ([type] = `EAutoMeasureType` name, e.g. `PULSE_RATE`).
     * Null arguments keep the current value. Times are minutes of the day; the watch
     * clamps them to its supported range and step. Returns the new list.
     */
    fun updateAutoMeasure(
        context: Context,
        type: String,
        enabled: Boolean?,
        startMinute: Int?,
        endMinute: Int?,
        interval: Int?,
        done: (List<Map<String, Any?>>?, String?) -> Unit,
    ) {
        precheck()?.let { return done(null, it) }
        if (!flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportAutoMeasure }) return done(null, "UNSUPPORTED")
        readAutoMeasureRaw { list, readError ->
            if (list == null) return@readAutoMeasureRaw done(null, readError ?: "FAILED")
            val item = list.firstOrNull { it.funType.name == type }
                ?: return@readAutoMeasureRaw done(null, "UNSUPPORTED")
            if (!item.apply(enabled, startMinute, endMinute, interval)) {
                return@readAutoMeasureRaw done(list.map { it.toMap() }, null)
            }
            writeAutoMeasureRaw(item) { error ->
                if (error != null) return@writeAutoMeasureRaw done(null, error)
                done(list.map { it.toMap() }, null)
            }
        }
    }

    /** Returns true when something changed. */
    private fun AutoMeasureData.apply(enabled: Boolean?, start: Int?, end: Int?, interval: Int?): Boolean {
        var changed = false
        if (enabled != null && isSwitchOpen != enabled) {
            isSwitchOpen = enabled
            changed = true
        }
        if (isSlotModify) {
            val low = supportStartMinute
            val high = maxOf(supportEndMinute, low)
            start?.coerceIn(low, high)?.let { if (it != currentStartMinute) { currentStartMinute = it; changed = true } }
            end?.coerceIn(low, high)?.let { if (it != currentEndMinute) { currentEndMinute = it; changed = true } }
        }
        if (isIntervalModify && interval != null) {
            val step = maxOf(stepUnit, 1)
            val rounded = maxOf(step, (interval / step) * step)
            if (rounded != measureInterval) {
                measureInterval = rounded
                changed = true
            }
        }
        return changed
    }

    private fun AutoMeasureData.toMap(): Map<String, Any?> = mapOf(
        "type" to funType.name,
        "enabled" to isSwitchOpen,
        "startMinute" to currentStartMinute,
        "endMinute" to currentEndMinute,
        "interval" to measureInterval,
        "supportStartMinute" to supportStartMinute,
        "supportEndMinute" to supportEndMinute,
        "stepUnit" to stepUnit,
        "slotModifiable" to isSlotModify,
        "intervalModifiable" to isIntervalModify,
    )

    private fun readAutoMeasureRaw(done: (List<AutoMeasureData>?, String?) -> Unit) {
        run(done) { finish ->
            val listener = object : IAutoMeasureSettingDataListener {
                override fun onSettingDataChange(list: List<AutoMeasureData>?) = finish(list ?: emptyList(), null)
                override fun onSettingDataChangeFail() = finish(null, "FAILED")
                override fun onSettingDataChangeSuccess() = Unit
            }
            VPOperateManager.getInstance().readAutoMeasureSettingData(writeResponse(finish), listener)
        }
    }

    private fun writeAutoMeasureRaw(item: AutoMeasureData, done: (String?) -> Unit) {
        run<Unit>({ _, error -> done(error) }) { finish ->
            val listener = object : IAutoMeasureSettingDataListener {
                override fun onSettingDataChange(list: List<AutoMeasureData>?) = Unit
                override fun onSettingDataChangeFail() = finish(null, "FAILED")
                override fun onSettingDataChangeSuccess() = finish(Unit, null)
            }
            VPOperateManager.getInstance().setAutoMeasureSettingData(writeResponse(finish), item, listener)
        }
    }

    // ===================================================================
    // Defaults for a newly paired watch
    // ===================================================================

    private const val DEFAULT_FIRST_DELAY_MS = 8_000L
    private const val DEFAULT_RETRY_MS = 20_000L
    private const val DEFAULT_BUSY_RETRY_MS = 15_000L
    private const val DEFAULT_MAX_ATTEMPTS = 6
    private var defaultAttempts = 0
    private val defaultsRunnable = Runnable { applyDefaults(force = false) { _, _ -> } }

    /**
     * [force] = false: turns on [AUTO_ON] (fall detection + SOS), once per paired watch.
     * [force] = true: turns on [DEFAULT_ON] and every auto-measure switch now
     * (e.g. "turn everything on" in the app).
     * Result: `{"settings": <customToMap>, "autoMeasure": [..]}`.
     */
    fun applyDefaults(force: Boolean, done: (Map<String, Any?>?, String?) -> Unit) {
        val ctx = HBandManager.appContext() ?: return done(null, "NOT_READY")
        val watch = WatchSession.mac(ctx)
        if (!force && (watch.isEmpty() || WatchSession.deviceDefaultsAppliedFor(ctx) == watch)) {
            return done(null, null)
        }
        if (!force) defaultAttempts++
        val keys = if (force) DEFAULT_ON else AUTO_ON
        update(ctx, keys.associateWith { true }) { settings, error ->
            if (settings == null && error != "UNSUPPORTED") {
                if (!force) defaultsFailed(error)
                return@update done(null, error)
            }
            if (!force) {
                // Automatic run: emergency switches only, the health detections are the app's call.
                WatchSession.setDeviceDefaultsAppliedFor(ctx, watch)
                HBandManager.note("Watch fall detection & SOS turned on")
                Log.i(TAG, "auto defaults applied: ${settings?.get("switches")}")
                return@update done(mapOf("settings" to settings, "autoMeasure" to emptyList<Any>()), null)
            }
            enableAllAutoMeasure(ctx) { autoMeasure, autoError ->
                if (autoError != null && autoError != "UNSUPPORTED") {
                    return@enableAllAutoMeasure done(null, autoError)
                }
                Log.i(TAG, "defaults applied: ${settings?.get("switches")} auto=$autoMeasure")
                done(mapOf("settings" to settings, "autoMeasure" to autoMeasure), null)
            }
        }
    }

    private fun defaultsFailed(error: String?) {
        Log.w(TAG, "defaults failed: $error (attempt $defaultAttempts)")
        when (error) {
            // A health sync can own the watch for minutes after connecting: wait for it,
            // without using up the attempts kept for real failures.
            "BUSY" -> {
                defaultAttempts--
                main.postDelayed(defaultsRunnable, DEFAULT_BUSY_RETRY_MS)
            }
            "TIMEOUT", "FAILED", "WRITE_FAILED" ->
                if (defaultAttempts < DEFAULT_MAX_ATTEMPTS) main.postDelayed(defaultsRunnable, DEFAULT_RETRY_MS)
            else -> Unit // NOT_READY → tried again at the next session ready
        }
    }

    /** Opens every auto-measure entry that is off, one write per entry. */
    private fun enableAllAutoMeasure(context: Context, done: (List<Map<String, Any?>>?, String?) -> Unit) {
        if (!flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportAutoMeasure }) return done(null, "UNSUPPORTED")
        precheck()?.let { return done(null, it) }
        readAutoMeasureRaw { list, error ->
            if (list == null) return@readAutoMeasureRaw done(null, error ?: "FAILED")
            val closed = list.filter { !it.isSwitchOpen }
            fun next(index: Int) {
                if (index >= closed.size) return done(list.map { it.toMap() }, null)
                val item = closed[index]
                item.isSwitchOpen = true
                writeAutoMeasureRaw(item) { writeError ->
                    if (writeError != null) {
                        item.isSwitchOpen = false
                        Log.w(TAG, "auto measure ${item.funType} on failed: $writeError")
                    }
                    next(index + 1)
                }
            }
            next(0)
        }
    }

    // ===================================================================
    // Plumbing
    // ===================================================================

    private fun precheck(): String? {
        if (!HBandManager.isReady()) return "NOT_READY"
        if (running || HBandManager.isBusy() || PhoneFeatures.isOpRunning()) return "BUSY"
        return null
    }

    /** Runs one watch command with a timeout; [done] is called once, on the main thread. */
    private fun <T> run(done: (T?, String?) -> Unit, op: (finish: (T?, String?) -> Unit) -> Unit) {
        running = true
        var called = false
        lateinit var timeout: Runnable
        val finish: (T?, String?) -> Unit = { value, error ->
            main.post {
                if (!called) {
                    called = true
                    main.removeCallbacks(timeout)
                    running = false
                    done(value, error)
                }
            }
        }
        timeout = Runnable { finish(null, "TIMEOUT") }
        main.postDelayed(timeout, OP_TIMEOUT_MS)
        try {
            op(finish)
        } catch (e: Throwable) {
            Log.e(TAG, "settings command failed: $e")
            finish(null, "FAILED")
        }
    }

    private fun <T> writeResponse(finish: (T?, String?) -> Unit) =
        IBleWriteResponse { code -> if (code != Code.REQUEST_SUCCESS) finish(null, "WRITE_FAILED") }

    private inline fun flag(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: Throwable) {
        false
    }
}
