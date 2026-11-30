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
 * Tracks peak microphone amplitude so if Android/OEM hardware silences the mic (all zeros),
 * the blank file is discarded cleanly instead of being saved.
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

        val recordingsDir = File(context.getExternalFilesDir(null), "recordings").apply {
            if (!exists()) mkdirs()
        }
        val safeNumber = (number ?: "call").replace(Regex("[^0-9+]"), "").ifEmpty { "call" }
        val fileName = "rec_${safeNumber}_${System.currentTimeMillis()}.mp3"
        val outFile = File(recordingsDir, fileName)

        val sources = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )

        for (source in sources) {
            var recorder: MediaRecorder? = null
            try {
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
                startAmplitudeMonitor()

                Log.d(TAG, "Started background call recording (source=$source) -> ${outFile.absolutePath}")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start MediaRecorder with source=$source: ${e.message}")
                try {
                    recorder?.reset()
                    recorder?.release()
                } catch (_: Exception) {}
            }
        }

        try {
            if (outFile.exists()) outFile.delete()
        } catch (_: Exception) {}
        return false
    }

    private fun startAmplitudeMonitor() {
        monitorThread?.interrupt()
        monitorThread = Thread {
            try {
                while (isRecording) {
                    val amp = try {
                        mediaRecorder?.maxAmplitude ?: 0
                    } catch (_: Exception) {
                        0
                    }
                    if (amp > peakAmplitude) {
                        peakAmplitude = amp
                    }
                    Thread.sleep(400)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {}
        }.apply {
            isDaemon = true
            start()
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

        // Sample one final amplitude before stopping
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
                if (recordedPeak == 0) {
                    Log.w(TAG, "Recorded audio is completely silent (peakAmplitude=0); discarding blank file so OEM .wav scanner can run: $savedPath")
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
