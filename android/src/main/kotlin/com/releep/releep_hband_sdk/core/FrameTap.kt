package com.releep.releep_hband_sdk.core

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.inuker.bluetooth.library.BluetoothClient
import com.inuker.bluetooth.library.Constants
import com.inuker.bluetooth.library.connect.CharacterChangeCallbackManager
import com.inuker.bluetooth.library.connect.response.BleNotifyResponse
import com.inuker.bluetooth.library.connect.listener.ICharacterChangeCallback
import com.inuker.bluetooth.library.jieli.JLConstants
import java.util.ArrayDeque
import java.util.UUID

/**
 * Captures every notification the watch sends, on every GATT characteristic —
 * including the JieLi (RCSP) channel, which the SDK's ble_change.txt log
 * skips: BleConnectWorker hands JieLi frames to WatchManager / JLOTAManager and
 * logs only the other channels. Used to check what a watch really sends (for
 * example on SOS) when no known frame signature or SDK callback fires.
 *
 * Every frame passes through the SDK's global CharacterChangeCallbackManager,
 * which holds a single callback (BluetoothClientImpl). [install] wraps that
 * callback: the frame is recorded, then the SDK's callback runs as before.
 * Each frame is also written to Logcat under the tag [TAG].
 */
object FrameTap {

    const val TAG = "HBandFrameTap"
    private const val MAX_FRAMES = 500

    data class Frame(
        val timeMillis: Long,
        val channel: String,
        val service: String,
        val characteristic: String,
        val hex: String,
    ) {
        fun toMap(): Map<String, Any> = mapOf(
            "timeMillis" to timeMillis,
            "channel" to channel,
            "service" to service,
            "characteristic" to characteristic,
            "hex" to hex,
        )
    }

    private val frames = ArrayDeque<Frame>()

    private class Wrapper(val inner: ICharacterChangeCallback?) : ICharacterChangeCallback {
        override fun onCharacterChanged(mac: String?, service: UUID?, character: UUID?, value: ByteArray?) {
            try {
                record(service, character, value)
            } catch (t: Throwable) {
                // Never let the observer break the SDK's data path.
            }
            inner?.onCharacterChanged(mac, service, character, value)
        }
    }

    /**
     * Wraps the SDK's callback (idempotent). Call after the SDK is initialised
     * and again on each connect: if the SDK registered a new callback since,
     * the new one is wrapped.
     */
    fun install(): Boolean = try {
        val manager = CharacterChangeCallbackManager.getInstance()
        val field = CharacterChangeCallbackManager::class.java.getDeclaredField("mCallback")
        field.isAccessible = true
        synchronized(manager) {
            val current = field.get(manager) as ICharacterChangeCallback?
            if (current !is Wrapper) {
                if (current == null) Log.w(TAG, "SDK callback not registered yet; frames still captured")
                manager.registerCallback(Wrapper(current))
                Log.i(TAG, "Frame tap installed")
            }
        }
        true
    } catch (t: Throwable) {
        Log.e(TAG, "Frame tap install failed: $t")
        false
    }

    // ===================================================================
    // JieLi call signal (used by CallSosDetector)
    // ===================================================================

    /**
     * JieLi watches (VANTA) send RCSP CMD_SEARCH_DEVICE (0x19) "stop" — frame
     * FE DC BA 80 19 … EF on AE02 — whenever a call starts, whoever dialled.
     * Its timing tells who dialled: when the watch dials (SOS), the frame comes
     * before the phone reports the outgoing call; when the phone dials, after.
     */
    @Volatile var lastCallSignalAt = 0L // SystemClock.elapsedRealtime()
        private set

    /** Called (on the BLE thread) each time the call signal arrives. */
    @Volatile var onCallSignal: (() -> Unit)? = null

    /** AE02 notifications turned on for the current link (reset on each new session). */
    @Volatile var jieLiSubscribed = false
        private set

    private fun isCallSignal(value: ByteArray): Boolean =
        value.size >= 5 &&
            value[0] == 0xFE.toByte() && value[1] == 0xDC.toByte() && value[2] == 0xBA.toByte() &&
            value[4] == 0x19.toByte()

