package com.releep.releep_hband_sdk.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Sends an emergency (SOS / fall) to the app's own backend natively, as soon as the
 * guard detects it — also while the Flutter UI is not running (app swiped away),
 * when Dart code cannot run.
 *
 * The app configures one or more HTTP requests ([configure]): URL, method, headers
 * (e.g. its auth token), query and a JSON body. They run in order; a request runs
 * only after the previous one succeeded (2xx). Every string may contain placeholders
 * that are filled in per emergency:
 *
 *   {{lat}} {{lng}} {{accuracy}}  phone location ("" when none)
 *   {{locationTime}}              location time, ISO-8601 UTC (event time when none)
 *   {{locationSource}}            gps / network (fresh fix), last (last known), "" when none
 *   {{locationAgeSec}}            age of the location in seconds ("" when none)
 *   {{eventTime}}                 detection time, ISO-8601 UTC
 *   {{eventTimeMs}}               detection time, ms since epoch
 *   {{eventId}} {{eventType}}     the guard event
 *   {{mac}} {{watchName}}         the saved watch
 *
 * Failed requests are retried with back-off while the process lives. The result is
 * reported back as the event's `reportStatus` (sending / sent / failed: ...).
 * Simulated events are never sent.
 */
object EmergencyReporter {

    private const val TAG = "HBandReport"
    private const val PREFS = "releep_hband_report"
    private const val KEY_CONFIG = "config"

    private val RETRY_DELAYS_MS = longArrayOf(10_000, 30_000, 60_000, 120_000)
    private const val TIMEOUT_MS = 20_000
    private const val FRESH_LOCATION_WAIT_MS = 5_000L
    private const val RECENT_LOCATION_MS = 2 * 60_000L
    private const val LAST_LOCATION_MAX_AGE_MS = 24 * 60 * 60_000L

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** [config] = `{"requests": [...]}` as JSON, or null to switch the report off. */
    fun configure(context: Context, config: String?) {
        val editor = prefs(context).edit()
        if (config.isNullOrBlank()) {
            editor.remove(KEY_CONFIG)
        } else {
            val requests = JSONObject(config).optJSONArray("requests")
            require(requests != null && requests.length() > 0) { "requests is empty" }
            for (i in 0 until requests.length()) {
                val url = requests.getJSONObject(i).optString("url")
                require(url.startsWith("https://") || url.startsWith("http://")) { "request $i: bad url" }
            }
            editor.putString(KEY_CONFIG, config)
        }
        editor.apply()
    }

    fun isConfigured(context: Context): Boolean = config(context) != null

    private fun config(context: Context): JSONArray? = try {
        prefs(context).getString(KEY_CONFIG, null)?.let { JSONObject(it).optJSONArray("requests") }
    } catch (e: Exception) {
        null
    }

    /** Requests without their headers / body, so tokens are not shown to the app UI. */
    fun summary(context: Context): Map<String, Any?> {
        val requests = config(context)
        return mapOf(
            "supported" to true,
            "backgroundLocation" to com.releep.releep_hband_sdk.guard.GuardService.hasLocationType,
            "configured" to (requests != null),
            "requests" to (0 until (requests?.length() ?: 0)).map { i ->
                val r = requests!!.getJSONObject(i)
                mapOf("method" to r.optString("method", "POST"), "url" to r.optString("url"))
            },
        )
    }

    /**
     * Sends [eventId]. [onStatus] is called on the main thread with
     * `sending`, `sent` or `failed: <reason>` (also between retries).
     */
    fun report(
        context: Context,
        eventId: String,
        eventType: String,
        eventTime: Long,
        onStatus: (String) -> Unit,
    ) {
        val requests = config(context) ?: return
        val ctx = context.applicationContext
        val status: (String) -> Unit = { s -> main.post { onStatus(s) } }
        status("sending")
        executor.execute {
            val values = values(ctx, eventId, eventType, eventTime)
            run(ctx, requests, values, from = 0, attempt = 0, status = status)
        }
    }

    private fun run(
        context: Context,
        requests: JSONArray,
        values: Map<String, String>,
        from: Int,
        attempt: Int,
        status: (String) -> Unit,
    ) {
        for (i in from until requests.length()) {
            val error = send(requests.getJSONObject(i), values)
            if (error == null) continue
            Log.w(TAG, "request $i failed (attempt ${attempt + 1}): $error")
            if (attempt < RETRY_DELAYS_MS.size) {
                status("failed: $error — retrying")
                executor.schedule(
                    { run(context, requests, values, i, attempt + 1, status) },
                    RETRY_DELAYS_MS[attempt],
                    TimeUnit.MILLISECONDS,
                )
            } else {
                status("failed: $error")
            }
            return
        }
        Log.i(TAG, "emergency ${values["eventId"]} reported (${requests.length()} request(s))")
        status("sent")
    }

    // ---------------------------------------------------------------- HTTP

