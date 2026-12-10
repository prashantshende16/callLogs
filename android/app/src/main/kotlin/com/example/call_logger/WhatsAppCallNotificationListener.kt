package com.example.call_logger

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * WhatsAppCallNotificationListener
 *
 * Listens for WhatsApp & WhatsApp Business call notifications:
 * - On call start (Incoming / Outgoing / Ongoing): logs start entry into SQLite with is_whatsapp = 1
 *   and captures call coordinates via CallLocationHelper.
 * - On call end (notification removed) or Missed call: updates final duration and call type in SQLite.
 */
class WhatsAppCallNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "WhatsAppCallListener"
        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

        @Volatile
        private var activeCallKey: String? = null
        @Volatile
        private var activeCaller: String? = null
        @Volatile
        private var activeStartTime: Long = 0L
        @Volatile
        private var activeConnectTime: Long = 0L
        @Volatile
        private var activeType: Int = 1 // 1=Incoming, 2=Outgoing, 3=Missed
        @Volatile
        private var locationCaptured: Boolean = false

        private const val PREFS_NAME = "call_logger_prefs"
        private const val KEY_WHATSAPP_DETECT_MODE = "whatsapp_detect_mode"

        fun isDetectModeEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_WHATSAPP_DETECT_MODE, true)
        }

        fun setDetectModeEnabled(context: Context, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_WHATSAPP_DETECT_MODE, enabled).apply()
        }

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val componentName = ComponentName(context, WhatsAppCallNotificationListener::class.java).flattenToString()
            return flat.contains(componentName)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (!isDetectModeEnabled(this)) return
        if (sbn == null || sbn.packageName !in WHATSAPP_PACKAGES) return

        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""

        val combined = "$title $text $subText".lowercase()
        val isCallCategory = notification.category == Notification.CATEGORY_CALL
        val isCallKeyword = combined.contains("voice call") ||
            combined.contains("video call") ||
            combined.contains("whatsapp call") ||
            combined.contains("ongoing call") ||
            combined.contains("incoming call") ||
            (isCallCategory && (combined.contains("calling") || combined.contains("ringing")))

        if (!isCallCategory && !isCallKeyword) return

        val now = System.currentTimeMillis()
        val caller = title.ifBlank { "WhatsApp Call" }

        // Handle "Missed voice/video call" notification
        if (combined.contains("missed")) {
            val missedStart = if (activeStartTime > 0L) activeStartTime else now
            val targetCaller = if (caller != "WhatsApp Call") caller else (activeCaller ?: caller)
            Thread {
                NativeDatabaseHelper.getInstance(applicationContext)
                    .recordWhatsAppCallEnd(targetCaller, missedStart, duration = 0L, type = 3)
                CallMonitorService.notifyFlutterCallLogged()
            }.start()
            resetState()
            Log.d(TAG, "WhatsApp missed call logged: $targetCaller")
            return
        }

        // Determine call direction (Incoming vs Outgoing)
        val detectedType = when {
            combined.contains("incoming") -> 1
            combined.contains("calling") || combined.contains("outgoing") || combined.contains("ringing") -> 2
            else -> activeType
        }

        // Start tracking if this is a new WhatsApp call
        if (activeCallKey == null || activeCallKey != sbn.key) {
            activeCallKey = sbn.key
            activeCaller = caller
            activeStartTime = now
            activeType = detectedType
            activeConnectTime = 0L
            locationCaptured = false

            Thread {
                NativeDatabaseHelper.getInstance(applicationContext)
                    .recordWhatsAppCallStart(caller, detectedType, now)
                CallMonitorService.notifyFlutterCallLogged()
            }.start()
            Log.d(TAG, "WhatsApp call started: caller=$caller, type=$detectedType, text=$text")
        }

        // Detect when call actually connects ("Ongoing" or timer like "00:01")
        val isOngoing = combined.contains("ongoing") ||
            Regex("\\b\\d{1,2}:\\d{2}\\b").containsMatchIn(text)
        if (isOngoing) {
            if (activeConnectTime == 0L) {
                activeConnectTime = now
            }
            if (!locationCaptured) {
                locationCaptured = true
                CallLocationHelper.captureLocationForCall(
                    applicationContext,
                    activeCaller ?: caller,
                    activeStartTime
                )
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (!isDetectModeEnabled(this)) return
        if (sbn == null || sbn.packageName !in WHATSAPP_PACKAGES) return
        if (activeCallKey != null && sbn.key == activeCallKey) {
            val endTime = System.currentTimeMillis()
            val caller = activeCaller ?: "WhatsApp Call"
            val start = if (activeStartTime > 0L) activeStartTime else endTime
            val duration = if (activeConnectTime > 0L) {
                maxOf(0L, (endTime - activeConnectTime) / 1000L)
            } else {
                0L
            }
            val finalType = activeType

            resetState()

            Thread {
                NativeDatabaseHelper.getInstance(applicationContext)
                    .recordWhatsAppCallEnd(caller, start, duration, finalType)
                CallMonitorService.notifyFlutterCallLogged()
            }.start()
            Log.d(TAG, "WhatsApp call ended: caller=$caller, duration=${duration}s, type=$finalType")
        }
    }

    private fun resetState() {
        activeCallKey = null
        activeCaller = null
        activeStartTime = 0L
        activeConnectTime = 0L
        activeType = 1
        locationCaptured = false
    }
}
