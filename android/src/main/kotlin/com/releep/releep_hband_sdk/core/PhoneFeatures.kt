package com.releep.releep_hband_sdk.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.util.Log
import com.inuker.bluetooth.library.Code
import com.veepoo.protocol.VPOperateManager
import com.veepoo.protocol.listener.base.IBleWriteResponse
import com.veepoo.protocol.listener.data.IContactOptListener
import com.veepoo.protocol.listener.data.IDeviceBTConnectionListener
import com.veepoo.protocol.listener.data.IDeviceBTInfoListener
import com.veepoo.protocol.listener.data.ISOSCallTimesListener
import com.veepoo.protocol.model.datas.BTInfo
import com.veepoo.protocol.model.datas.Contact
import com.veepoo.protocol.model.enums.EContactOpt
import com.veepoo.protocol.shareprence.VpSpGetUtil

/**
 * Watch ↔ phone call features:
 *
 *  - Contacts on the watch, incl. SOS (emergency) contacts and the SOS call count.
 *    When SOS is pressed the watch itself dials its SOS contacts.
 *  - Call Bluetooth ("BT", Bluetooth Classic / HFP). The watch places that call through
 *    the phone over this link, so it must be paired and connected — BLE alone is not enough.
 *
 * All callbacks are delivered on the main thread.
 */
object PhoneFeatures {

    private const val TAG = "HBandPhone"
    private const val OP_TIMEOUT_MS = 15_000L
    private const val AUTO_PAIR_INTERVAL_MS = 30_000L
    private const val AUTO_PAIR_MAX_ATTEMPTS = 3
    private const val CONNECTING_STALE_MS = 45_000L
    private const val AUTO_PAIR_SETTLE_MS = 8_000L

    private val main = Handler(Looper.getMainLooper())

    /** Receive every call-Bluetooth state change (see [btStateMap]) — one per Flutter engine. */
    private val btListeners = java.util.concurrent.CopyOnWriteArrayList<(Map<String, Any?>) -> Unit>()

    fun addBtListener(l: (Map<String, Any?>) -> Unit) {
        btListeners.addIfAbsent(l)
    }

    fun removeBtListener(l: (Map<String, Any?>) -> Unit) {
        btListeners.remove(l)
    }

    private val btListener: ((Map<String, Any?>) -> Unit)?
        get() = if (btListeners.isEmpty()) null else { state -> btListeners.forEach { it(state) } }

    private var btSupported: Boolean? = null
    private var lastBtInfo: BTInfo? = null
    private var btLink: String? = null // connecting · connected · disconnected · timeout
    private var opRunning = false

    /** A contact / SOS-call-count command is running (see DeviceSettings). */
    fun isOpRunning(): Boolean = opRunning
    private var autoPairAttempts = 0
    private var lastAutoPairAt = 0L
    private var connectingSince = 0L
    private var sessionReadyAt = 0L
    private var autoPairPaused = false // user disconnected BT on purpose → wait for the next session
    private val autoPairRetry = Runnable { maybeAutoPair() }

    // ===================================================================
    // Call Bluetooth
    // ===================================================================

    /** Registers the SDK's BT listeners. The watch reports its BT state right after the password check. */
    fun init() {
        val manager = VPOperateManager.getInstance()
        manager.registerBTInfoListener(btInfoListener)
        manager.registerBTConnectionListener(btConnectionListener)
    }

    fun reset() {
        lastBtInfo = null
        btLink = null
        btSupported = null
        autoPairAttempts = 0
        main.removeCallbacks(autoPairRetry)
        main.removeCallbacks(defaultSosCallTimes)
    }

    /**
     * The BLE link to the watch dropped (or phone Bluetooth went off). The last call
     * Bluetooth report and link state describe the old link: drop them, so auto-pair waits
     * for the watch's fresh report instead of "repairing" a link that comes back by itself.
     */
    fun onLinkLost() {
        lastBtInfo = null
        btLink = null
        main.removeCallbacks(autoPairRetry)
    }

