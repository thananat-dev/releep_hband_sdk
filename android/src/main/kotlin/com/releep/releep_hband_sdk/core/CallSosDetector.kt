package com.releep.releep_hband_sdk.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * SOS detection for watches that send nothing over BLE when SOS is pressed and
 * only dial the SOS contact through call Bluetooth (seen on VANTA, fw 00.91.01).
 *
 * An outgoing call (IDLE → OFFHOOK without RINGING) while the saved watch is
 * connected as the phone's HFP headset is a candidate. Calls dialled on the
 * phone itself are filtered out in two steps:
 *  1. With PROCESS_OUTGOING_CALLS, a number that is not one of the watch's SOS
 *     contacts ([WatchSession.sosNumbers]) is ignored — the watch dials only those.
 *  2. On JieLi watches, the BLE call signal's timing tells who dialled
 *     ([classifyOutgoingCall]) — this settles calls to the SOS number itself.
 * Without either, every outgoing call counts. Tested on VANTA (fw 00.91.01),
 * Android 16. On by default; switch off with [WatchSession.setCallSosDetection].
 *
 * Runs only while the guard is monitoring; all callbacks arrive on the main thread.
 */
object CallSosDetector {

    private const val TAG = "HBandCallSos"

    private var telephony: TelephonyManager? = null
    private var callback: Any? = null // TelephonyCallback (API 31+) or PhoneStateListener
    private var headset: BluetoothHeadset? = null
    private var lastState = TelephonyManager.CALL_STATE_IDLE

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    val isRunning: Boolean get() = callback != null

