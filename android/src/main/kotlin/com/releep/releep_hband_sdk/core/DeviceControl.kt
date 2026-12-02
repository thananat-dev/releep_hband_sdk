package com.releep.releep_hband_sdk.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.inuker.bluetooth.library.Code
import com.veepoo.protocol.VPOperateManager
import com.veepoo.protocol.listener.base.IBleWriteResponse
import com.veepoo.protocol.listener.data.IFindDevicelistener
import com.veepoo.protocol.listener.data.IResponseListener
import com.veepoo.protocol.shareprence.VpSpGetUtil

/**
 * One-shot commands on the connected watch:
 *
 *  - **Find watch**: the watch vibrates / rings so the user can find it.
 *  - **Restart** (data kept), **power off**, **factory reset** (data cleared,
 *    the watch powers off). All three drop the BLE link; the guard reconnects
 *    once the watch is back on.
 *
 * Callbacks are delivered on the main thread.
 */
object DeviceControl {

    private const val TAG = "HBandControl"
    private const val FIND_TIMEOUT_MS = 10_000L

    /** The watch drops the link right away, often before it acknowledges the write. */
    private const val SYSTEM_ACK_MS = 4_000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var finding = false

    // ===================================================================
    // Find watch
    // ===================================================================

    /**
     * Starts the watch's "find me" alert. [done] gets `finding` (alert running),
     * `found` (the watch confirmed it) or an error: `NOT_READY`, `BUSY`,
     * `UNSUPPORTED`, `NOT_FOUND`, `TIMEOUT`, `WRITE_FAILED`.
     */
    fun findWatch(context: Context, done: (String?, String?) -> Unit) {
        precheck()?.let { return done(null, it) }
        val sp = VpSpGetUtil.getVpSpVariInstance(context)
        val supported = flag { sp.isSupportFindDeviceByPhone }
        if (!supported) return done(null, "UNSUPPORTED")

        finding = true
        val finish = once<String?> { status, error ->
            if (error != null) finding = false
            done(status, error)
        }
        val timeout = Runnable { finish(null, "TIMEOUT") }
        main.postDelayed(timeout, FIND_TIMEOUT_MS)
        fun end(status: String?, error: String?) {
            main.post {
                main.removeCallbacks(timeout)
                finish(status, error)
            }
        }

        try {
            VPOperateManager.getInstance().startFindDeviceByPhone(
                IBleWriteResponse { code ->
                    if (code != Code.REQUEST_SUCCESS) end(null, "WRITE_FAILED")
                },
                object : IFindDevicelistener {
                    override fun findingDevice() = end("finding", null)
                    override fun findedDevice() = end("found", null)
                    override fun unFindDevice() = end(null, "NOT_FOUND")
                    override fun unSupportFindDeviceByPhone() = end(null, "UNSUPPORTED")
                },
            )
        } catch (e: Throwable) {
            Log.w(TAG, "findWatch failed", e)
            end(null, "FAILED")
        }
    }

    /** Stops the "find me" alert (no-op when none is running). */
    fun stopFindWatch(done: (Any?, String?) -> Unit) {
        if (!HBandManager.isReady()) {
            finding = false
            return done(null, null)
        }
        val finish = once<Any?> { _, error ->
            finding = false
            done(null, error)
        }
        val timeout = Runnable { finish(null, null) }
        main.postDelayed(timeout, 3_000L)
        try {
            VPOperateManager.getInstance().stopFindDeviceByPhone(
                IBleWriteResponse { _ ->
                    main.post {
                        main.removeCallbacks(timeout)
                        finish(null, null)
                    }
                },
                object : IFindDevicelistener {
                    override fun findingDevice() {}
                    override fun findedDevice() {}
                    override fun unFindDevice() {}
                    override fun unSupportFindDeviceByPhone() {}
                },
            )
        } catch (e: Throwable) {
            Log.w(TAG, "stopFindWatch failed", e)
            main.removeCallbacks(timeout)
            finish(null, null)
        }
    }

    // ===================================================================
    // Restart / power off / factory reset
    // ===================================================================

    /** Restarts the watch; its data is kept. */
    fun restart(done: (Any?, String?) -> Unit) =
        system(done) { response -> VPOperateManager.getInstance().resetDeviceData(response) }

    fun powerOff(done: (Any?, String?) -> Unit) = system(done) { response ->
        VPOperateManager.getInstance().powerOffDevice(response, IResponseListener { })
    }

    /** Clears every record and setting on the watch, which then powers off. */
    fun factoryReset(done: (Any?, String?) -> Unit) =
        system(done) { response -> VPOperateManager.getInstance().clearDeviceData(response) }

    private fun system(done: (Any?, String?) -> Unit, command: (IBleWriteResponse) -> Unit) {
        precheck()?.let { return done(null, it) }
        val finish = once<Any?> { _, error -> done(null, error) }
        // No answer usually means the watch already went down: that is success.
        val ack = Runnable { finish(null, null) }
        main.postDelayed(ack, SYSTEM_ACK_MS)
        try {
            command(IBleWriteResponse { code ->
                main.post {
                    main.removeCallbacks(ack)
                    finish(null, if (code == Code.REQUEST_SUCCESS) null else "WRITE_FAILED")
                }
            })
        } catch (e: Throwable) {
            Log.w(TAG, "system command failed", e)
            main.removeCallbacks(ack)
            finish(null, "FAILED")
        }
    }

    // ===================================================================
    // Plumbing
    // ===================================================================

    private fun precheck(): String? {
        if (!HBandManager.isReady()) return "NOT_READY"
        if (HBandManager.isBusy()) return "BUSY"
        return null
    }

    private fun <T> once(done: (T, String?) -> Unit): (T, String?) -> Unit {
        var called = false
        return { value, error ->
            if (!called) {
                called = true
                done(value, error)
            }
        }
    }

    private inline fun flag(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: Throwable) {
        false
    }
}
