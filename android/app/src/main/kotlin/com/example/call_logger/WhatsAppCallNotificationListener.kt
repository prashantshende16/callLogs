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
        private const val SNAPCHAT_PACKAGE = "com.snapchat.android"
        private val SUPPORTED_PACKAGES = WHATSAPP_PACKAGES + SNAPCHAT_PACKAGE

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
        private var activeIsWhatsapp: Boolean = false
        @Volatile
        private var activeIsSnapchat: Boolean = false
        @Volatile
        private var locationCaptured: Boolean = false
        @Volatile
        private var recordingStarted: Boolean = false

        private const val PREFS_NAME = "call_logger_prefs"
        private const val KEY_WHATSAPP_DETECT_MODE = "whatsapp_detect_mode"
        private const val KEY_CHAT_DETECT_MODE = "chat_detect_mode"

        fun isDetectModeEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_WHATSAPP_DETECT_MODE, true)
        }

        fun setDetectModeEnabled(context: Context, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_WHATSAPP_DETECT_MODE, enabled).apply()
        }

        fun isChatDetectModeEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_CHAT_DETECT_MODE, true)
        }

        fun setChatDetectModeEnabled(context: Context, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_CHAT_DETECT_MODE, enabled).apply()
        }

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val componentName = ComponentName(context, WhatsAppCallNotificationListener::class.java).flattenToString()
            return flat.contains(componentName)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName !in SUPPORTED_PACKAGES) return

        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
            ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?: extractLastMessagingStyleText(extras)
            ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""

        val combined = "$title $text $subText".lowercase()
        val channelId = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            notification.channelId ?: ""
        } else {
            ""
        }
        val isSnapchatCallChannel = sbn.packageName == SNAPCHAT_PACKAGE && channelId.startsWith("talk_group")
        val isCallCategory = notification.category == Notification.CATEGORY_CALL
        val isCallKeyword = combined.contains("voice call") ||
            combined.contains("video call") ||
            combined.contains("audio call") ||
            combined.contains("whatsapp call") ||
            combined.contains("snapchat call") ||
            combined.contains("ongoing call") ||
            combined.contains("incoming call") ||
            combined.contains("outgoing call") ||
            combined.contains("tap to return to call") ||
            combined.contains("missed call") ||
            combined.contains("missed voice") ||
            combined.contains("missed video") ||
            combined.contains("missed audio") ||
            isSnapchatCallChannel ||
            (isCallCategory && (combined.contains("calling") || combined.contains("ringing")))

        val isWhatsapp = sbn.packageName in WHATSAPP_PACKAGES
        val isSnapchat = sbn.packageName == SNAPCHAT_PACKAGE

        if (!isCallCategory && !isCallKeyword) {
            // Capture incoming chat message notification (if enabled & not a group summary/system notice)
            if (isChatDetectModeEnabled(this)) {
                handleChatNotification(sbn, notification, title, text, isWhatsapp, isSnapchat)
            }
            return
        }

        if (!isDetectModeEnabled(this)) return

        val now = System.currentTimeMillis()
        val defaultLabel = if (isSnapchat) "Snapchat Call" else "WhatsApp Call"
        val caller = title.ifBlank { defaultLabel }

        // Handle "Missed voice/video/audio call" notification
        if (combined.contains("missed")) {
            val missedStart = if (activeStartTime > 0L) activeStartTime else now
            val targetCaller = if (caller != defaultLabel) caller else (activeCaller ?: caller)
            Thread {
                NativeDatabaseHelper.getInstance(applicationContext)
                    .recordSocialCallEnd(targetCaller, missedStart, duration = 0L, type = 3, isWhatsapp = isWhatsapp, isSnapchat = isSnapchat)
                CallMonitorService.notifyFlutterCallLogged()
            }.start()
            resetState()
            Log.d(TAG, "Social missed call logged: $targetCaller (wa=$isWhatsapp, snap=$isSnapchat)")
            return
        }

        // Determine call direction (Incoming vs Outgoing)
        val detectedType = when {
            combined.contains("incoming") -> 1
            combined.contains("calling") || combined.contains("outgoing") || combined.contains("ringing") -> 2
            else -> activeType
        }

        // Start tracking if this is a new WhatsApp or Snapchat call
        if (activeCallKey == null || activeCallKey != sbn.key) {
            activeCallKey = sbn.key
            activeCaller = caller
            activeStartTime = now
            activeType = detectedType
            activeIsWhatsapp = isWhatsapp
            activeIsSnapchat = isSnapchat
            activeConnectTime = 0L
            locationCaptured = false
            recordingStarted = false

            Thread {
                NativeDatabaseHelper.getInstance(applicationContext)
                    .recordSocialCallStart(caller, detectedType, now, isWhatsapp = isWhatsapp, isSnapchat = isSnapchat)
                CallMonitorService.notifyFlutterCallLogged()
            }.start()
            Log.d(TAG, "Social call started: caller=$caller, wa=$isWhatsapp, snap=$isSnapchat, type=$detectedType, text=$text")
        }

        // Detect when call actually connects ("Ongoing" or timer like "00:01")
        val isOngoing = combined.contains("ongoing") ||
            combined.contains("tap to return to call") ||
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
            if (!recordingStarted) {
                recordingStarted = true
                val targetName = activeCaller ?: caller
                val started = CallAccessibilityService.instance?.startCallRecording(targetName)
                    ?: CallAudioRecorder.startRecording(applicationContext, targetName)
                Log.d(TAG, "Social call audio recording started=$started for $targetName")
            }
        }
    }

    private fun handleChatNotification(
        sbn: StatusBarNotification,
        notification: Notification,
        title: String,
        text: String,
        isWhatsapp: Boolean,
        isSnapchat: Boolean
    ) {
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (title.isBlank() || text.isBlank()) return

        val lowerText = text.lowercase()
        val lowerTitle = title.lowercase()
        val isNoise = lowerText.contains("checking for new messages") ||
            (lowerText.contains("new messages") && Regex("^\\d+\\s+new\\s+messages").containsMatchIn(lowerText)) ||
            (lowerTitle == "whatsapp" && lowerText.contains("messages from")) ||
            lowerText.contains("is typing") ||
            lowerText == "typing..." ||
            lowerText.contains("backup in progress") ||
            lowerText.contains("backing up") ||
            lowerText.contains("whatsapp web") ||
            lowerText.contains("currently active") ||
            lowerText.contains("sending ")

        if (isNoise) return

        val appName = when {
            sbn.packageName == "com.whatsapp.w4b" -> "WhatsApp Business"
            isWhatsapp -> "WhatsApp"
            isSnapchat -> "Snapchat"
            else -> "App"
        }
        val ts = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis()
        Thread {
            NativeDatabaseHelper.getInstance(applicationContext)
                .insertChatMessage(appName, title, text, ts, sbn.packageName)
        }.start()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (!isDetectModeEnabled(this)) return
        if (sbn == null || sbn.packageName !in SUPPORTED_PACKAGES) return
        if (activeCallKey != null && sbn.key == activeCallKey) {
            val endTime = System.currentTimeMillis()
            val isWa = activeIsWhatsapp
            val isSnap = activeIsSnapchat
            val defaultLabel = if (isSnap) "Snapchat Call" else "WhatsApp Call"
            val caller = activeCaller ?: defaultLabel
            val start = if (activeStartTime > 0L) activeStartTime else endTime
            val duration = if (activeConnectTime > 0L) {
                maxOf(0L, (endTime - activeConnectTime) / 1000L)
            } else {
                0L
            }
            val finalType = activeType
            val wasRecording = recordingStarted

            resetState()

            Thread {
                val recordedPath = if (wasRecording) {
                    CallAccessibilityService.instance?.stopCallRecording()
                        ?: CallAudioRecorder.stopRecording()
                } else {
                    null
                }
                val db = NativeDatabaseHelper.getInstance(applicationContext)
                db.recordSocialCallEnd(caller, start, duration, finalType, isWhatsapp = isWa, isSnapchat = isSnap)
                if (!recordedPath.isNullOrBlank()) {
                    db.updateAudioPath(caller, start, recordedPath)
                }
                CallMonitorService.notifyFlutterCallLogged()
            }.start()
            Log.d(TAG, "Social call ended: caller=$caller, wa=$isWa, snap=$isSnap, duration=${duration}s, type=$finalType")
        }
    }

    private fun extractLastMessagingStyleText(extras: android.os.Bundle): String? {
        return try {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
            if (messages.isEmpty()) return null
            val lastBundle = messages.lastOrNull() as? android.os.Bundle ?: return null
            lastBundle.getCharSequence("text")?.toString()?.trim()
        } catch (_: Exception) {
            null
        }
    }

    private fun resetState() {
        activeCallKey = null
        activeCaller = null
        activeStartTime = 0L
        activeConnectTime = 0L
        activeType = 1
        activeIsWhatsapp = false
        activeIsSnapchat = false
        locationCaptured = false
        recordingStarted = false
    }
}