    /**
     * Called by [HBandManager] once the BLE session is ready (MAC saved, password checked).
     * The watch's first BT report arrives during the password sync, i.e. before this point,
     * so the auto-pair decision is (re)evaluated here as well as on every report.
     */
    fun onSessionReady() {
        autoPairAttempts = 0
        autoPairPaused = false
        main.removeCallbacks(autoPairRetry)
        // A bonded watch reconnects call Bluetooth by itself within a few seconds of the
        // BLE session: give it that time before pairing (and restarting its call Bluetooth).
        sessionReadyAt = SystemClock.elapsedRealtime()
        main.postDelayed(autoPairRetry, AUTO_PAIR_SETTLE_MS)
        defaultAttempts = 0
        main.removeCallbacks(defaultSosCallTimes)
        // Let the first sync / app commands start first.
        main.postDelayed(defaultSosCallTimes, 5_000L)
        sosRefreshAttempts = 0
        main.removeCallbacks(sosNumbersRefresh)
        main.postDelayed(sosNumbersRefresh, SOS_REFRESH_DELAY_MS)
    }

    // ===================================================================
    // SOS numbers cache (CallSosDetector tells SOS calls by the dialled number)
    // ===================================================================

    private const val SOS_REFRESH_DELAY_MS = 12_000L
    private const val SOS_REFRESH_MAX_ATTEMPTS = 5
    private var sosRefreshAttempts = 0

    /** Reads the watch's contacts once per session so the SOS numbers cache is fresh. */
    private val sosNumbersRefresh: Runnable = Runnable {
        val ctx = HBandManager.appContext() ?: return@Runnable
        if (!HBandManager.isReady()) return@Runnable
        if (opRunning || HBandManager.isBusy()) {
            if (++sosRefreshAttempts < SOS_REFRESH_MAX_ATTEMPTS) main.postDelayed(sosNumbersRefresh, SOS_REFRESH_DELAY_MS)
            return@Runnable
        }
        readContactsRaw(ctx) { list, error ->
            if (error != null) Log.w(TAG, "SOS numbers refresh failed: $error")
            else Log.i(TAG, "SOS numbers refreshed (${list?.count { it.isSettingSOS } ?: 0})")
        }
    }

    private fun cacheSosNumbers(contacts: List<Contact>) {
        val ctx = HBandManager.appContext() ?: return
        val numbers = contacts.filter { it.isSettingSOS }.map { it.phoneNumber }.filter { it.isNotBlank() }.toSet()
        WatchSession.setSosNumbers(ctx, numbers)
    }

    // ===================================================================
    // Default SOS call count
    // ===================================================================

    /** SOS call count given to a newly paired watch. The factory value is often 3, so
     *  one SOS press made the watch dial its contact three times. */
    const val DEFAULT_SOS_CALL_TIMES = 1
    private const val DEFAULT_MAX_ATTEMPTS = 5
    private const val DEFAULT_RETRY_MS = 20_000L
    private var defaultAttempts = 0
    private val defaultSosCallTimes = Runnable { applyDefaultSosCallTimes() }

    /** Once per paired watch: SOS call count → [DEFAULT_SOS_CALL_TIMES]. A count changed later is kept. */
    private fun applyDefaultSosCallTimes() {
        val ctx = HBandManager.appContext() ?: return
        val watch = WatchSession.mac(ctx)
        if (!HBandManager.isReady() || watch.isEmpty() || WatchSession.sosDefaultAppliedFor(ctx) == watch) return
        defaultAttempts++
        readSosCallTimes(ctx) { value, error ->
            if (value == null) return@readSosCallTimes defaultFailed(ctx, watch, error)
            val current = value["times"] as? Int ?: 0
            val low = maxOf(value["min"] as? Int ?: 1, 1)
            val high = value["max"] as? Int ?: 0
            val wanted = if (high >= low) DEFAULT_SOS_CALL_TIMES.coerceIn(low, high) else DEFAULT_SOS_CALL_TIMES
            if (current == wanted) {
                WatchSession.setSosDefaultAppliedFor(ctx, watch)
                Log.i(TAG, "SOS call times already $current")
                return@readSosCallTimes
            }
            setSosCallTimes(ctx, wanted) { _, setError ->
                if (setError != null) return@setSosCallTimes defaultFailed(ctx, watch, setError)
                WatchSession.setSosDefaultAppliedFor(ctx, watch)
                Log.i(TAG, "SOS call times: $current -> $wanted (range $low-$high)")
                HBandManager.note("SOS call count set to $wanted (was $current)")
            }
        }
    }