    fun start(context: Context) {
        if (callback != null) {
            // Already running: pick up PROCESS_OUTGOING_CALLS if it was granted since.
            registerOutgoingNumberReceiver(context.applicationContext)
            return
        }
        val ctx = context.applicationContext
        if (!WatchSession.isCallSosDetection(ctx)) return
        if (!hasPermission(ctx)) {
            Log.w(TAG, "Not started: READ_PHONE_STATE not granted")
            return
        }
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return
        lastState = TelephonyManager.CALL_STATE_IDLE
        try {
            callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) = onCallState(state)
                }
                tm.registerTelephonyCallback(ctx.mainExecutor, cb)
                cb
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) = onCallState(state)
                }
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                listener
            }
            telephony = tm
        } catch (e: Exception) {
            Log.e(TAG, "Call state listener failed: $e")
            callback = null
            return
        }
        openHeadsetProxy(ctx)
        registerOutgoingNumberReceiver(ctx)
        Log.i(TAG, "Call-based SOS detection started")
    }

    // -------------------------------------------------------------------
    // Dialled number (PROCESS_OUTGOING_CALLS) vs the watch's SOS contacts
    // -------------------------------------------------------------------

    /** A number seen this long around OFFHOOK belongs to that call. */
    private const val NUMBER_MAX_AGE_MS = 10_000L

    private var numberReceiver: BroadcastReceiver? = null
    private var lastDialledNumber: String? = null
    private var lastDialledAt = 0L

    private fun registerOutgoingNumberReceiver(context: Context) {
        if (numberReceiver != null) return
        if (context.checkSelfPermission(Manifest.permission.PROCESS_OUTGOING_CALLS) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "Dialled number unavailable: PROCESS_OUTGOING_CALLS not granted")
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                lastDialledNumber = intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)
                lastDialledAt = SystemClock.elapsedRealtime()
                Log.i(TAG, "Outgoing number seen: ${mask(lastDialledNumber)}")
            }
        }
        try {
            @Suppress("DEPRECATION")
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(Intent.ACTION_NEW_OUTGOING_CALL), ContextCompat.RECEIVER_EXPORTED,
            )
            numberReceiver = receiver
        } catch (e: Exception) {
            Log.w(TAG, "Outgoing number receiver failed: $e")
        }
    }

    private fun unregisterOutgoingNumberReceiver() {
        val receiver = numberReceiver ?: return
        try {
            HBandManager.appContext()?.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        numberReceiver = null
    }

    /** Last 9 digits: matches 0812345678, +66812345678 and 66812345678. */
    private fun normalize(number: String): String = number.filter { it.isDigit() }.takeLast(9)

    private fun mask(number: String?): String =
        if (number.isNullOrEmpty()) "?" else "***" + number.filter { it.isDigit() }.takeLast(4)

    /** True / false when the dialled number is known and the SOS list is cached; null otherwise. */
    private fun dialledSosNumber(context: Context, offhookAt: Long): Boolean? {
        val number = lastDialledNumber ?: return null
        if (offhookAt - lastDialledAt !in 0..NUMBER_MAX_AGE_MS) return null
        val sos = WatchSession.sosNumbers(context).map { normalize(it) }.filter { it.isNotEmpty() }
        if (sos.isEmpty()) return null
        return normalize(number) in sos
    }

    fun stop() {
        val tm = telephony
        val cb = callback
        if (tm != null && cb != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb is TelephonyCallback) {
                    tm.unregisterTelephonyCallback(cb)
                } else if (cb is PhoneStateListener) {
                    @Suppress("DEPRECATION")
                    tm.listen(cb, PhoneStateListener.LISTEN_NONE)
                }
            } catch (_: Exception) {
            }
        }
        callback = null
        telephony = null
        unregisterOutgoingNumberReceiver()
        headset?.let { proxy ->
            try {
                (HBandManager.appContext()?.getSystemService(BluetoothManager::class.java))
                    ?.adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
            } catch (_: Exception) {
            }
        }
        headset = null
    }

    private fun openHeadsetProxy(context: Context) {
        if (headset != null) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        try {
            adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (callback == null) {
                        adapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                        return
                    }
                    headset = proxy as? BluetoothHeadset
                }

                override fun onServiceDisconnected(profile: Int) {
                    headset = null
                }
            }, BluetoothProfile.HEADSET)
        } catch (e: SecurityException) {
            Log.w(TAG, "Headset proxy unavailable: $e")
        }
    }

    private fun onCallState(state: Int) {
        val previous = lastState
        lastState = state
        // IDLE → OFFHOOK = outgoing call; incoming calls pass through RINGING.
        if (previous != TelephonyManager.CALL_STATE_IDLE || state != TelephonyManager.CALL_STATE_OFFHOOK) return
        val ctx = HBandManager.appContext() ?: return
        if (!isWatchHeadsetConnected(ctx)) {
            Log.i(TAG, "Outgoing call ignored: watch is not the connected call headset")
            return
        }
        classifyOutgoingCall()
    }

    // -------------------------------------------------------------------
    // Watch-dialled vs phone-dialled (JieLi call-signal timing)
    // -------------------------------------------------------------------

    /**
     * Signal between these two leads before OFFHOOK → the watch dialled.
     * Measured on VANTA (fw 00.91.01) + Android 16: watch-dialled leads were
     * 547–1200 ms; phone-dialled calls ranged from 43 ms before to 853 ms after.
     */
    private const val WATCH_MIN_LEAD_MS = 300L
    private const val WATCH_FIRST_WINDOW_MS = 3000L

    /** After OFFHOOK, wait this long for a late signal (→ the phone dialled). */
    private const val PHONE_FIRST_WAIT_MS = 1500L

    private val main = Handler(Looper.getMainLooper())
    private var pendingDecision: Runnable? = null

    /**
     * On JieLi watches (VANTA) the watch sends a call signal over BLE whenever a
     * call starts ([FrameTap.lastCallSignalAt]). When the watch dials (SOS) it
     * arrives before the phone reports OFFHOOK; when the phone dials, after.
     * Without the JieLi channel every outgoing call counts, as before.
     */
    private fun classifyOutgoingCall() {
        val offhookAt = SystemClock.elapsedRealtime()
        val ctx = HBandManager.appContext() ?: return
        // The watch dials only its SOS contacts: any other number was dialled on the phone.
        when (dialledSosNumber(ctx, offhookAt)) {
            false -> {
                Log.i(TAG, "Outgoing call ignored: ${mask(lastDialledNumber)} is not an SOS contact")
                HBandManager.onNonSosNumberCall()
                return
            }
            true -> Log.i(TAG, "Outgoing call to an SOS contact (${mask(lastDialledNumber)}) — checking who dialled")
            null -> Log.i(TAG, "Dialled number or SOS list unknown — checking who dialled")
        }
        if (!FrameTap.jieLiSubscribed || !HBandManager.isReady()) {
            Log.i(TAG, "Outgoing call → SOS (no JieLi call signal on this watch)")
            HBandManager.onCallSos(JSONObject().put("callOrigin", "unknown"))
            return
        }
        val lead = offhookAt - FrameTap.lastCallSignalAt
        if (lead in WATCH_MIN_LEAD_MS..WATCH_FIRST_WINDOW_MS) {
            Log.i(TAG, "Outgoing call → SOS: watch dialled (signal ${lead}ms before OFFHOOK)")
            HBandManager.onCallSos(JSONObject().put("callOrigin", "watch").put("signalLeadMs", lead))
            return
        }
        if (lead in 0 until WATCH_MIN_LEAD_MS) {
            // Signal and OFFHOOK almost together: the phone dialled.
            Log.i(TAG, "Outgoing call ignored: dialled on the phone (signal ${lead}ms before OFFHOOK)")
            HBandManager.onPhoneDialledCall(-lead)
            return
        }
        // No signal yet: the phone dialled if it arrives shortly after OFFHOOK.
        pendingDecision?.let { main.removeCallbacks(it) }
        FrameTap.onCallSignal = {
            main.post {
                val decision = pendingDecision ?: return@post
                main.removeCallbacks(decision)
                pendingDecision = null
                FrameTap.onCallSignal = null
                val lag = FrameTap.lastCallSignalAt - offhookAt
                Log.i(TAG, "Outgoing call ignored: dialled on the phone (signal ${lag}ms after OFFHOOK)")
                HBandManager.onPhoneDialledCall(lag)
            }
        }
        val decision = Runnable {
            pendingDecision = null
            FrameTap.onCallSignal = null
            Log.i(TAG, "Outgoing call → SOS: no call signal within ${PHONE_FIRST_WAIT_MS}ms (fail-safe)")
            HBandManager.onCallSos(JSONObject().put("callOrigin", "unknown"))
        }
        pendingDecision = decision
        main.postDelayed(decision, PHONE_FIRST_WAIT_MS)
    }

    @SuppressLint("MissingPermission")
    private fun isWatchHeadsetConnected(context: Context): Boolean {
        val proxy = headset ?: return false
        val mac = WatchSession.mac(context)
        val name = WatchSession.name(context)
        return try {
            proxy.connectedDevices.any { device ->
                device.address.equals(mac, ignoreCase = true) ||
                    (name.isNotEmpty() && device.name == name)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot read headset devices: $e")
            false
        }
    }
}
