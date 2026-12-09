package com.example.call_logger

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * CallMonitorService
 *
 * Transparent background foreground service for "Call Log Keeper".
 * Displays a persistent, visible ongoing notification while monitoring calls.
 * Uses:
 * 1. ContentObserver on CallLog.Calls.CONTENT_URI for instant write detection
 * 2. TelephonyCallback (Android 12+) and PhoneStateListener for real-time call state transitions
 * 3. onTaskRemoved restart mechanism to persist even when app is swiped away from Recents
 */
class CallMonitorService : Service() {

    companion object {
        private const val TAG = "CallMonitorService"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "call_log_keeper_channel"

        const val ACTION_START = "ACTION_START_MONITORING"
        const val ACTION_STOP = "ACTION_STOP_MONITORING"
        const val ACTION_START_RECORDING = "ACTION_START_CALL_RECORDING"
        const val EXTRA_CALL_NUMBER = "extra_call_number"

        var isServiceRunning = false
            private set

        var onCallLoggedListener: (() -> Unit)? = null

        fun notifyFlutterCallLogged() {
            Handler(Looper.getMainLooper()).post {
                onCallLoggedListener?.invoke()
            }
        }
    }

    private lateinit var telephonyManager: TelephonyManager
    private var lastState = TelephonyManager.CALL_STATE_IDLE
    private var wasRinging = false
    private val handler = Handler(Looper.getMainLooper())
    private var callLogObserver: ContentObserver? = null
    private var isTelephonyRegistered = false

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "CallMonitorService onCreate: Starting foreground notification")
        startForegroundNotification()
        isServiceRunning = true

        // Register ContentObserver on system CallLog to immediately detect new entries
        registerCallLogObserver()

        // Register Telephony callback / listener safely (only if READ_PHONE_STATE is granted)
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        registerTelephonyListener()

        // Start real-time FileObserver & MediaStore watcher for system call recordings
        CallRecordingWatcher.start(this)
    }

    private fun registerTelephonyListener() {
        if (isTelephonyRegistered) return
        val hasPhoneState = ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.READ_PHONE_STATE
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) {
            Log.w(TAG, "READ_PHONE_STATE not granted yet; deferring telephony listener registration.")
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                telephonyManager.registerTelephonyCallback(
                    mainExecutor,
                    object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                        override fun onCallStateChanged(state: Int) = handleState(state, null)
                    }
                )
            } else {
                @Suppress("DEPRECATION")
                telephonyManager.listen(object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, number: String?) = handleState(state, number)
                }, PhoneStateListener.LISTEN_CALL_STATE)
            }
            isTelephonyRegistered = true
            Log.d(TAG, "Registered Telephony listener successfully")
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException registering telephony listener: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Error registering telephony listener: ${e.message}")
        }
    }

    private fun registerCallLogObserver() {
        try {
            callLogObserver = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    Log.d(TAG, "CallLog ContentObserver triggered: uri=$uri")
                    Thread {
                        val helper = NativeDatabaseHelper.getInstance(this@CallMonitorService)
                        val count = helper.syncRecentCallFromSystem()
                        if (count > 0) {
                            Log.d(TAG, "ContentObserver successfully synced recent call")
                            notifyFlutterCallLogged()
                        }
                    }.start()
                }
            }
            contentResolver.registerContentObserver(
                CallLog.Calls.CONTENT_URI,
                true,
                callLogObserver!!
            )
            Log.d(TAG, "Registered CallLog ContentObserver successfully")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register CallLog ContentObserver: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.d(TAG, "Stopping CallMonitorService on user request")
            CallAudioRecorder.stopRecording()
            isServiceRunning = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        isServiceRunning = true
        startForegroundNotification()
        registerTelephonyListener()
        if (intent?.action == ACTION_START_RECORDING) {
            val number = intent.getStringExtra(EXTRA_CALL_NUMBER) ?: CallStateReceiver.activeCallNumber
            CallAudioRecorder.startRecording(applicationContext, number)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "onTaskRemoved: App swiped from Recents. Ensuring service persistence.")
        val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
        val isMonitoringEnabled = prefs.getBoolean("flutter.is_monitoring_enabled", true)
        if (isMonitoringEnabled) {
            val restartIntent = Intent(applicationContext, CallMonitorService::class.java).apply {
                action = ACTION_START
            }
            val pendingIntent = PendingIntent.getService(
                applicationContext,
                101,
                restartIntent,
                PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            alarmManager?.set(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + 1000,
                pendingIntent
            )
        }
    }

    private fun handleState(state: Int, number: String?) {
        Log.d(TAG, "handleState: state=$state, lastState=$lastState, wasRinging=$wasRinging, number=$number")
        val now = System.currentTimeMillis()

        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                wasRinging = true
                if (!number.isNullOrBlank()) {
                    CallStateReceiver.activeCallNumber = number.trim()
                    CallStateReceiver.activeCallType = 1
                    CallStateReceiver.activeCallStartTime = now

                    // STEP 1: Insert incoming number immediately on ring
                    Thread {
                        val helper = NativeDatabaseHelper.getInstance(this)
                        helper.recordCallStart(number.trim(), type = 1, timestamp = now)
                        notifyFlutterCallLogged()
                    }.start()
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (CallStateReceiver.activeCallConnectTime == 0L) {
                    CallStateReceiver.activeCallConnectTime = now
                }
                if (CallStateReceiver.activeCallStartTime == 0L) {
                    CallStateReceiver.activeCallStartTime = now
                }
                if (!number.isNullOrBlank() && CallStateReceiver.activeCallNumber == null) {
                    CallStateReceiver.activeCallNumber = number.trim()
                    Thread {
                        val helper = NativeDatabaseHelper.getInstance(this)
                        helper.recordCallStart(number.trim(), type = CallStateReceiver.activeCallType, timestamp = now)
                        notifyFlutterCallLogged()
                    }.start()
                }
                // Capture call coordinates (Device GPS/Network if on, else Wi-Fi / Mobile IP)
                CallLocationHelper.captureLocationForCall(
                    applicationContext,
                    CallStateReceiver.activeCallNumber ?: number,
                    CallStateReceiver.activeCallStartTime
                )

                // Method 2: Prefer CallAccessibilityService context if enabled, else start via FGS
                val accSvc = CallAccessibilityService.instance
                if (accSvc != null) {
                    accSvc.startCallRecording(CallStateReceiver.activeCallNumber ?: number)
                } else {
                    startForegroundNotification()
                    CallAudioRecorder.startRecording(applicationContext, CallStateReceiver.activeCallNumber ?: number)
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (lastState != TelephonyManager.CALL_STATE_IDLE) {
                    val referenceTime = System.currentTimeMillis()
                    val recordedAudioPath = CallAudioRecorder.stopRecording()
                    // STEP 2: Rapid poll to capture the newly logged call & update duration
                    Thread {
                        val helper = NativeDatabaseHelper.getInstance(this)
                        var captured = false
                        for (i in 0..15) {
                            if (i > 0) Thread.sleep(250)
                            val count = helper.syncRecentCallFromSystem(referenceTime)
                            if (count > 0) {
                                Log.d(TAG, "Captured call from handleState IDLE on attempt $i")
                                notifyFlutterCallLogged()
                                captured = true
                                break
                            }
                        }
                        if (!captured && CallStateReceiver.activeCallNumber != null && CallStateReceiver.activeCallStartTime > 0L) {
                            val duration = if (CallStateReceiver.activeCallConnectTime > 0L) {
                                (System.currentTimeMillis() - CallStateReceiver.activeCallConnectTime) / 1000L
                            } else 0L
                            helper.updateFallbackDuration(CallStateReceiver.activeCallNumber!!, CallStateReceiver.activeCallStartTime, duration)
                            notifyFlutterCallLogged()
                        }

                        // Scan, copy to app storage, and link audio recording with multi-stage retry
                        try {
                            var startRef = if (CallStateReceiver.activeCallStartTime > 0L) CallStateReceiver.activeCallStartTime else referenceTime - 60_000L
                            var endRef = referenceTime
                            var targetNumber = CallStateReceiver.activeCallNumber

                            if (targetNumber.isNullOrBlank() || targetNumber == "Unknown") {
                                val latest = helper.getLatestCall()
                                if (latest != null) {
                                    targetNumber = latest["number"] as? String
                                    val dbDate = (latest["date"] as? Long) ?: 0L
                                    val dbDur = (latest["duration"] as? Long) ?: 0L
                                    if (dbDate > 0L) {
                                        startRef = dbDate
                                        endRef = dbDate + (dbDur * 1000L)
                                    }
                                }
                            }

                            // Priority 1: Scan & copy Android system/dialer 2-way call recording (has both sender + receiver voices)
                            val retryDelays = listOf(1500L, 2500L, 3500L, 4500L)
                            var copiedPath: String? = null

                            for ((index, delay) in retryDelays.withIndex()) {
                                Thread.sleep(delay)
                                copiedPath = NativeAudioScanner.scanAndAttachRecording(
                                    this@CallMonitorService,
                                    targetNumber,
                                    startRef,
                                    maxOf(endRef, System.currentTimeMillis())
                                )
                                if (copiedPath != null) {
                                    Log.d(TAG, "System 2-way recording linked on attempt ${index + 1}: $copiedPath")
                                    if (!recordedAudioPath.isNullOrBlank()) {
                                        try { java.io.File(recordedAudioPath).delete() } catch (_: Exception) {}
                                    }
                                    notifyFlutterCallLogged()
                                    break
                                }
                            }

                            // Priority 2: Fallback to mic .mp3 only if no system recording was found
                            if (copiedPath == null && !recordedAudioPath.isNullOrBlank()) {
                                val finalPath = NativeAudioScanner.renameRecordingWithNumber(recordedAudioPath, targetNumber, startRef)
                                helper.updateAudioPath(targetNumber, startRef, finalPath)
                                Log.d(TAG, "Fallback mic .mp3 linked in service: $finalPath")
                                notifyFlutterCallLogged()
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Audio recording scan error in service: ${e.message}")
                        }
                    }.start()
                    wasRinging = false
                }
            }
        }
        lastState = state
    }

    private fun startForegroundNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasMic = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED

            val hasLoc = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED

            var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMic) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (hasLoc) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }

            try {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } catch (e: SecurityException) {
                Log.w(TAG, "Starting FGS with $fgsType failed, falling back: ${e.message}")
                try {
                    var fallbackType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMic) {
                        fallbackType = fallbackType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                    if (hasLoc) {
                        fallbackType = fallbackType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                    }
                    startForeground(NOTIFICATION_ID, notification, fallbackType)
                } catch (e2: Exception) {
                    Log.e(TAG, "Failed to start foreground service with fallback: ${e2.message}")
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val channelId = CHANNEL_ID
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Android Services",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background services running"
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val iconRes = resources.getIdentifier("ic_gear_setting", "drawable", packageName).let {
            if (it != 0) it else resources.getIdentifier("ic_call_service", "drawable", packageName)
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("Android Services is running")
                .setContentText("Background service active")
                .setSmallIcon(if (iconRes != 0) iconRes else android.R.drawable.ic_menu_preferences)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Android Services is running")
                .setContentText("Background service active")
                .setSmallIcon(if (iconRes != 0) iconRes else android.R.drawable.ic_menu_preferences)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        }
    }

    override fun onDestroy() {
        isServiceRunning = false
        CallAudioRecorder.stopRecording()
        CallRecordingWatcher.stop(this)
        Log.d(TAG, "CallMonitorService destroyed")
        callLogObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
