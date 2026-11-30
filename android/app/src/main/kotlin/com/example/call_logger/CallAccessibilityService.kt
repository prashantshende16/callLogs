package com.example.call_logger

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * CallAccessibilityService
 *
 * Sanctioned AccessibilityService that grants background microphone capture exemption
 * on Android 10-14 during active calls so MediaRecorder is not silenced by AudioPolicyService.
 */
class CallAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "CallAccessibilitySvc"

        @Volatile
        var instance: CallAccessibilityService? = null
            private set

        val isEnabled: Boolean
            get() = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "CallAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No UI inspection needed; service binding provides audio capture exemption.
    }

    override fun onInterrupt() {
        Log.d(TAG, "CallAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        CallAudioRecorder.stopRecording()
        Log.d(TAG, "CallAccessibilityService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        CallAudioRecorder.stopRecording()
        super.onDestroy()
    }

    fun startCallRecording(number: String?): Boolean {
        Log.d(TAG, "Starting call recording from AccessibilityService context for number=$number")
        return CallAudioRecorder.startRecording(this, number)
    }

    fun stopCallRecording(): String? {
        Log.d(TAG, "Stopping call recording from AccessibilityService context")
        return CallAudioRecorder.stopRecording()
    }
}