    private fun defaultFailed(ctx: Context, watch: String, error: String?) {
        Log.w(TAG, "SOS call times default failed: $error (attempt $defaultAttempts)")
        when (error) {
            "UNSUPPORTED" -> WatchSession.setSosDefaultAppliedFor(ctx, watch) // nothing to set on this watch
            "BUSY", "TIMEOUT", "FAILED", "WRITE_FAILED" ->
                if (defaultAttempts < DEFAULT_MAX_ATTEMPTS) main.postDelayed(defaultSosCallTimes, DEFAULT_RETRY_MS)
            else -> Unit // NOT_READY → tried again at the next session ready
        }
    }

    /**
     * Auto-pairs call Bluetooth so the user never has to open the phone's Bluetooth settings.
     * The first time Android still shows its own "Pair with …?" dialog (one tap); after the
     * bond exists the SDK reconnects silently. Retries every 30 s, at most 3× per BLE session.
     */
    private fun maybeAutoPair() {
        val ctx = HBandManager.appContext() ?: return
        if (autoPairPaused || !WatchSession.isAutoPairBt(ctx) || !HBandManager.isReady()) return
        val info = lastBtInfo ?: return
        if (btSupported == false || info.status == BTInfo.BTStatus.CONNECTED) return
        if (!info.isBTOpen) {
            Log.i(TAG, "Auto-pair skipped: call Bluetooth is switched off on the watch")
            return
        }
        if (restartingBt) return
        val settling = sessionReadyAt + AUTO_PAIR_SETTLE_MS - SystemClock.elapsedRealtime()
        if (settling > 0) {
            main.removeCallbacks(autoPairRetry)
            main.postDelayed(autoPairRetry, settling)
            return
        }
        if (btLink == "connecting") {
            // A connect whose BLE session dropped never reports back; left as "connecting"
            // it would block every later auto-pair. Give a live one time to finish.
            val left = connectingSince + CONNECTING_STALE_MS - SystemClock.elapsedRealtime()
            if (left > 0) {
                main.removeCallbacks(autoPairRetry)
                main.postDelayed(autoPairRetry, left)
                return
            }
            Log.i(TAG, "Auto-pair: previous connect never reported back — treating it as failed")
            btLink = "timeout"
        }
        if (autoPairAttempts >= AUTO_PAIR_MAX_ATTEMPTS) return
        if (!hasConnectPermission(ctx)) {
            Log.w(TAG, "Auto-pair skipped: BLUETOOTH_CONNECT not granted")
            return
        }
        val wait = lastAutoPairAt + AUTO_PAIR_INTERVAL_MS - SystemClock.elapsedRealtime()
        if (wait > 0) {
            main.removeCallbacks(autoPairRetry)
            main.postDelayed(autoPairRetry, wait)
            return
        }
        autoPairAttempts++
        lastAutoPairAt = SystemClock.elapsedRealtime()
        HBandManager.note("Pairing call Bluetooth automatically (attempt $autoPairAttempts/$AUTO_PAIR_MAX_ATTEMPTS)")
        if (connectBt(ctx) != null) return
        // Re-check later in case the attempt times out without a new report.
        main.removeCallbacks(autoPairRetry)
        main.postDelayed(autoPairRetry, AUTO_PAIR_INTERVAL_MS)
    }

    private fun hasConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun btState(context: Context): Map<String, Any?> = btStateMap(context)

    private var pendingBtRead: (() -> Unit)? = null

    fun readBtInfo(context: Context, done: (Map<String, Any?>?, String?) -> Unit) {
        if (!HBandManager.isReady()) return done(null, "NOT_READY")
        val finish = once(done)
        val timeout = Runnable { finish(btStateMap(context), null) }
        main.postDelayed(timeout, OP_TIMEOUT_MS)
        pendingBtRead = {
            main.removeCallbacks(timeout)
            finish(btStateMap(context), null)
        }
        VPOperateManager.getInstance().readBTInfo(IBleWriteResponse { code ->
            if (code != Code.REQUEST_SUCCESS) main.post {
                main.removeCallbacks(timeout)
                pendingBtRead = null
                finish(null, "WRITE_FAILED")
            }
        }, btInfoListener)
    }

