package com.example.call_logger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * CallStateReceiver
 *
 * Static broadcast receiver triggered on PHONE_STATE and NEW_OUTGOING_CALL even when app is closed.
 * Intercepts real-time call lifecycle:
 * - STEP 1 (Instant capture): The millisecond the phone rings (incoming) or user dials (outgoing),
 *   extracts the number and immediately writes it into SQLite call_records before the call even connects or ends.
 * - STEP 2 (Lifecycle update): When call connects and terminates (IDLE), uses goAsync() and WakeLock
 *   to rapidly poll system CallLog, updating the exact duration and type, or falls back to calculated elapsed time.
 */
class CallStateReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "CallStateReceiver"

        @Volatile
        var activeCallNumber: String? = null
        @Volatile
        var activeCallStartTime: Long = 0L
        @Volatile
        var activeCallConnectTime: Long = 0L
        @Volatile
        var activeCallType: Int = 1 // 1 = Incoming, 2 = Outgoing

        var callEventListener: ((Map<String, Any?>) -> Unit)? = null

        fun notifyFlutter(data: Map<String, Any?>) {
            Handler(Looper.getMainLooper()).post {
                callEventListener?.invoke(data)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d(TAG, "onReceive action=$action")

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "CallLogKeeper:ReceiverWakeLock"
        )
        wakeLock?.acquire(20000L) // 20 seconds max for multi-stage audio detection

        // Ensure CallMonitorService is alive if monitoring is enabled in preferences
        ensureServiceRunning(context)

        try {
            // =========================================================================
            // CASE A: NEW OUTGOING CALL (User dials a number in the phone dialer)
            // =========================================================================
            if (action == Intent.ACTION_NEW_OUTGOING_CALL || action == "android.intent.action.NEW_OUTGOING_CALL") {
                val outgoingNumber = intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)
                    ?: intent.getStringExtra("android.intent.extra.PHONE_NUMBER")
                    ?: intent.extras?.getString("phoneNumber")

                Log.d(TAG, "ACTION_NEW_OUTGOING_CALL detected. Number: $outgoingNumber")
                if (!outgoingNumber.isNullOrBlank()) {
                    val now = System.currentTimeMillis()
                    activeCallNumber = outgoingNumber.trim()
                    activeCallType = 2 // Outgoing
                    activeCallStartTime = now
                    activeCallConnectTime = 0L

                    // STEP 1: IMMEDIATELY insert outgoing dialed number into SQLite
                    val helper = NativeDatabaseHelper.getInstance(context)
                    helper.recordCallStart(activeCallNumber!!, type = 2, timestamp = now)
                    CallMonitorService.notifyFlutterCallLogged()

                    notifyFlutter(mapOf(
                        "event" to "dialing",
                        "number" to activeCallNumber
                    ))
                }
                return
            }

            // =========================================================================
            // CASE B: PHONE STATE CHANGED (RINGING, OFFHOOK, IDLE)
            // =========================================================================
            if (action == TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
                val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
                val rawNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                    ?: intent.getStringExtra("incoming_number")
                    ?: intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)
                    ?: intent.getStringExtra("android.intent.extra.PHONE_NUMBER")
                    ?: intent.extras?.getString("phoneNumber")

                Log.d(TAG, "PHONE_STATE_CHANGED: state=$stateStr, rawNumber=$rawNumber, activeNumber=$activeCallNumber")

                // Forward raw event to Flutter if Flutter is alive
                notifyFlutter(mapOf(
                    "event" to when (stateStr) {
                        TelephonyManager.EXTRA_STATE_RINGING -> "ringing"
                        TelephonyManager.EXTRA_STATE_OFFHOOK -> "connected"
                        TelephonyManager.EXTRA_STATE_IDLE -> "ended"
                        else -> "idle"
                    },
                    "number" to (rawNumber ?: activeCallNumber ?: "Unknown")
                ))

                when (stateStr) {
                    // -------------------------------------------------------------
                    // 1. INCOMING CALL DETECTED (RINGING) - STEP 1 (Instant capture)
                    // -------------------------------------------------------------
                    TelephonyManager.EXTRA_STATE_RINGING -> {
                        val now = System.currentTimeMillis()
                        val number = if (!rawNumber.isNullOrBlank()) rawNumber.trim() else "Unknown"

                        activeCallNumber = number
                        activeCallType = 1 // Incoming
                        activeCallStartTime = now
                        activeCallConnectTime = 0L

                        if (number != "Unknown") {
                            // STEP 1: Immediately insert incoming number into SQLite
                            val helper = NativeDatabaseHelper.getInstance(context)
                            helper.recordCallStart(number, type = 1, timestamp = now)
                            CallMonitorService.notifyFlutterCallLogged()
                            Log.d(TAG, "STEP 1: Recorded incoming call ringing number: $number into SQLite")
                        }
                    }

                    // -------------------------------------------------------------
                    // 2. CALL CONNECTED / OFFHOOK
                    // -------------------------------------------------------------
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                        val now = System.currentTimeMillis()
                        if (activeCallConnectTime == 0L) {
                            activeCallConnectTime = now
                        }
                        if (activeCallStartTime == 0L) {
                            activeCallStartTime = now
                        }

                        // If number was discovered during OFFHOOK (e.g. outgoing call without NEW_OUTGOING_CALL)
                        if (!rawNumber.isNullOrBlank() && (activeCallNumber == null || activeCallNumber == "Unknown")) {
                            activeCallNumber = rawNumber.trim()
                            val helper = NativeDatabaseHelper.getInstance(context)
                            helper.recordCallStart(activeCallNumber!!, type = activeCallType, timestamp = activeCallStartTime)
                            CallMonitorService.notifyFlutterCallLogged()
                        }

                        // Method 2: Prefer CallAccessibilityService context (exempt from Android 10-14 background mic muting),
                        // otherwise fall back to CallMonitorService FGS.
                        val accSvc = CallAccessibilityService.instance
                        if (accSvc != null) {
                            accSvc.startCallRecording(activeCallNumber)
                        } else {
                            try {
                                val recIntent = Intent(context, CallMonitorService::class.java).apply {
                                    setAction(CallMonitorService.ACTION_START_RECORDING)
                                    putExtra(CallMonitorService.EXTRA_CALL_NUMBER, activeCallNumber)
                                }
                                ContextCompat.startForegroundService(context, recIntent)
                            } catch (e: Exception) {
                                Log.w(TAG, "Could not start recording via FGS, trying direct: ${e.message}")
                                CallAudioRecorder.startRecording(context.applicationContext, activeCallNumber)
                            }
                        }

                        // Capture call coordinates (Device GPS/Network if on, else Wi-Fi / Mobile IP)
                        CallLocationHelper.captureLocationForCall(
                            context.applicationContext,
                            activeCallNumber,
                            activeCallStartTime
                        )

                        Log.d(TAG, "Call OFFHOOK connected at $now for $activeCallNumber")
                    }

                    // -------------------------------------------------------------
                    // 3. CALL ENDED / TERMINATED (IDLE) - STEP 2 (Duration & Update)
                    // -------------------------------------------------------------
                    TelephonyManager.EXTRA_STATE_IDLE -> {
                        Log.d(TAG, "Call IDLE ended. Beginning Step 2 capture and update.")
                        val recordedAudioPath = CallAudioRecorder.stopRecording()
                        val pendingResult = goAsync()
                        val targetNumber = activeCallNumber
                        val callStart = activeCallStartTime
                        val callConnect = activeCallConnectTime
                        val callType = activeCallType

                        Thread {
                            try {
                                val referenceTime = System.currentTimeMillis()
                                val helper = NativeDatabaseHelper.getInstance(context)
                                var captured = false

                                // Rapidly poll system CallLog every 200ms for up to 4 seconds
                                for (attempt in 0..20) {
                                    if (attempt > 0) Thread.sleep(200)
                                    val count = helper.syncRecentCallFromSystem(referenceTime)
                                    if (count > 0) {
                                        Log.d(TAG, "STEP 2 SUCCESS: Captured/updated call on attempt $attempt")
                                        captured = true
                                        CallMonitorService.notifyFlutterCallLogged()
                                        break
                                    }
                                }

                                if (!captured) {
                                    // Fallback: sync last 5 calls
                                    val count = helper.syncHistoricalCalls(5)
                                    if (count > 0) {
                                        captured = true
                                        CallMonitorService.notifyFlutterCallLogged()
                                    }
                                }

                                // If system CallLog was deleted before poll or empty, apply local calculated duration
                                if (!captured && !targetNumber.isNullOrBlank() && targetNumber != "Unknown" && callStart > 0L) {
                                    val duration = if (callConnect > 0L) (System.currentTimeMillis() - callConnect) / 1000L else 0L
                                    Log.d(TAG, "Applying fallback calculated duration=$duration for $targetNumber")
                                    helper.updateFallbackDuration(targetNumber, callStart, duration)
                                    CallMonitorService.notifyFlutterCallLogged()
                                }

                                // STEP 3: Scan, copy to app storage, and link audio recording to SQLite with multi-stage retry
                                try {
                                    var scanNumber = targetNumber
                                    var startRef = if (callStart > 0L) callStart else referenceTime - 60_000L
                                    var endRef = referenceTime

                                    // If number wasn't delivered in broadcast, get exact number & timestamps from Step 2 DB record
                                    if (scanNumber.isNullOrBlank() || scanNumber == "Unknown") {
                                        val latest = helper.getLatestCall()
                                        if (latest != null) {
                                            scanNumber = latest["number"] as? String
                                            val dbDate = (latest["date"] as? Long) ?: 0L
                                            val dbDur = (latest["duration"] as? Long) ?: 0L
                                            if (dbDate > 0L) {
                                                startRef = dbDate
                                                endRef = dbDate + (dbDur * 1000L)
                                            }
                                        }
                                    }

                                    // Priority 1: Scan & copy Android system/dialer 2-way recording (has both sender + receiver voices)
                                    val retryDelays = listOf(1500L, 2500L, 3500L, 4500L) // Multi-stage polling up to 12 seconds
                                    var copiedPath: String? = null

                                    for ((index, delay) in retryDelays.withIndex()) {
                                        Thread.sleep(delay)
                                        copiedPath = NativeAudioScanner.scanAndAttachRecording(
                                            context,
                                            scanNumber,
                                            startRef,
                                            maxOf(endRef, System.currentTimeMillis())
                                        )
                                        if (copiedPath != null) {
                                            Log.d(TAG, "System 2-way recording linked on attempt ${index + 1}: $copiedPath")
                                            if (!recordedAudioPath.isNullOrBlank()) {
                                                try { java.io.File(recordedAudioPath).delete() } catch (_: Exception) {}
                                            }
                                            CallMonitorService.notifyFlutterCallLogged()
                                            break
                                        }
                                    }

                                    // Priority 2: Fallback to mic .mp3 only if no system recording was found
                                    if (copiedPath == null && !recordedAudioPath.isNullOrBlank()) {
                                        val finalPath = NativeAudioScanner.renameRecordingWithNumber(recordedAudioPath, scanNumber, startRef)
                                        helper.updateAudioPath(scanNumber, startRef, finalPath)
                                        Log.d(TAG, "Fallback mic .mp3 attached to call: $finalPath")
                                        CallMonitorService.notifyFlutterCallLogged()
                                    }
                                } catch (e: Exception) {
                                    Log.w(TAG, "Voice recording scan error: ${e.message}")
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error in async call capture: ${e.message}", e)
                            } finally {
                                // Reset companion call tracking
                                activeCallNumber = null
                                activeCallStartTime = 0L
                                activeCallConnectTime = 0L
                                activeCallType = 1

                                try {
                                    if (wakeLock?.isHeld == true) {
                                        wakeLock.release()
                                    }
                                } catch (_: Exception) {}
                                pendingResult.finish()
                                Log.d(TAG, "CallStateReceiver Step 2 completed successfully")
                            }
                        }.start()
                        return // Don't release wakeLock here; thread will release it
                    }
                }
            }
        } finally {
            try {
                if (wakeLock?.isHeld == true && intent.getStringExtra(TelephonyManager.EXTRA_STATE) != TelephonyManager.EXTRA_STATE_IDLE) {
                    wakeLock?.release()
                }
            } catch (_: Exception) {}
        }
    }

    private fun ensureServiceRunning(context: Context) {
        val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val isMonitoringEnabled = prefs.getBoolean("flutter.is_monitoring_enabled", true)
        if (isMonitoringEnabled && !CallMonitorService.isServiceRunning) {
            try {
                val serviceIntent = Intent(context, CallMonitorService::class.java).apply {
                    action = CallMonitorService.ACTION_START
                }
                ContextCompat.startForegroundService(context, serviceIntent)
                Log.d(TAG, "Ensured CallMonitorService is running from receiver")
            } catch (e: Exception) {
                Log.w(TAG, "Could not start CallMonitorService: ${e.message}")
            }
        }
    }
}
