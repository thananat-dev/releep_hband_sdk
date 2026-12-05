package com.releep.releep_hband_sdk.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.releep.releep_hband_sdk.guard.GuardService
import org.json.JSONObject

/** Notification channels + builders for the guard service and emergency alerts. */
object GuardNotifications {

    const val SERVICE_CHANNEL = "hband_guard_service"
    const val ALERT_CHANNEL = "hband_sos_alerts"
    const val SERVICE_NOTIFICATION_ID = 0x4842

    /** Intent extra set when the app is opened from an emergency notification. */
    const val EXTRA_EMERGENCY_EVENT_ID = "hband_emergency_event_id"

    private fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(SERVICE_CHANNEL, "Watch guard", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Keeps the watch connection alive" }
        )
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, "SOS alerts", NotificationManager.IMPORTANCE_HIGH)
                .apply {
                    description = "Emergency alerts from the watch"
                    enableVibration(true)
                }
        )
    }

    private fun launchIntent(context: Context, eventId: String?): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (eventId != null) intent.putExtra(EXTRA_EMERGENCY_EVENT_ID, eventId)
        return PendingIntent.getActivity(
            context,
            eventId?.hashCode() ?: 1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun builder(context: Context, channel: String): Notification.Builder {
        ensureChannels(context)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
    }

    private fun smallIcon(context: Context): Int =
        context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_sys_data_bluetooth

    // ------------------------------------------------------------------
    // Guard service notification: watch name, connection, battery
    // ------------------------------------------------------------------

    private const val TEXT_PREFS = "releep_hband_guard_notification"
    private const val KEY_TEXTS = "texts"
    private const val KEY_BATTERY = "battery"
    private const val KEY_CHARGING = "charging"
    private const val KEY_BATTERY_AT = "batteryAt"

    /** Battery shown only while it is this fresh (the watch may have run down since). */
    private const val BATTERY_MAX_AGE_MS = 6 * 60 * 60_000L

    /**
     * Texts are set by the app (its own language). Placeholders: {{watchName}},
     * {{status}}, {{battery}} (the battery / charging text, "" while unknown) and,
     * inside those two, {{percent}}.
     */
    private val DEFAULT_TEXTS = JSONObject()
        .put("title", "{{watchName}}")
        .put("text", "{{status}} · {{battery}}")
        .put("battery", "Battery {{percent}}%")
        .put("charging", "Charging {{percent}}%")
        .put(
            "statuses", JSONObject()
                .put("connected", "Connected · SOS & fall alerts on")
                .put("connecting", "Connecting to the watch…")
                .put("disconnected", "Watch disconnected · reconnecting")
                .put("bluetoothOff", "Bluetooth is off")
        )

    private fun textPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(TEXT_PREFS, Context.MODE_PRIVATE)

    /** [json] holds any of the keys of [DEFAULT_TEXTS]; null restores the defaults. */
    fun configureService(context: Context, json: String?) {
        val editor = textPrefs(context).edit()
        if (json.isNullOrBlank()) editor.remove(KEY_TEXTS) else editor.putString(KEY_TEXTS, JSONObject(json).toString())
        editor.apply()
        refreshService(context)
    }

    private fun texts(context: Context): JSONObject {
        val custom = try {
            textPrefs(context).getString(KEY_TEXTS, null)?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        } ?: return DEFAULT_TEXTS
        val merged = JSONObject(DEFAULT_TEXTS.toString())
        custom.keys().forEach { key ->
            if (key == "statuses") {
                val statuses = merged.getJSONObject("statuses")
                custom.optJSONObject(key)?.let { c -> c.keys().forEach { statuses.put(it, c.optString(it)) } }
            } else {
                merged.put(key, custom.optString(key))
            }
        }
        return merged
    }

    /** Latest battery reading; refreshes the guard notification. */
    fun updateBattery(context: Context, percent: Int, charging: Boolean) {
        if (percent < 0) return
        textPrefs(context).edit()
            .putInt(KEY_BATTERY, percent.coerceAtMost(100))
            .putBoolean(KEY_CHARGING, charging)
            .putLong(KEY_BATTERY_AT, System.currentTimeMillis())
            .apply()
        refreshService(context)
    }

    /** Drops the battery of a forgotten watch. */
    fun clearBattery(context: Context) {
        textPrefs(context).edit().remove(KEY_BATTERY).remove(KEY_CHARGING).remove(KEY_BATTERY_AT).apply()
    }

    fun serviceNotification(context: Context): Notification {
        val texts = texts(context)
        val prefs = textPrefs(context)
        val fresh = System.currentTimeMillis() - prefs.getLong(KEY_BATTERY_AT, 0) < BATTERY_MAX_AGE_MS
        val percent = prefs.getInt(KEY_BATTERY, -1)
        val battery = if (fresh && percent >= 0) {
            texts.optString(if (prefs.getBoolean(KEY_CHARGING, false)) "charging" else "battery")
                .replace("{{percent}}", percent.toString())
        } else ""
        val status = texts.getJSONObject("statuses").optString(HBandManager.guardStatus(context))
        val name = WatchSession.name(context).ifBlank { "Watch" }
        fun fill(template: String) = template
            .replace("{{watchName}}", name)
            .replace("{{status}}", status)
            .replace("{{battery}}", battery)
            .split(" · ").map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" · ")
        return builder(context, SERVICE_CHANNEL)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(fill(texts.optString("title")).ifEmpty { name })
            .setContentText(fill(texts.optString("text")))
            .setContentIntent(launchIntent(context, null))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    /** Redraws the guard notification (connection / battery changed). */
    fun refreshService(context: Context) {
        if (!GuardService.isRunning) return
        try {
            context.getSystemService(NotificationManager::class.java)
                ?.notify(SERVICE_NOTIFICATION_ID, serviceNotification(context))
        } catch (_: Exception) {
        }
    }

    /** High-priority, full-screen-intent notification so the alert shows on the lock screen. */
    fun postEmergency(context: Context, eventId: String, title: String, text: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val pending = launchIntent(context, eventId)
        val notification = builder(context, ALERT_CHANNEL)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(true)
            .apply {
                @Suppress("DEPRECATION")
                setPriority(Notification.PRIORITY_MAX)
            }
            .build()
        try {
            nm.notify(eventId.hashCode(), notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted — the in-app alert still fires.
        }
    }
}
