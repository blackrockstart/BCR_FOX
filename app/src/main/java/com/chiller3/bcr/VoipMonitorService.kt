/*
 * SPDX-FileCopyrightText: 2026 Custom Fork
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.chiller3.bcr.output.OutputFile

class VoipMonitorService : Service(),
    RecorderThread.OnRecordingCompletedListener,
    RecorderThread.OnRecordingStateChangedListener {

    companion object {
        private const val TAG = "VoipMonitorService"
        private const val NOTIFICATION_ID = 99991
        private const val START_DELAY_MS = 2500L
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var prefs: Preferences
    private lateinit var notifications: Notifications

    private var activeRecorder: RecorderThread? = null
    private var isForegroundActive = false
    private var pendingStartRunnable: Runnable? = null
    private var lastClientCount = 0

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val externalCount = configs.size
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION &&
                activeRecorder != null &&
                externalCount > lastClientCount
            ) {
                Log.i(TAG, "External VoIP app started recording ($lastClientCount -> $externalCount), restarting capture to reclaim priority")
                handler.post {
                    restartVoipRecording()
                }
            }
            lastClientCount = externalCount
        }
    }

    private val checkRunnable = object : Runnable {
        override fun run() {
            checkAudioMode()
            handler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        prefs = Preferences(this)
        notifications = Notifications(this)

        promoteToForeground("VoIP Monitor Active")

        if (!Permissions.haveRequired(this)) {
            Log.w(TAG, "Required permissions not granted yet, stopping VoipMonitorService")
            demoteFromForeground()
            stopSelf()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            audioManager.registerAudioRecordingCallback(recordingCallback, handler)
        }

        handler.post(checkRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isForegroundActive) {
            promoteToForeground("VoIP Monitor Active")
        }
        if (!Permissions.haveRequired(this)) {
            demoteFromForeground()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun promoteToForeground(title: String) {
        try {
            val notification = notifications.createPersistentNotification(
                R.string.notification_recording_in_progress,
                title,
                emptyList()
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to promote VoipMonitorService to foreground", e)
        }
    }

    private fun demoteFromForeground() {
        if (isForegroundActive) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping foreground", e)
            }
            isForegroundActive = false
        }
    }

    private fun checkAudioMode() {
        if (!prefs.isCallRecordingEnabled || !Permissions.haveRequired(this)) {
            return
        }

        val mode = audioManager.mode
        if (mode == AudioManager.MODE_IN_COMMUNICATION) {
            if (activeRecorder == null && pendingStartRunnable == null) {
                Log.i(TAG, "Detected VoIP call (MODE_IN_COMMUNICATION), scheduling recording start in ${START_DELAY_MS}ms")
                val runnable = Runnable {
                    pendingStartRunnable = null
                    if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION && activeRecorder == null) {
                        startVoipRecording()
                    }
                }
                pendingStartRunnable = runnable
                handler.postDelayed(runnable, START_DELAY_MS)
            }
        } else {
            pendingStartRunnable?.let {
                handler.removeCallbacks(it)
                pendingStartRunnable = null
            }
            if (activeRecorder != null) {
                Log.i(TAG, "VoIP call ended (mode=$mode), stopping recording")
                stopVoipRecording()
            }
        }
    }

    private fun startVoipRecording() {
        try {
            promoteToForeground("VoIP Call Recording")
            val recorder = RecorderThread(this, this, parentCall = null, isVoip = true)
            activeRecorder = recorder
            recorder.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VoIP recording", e)
            activeRecorder = null
        }
    }

    private fun stopVoipRecording() {
        activeRecorder?.cancel()
        activeRecorder = null
        promoteToForeground("VoIP Monitor Active")
    }

    private fun restartVoipRecording() {
        if (activeRecorder != null) {
            Log.i(TAG, "Restarting VoIP recording thread")
            activeRecorder?.cancel()
            activeRecorder = null
            handler.postDelayed({
                if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION && activeRecorder == null) {
                    startVoipRecording()
                }
            }, 400L)
        }
    }

    override fun onRecordingStateChanged(thread: RecorderThread) {
        // No-op for VoIP
    }

    override fun onRecordingCompleted(
        thread: RecorderThread,
        file: OutputFile?,
        additionalFiles: List<OutputFile>,
        status: RecorderThread.Status
    ) {
        handler.post {
            if (status is RecorderThread.Status.Succeeded && file != null) {
                notifications.notifyRecordingSuccess(file, additionalFiles)
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(checkRunnable)
        pendingStartRunnable?.let { handler.removeCallbacks(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                audioManager.unregisterAudioRecordingCallback(recordingCallback)
            } catch (_: Exception) {
            }
        }
        stopVoipRecording()
        demoteFromForeground()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