    private fun send(request: JSONObject, values: Map<String, String>): String? {
        var connection: HttpURLConnection? = null
        return try {
            val method = request.optString("method", "POST").uppercase(Locale.US)
            val builder = Uri.parse(fill(request.getString("url"), values)).buildUpon()
            request.optJSONObject("query")?.let { query ->
                query.keys().forEach { key -> builder.appendQueryParameter(key, fill(query.optString(key), values)) }
            }
            connection = (URL(builder.build().toString()).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
            }
            request.optJSONObject("headers")?.let { headers ->
                headers.keys().forEach { key -> connection.setRequestProperty(key, fill(headers.optString(key), values)) }
            }
            val body = request.opt("body")
            if (body != null && body != JSONObject.NULL && method != "GET") {
                val json = fillJson(body, values).toString()
                if (connection.getRequestProperty("Content-Type") == null) {
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                connection.doOutput = true
                connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            stream?.use { it.readBytes() }
            if (code in 200..299) null else "HTTP $code"
        } catch (e: Exception) {
            e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
        } finally {
            connection?.disconnect()
        }
    }

    // ---------------------------------------------------------- placeholders

    private fun fill(text: String, values: Map<String, String>): String {
        if (!text.contains("{{")) return text
        var out = text
        values.forEach { (key, value) -> out = out.replace("{{$key}}", value) }
        return out
    }

    private fun fillJson(node: Any, values: Map<String, String>): Any = when (node) {
        is JSONObject -> JSONObject().also { copy ->
            node.keys().forEach { key -> copy.put(key, fillJson(node.get(key), values)) }
        }
        is JSONArray -> JSONArray().also { copy ->
            for (i in 0 until node.length()) copy.put(fillJson(node.get(i), values))
        }
        is String -> fill(node, values)
        else -> node
    }

    private fun values(context: Context, eventId: String, eventType: String, eventTime: Long): Map<String, String> {
        val fix = location(context)
        val location = fix?.location
        return mapOf(
            "lat" to (location?.latitude?.toString() ?: ""),
            "lng" to (location?.longitude?.toString() ?: ""),
            "accuracy" to (location?.accuracy?.toString() ?: ""),
            "locationTime" to iso(location?.time ?: eventTime),
            "locationSource" to (fix?.source ?: ""),
            "locationAgeSec" to (location?.let { ((System.currentTimeMillis() - it.time) / 1000).coerceAtLeast(0).toString() } ?: ""),
            "eventTime" to iso(eventTime),
            "eventTimeMs" to eventTime.toString(),
            "eventId" to eventId,
            "eventType" to eventType,
            "mac" to WatchSession.mac(context),
            "watchName" to WatchSession.name(context),
        )
    }

    private fun iso(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(time))

    // -------------------------------------------------------------- location

    private class Fix(val location: Location, val source: String)

    /**
     * 1. A last-known fix under [RECENT_LOCATION_MS] old is used at once.
     * 2. Else GPS and network fixes are requested together (API 30+); the first one
     *    within [FRESH_LOCATION_WAIT_MS] wins. Network (Wi-Fi / cell) also works indoors.
     * 3. Else the newest last-known fix up to [LAST_LOCATION_MAX_AGE_MS] old; its real
     *    time goes out as {{locationTime}} / {{locationAgeSec}}.
     * Null without location permission, or when Android withholds location from a
     * background app.
     */
    @SuppressLint("MissingPermission")
    private fun location(context: Context): Fix? {
        val fine = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!fine && !coarse) {
            Log.i(TAG, "location: no permission")
            return null
        }
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = try {
            manager.getProviders(true)
        } catch (e: Exception) {
            return null
        }
        val now = System.currentTimeMillis()
        val last = providers.mapNotNull { provider ->
            try {
                manager.getLastKnownLocation(provider)
            } catch (e: Exception) {
                null
            }
        }.maxByOrNull { it.time }

        if (last != null && now - last.time < RECENT_LOCATION_MS) {
            Log.i(TAG, "location: recent last known (${last.provider}, ${(now - last.time) / 1000} s old)")
            return Fix(last, "last")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wanted = listOfNotNull(
                LocationManager.GPS_PROVIDER.takeIf { fine && it in providers },
                LocationManager.NETWORK_PROVIDER.takeIf { it in providers },
            )
            if (wanted.isNotEmpty()) {
                val lock = Any()
                var fresh: Location? = null
                var pending = wanted.size
                val latch = CountDownLatch(1)
                val cancel = android.os.CancellationSignal()
                val started = System.currentTimeMillis()
                wanted.forEach { provider ->
                    try {
                        manager.getCurrentLocation(provider, cancel, context.mainExecutor) { fix ->
                            synchronized(lock) {
                                pending--
                                if (fix != null && fresh == null) fresh = fix
                                if (fresh != null || pending == 0) latch.countDown()
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "current location ($provider) failed: $e")
                        synchronized(lock) {
                            pending--
                            if (pending == 0) latch.countDown()
                        }
                    }
                }
                try {
                    latch.await(FRESH_LOCATION_WAIT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                }
                cancel.cancel()
                synchronized(lock) { fresh }?.let {
                    Log.i(
                        TAG,
                        "location: fresh fix (${it.provider}, ±${it.accuracy.toInt()} m, " +
                            "${System.currentTimeMillis() - started} ms, asked $wanted)",
                    )
                    return Fix(it, it.provider ?: "fresh")
                }
                Log.i(TAG, "location: no fresh fix from $wanted in ${System.currentTimeMillis() - started} ms")
            }
        }

        if (last != null && now - last.time < LAST_LOCATION_MAX_AGE_MS) {
            Log.i(TAG, "location: last known (${last.provider}, ${(now - last.time) / 1000} s old)")
            return Fix(last, "last")
        }
        Log.i(
            TAG,
            "location: none (last known: ${last?.let { "${(now - it.time) / 1000} s old" } ?: "none"}, " +
                "background location type: ${com.releep.releep_hband_sdk.guard.GuardService.hasLocationType})",
        )
        return null
    }

    private fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