    /**
     * Starts Bluetooth Classic pairing / connection with the watch. Android shows the system
     * pairing dialog the first time. Progress arrives through [btListener].
     */
    fun connectBt(context: Context): String? {
        if (!HBandManager.isReady()) return "NOT_READY"
        if (btSupported == false) return "UNSUPPORTED"
        autoPairPaused = false
        val mac = WatchSession.mac(context).takeIf { it.isNotEmpty() } ?: return "NOT_READY"
        // A restart of the watch's call Bluetooth is running: it connects when done.
        if (restartingBt) return null
        val failedBefore = btLink == "timeout" || btLink == "disconnected" || autoPairAttempts >= 2
        if (failedBefore) {
            // A bond without the call/audio profiles (e.g. made over BLE only) makes Android
            // refuse every connect ("Remote does not have A2DP Sink UUID"): pair from scratch.
            if (dropStaleBond(context, mac)) {
                // Removing the bond also drops the BLE link (same address). Pairing starts
                // again, without the stale bond, once the session is ready.
                btLink = null
                return null
            }
            // Paging the watch got no answer (PAGE_TIMEOUT): its call Bluetooth is not
            // accepting connections, e.g. still tied to a phone it was paired with before
            // ("has pair info"). Switching it off and on again makes it connectable.
            restartWatchBt {
                Log.i(TAG, "call Bluetooth: connecting $mac after restart")
                VPOperateManager.getInstance().connectBT(mac, BluetoothDevice.TRANSPORT_BREDR, btConnectionListener)
            }
            setLink("connecting")
            return null
        }
        Log.i(TAG, "call Bluetooth: connecting $mac")
        VPOperateManager.getInstance().connectBT(mac, btConnectionListener)
        return null
    }

    private var restartingBt = false

    private val AUDIO_UUIDS = setOf(
        "0000110b-0000-1000-8000-00805f9b34fb", // A2DP sink
        "0000111e-0000-1000-8000-00805f9b34fb", // Handsfree
        "00001108-0000-1000-8000-00805f9b34fb", // Headset
    )

    /** Removes the phone's bond with [mac] when it lists none of the call/audio profiles. */
    @SuppressLint("MissingPermission")
    private fun dropStaleBond(context: Context, mac: String): Boolean {
        if (!hasConnectPermission(context)) return false
        return try {
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return false
            val device = adapter.getRemoteDevice(mac.uppercase())
            if (device.bondState != BluetoothDevice.BOND_BONDED) return false
            val uuids = device.uuids?.map { it.uuid.toString().lowercase() }.orEmpty()
            if (uuids.any { it in AUDIO_UUIDS }) return false
            val removed = device.javaClass.getMethod("removeBond").invoke(device) as? Boolean == true
            HBandManager.note("Removed a stale call Bluetooth bond (no call profiles) before pairing again")
            Log.i(TAG, "call Bluetooth: stale bond with $mac (uuids=$uuids) removed: $removed")
            removed
        } catch (e: Throwable) {
            Log.w(TAG, "call Bluetooth: stale bond check failed: $e")
            false
        }
    }

    /** Turns the watch's call Bluetooth off, then on again (and auto-reconnect on), then calls [then]. */
    private fun restartWatchBt(then: () -> Unit) {
        restartingBt = true
        HBandManager.note("Restarting the watch's call Bluetooth before pairing")
        val manager = VPOperateManager.getInstance()
        val ignore = IBleWriteResponse { code -> Log.d(TAG, "BT switch write: $code") }
        try {
            manager.setBTSwitchStatus(false, ignore)
        } catch (e: Throwable) {
            Log.w(TAG, "BT switch off failed: $e")
        }
        main.postDelayed({
            try {
                manager.setBTSwitchStatus(true, ignore)
            } catch (e: Throwable) {
                Log.w(TAG, "BT switch on failed: $e")
            }
            main.postDelayed({
                restartingBt = false
                then()
            }, BT_RESTART_ON_MS)
        }, BT_RESTART_OFF_MS)
    }

    private const val BT_RESTART_OFF_MS = 2_000L
    private const val BT_RESTART_ON_MS = 3_000L

