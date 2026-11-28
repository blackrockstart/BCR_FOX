/*
 * SPDX-FileCopyrightText: 2022-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.telecom.Call
import android.util.Log
import com.chiller3.bcr.extension.toSingleLineString
import com.chiller3.bcr.format.Encoder
import com.chiller3.bcr.format.Format
import com.chiller3.bcr.format.SampleRate
import com.chiller3.bcr.output.CallMetadata
import com.chiller3.bcr.output.CallMetadataCollector
import com.chiller3.bcr.output.OutputDirUtils
import com.chiller3.bcr.output.OutputFile
import com.chiller3.bcr.output.OutputFilenameGenerator
import com.chiller3.bcr.output.OutputPath
import com.chiller3.bcr.output.Retention
import com.chiller3.bcr.rule.RecordRule
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RecorderThread(
    private val context: Context,
    private val listener: OnRecordingCompletedListener,
    private val parentCall: Call?,
    private val isVoip: Boolean = false,
) : Thread(RecorderThread::class.java.simpleName) {
    private val tag = "${RecorderThread::class.java.simpleName}/${nextThreadNum.getAndIncrement()}"
    private val prefs = Preferences(context)

    // Thread state
    @Volatile
    private var isCancelled = false
    private var captureFailed = false

    // Pause state
    @Volatile
    var isPaused = false
        private set
    private var wasEverPaused = false

    // Holding state
    @Volatile
    var isHolding = false
        private set
    private var wasEverHolding = false

    // Keep state
    enum class KeepState {
        KEEP,
        DISCARD,
    }
    private val keepState = AtomicReference<KeepState?>(null)
    private val keepStateChanged = Object()

    var keepRecording: KeepState?
        get() = keepState.get()
        set(value) {
            if (value != null && !keepRecordingCompareAndSet(null, value)) {
                Log.w(tag, "Keep state was already set to ${keepState.get()}")
            }
            evaluateRules()
        }

    private var recordRules: List<RecordRule>? = null

    // Output file
    private val savedFormat = Format.getByName(prefs.formatName) ?: Format.all.first()
    private val format = savedFormat.format
    private val formatParam = prefs.getFormatParam(format) ?: format.paramInfo.default
    private val sampleRate = SampleRate.getByName(prefs.sampleRateName) ?: SampleRate.all.first()
    private val writeMetadata = prefs.writeMetadata
    private val retention = Retention.fromPreferences(prefs)

    // Filename
    private val callMetadataCollector = parentCall?.let { CallMetadataCollector(context, it) }
    private val outputFilenameGenerator = OutputFilenameGenerator(context)
    private val dirUtils = OutputDirUtils(context, outputFilenameGenerator.redactor)
    private val voipOutputPath: OutputPath = OutputPath(
        listOf(
            "${
                LocalDateTime.now()
                    .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss.SSS"))
            }_voip.${format.extension}"
        ),
        "voip"
    )
    val outputPath: OutputPath
        get() = if (callMetadataCollector != null) {
            outputFilenameGenerator.generate(callMetadataCollector.callMetadata)
        } else {
            voipOutputPath
        }

    // Logging
    private val logcatPath: OutputPath
        get() = outputPath.copy(
            value = outputPath.value.dropLast(1) + "${outputPath.value.last()}.log",
        )
    private var logcatFile: OutputFile? = null
    private var logcatProcess: Process? = null

    // Audio input
    private val sources: Array<Int>
    private val minSilenceMs = prefs.minSilenceMs

    init {
        Log.i(tag, "Created thread for call: $parentCall (isVoip=$isVoip)")

        onCallDetailsChanged(parentCall?.details)

        sources = if (isVoip) {
            arrayOf(
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.VOICE_DOWNLINK,
                MediaRecorder.AudioSource.REMOTE_SUBMIX,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
            )
        } else {
            savedFormat.audioSource.sources
        }
    }

    private fun keepRecordingCompareAndSet(expect: KeepState?, update: KeepState): Boolean {
        synchronized(keepStateChanged) {
            val ret = keepState.compareAndSet(expect, update)
            if (ret) {
                Log.d(tag, "Keep state updated: $update")
                keepStateChanged.notifyAll()
            }
            return ret
        }
    }

    private fun evaluateRules() {
        if (isVoip || parentCall == null) {
            keepRecordingCompareAndSet(null, KeepState.KEEP)
            isPaused = false
            listener.onRecordingStateChanged(this)
            return
        }

        val rules = recordRules ?: prefs.recordRules ?: RecordRule.DEFAULT_LIST
        recordRules = rules

        val result = RecordRule.evaluate(context, rules, parentCall.details)
        val newKeepState = when (result) {
            RecordRule.Action.SAVE -> KeepState.KEEP
            RecordRule.Action.DISCARD -> KeepState.DISCARD
            RecordRule.Action.IGNORE -> null
        }

        if (newKeepState != null) {
            keepRecordingCompareAndSet(null, newKeepState)
        }

        val newPaused = keepState.get() == null
        if (isPaused != newPaused) {
            isPaused = newPaused
            Log.d(tag, "Pause state updated: $isPaused")
            listener.onRecordingStateChanged(this)
        }
    }

    fun onCallDetailsChanged(details: Call.Details? = null) {
        if (details != null) {
            callMetadataCollector?.update(false)
        }
        evaluateRules()
    }

    fun onCallStateChanged(state: Int) {
        isHolding = state == Call.STATE_HOLDING
        if (isHolding) {
            wasEverHolding = true
        }
        Log.d(tag, "Holding state updated: $isHolding")
        listener.onRecordingStateChanged(this)
    }

    val isRecording: Boolean
        get() = !isPaused && !isHolding

    override fun run() {
        var file: OutputFile? = null
        val additionalFiles = mutableListOf<OutputFile>()
        var status: Status = Status.Discarded

        startLogcat()

        try {
            Log.i(tag, "Recording thread started")

            if (isCancelled) {
                Log.i(tag, "Recording cancelled before it began")
            } else {
                val initialFile = dirUtils.createFileInDefaultDir(outputPath.value, format.mimeType)
                file = initialFile

                try {
                    recordUntilCancelled(initialFile)
                } finally {
                    val state = keepState.get()
                    if (state != KeepState.KEEP) {
                        Log.i(tag, "Deleting recording because keep state is $state")
                        dirUtils.tryDelete(initialFile)
                        file = null
                    }
                }

                if (file != null) {
                    callMetadataCollector?.update(true)

                    val finalFile = dirUtils.moveToOutputDir(file, outputPath.value, format.mimeType)
                    file = finalFile

                    val metadataFile = writeMetadataFile(outputPath, finalFile)
                    if (metadataFile != null) {
                        additionalFiles.add(metadataFile)
                    }

                    processRetention()

                    status = Status.Succeeded
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Error during recording", e)
            status = Status.Failed(e.toSingleLineString(), file)
        } finally {
            Log.i(tag, "Recording thread completed")

            stopLogcat()

            logcatFile?.let {
                try {
                    additionalFiles.add(dirUtils.moveToOutputDir(it, logcatPath.value, MIME_LOGCAT))
                } catch (e: Exception) {
                    Log.w(tag, "Failed to move logcat file to output directory", e)
                }
            }

            if (captureFailed) {
                val packageName = parentCall?.details?.accountHandle?.componentName?.packageName ?: "voip"
                Log.w(tag, "No audio was captured; call is likely handled by $packageName")
            }

            listener.onRecordingCompleted(this, file, additionalFiles, status)
        }
    }

    fun cancel() {
        Log.d(tag, "Requested cancellation")
        isCancelled = true

        synchronized(keepStateChanged) {
            keepStateChanged.notifyAll()
        }
    }

    private fun startLogcat() {
        if (!prefs.debugMode) {
            return
        }

        Log.d(tag, "Starting log file (${BuildConfig.VERSION_NAME})")

        try {
            val file = dirUtils.createFileInDefaultDir(logcatPath.value, MIME_LOGCAT)
            logcatFile = file
            logcatProcess = Logcat.dump(file.uri)
        } catch (e: Exception) {
            Log.w(tag, "Failed to start logcat", e)
        }
    }

    private fun stopLogcat() {
        val process = logcatProcess ?: return

        try {
            Log.d(tag, "Stopping log file")

            try {
                Os.kill(process.pid().toInt(), OsConstants.SIGTERM)
            } catch (e: Exception) {
                Log.w(tag, "Failed to send SIGTERM to logcat", e)
            }

            process.waitFor()
        } catch (e: Exception) {
            Log.w(tag, "Failed to stop logcat", e)
        } finally {
            logcatProcess = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord {
        val rate = sampleRate.value
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT

        val minBufSize = AudioRecord.getMinBufferSize(rate, channelConfig, audioFormat)
        if (minBufSize < 0) {
            throw IOException("Failure when querying minimum buffer size: $minBufSize")
        }
        Log.d(tag, "AudioRecord minimum buffer size: $minBufSize")

        var lastException: Exception? = null

        for (source in sources) {
            try {
                val record = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(audioFormat)
                            .setSampleRate(rate)
                            .setChannelMask(channelConfig)
                            .build()
                    )
                    .setBufferSizeInBytes(minBufSize * 3)
                    .build()

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release()
                    throw IOException("Failed to initialize AudioRecord with source $source")
                }

                Log.d(tag, "Created AudioRecord instance:")
                Log.d(tag, "- Source: $source")
                Log.d(tag, "- Initial buffer size in frames: ${record.bufferSizeInFrames}")
                Log.d(tag, "- Format: ${record.format}")

                return record
            } catch (e: Exception) {
                Log.w(tag, "Failed to create AudioRecord with source $source", e)
                lastException = e
            }
        }

        throw lastException ?: IOException("No valid audio sources found")
    }

    private fun openOutputFile(file: OutputFile): ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(file.uri, "wt")
            ?: throw IOException("Failed to open file at ${file.uri}")

    private fun recordUntilCancelled(file: OutputFile) {
        var record: AudioRecord? = null
        var pfd: ParcelFileDescriptor? = null
        var encoder: Encoder? = null

        try {
            record = createAudioRecord()
            record.startRecording()

            pfd = openOutputFile(file)
            val mediaFormat = format.getMediaFormat(
                record.channelCount,
                record.sampleRate,
                formatParam,
            )
            encoder = format.getEncoder(mediaFormat, pfd.fileDescriptor)
            encoder.start()

            val frameSize = record.channelCount *
                    Format.getBytesPerSample(record.audioFormat)
            val buf = ByteBuffer.allocateDirect(record.bufferSizeInFrames * frameSize / 3)
            buf.order(ByteOrder.nativeOrder())

            val shortBuf = buf.asShortBuffer()
            val silenceThreshold = (Short.MAX_VALUE * 0.001).toInt()
            var nonSilenceFrames = 0L
            val minNonSilenceFrames = record.sampleRate * minSilenceMs / 1000

            val startWallTime = SystemClock.elapsedRealtime()
            var totalFrames = 0L
            var encodedFrames = 0L
            var bufferOverruns = 0L

            Log.d(tag, "Buffer is ${buf.capacity()} bytes, ${buf.capacity() / frameSize} frames, " +
                    "${buf.capacity() / frameSize * 1_000_000_000L / record.sampleRate}ns")

            while (!isCancelled) {
                if (isPaused || isHolding) {
                    if (isPaused) {
                        wasEverPaused = true
                    }

                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }

                    synchronized(keepStateChanged) {
                        while (!isCancelled && (isPaused || isHolding)) {
                            keepStateChanged.wait()
                        }
                    }

                    if (isCancelled) {
                        break
                    }

                    record.startRecording()
                }

                buf.clear()
                val n = record.read(buf, buf.capacity())
                if (n < 0) {
                    throw IOException("Failure when reading from AudioRecord: $n")
                } else if (n == 0) {
                    Log.w(tag, "Read 0 bytes from AudioRecord")
                    continue
                }

                val frames = n / frameSize
                totalFrames += frames

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val overruns = record.underrunCount
                    if (overruns > bufferOverruns) {
                        Log.w(tag, "Buffer overruns increased: $bufferOverruns -> $overruns")
                        bufferOverruns = overruns.toLong()
                    }
                }

                if (nonSilenceFrames < minNonSilenceFrames) {
                    shortBuf.clear()
                    shortBuf.limit(n / 2)
                    while (shortBuf.hasRemaining()) {
                        val sample = shortBuf.get().toInt()
                        if (kotlin.math.abs(sample) > silenceThreshold) {
                            nonSilenceFrames += frames
                            break
                        }
                    }
                }

                buf.limit(n)
                encoder.encode(buf, false)
                encodedFrames += frames
            }

            encoder.encode(ByteBuffer.allocateDirect(0), true)

            val durationWall = (SystemClock.elapsedRealtime() - startWallTime) / 1000.0
            val durationTotal = totalFrames.toDouble() / record.sampleRate
            val durationEncoded = encodedFrames.toDouble() / record.sampleRate
            Log.d(tag, "Input complete: " +
                    "Wall: ${"%.1f".format(durationWall)}s, " +
                    "Total: $totalFrames frames (${"%.1f".format(durationTotal)}s), " +
                    "Encoded: $encodedFrames frames (${"%.1f".format(durationEncoded)}s), " +
                    "Sample rate: ${record.sampleRate}, " +
                    "Channel count: ${record.channelCount}, " +
                    "Buffer frames: ${buf.capacity() / frameSize}, " +
                    "Buffer overruns: $bufferOverruns, " +
                    "Was ever paused: $wasEverPaused, " +
                    "Was ever holding: $wasEverHolding")

            if (nonSilenceFrames < minNonSilenceFrames && !isVoip) {
                captureFailed = true
                keepState.set(KeepState.DISCARD)
            }
        } finally {
            try {
                encoder?.stop()
            } catch (e: Exception) {
                Log.w(tag, "Failed to stop encoder", e)
            }
            encoder?.release()

            try {
                pfd?.close()
            } catch (e: Exception) {
                Log.w(tag, "Failed to close output file", e)
            }

            try {
                record?.stop()
            } catch (e: Exception) {
                Log.w(tag, "Failed to stop AudioRecord", e)
            }
            record?.release()
        }
    }

    private fun writeMetadataFile(audioPath: OutputPath, audioFile: OutputFile): OutputFile? {
        if (!writeMetadata || callMetadataCollector == null) {
            Log.i(tag, "Metadata writing is disabled or not applicable")
            return null
        }

        val metadataPath = audioPath.copy(
            value = audioPath.value.dropLast(1) + "${audioPath.value.last()}.json",
        )
        val metadataFile = dirUtils.createFileInDefaultDir(metadataPath.value, MIME_METADATA)

        try {
            val metadata = callMetadataCollector.callMetadata.copy(
                output = CallMetadata.Output(
                    filename = audioFile.name,
                    format = CallMetadata.Format(
                        type = format.name,
                        mimeTypeContainer = format.mimeType,
                        mimeTypeAudio = format.mimeType,
                        parameter = format.paramInfo.format(formatParam),
                    ),
                ),
            )
            val json = Json { prettyPrint = true }
            val serialized = json.encodeToString(metadata)

            context.contentResolver.openOutputStream(metadataFile.uri, "wt")?.use {
                it.write(serialized.toByteArray())
            } ?: throw IOException("Failed to open metadata file at ${metadataFile.uri}")

            return dirUtils.moveToOutputDir(metadataFile, metadataPath.value, MIME_METADATA)
        } catch (e: Exception) {
            Log.w(tag, "Failed to write metadata file", e)
            dirUtils.tryDelete(metadataFile)
            return null
        }
    }

    private fun processRetention() {
        val now = callMetadataCollector?.callMetadata?.timestamp ?: ZonedDateTime.now()
        val files = dirUtils.listFiles()
        var deleted = 0

        for (file in files) {
            if (retention.shouldDelete(file, now)) {
                Log.i(tag, "Deleting old file due to retention policy: ${file.name}")
                if (dirUtils.tryDelete(file)) {
                    deleted++
                }
            }
        }

        if (deleted == 0) {
            Log.i(tag, "Keeping all existing files")
        } else {
            Log.i(tag, "Deleted $deleted old file(s)")
        }
    }

    class LostOutputDirPermissionsException : Exception("Lost permissions to output directory")

    sealed interface Status {
        data object Succeeded : Status
        data object Discarded : Status
        data class Failed(val error: String, val file: OutputFile?) : Status
    }

    fun interface OnRecordingCompletedListener {
        fun onRecordingCompleted(
            thread: RecorderThread,
            file: OutputFile?,
            additionalFiles: List<OutputFile>,
            status: Status,
        )
    }

    fun interface OnRecordingStateChangedListener {
        fun onRecordingStateChanged(thread: RecorderThread)
    }

    companion object {
        private val nextThreadNum = AtomicInteger(1)
        const val MIME_LOGCAT = "text/plain"
        const val MIME_METADATA = "application/json"
    }
}
