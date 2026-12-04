package com.releep.releep_hband_sdk.guard

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.releep.releep_hband_sdk.core.GuardNotifications
import com.releep.releep_hband_sdk.core.HBandManager
import com.releep.releep_hband_sdk.core.WatchSession

/**
 * Foreground service (type connectedDevice) that keeps the watch link, the
 * SOS frame poller and the reconnect watchdog alive in the background —
 * the standard companion-app pattern. START_STICKY + restart on swipe-away.
 *
 * Opt-in location type: when the app declares FOREGROUND_SERVICE_LOCATION and
 * has location permission, the service also runs as type location, so the
 * emergency report gets the phone location while the app is swiped away (with
 * "while in use" permission only). Android only grants that when the service
 * starts while the app is visible; started from the background (reboot, system
 * restart) it runs without location and is upgraded when the app is opened.
 */
class GuardService : Service() {

    companion object {
        private const val TAG = "HBandGuard"

        fun start(context: Context) {
            val intent = Intent(context, GuardService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                // e.g. ForegroundServiceStartNotAllowedException from background on Android 12+
                Log.e(TAG, "start failed: $e")
            }
        }

        private const val ACTION_REFRESH_TYPE = "com.releep.releep_hband_sdk.REFRESH_TYPE"

        /** Re-applies the service type (adds location) — call while the app is visible. */
        fun refreshType(context: Context) {
            if (!isRunning || !wantsLocation(context)) return
            try {
                val intent = Intent(context, GuardService::class.java).setAction(ACTION_REFRESH_TYPE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "refresh type failed: $e")
            }
        }

        /** The app opted in (declared FOREGROUND_SERVICE_LOCATION) and has location permission. */
        fun wantsLocation(context: Context): Boolean {
            val declared = try {
                val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                info.requestedPermissions?.contains("android.permission.FOREGROUND_SERVICE_LOCATION") == true
            } catch (_: Exception) {
                false
            }
            if (!declared) return false
            return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

        /** The service currently runs with the location type. */
        @Volatile
        var hasLocationType = false
            private set

        fun stop(context: Context) {
            context.stopService(Intent(context, GuardService::class.java))
        }

        @Volatile
        var isRunning = false
            private set
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        goForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (intent?.action == ACTION_REFRESH_TYPE) return START_STICKY
        if (!WatchSession.isConfigured(this) || !WatchSession.isGuardEnabled(this)) {
            // Nothing to guard (forgotten watch / guard switched off).
            stopSelf()
            return START_NOT_STICKY
        }
        HBandManager.startMonitoring(this)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The user swiped the app away: bring the guard back and schedule a
        // best-effort backup restart. Non-exact alarm — setExact needs the
        // SCHEDULE_EXACT_ALARM permission (crashed the original demo).
        try {
            if (WatchSession.isConfigured(this) && WatchSession.isGuardEnabled(this)) {
                start(this)
                scheduleRestartAlarm()
            }
        } catch (_: Exception) {
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        hasLocationType = false
        super.onDestroy()
    }

    private fun scheduleRestartAlarm() {
        val am = getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(this, GuardService::class.java)
        val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this, 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this, 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        am.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1500, pending
        )
    }

    private fun goForeground() {
        val notification = GuardNotifications.serviceNotification(this)
        val id = GuardNotifications.SERVICE_NOTIFICATION_ID
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(id, notification)
            return
        }
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (wantsLocation(this)) {
            try {
                startForeground(id, notification, base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                hasLocationType = true
                return
            } catch (e: Exception) {
                // Android 14+: not allowed from the background. Runs without location
                // until refreshType() while the app is visible.
                Log.i(TAG, "location type not allowed now: $e")
            }
        }
        startForeground(id, notification, base)
        hasLocationType = false
    }
}