    private fun record(service: UUID?, character: UUID?, value: ByteArray?) {
        if (value == null || value.isEmpty()) return
        if (character == JLConstants.JL_UUID_NOTIFICATION && isCallSignal(value)) {
            lastCallSignalAt = SystemClock.elapsedRealtime()
            onCallSignal?.invoke()
        }
        val channel = when {
            character == JLConstants.JL_UUID_NOTIFICATION -> "JL"
            character?.toString()?.startsWith("f0080002") == true -> "VP"
            // Any other channel: its short id, e.g. "ae42", "f0020002".
            else -> character?.toString()?.substringBefore('-')?.removePrefix("0000") ?: "?"
        }
        val frame = Frame(
            timeMillis = System.currentTimeMillis(),
            channel = channel,
            service = service?.toString() ?: "",
            characteristic = character?.toString() ?: "",
            hex = value.joinToString(",") { "%02X".format(it) },
        )
        synchronized(frames) {
            frames.addLast(frame)
            while (frames.size > MAX_FRAMES) frames.removeFirst()
        }
        Log.d(TAG, "[$channel] ${frame.characteristic} ${frame.hex}")
    }

    private fun uuid16(short: String): UUID = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")

    /**
     * Characteristics the SDK leaves unsubscribed (seen on VANTA): JieLi AE02 /
     * AE41 / AE42, Veepoo's extra F002 / F003 services, and FEE7. The SDK's own
     * channel (F0080002) is already on.
     */
    private val extraChannels: List<Pair<UUID, UUID>> by lazy {
        val f002 = UUID.fromString("f0020001-0451-4000-b000-000000000000")
        val f003 = UUID.fromString("f0030001-0451-4000-b000-000000000000")
        listOf(
            JLConstants.JL_UUID_SERVICE to JLConstants.JL_UUID_NOTIFICATION,
            uuid16("ae40") to uuid16("ae41"),
            uuid16("ae40") to uuid16("ae42"),
            f002 to UUID.fromString("f0020002-0451-4000-b000-000000000000"),
            f002 to UUID.fromString("f0020003-0451-4000-b000-000000000000"),
            f003 to UUID.fromString("f0030002-0451-4000-b000-000000000000"),
            f003 to UUID.fromString("f0030003-0451-4000-b000-000000000000"),
            uuid16("fee7") to uuid16("fec7"),
            uuid16("fee7") to uuid16("fec8"),
            uuid16("fee7") to uuid16("fec9"),
            uuid16("fee7") to uuid16("fea1"),
            uuid16("fee7") to uuid16("fea2"),
        )
    }

    /**
     * Diagnostics: turns on notifications (or indications) for every extra
     * characteristic in [extraChannels] on the connected watch, one at a time.
     * A characteristic that supports neither is skipped. [done] gets how many
     * were turned on.
     */
    fun subscribeAllChannels(context: Context, mac: String, done: (Int) -> Unit) =
        subscribe(context, mac, extraChannels, done)

    /**
     * Turns on AE02 (JieLi) notifications for a new session so the call signal
     * reaches [lastCallSignalAt]. Watches without the JieLi service just fail.
     */
    fun subscribeJieLi(context: Context, mac: String) {
        jieLiSubscribed = false
        subscribe(context, mac, extraChannels.take(1)) { count ->
            jieLiSubscribed = count > 0
            Log.i(TAG, "JieLi call signal ${if (jieLiSubscribed) "on" else "unavailable"}")
        }
    }

    private fun subscribe(context: Context, mac: String, channels: List<Pair<UUID, UUID>>, done: (Int) -> Unit) {
        val client = try {
            BluetoothClient(context.applicationContext)
        } catch (t: Throwable) {
            Log.e(TAG, "Subscribe failed: $t")
            done(0)
            return
        }
        var subscribed = 0
        fun next(index: Int) {
            if (index >= channels.size) {
                install()
                Log.i(TAG, "Subscribed $subscribed/${channels.size} channels")
                done(subscribed)
                return
            }
            val (service, character) = channels[index]
            fun attempt(indicate: Boolean) {
                val response = object : BleNotifyResponse {
                    override fun onNotify(service: UUID?, character: UUID?, value: ByteArray?) = Unit // captured by the tap
                    override fun onResponse(code: Int) {
                        val ok = code == Constants.REQUEST_SUCCESS
                        Log.i(TAG, "${if (indicate) "indicate" else "notify"} $character: code=$code")
                        when {
                            ok -> { subscribed++; next(index + 1) }
                            !indicate -> attempt(true)
                            else -> next(index + 1)
                        }
                    }
                }
                try {
                    if (indicate) client.indicate(mac, service, character, response)
                    else client.notify(mac, service, character, response)
                } catch (t: Throwable) {
                    Log.e(TAG, "Subscribe $character failed: $t")
                    next(index + 1)
                }
            }
            attempt(false)
        }
        next(0)
    }

    /** Last [limit] captured frames, oldest first. */
    fun recent(limit: Int): List<Map<String, Any>> = synchronized(frames) {
        frames.toList().takeLast(limit.coerceAtLeast(0)).map { it.toMap() }
    }

    fun clear() = synchronized(frames) { frames.clear() }
}
