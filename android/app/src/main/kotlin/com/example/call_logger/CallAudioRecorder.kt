package com.example.call_logger

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File

/**
 * CallAudioRecorder
 *
 * Built-in background call voice recorder (Method 2).
 * Automatically starts recording when a call connects (OFFHOOK) and stops when it ends (IDLE),
 * saving the audio file directly into the app's protected recordings directory as .mp3.
 *
 * Probes AudioSources (VOICE_RECOGNITION -> VOICE_COMMUNICATION -> MIC -> CAMCORDER)
 * if the first source returns 0 amplitude, and discards completely silent files.
 */
object CallAudioRecorder {

    private const val TAG = "CallAudioRecorder"

    private var mediaRecorder: MediaRecorder? = null
    private var currentFilePath: String? = null
    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    private var peakAmplitude: Int = 0
    private var monitorThread: Thread? = null

    @Synchronized
    fun startRecording(context: Context, number: String?): Boolean {
        if (isRecording) {
            Log.d(TAG, "Already recording: $currentFilePath")
            return true
        }

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; cannot start background recorder.")
            return false
        }

        val appContext = context.applicationContext
        val recordingsDir = File(appContext.getExternalFilesDir(null), "recordings").apply {
            if (!exists()) mkdirs()
            File(this, ".nomedia").let { if (!it.exists()) try { it.createNewFile() } catch (_: Exception) {} }
        }
        val safeNumber = (number ?: "call").replace(Regex("[^0-9+]"), "").ifEmpty { "call" }
        val outFile = File(recordingsDir, "rec_${safeNumber}_${System.currentTimeMillis()}.mp3")

        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER
        )

        if (!startWithSource(appContext, sources[0], outFile)) {
            for (i in 1 until sources.size) {
                if (startWithSource(appContext, sources[i], outFile)) {
                    startAmplitudeMonitor(appContext, outFile, sources.drop(i + 1))
                    return true
                }
            }
            return false
        }

        startAmplitudeMonitor(appContext, outFile, sources.drop(1))
        return true
    }

    private fun startWithSource(context: Context, source: Int, outFile: File): Boolean {
        var recorder: MediaRecorder? = null
        return try {
            recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            recorder.apply {
                setAudioSource(source)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(128_000)
                setAudioSamplingRate(44_100)
                setOutputFile(outFile.absolutePath)
                prepare()
                start()
            }

            mediaRecorder = recorder
            currentFilePath = outFile.absolutePath
            isRecording = true
            peakAmplitude = 0
            Log.d(TAG, "Started MediaRecorder with source=$source -> ${outFile.absolutePath}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start MediaRecorder with source=$source: ${e.message}")
            try {
                recorder?.reset()
                recorder?.release()
            } catch (_: Exception) {}
            false
        }
    }

    private fun startAmplitudeMonitor(context: Context, outFile: File, fallbackSources: List<Int>) {
        monitorThread?.interrupt()
        monitorThread = Thread {
            try {
                var elapsedMs = 0L
                var fallbackIdx = 0

                while (isRecording) {
                    Thread.sleep(400)
                    elapsedMs += 400
                    if (!isRecording) break

                    val amp = try {
                        mediaRecorder?.maxAmplitude ?: 0
                    } catch (_: Exception) {
                        0
                    }
                    if (amp > peakAmplitude) {
                        peakAmplitude = amp
                    }

                    // If after 1.6s the current AudioSource is still producing 0 amplitude,
                    // switch to the next fallback AudioSource.
                    if (elapsedMs >= 1600 && peakAmplitude == 0 && fallbackIdx < fallbackSources.size) {
                        val nextSource = fallbackSources[fallbackIdx++]
                        Log.w(TAG, "Current AudioSource produced 0 amplitude after ${elapsedMs}ms; switching to source=$nextSource")
                        switchSource(context, nextSource, outFile)
                        elapsedMs = 0L
                    }
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {}
        }.apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    private fun switchSource(context: Context, nextSource: Int, outFile: File) {
        if (!isRecording) return
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {}
        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {}
        mediaRecorder = null

        try {
            if (outFile.exists()) outFile.delete()
        } catch (_: Exception) {}

        if (!startWithSource(context, nextSource, outFile)) {
            isRecording = false
            currentFilePath = null
        }
    }

    @Synchronized
    fun stopRecording(): String? {
        if (!isRecording && mediaRecorder == null) {
            return null
        }

        isRecording = false
        monitorThread?.interrupt()
        monitorThread = null

        try {
            val amp = mediaRecorder?.maxAmplitude ?: 0
            if (amp > peakAmplitude) peakAmplitude = amp
        } catch (_: Exception) {}

        val savedPath = currentFilePath
        val recordedPeak = peakAmplitude

        try {
            mediaRecorder?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "MediaRecorder stop() warning (call may have been too short): ${e.message}")
        }

        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (e: Exception) {
            Log.w(TAG, "MediaRecorder release() warning: ${e.message}")
        } finally {
            mediaRecorder = null
            currentFilePath = null
            peakAmplitude = 0
        }

        if (!savedPath.isNullOrBlank()) {
            val file = File(savedPath)
            if (file.exists() && file.length() >= 512) {
                if (recordedPeak < 200) {
                    Log.w(TAG, "Recorded audio is silent/blank (peakAmplitude=$recordedPeak); discarding: $savedPath")
                    try {
                        file.delete()
                    } catch (_: Exception) {}
                    return null
                }
                Log.d(TAG, "Saved background call recording: $savedPath (${file.length()} bytes, peakAmp=$recordedPeak)")
                return savedPath
            } else {
                Log.w(TAG, "Recorded file is empty or too small, discarding: $savedPath")
                try {
                    if (file.exists()) file.delete()
                } catch (_: Exception) {}
            }
        }
        return null
    }
}