    /**
     * The watch is being removed from this phone: drop its call Bluetooth and delete the
     * phone's Classic bond, so the watch can be paired with another phone afterwards.
     */
    @SuppressLint("MissingPermission")
    fun forgetCallBt(context: Context, mac: String) {
        if (mac.isEmpty()) return
        autoPairPaused = true
        main.removeCallbacks(autoPairRetry)
        try {
            VPOperateManager.getInstance().disconnectBT(mac, btConnectionListener)
        } catch (e: Throwable) {
            Log.w(TAG, "forget: disconnect call Bluetooth failed: $e")
        }
        if (!hasConnectPermission(context)) return
        try {
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
            val device = adapter.getRemoteDevice(mac.uppercase())
            if (device.bondState == BluetoothDevice.BOND_NONE) return
            // Hidden API, the only way for an app to unpair a device.
            val removed = device.javaClass.getMethod("removeBond").invoke(device) as? Boolean
            Log.i(TAG, "forget: removed call Bluetooth bond with $mac: $removed")
        } catch (e: Throwable) {
            Log.w(TAG, "forget: remove bond failed: $e")
        }
    }

    fun disconnectBt(context: Context): String? {
        val mac = WatchSession.mac(context).takeIf { it.isNotEmpty() } ?: return "NOT_READY"
        autoPairPaused = true
        main.removeCallbacks(autoPairRetry)
        VPOperateManager.getInstance().disconnectBT(mac, btConnectionListener)
        return null
    }

    private val btInfoListener = object : IDeviceBTInfoListener {
        override fun onDeviceBTFunctionNotSupport() {
            main.post {
                btSupported = false
                publishBt()
            }
        }

        override fun onDeviceBTInfoSettingSuccess(btInfo: BTInfo) = onBtInfo(btInfo)
        override fun onDeviceBTInfoSettingFailed() {}
        override fun onDeviceBTInfoReadSuccess(btInfo: BTInfo) = onBtInfo(btInfo)
        override fun onDeviceBTInfoReadFailed() {
            main.post {
                pendingBtRead?.invoke()
                pendingBtRead = null
            }
        }

        override fun onDeviceBTInfoReport(btInfo: BTInfo) = onBtInfo(btInfo)
    }

    private fun onBtInfo(info: BTInfo) {
        main.post {
            val previous = lastBtInfo?.status
            Log.i(TAG, "call Bluetooth info: $info")
            btSupported = true
            lastBtInfo = info
            if (info.status == BTInfo.BTStatus.CONNECTED) btLink = "connected"
            else if (btLink == "connected") btLink = "disconnected"
            pendingBtRead?.invoke()
            pendingBtRead = null
            if (previous != info.status) {
                HBandManager.note(
                    if (info.status == BTInfo.BTStatus.CONNECTED) "Call Bluetooth connected — SOS calls go through this phone"
                    else "Call Bluetooth not connected (${info.status.name.lowercase()}) — the watch cannot place SOS calls"
                )
            }
            publishBt()
            if (info.status == BTInfo.BTStatus.CONNECTED) main.removeCallbacks(autoPairRetry)
            else maybeAutoPair()
        }
    }

    private val btConnectionListener = object : IDeviceBTConnectionListener {
        override fun onDeviceBTConnecting() = setLink("connecting")
        override fun onDeviceBTConnected() = setLink("connected")
        override fun onDeviceBTDisconnected() = setLink("disconnected")
        override fun onDeviceBTConnectTimeout() = setLink("timeout")
    }

    private fun setLink(link: String) {
        main.post {
            if (link == "connecting" && btLink != "connecting") connectingSince = SystemClock.elapsedRealtime()
            btLink = link
            publishBt()
            when (link) {
                "connected" -> main.removeCallbacks(autoPairRetry)
                "timeout", "disconnected" -> maybeAutoPair()
            }
        }
    }

    private fun publishBt() {
        val ctx = HBandManager.appContext() ?: return
        btListener?.invoke(btStateMap(ctx))
    }

