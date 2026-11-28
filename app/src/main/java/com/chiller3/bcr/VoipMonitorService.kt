/*
 * SPDX-FileCopyrightText: 2022-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.chiller3.bcr.output.OutputFile

class VoipMonitorService : Service(), RecorderThread.OnRecordingCompletedListener {
    companion object {
        private const val TAG = "VoipMonitorService"
        private const val NOTIFICATION_ID = 99991
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var prefs: Preferences
    private lateinit var notifications: Notifications
    private var activeRecorder: RecorderThread? = null

    private val checkRunnable = object : Runnable {
        override fun run() {
            checkAudioMode()
            handler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate() {
        super.onCreate()

        if (!Permissions.haveRequired(this)) {
            Log.w(TAG, "Required permissions not granted yet, stopping VoipMonitorService")
            stopSelf()
            return
        }

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        prefs = Preferences(this)
        notifications = Notifications(this)
        handler.post(checkRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Permissions.haveRequired(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun checkAudioMode() {
        if (!prefs.isCallRecordingEnabled || !Permissions.haveRequired(this)) return

        val mode = audioManager.mode
        if (mode == AudioManager.MODE_IN_COMMUNICATION && activeRecorder == null) {
            Log.i(TAG, "Detected VoIP call (MODE_IN_COMMUNICATION), starting recording")
            startVoipRecording()
        } else if (mode != AudioManager.MODE_IN_COMMUNICATION && activeRecorder != null) {
            Log.i(TAG, "VoIP call ended, stopping recording")
            stopVoipRecording()
        }
    }

    private fun startVoipRecording() {
        try {
            val recorder = RecorderThread(this, this, parentCall = null, isVoip = true)
            activeRecorder = recorder
            val notification = notifications.createPersistentNotification(
                R.string.notification_recording_in_progress,
                "VoIP Call Recording",
                emptyList()
            )
            startForeground(NOTIFICATION_ID, notification)
            recorder.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VoIP recording", e)
            activeRecorder = null
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun stopVoipRecording() {
        activeRecorder?.cancel()
        activeRecorder = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onRecordingStateChanged(thread: RecorderThread) {}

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
        stopVoipRecording()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
/*
 * SPDX-FileCopyrightText: 2022-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.chiller3.bcr.output.OutputFile

class VoipMonitorService : Service(), RecorderThread.OnRecordingCompletedListener {
    companion object {
        private const val TAG = "VoipMonitorService"
        private const val NOTIFICATION_ID = 99991
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var prefs: Preferences
    private lateinit var notifications: Notifications
    private var activeRecorder: RecorderThread? = null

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

        // Immediately call startForeground() to avoid RemoteServiceException (5-second timeout)
        val initialNotification = notifications.createPersistentNotification(
            R.string.notification_recording_initializing,
            "VoIP Monitor Active",
            emptyList()
        )
        startForeground(NOTIFICATION_ID, initialNotification)

        if (!Permissions.haveRequired(this)) {
            Log.w(TAG, "Permissions not granted yet, stopping VoipMonitorService")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        handler.post(checkRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Permissions.haveRequired(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun checkAudioMode() {
        if (!prefs.isCallRecordingEnabled || !Permissions.haveRequired(this)) return

        val mode = audioManager.mode
        if (mode == AudioManager.MODE_IN_COMMUNICATION && activeRecorder == null) {
            Log.i(TAG, "Detected VoIP call (MODE_IN_COMMUNICATION), starting recording")
            startVoipRecording()
        } else if (mode != AudioManager.MODE_IN_COMMUNICATION && activeRecorder != null) {
            Log.i(TAG, "VoIP call ended, stopping recording")
            stopVoipRecording()
        }
    }

    private fun startVoipRecording() {
        try {
            val recorder = RecorderThread(this, this, parentCall = null, isVoip = true)
            activeRecorder = recorder
            val notification = notifications.createPersistentNotification(
                R.string.notification_recording_in_progress,
                "VoIP Call Recording",
                emptyList()
            )
            startForeground(NOTIFICATION_ID, notification)
            recorder.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VoIP recording", e)
            activeRecorder = null
        }
    }

    private fun stopVoipRecording() {
        activeRecorder?.cancel()
        activeRecorder = null
        val idleNotification = notifications.createPersistentNotification(
            R.string.notification_recording_initializing,
            "VoIP Monitor Active",
            emptyList()
        )
        startForeground(NOTIFICATION_ID, idleNotification)
    }

    override fun onRecordingStateChanged(thread: RecorderThread) {}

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
        activeRecorder?.cancel()
        activeRecorder = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
