package com.example.call_logger

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * CallRecordingWatcher
 *
 * Real-time watcher that traces new system/dialer call recording files the moment
 * Android finishes writing them to storage or indexing them in MediaStore:
 * 1. FileObserver on all OEM call recording directories (CLOSE_WRITE / MOVED_TO)
 * 2. ContentObserver on MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
 *
 * Automatically copies newly created system recordings into app storage and links them
 * to the corresponding call record in SQLite.
 */
object CallRecordingWatcher {

    private const val TAG = "CallRecordingWatcher"

    private val fileObservers = mutableListOf<FileObserver>()
    private var mediaObserver: ContentObserver? = null
    @Volatile
    private var isStarted = false
    @Volatile
    private var lastHandledPath: String? = null
    @Volatile
    private var lastHandledTimeMs: Long = 0L
    @Volatile
    private var lastSystemAttachedCallDate: Long = 0L

    @Synchronized
    fun start(context: Context) {
        if (isStarted) return
        val appContext = context.applicationContext
        isStarted = true

        // 1. Watch OEM recording directories with FileObserver
        val watchDirs = (NativeAudioScanner.BASE_SEARCH_DIRS + listOf(
            "/storage/emulated/0/Recordings/Calls",
            "/storage/emulated/0/Recordings/Calls/Incoming",
            "/storage/emulated/0/Recordings/Calls/Outgoing"
        )).distinct()

        for (dirPath in watchDirs) {
            val dir = File(dirPath)
            if (dir.exists() && dir.isDirectory) {
                registerDirObserver(appContext, dir)
            }
        }

        // 2. Watch MediaStore.Audio.Media for newly indexed recordings
        try {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    handleMediaStoreChange(appContext)
                }
            }
            appContext.contentResolver.registerContentObserver(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            mediaObserver = observer
            Log.d(TAG, "Registered MediaStore.Audio ContentObserver")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register MediaStore ContentObserver: ${e.message}")
        }
    }

    @Synchronized
    fun stop(context: Context) {
        isStarted = false
        for (obs in fileObservers) {
            try {
                obs.stopWatching()
            } catch (_: Exception) {}
        }
        fileObservers.clear()

        mediaObserver?.let {
            try {
                context.applicationContext.contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {}
        }
        mediaObserver = null
    }

    private fun registerDirObserver(context: Context, dir: File) {
        try {
            val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
            val observer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                object : FileObserver(dir, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (!path.isNullOrBlank()) {
                            handleNewFile(context, File(dir, path))
                        }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                object : FileObserver(dir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (!path.isNullOrBlank()) {
                            handleNewFile(context, File(dir, path))
                        }
                    }
                }
            }
            observer.startWatching()
            fileObservers.add(observer)
            Log.d(TAG, "Watching directory: ${dir.absolutePath}")
        } catch (e: Exception) {
            Log.w(TAG, "Could not watch ${dir.absolutePath}: ${e.message}")
        }
    }

    private fun handleNewFile(context: Context, file: File) {
        if (!NativeAudioScanner.isAudioFile(file)) return
        val now = System.currentTimeMillis()
        if (file.absolutePath == lastHandledPath && (now - lastHandledTimeMs) < 5_000L) {
            return
        }
        lastHandledPath = file.absolutePath
        lastHandledTimeMs = now

        Thread {
            try {
                Thread.sleep(500) // Allow dialer to finish flushing headers
                if (!file.exists() || file.length() < 512) return@Thread

                val helper = NativeDatabaseHelper.getInstance(context)
                val latest = helper.getLatestCall() ?: return@Thread
                val callDate = (latest["date"] as? Long) ?: 0L
                val callDur = (latest["duration"] as? Long) ?: 0L
                val callNumber = (latest["number"] as? String) ?: ""
                val existingAudio = (latest["audio_path"] as? String) ?: ""

                // Only attach if the call occurred recently (within 10 minutes)
                // and doesn't already have a system-copied backup_ recording
                val callEnd = callDate + (callDur * 1000L)
                if (callDate > 0 && (now - callEnd) <= 10 * 60_000L && lastSystemAttachedCallDate != callDate) {
                    val copied = NativeAudioScanner.backupFileToAppStorage(context, file, callNumber)
                    if (!copied.isNullOrBlank()) {
                        lastSystemAttachedCallDate = callDate
                        helper.updateAudioPath(callNumber, callDate, copied)
                        Log.d(TAG, "FileObserver copied & linked system recording: $copied")
                        CallMonitorService.notifyFlutterCallLogged()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error in FileObserver handler: ${e.message}")
            }
        }.start()
    }

    private fun handleMediaStoreChange(context: Context) {
        val now = System.currentTimeMillis()
        if ((now - lastHandledTimeMs) < 2_000L) return
        lastHandledTimeMs = now

        Thread {
            try {
                Thread.sleep(600)
                val helper = NativeDatabaseHelper.getInstance(context)
                val latest = helper.getLatestCall() ?: return@Thread
                val callDate = (latest["date"] as? Long) ?: 0L
                val callDur = (latest["duration"] as? Long) ?: 0L
                val callNumber = (latest["number"] as? String) ?: ""
                val existingAudio = (latest["audio_path"] as? String) ?: ""

                val callEnd = callDate + (callDur * 1000L)
                if (callDate > 0 && (System.currentTimeMillis() - callEnd) <= 10 * 60_000L && lastSystemAttachedCallDate != callDate) {
                    val copied = NativeAudioScanner.findRecordingForCall(
                        context,
                        callNumber,
                        callDate,
                        maxOf(callEnd, System.currentTimeMillis())
                    )
                    if (!copied.isNullOrBlank()) {
                        lastSystemAttachedCallDate = callDate
                        helper.updateAudioPath(callNumber, callDate, copied)
                        Log.d(TAG, "MediaStore observer copied & linked system recording: $copied")
                        CallMonitorService.notifyFlutterCallLogged()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error in MediaStore observer handler: ${e.message}")
            }
        }.start()
    }
}