    private fun btStateMap(context: Context): Map<String, Any?> {
        val info = lastBtInfo
        val supported = btSupported ?: flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportBTFunction }
        return mapOf(
            "supported" to supported,
            "known" to (info != null),
            // disconnected · connected · broadcasting (= waiting to be paired)
            "status" to info?.status?.name?.lowercase(),
            "btOpen" to info?.isBTOpen,
            "autoConnect" to info?.isAutoCon,
            "audioOpen" to info?.isAudioOpen,
            "hasPairInfo" to info?.isHavePairInfo,
            "link" to btLink,
        )
    }

    // ===================================================================
    // Contacts / SOS contacts
    // ===================================================================

    fun contactSupport(context: Context): Map<String, Any?> {
        val sp = VpSpGetUtil.getVpSpVariInstance(context)
        return mapOf(
            "contacts" to flag { sp.isSupportContactFunction },
            "sosContacts" to flag { sp.isSupportSOSContactFunction },
            "contactType" to (try { sp.contactType } catch (_: Throwable) { 0 }),
        )
    }

    fun readContacts(context: Context, done: (List<Map<String, Any?>>?, String?) -> Unit) {
        val error = precheck(context)
        if (error != null) return done(null, error)
        runOp(done) { listener, response -> VPOperateManager.getInstance().readContact(-1, listener, response) }
    }

    fun addContact(
        context: Context,
        name: String,
        phone: String,
        sos: Boolean,
        done: (List<Map<String, Any?>>?, String?) -> Unit,
    ) {
        val error = precheck(context)
        if (error != null) return done(null, error)
        val sosSupported = flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportSOSContactFunction }
        if (sos && !sosSupported) return done(null, "UNSUPPORTED")
        val contact = Contact(0, name, phone, sos && sosSupported, sosSupported)
        runOp(done) { listener, response -> VPOperateManager.getInstance().addContact(contact, listener, response) }
    }

    fun deleteContact(context: Context, id: Int, done: (List<Map<String, Any?>>?, String?) -> Unit) {
        withContact(context, id, done) { contact, listener, response ->
            VPOperateManager.getInstance().deleteContact(contact, listener, response)
        }
    }

    fun moveContact(context: Context, id: Int, toId: Int, done: (List<Map<String, Any?>>?, String?) -> Unit) {
        readContactsRaw(context) { list, error ->
            if (error != null) return@readContactsRaw done(null, error)
            val contact = list?.firstOrNull { it.contactID == id }
            val target = list?.firstOrNull { it.contactID == toId }
            if (contact == null || target == null) return@readContactsRaw done(null, "NOT_FOUND")
            if (id == toId) return@readContactsRaw done(list.map { it.toMap() }, null)
            runOp(done) { listener, response ->
                VPOperateManager.getInstance().moveContact(contact, target, listener, response)
            }
        }
    }

    fun setSosContact(context: Context, id: Int, enabled: Boolean, done: (List<Map<String, Any?>>?, String?) -> Unit) {
        if (!flag { VpSpGetUtil.getVpSpVariInstance(context).isSupportSOSContactFunction }) {
            return done(null, "UNSUPPORTED")
        }
        withContact(context, id, done) { contact, listener, response ->
            Log.i(TAG, "set SOS $enabled for $contact")
            contact.isSettingSOS = enabled
            VPOperateManager.getInstance().setContactSOSState(enabled, contact, listener, response)
        }
    }

    /** Reads the list first so the SDK gets the full contact (with its id) it expects. */
    private fun withContact(
        context: Context,
        id: Int,
        done: (List<Map<String, Any?>>?, String?) -> Unit,
        op: (Contact, IContactOptListener, IBleWriteResponse) -> Unit,
    ) {
        readContactsRaw(context) { list, error ->
            if (error != null) return@readContactsRaw done(null, error)
            val contact = list?.firstOrNull { it.contactID == id } ?: return@readContactsRaw done(null, "NOT_FOUND")
            runOp(done) { listener, response -> op(contact, listener, response) }
        }
    }

    /** Last list the watch sent (answer to a "same CRC" read). */
    private var lastContacts: List<Contact>? = null

    private fun readContactsRaw(context: Context, done: (List<Contact>?, String?) -> Unit) {
        val error = precheck(context)
        if (error != null) return done(null, error)
        runRaw(done) { listener, response -> VPOperateManager.getInstance().readContact(-1, listener, response) }
    }

    fun readSosCallTimes(context: Context, done: (Map<String, Any?>?, String?) -> Unit) {
        val error = precheck(context, sos = true)
        if (error != null) return done(null, error)
        runCallTimes(done) { listener, response -> VPOperateManager.getInstance().readSOSCallTimes(listener, response) }
    }

    fun setSosCallTimes(context: Context, times: Int, done: (Map<String, Any?>?, String?) -> Unit) {
        val error = precheck(context, sos = true)
        if (error != null) return done(null, error)
        runCallTimes(done) { listener, response ->
            VPOperateManager.getInstance().setSOSCallTimes(times, listener, response)
        }
    }

    // ===================================================================
    // Plumbing
    // ===================================================================

    private fun precheck(context: Context, sos: Boolean = false): String? {
        if (!HBandManager.isReady()) return "NOT_READY"
        if (HBandManager.isBusy() || opRunning) return "BUSY"
        val sp = VpSpGetUtil.getVpSpVariInstance(context)
        val supported = if (sos) flag { sp.isSupportSOSContactFunction } else flag { sp.isSupportContactFunction }
        return if (supported) null else "UNSUPPORTED"
    }

    /** Runs a contact op; on success re-reads the list so callers always get the current contacts. */
    private fun runOp(
        done: (List<Map<String, Any?>>?, String?) -> Unit,
        op: (IContactOptListener, IBleWriteResponse) -> Unit,
    ) {
        runRaw({ list, error -> done(list?.map { it.toMap() }, error) }, op)
    }

    private fun runRaw(done: (List<Contact>?, String?) -> Unit, op: (IContactOptListener, IBleWriteResponse) -> Unit) {
        opRunning = true
        val finish = once<List<Contact>?> { list, error ->
            opRunning = false
            done(list, error)
        }
        val timeout = Runnable { finish(null, "TIMEOUT") }
        main.postDelayed(timeout, OP_TIMEOUT_MS)
        fun end(list: List<Contact>?, error: String?) {
            main.post {
                main.removeCallbacks(timeout)
                finish(list, error)
            }
        }

        val listener = object : IContactOptListener {
            override fun onContactOptSuccess(opt: EContactOpt, crc: Int) {
                if (opt == EContactOpt.READ) return
                // Re-read so the caller gets ids assigned by the watch.
                main.post {
                    VPOperateManager.getInstance().readContact(-1, this, IBleWriteResponse { code ->
                        if (code != Code.REQUEST_SUCCESS) end(null, "WRITE_FAILED")
                    })
                }
            }

            override fun onContactOptFailed(opt: EContactOpt) {
                Log.w(TAG, "contact $opt failed")
                end(null, "FAILED")
            }

            override fun onContactReadSuccess(contactList: List<Contact>) {
                Log.i(TAG, "contacts on watch: $contactList")
                lastContacts = contactList
                cacheSosNumbers(contactList)
                end(contactList, null)
            }

            // Nothing changed since the last read: hand back that list, not an empty one.
            override fun onContactReadASSameCRC() = end(lastContacts ?: emptyList(), null)
            override fun onContactReadFailed() = end(null, "FAILED")
        }
        try {
            op(listener, IBleWriteResponse { code -> if (code != Code.REQUEST_SUCCESS) end(null, "WRITE_FAILED") })
        } catch (e: Exception) {
            Log.e(TAG, "contact op failed: $e")
            end(null, "FAILED")
        }
    }

    private fun runCallTimes(done: (Map<String, Any?>?, String?) -> Unit, op: (ISOSCallTimesListener, IBleWriteResponse) -> Unit) {
        opRunning = true
        val finish = once<Map<String, Any?>?> { value, error ->
            opRunning = false
            done(value, error)
        }
        val timeout = Runnable { finish(null, "TIMEOUT") }
        main.postDelayed(timeout, OP_TIMEOUT_MS)
        fun end(value: Map<String, Any?>?, error: String?) {
            main.post {
                main.removeCallbacks(timeout)
                finish(value, error)
            }
        }

        val listener = object : ISOSCallTimesListener {
            override fun onSOSCallTimesSettingSuccess(times: Int) = end(mapOf("times" to times), null)
            override fun onSOSCallTimesSettingFailed() = end(null, "FAILED")
            override fun onSOSCallTimesReadSuccess(times: Int, minTimes: Int, maxTimes: Int) =
                end(mapOf("times" to times, "min" to minTimes, "max" to maxTimes), null)

            override fun onSOSCallTimesReadFailed() = end(null, "FAILED")
        }
        try {
            op(listener, IBleWriteResponse { code -> if (code != Code.REQUEST_SUCCESS) end(null, "WRITE_FAILED") })
        } catch (e: Exception) {
            Log.e(TAG, "SOS call times op failed: $e")
            end(null, "FAILED")
        }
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

    private fun Contact.toMap(): Map<String, Any?> = mapOf(
        "id" to contactID,
        "name" to name,
        "phone" to phoneNumber,
        "sos" to isSettingSOS,
    )

    private inline fun flag(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: Throwable) {
        false
    }
}
