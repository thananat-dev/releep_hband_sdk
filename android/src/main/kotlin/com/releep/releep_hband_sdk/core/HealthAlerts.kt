package com.releep.releep_hband_sdk.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.inuker.bluetooth.library.Code
import com.veepoo.protocol.VPOperateManager
import com.veepoo.protocol.listener.base.IBleWriteResponse
import com.veepoo.protocol.listener.data.IHeartWaringDataListener
import com.veepoo.protocol.listener.data.ILongSeatDataListener
import com.veepoo.protocol.model.datas.HeartWaringData
import com.veepoo.protocol.model.datas.LongSeatData
import com.veepoo.protocol.model.enums.EHeartWaringStatus
import com.veepoo.protocol.model.enums.ELongSeatStatus
import com.veepoo.protocol.model.settings.HeartWaringSetting
import com.veepoo.protocol.model.settings.LongSeatSetting
import com.veepoo.protocol.shareprence.VpSpGetUtil

/**
 * Alerts the watch raises by itself (it vibrates, the phone is not needed):
 *
 *  - **Heart rate alarm**: heart rate above [high] or below [low] bpm.
 *  - **Sedentary reminder**: no movement for `threshold` minutes between the
 *    start and end time of day.
 *
 * Both are read back from the watch after a change. Errors: `NOT_READY`,
 * `BUSY`, `UNSUPPORTED`, `TIMEOUT`, `WRITE_FAILED`, `FAILED`.
 * Callbacks are delivered on the main thread.
 */
object HealthAlerts {

    private const val TAG = "HBandAlerts"
    private const val TIMEOUT_MS = 8_000L

    private val main = Handler(Looper.getMainLooper())

    // ===================================================================
    // Heart rate alarm
    // ===================================================================

    fun readHeartAlarm(context: Context, done: (Map<String, Any?>?, String?) -> Unit) =
        run(done, supported(context) { it.isSupportHeartwaring }) { response, end ->
            VPOperateManager.getInstance().readHeartWarning(response, heartListener(end))
        }

    fun setHeartAlarm(
        context: Context, enabled: Boolean, high: Int, low: Int, done: (Map<String, Any?>?, String?) -> Unit,
    ) = run(done, supported(context) { it.isSupportHeartwaring }) { response, end ->
            VPOperateManager.getInstance().settingHeartWarning(
                response, heartListener(end), HeartWaringSetting(high, low, enabled),
            )
        }

    private fun heartListener(end: (Map<String, Any?>?, String?) -> Unit) =
        IHeartWaringDataListener { data: HeartWaringData? ->
            when (data?.status) {
                EHeartWaringStatus.UNSUPPORT -> end(null, "UNSUPPORTED")
                EHeartWaringStatus.OPEN_FAIL, EHeartWaringStatus.CLOSE_FAIL,
                EHeartWaringStatus.READ_FAIL, null -> end(null, "FAILED")
                else -> end(
                    mapOf("enabled" to data.isOpen, "high" to data.heartHigh, "low" to data.heartLow),
                    null,
                )
            }
        }

    // ===================================================================
    // Sedentary reminder
    // ===================================================================

    fun readLongSeat(context: Context, done: (Map<String, Any?>?, String?) -> Unit) =
        run(done, supported(context) { it.isSupportLongseat }) { response, end ->
            VPOperateManager.getInstance().readLongSeat(response, longSeatListener(end))
        }

    /** Times are minutes of the day; [threshold] is in minutes (the watch takes 30–240). */
    fun setLongSeat(
        context: Context,
        enabled: Boolean,
        startMinute: Int,
        endMinute: Int,
        threshold: Int,
        done: (Map<String, Any?>?, String?) -> Unit,
    ) = run(done, supported(context) { it.isSupportLongseat }) { response, end ->
        val setting = LongSeatSetting(
            startMinute / 60, startMinute % 60, endMinute / 60, endMinute % 60, threshold, enabled,
        )
        VPOperateManager.getInstance().settingLongSeat(response, setting, longSeatListener(end))
    }

    private fun longSeatListener(end: (Map<String, Any?>?, String?) -> Unit) =
        ILongSeatDataListener { data: LongSeatData? ->
            when (data?.status) {
                ELongSeatStatus.UNSUPPORT -> end(null, "UNSUPPORTED")
                ELongSeatStatus.OPEN_FAIL, ELongSeatStatus.CLOSE_FAIL,
                ELongSeatStatus.READ_FAIL, null -> end(null, "FAILED")
                else -> end(
                    mapOf(
                        "enabled" to data.isOpen,
                        "startMinute" to data.startHour * 60 + data.startMinute,
                        "endMinute" to data.endHour * 60 + data.endMinute,
                        "threshold" to data.threshold,
                    ),
                    null,
                )
            }
        }

    // ===================================================================
    // Plumbing
    // ===================================================================

    /**
     * The SDK drops a command for a feature the watch lacks without any answer,
     * so check the watch's function flags first.
     */
    private fun supported(context: Context, flag: (VpSpGetUtil) -> Boolean): Boolean = try {
        flag(VpSpGetUtil.getVpSpVariInstance(context))
    } catch (_: Throwable) {
        false
    }

    private fun run(
        done: (Map<String, Any?>?, String?) -> Unit,
        supported: Boolean,
        command: (IBleWriteResponse, (Map<String, Any?>?, String?) -> Unit) -> Unit,
    ) {
        if (!HBandManager.isReady()) return done(null, "NOT_READY")
        if (!supported) return done(null, "UNSUPPORTED")
        if (HBandManager.isBusy()) return done(null, "BUSY")
        var called = false
        lateinit var timeout: Runnable
        fun end(value: Map<String, Any?>?, error: String?) {
            main.post {
                if (called) return@post
                called = true
                main.removeCallbacks(timeout)
                done(value, error)
            }
        }
        timeout = Runnable { end(null, "TIMEOUT") }
        main.postDelayed(timeout, TIMEOUT_MS)
        try {
            command(IBleWriteResponse { code -> if (code != Code.REQUEST_SUCCESS) end(null, "WRITE_FAILED") }, ::end)
        } catch (e: Throwable) {
            Log.w(TAG, "alert command failed", e)
            end(null, "FAILED")
        }
    }
}
