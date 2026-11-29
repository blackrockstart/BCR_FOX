/*
 * SPDX-FileCopyrightText: 2022-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr

import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipFile
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import android.system.Os
import android.telecom.Call
import android.util.Log
import androidx.core.net.toFile
import androidx.documentfile.provider.DocumentFile
import com.chiller3.bcr.extension.deleteIfEmptyDir
import com.chiller3.bcr.extension.listFilesWithPathsRecursively
import com.chiller3.bcr.extension.phoneNumber
import com.chiller3.bcr.extension.threadIdCompat
import com.chiller3.bcr.extension.toDocumentFile
import com.chiller3.bcr.format.Encoder
import com.chiller3.bcr.format.Format
import com.chiller3.bcr.output.CallMetadata
import com.chiller3.bcr.output.CallMetadataCollector
import com.chiller3.bcr.output.CallMetadataJson
import com.chiller3.bcr.output.DaysRetention
import com.chiller3.bcr.output.FormatJson
import com.chiller3.bcr.output.NoRetention
import com.chiller3.bcr.output.OutputDirUtils
import com.chiller3.bcr.output.OutputFile
import com.chiller3.bcr.output.OutputFilenameGenerator
import com.chiller3.bcr.output.OutputJson
import com.chiller3.bcr.output.OutputPath
import com.chiller3.bcr.output.ParameterType
import com.chiller3.bcr.output.PhoneNumber
import com.chiller3.bcr.output.RecordingJson
import com.chiller3.bcr.output.Retention
import com.chiller3.bcr.rule.RecordRule
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import android.os.Process as AndroidProcess

class RecorderThread(
    private val context: Context,
    private val listener: OnRecordingCompletedListener,
    private val parentCall: Call?,
    private val isVoip: Boolean = false,
) : Thread(RecorderThread::class.java.simpleName) {
    private val tag = "${RecorderThread::class.java.simpleName}/$threadIdCompat"
    private val prefs = Preferences(context)

    enum class State {
        NOT_STARTED,
        RECORDING,
        FINALIZING,
        COMPLETED,
    }

    @Volatile var state = State.NOT_STARTED
        private set
    @Volatile private var isCancelled = false

    enum class KeepState {
        KEEP,
        DISCARD,
        DISCARD_TOO_SHORT,
    }

    private val _keepRecording = AtomicReference<KeepState>()
    var keepRecording: KeepState?
        get() = _keepRecording.get()
        set(value) {
            require(value != null)

            _keepRecording.set(value)
            Log.d(tag, "Keep state updated: $value")

            listener.onRecordingStateChanged(this)
        }

    private fun keepRecordingCompareAndSet(expected: KeepState?, value: KeepState?) {
        require(value != null)

        if (_keepRecording.compareAndSet(expected, value)) {
            Log.d(tag, "Keep state updated: $value")

            listener.onRecordingStateChanged(this)
        }
    }

    @Volatile var isPaused = false
        set(value) {
            field = value
            Log.d(tag, "Pause state updated: $value")

            listener.onRecordingStateChanged(this)
        }

    @Volatile var isHolding = false
        set(value) {
            field = value
            Log.d(tag, "Holding state updated: $value")

            listener.onRecordingStateChanged(this)
        }

    private val callMetadataCollector = parentCall?.let { CallMetadataCollector(context, it) }
    private val outputFilenameGenerator = OutputFilenameGenerator(context)
    private val dirUtils = OutputDirUtils(context, outputFilenameGenerator.redactor)
    private val voipOutputPath: OutputPath = run {
        val ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss.SSS"))
        val name = "${ts}_voip"
        OutputPath(listOf(name), name)
    }
    val outputPath: OutputPath
        get() = if (callMetadataCollector != null) {
            outputFilenameGenerator.generate(callMetadataCollector.callMetadata)
        } else {
            voipOutputPath
        }

    private val minDuration: Int

    private val format: Format
    private val formatParam: UInt?
    private val sampleRate: UInt

    private lateinit var logcatPath: OutputPath
    private lateinit var logcatFile: DocumentFile
    private lateinit var logcatProcess: Process

    private var wallBeginNanos = 0L

    private val sources: Array<Int>

    init {
        Log.i(tag, "Created thread for call: $parentCall (isVoip=$isVoip)")

        minDuration = prefs.minDuration

        val savedFormat = Format.fromPreferences(prefs)
        format = savedFormat.format
        formatParam = savedFormat.param
        sampleRate = savedFormat.sampleRate ?: format.sampleRateInfo.default

        sources = savedFormat.audioSource.sources
    }

    fun onCallDetailsChanged(call: Call, details: Call.Details) {
        callMetadataCollector?.updateCallDetails(call, details)
        listener.onRecordingStateChanged(this)
    }

    private fun evaluateRules() {
        if (keepRecording != null) {
            return
        }

        if (isVoip || parentCall == null || callMetadataCollector == null) {
            keepRecordingCompareAndSet(null, KeepState.KEEP)
            isPaused = false
            listener.onRecordingStateChanged(this)
            return
        }

        val numbers = hashSetOf<PhoneNumber>()

        if (parentCall.details.hasProperty(Call.Details.PROPERTY_CONFERENCE)) {
            for (childCall in parentCall.children) {
                childCall.details?.phoneNumber?.let { numbers.add(it) }
            }
        } else {
            parentCall.details?.phoneNumber?.let { numbers.add(it) }
        }

        Log.i(tag, "Evaluating record rules for ${numbers.size} phone number(s)")

        val rules = prefs.recordRules ?: Preferences.DEFAULT_RECORD_RULES
        val metadata = callMetadataCollector.callMetadata

        val action = try {
            RecordRule.evaluate(context, rules, numbers, metadata.direction, metadata.simSlot)
        } catch (e: Exception) {
            Log.w(tag, "Failed to evaluate record rules", e)
            RecordRule.Action.Save(initialState = RecordRule.InitialState.RECORDING)
        }

        Log.i(tag, "Record rule action: $action")

        val (keep, initialState) = when (action) {
            is RecordRule.Action.Save -> true to action.initialState
            is RecordRule.Action.Discard -> false to action.initialState
            RecordRule.Action.Ignore -> {
                Log.i(tag, "Cancelling due to record rules")
                cancel()
                return
            }
        }

        keepRecordingCompareAndSet(
            null,
            if (keep) {
                if (minDuration > 0) {
                    KeepState.DISCARD_TOO_SHORT
                } else {
                    KeepState.KEEP
                }
            } else {
                KeepState.DISCARD
            },
        )

        isPaused = initialState == RecordRule.InitialState.PAUSED

        listener.onRecordingStateChanged(this)
    }

    override fun run() {
        wallBeginNanos = System.nanoTime()

        var status: Status = Status.Cancelled
        var outputDocFile: DocumentFile? = null
        var outputDocPath: OutputPath? = null
        val additionalFiles = ArrayList<OutputFile>()
        var moveError: Exception? = null

        startLogcat()

        try {
            Log.i(tag, "Recording thread started")

            evaluateRules()

            if (isCancelled) {
                Log.i(tag, "Recording cancelled before it began")
            } else {
                state = State.RECORDING
                listener.onRecordingStateChanged(this)

                val initialPath = outputPath
                outputDocFile = dirUtils.createFileInDefaultDir(
                    initialPath.value, format.mimeTypeContainer)
                outputDocPath = initialPath

                var recordingInfo: RecordingInfo? = null

                try {
                    dirUtils.openFile(outputDocFile, read = true, write = true, truncate = true)
                        .use {
                            recordingInfo = if (isVoip) {
                                recordVoipAlsaUntilCancelled(it)
                            } else {
                                recordUntilCancelled(it)
                            }
                            Os.fsync(it.fileDescriptor)
                        }

                    status = Status.Succeeded
                } finally {
                    state = State.FINALIZING
                    listener.onRecordingStateChanged(this)

                    callMetadataCollector?.update(true)
                    val finalPath = outputPath

                    if (keepRecording == KeepState.KEEP) {
                        try {
                            outputDocFile = dirUtils.moveToOutputDir(
                                outputDocFile,
                                finalPath.value,
                                format.mimeTypeContainer,
                            )
                            outputDocPath = finalPath
                        } catch (e: Exception) {
                            moveError = if (prefs.hasOutputDirPermissions()) {
                                e
                            } else {
                                LostOutputDirPermissionsException(e)
                            }
                        }

                        writeMetadataFile(finalPath.value, recordingInfo)?.let {
                            additionalFiles.add(it)
                        }
                    } else {
                        Log.i(tag, "Deleting recording: $finalPath")
                        outputDocFile.delete()
                        outputDocFile = null

                        status = Status.Discarded(DiscardReason.Intentional)
                    }

                    processRetention()
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Error during recording", e)

            if (e is PureSilenceException) {
                outputDocFile?.delete()
                outputDocFile = null

                additionalFiles.forEach {
                    it.toDocumentFile(context).delete()
                }
                additionalFiles.clear()

                val packageName = parentCall?.details?.accountHandle?.componentName?.packageName ?: "voip"
                status = Status.Discarded(DiscardReason.Silence(packageName))
            } else {
                val mediaFrame = e.stackTrace.find { it.className.startsWith("android.media.") }
                val component = if (mediaFrame != null) {
                    FailureComponent.AndroidMedia(mediaFrame)
                } else {
                    FailureComponent.Other
                }

                status = Status.Failed(component, e)
            }
        } finally {
            Log.i(tag, "Recording thread completed")

            try {
                val logcatOutput = stopLogcat()

                if (prefs.isDebugMode || status is Status.Failed) {
                    additionalFiles.add(logcatOutput)
                } else {
                    Log.d(tag, "No need to preserve logcat")
                    logcatOutput.toDocumentFile(context).delete()
                }
            } catch (e: Exception) {
                Log.w(tag, "Failed to dump logcat", e)
            }

            val outputFile = outputDocFile?.let {
                OutputFile(
                    it.uri,
                    outputFilenameGenerator.redactor.redact(it.uri),
                    outputDocPath!!.value.joinToString("/"),
                    moveError,
                    format.mimeTypeContainer,
                )
            }

            state = State.COMPLETED
            listener.onRecordingStateChanged(this)
            listener.onRecordingCompleted(this, outputFile, additionalFiles, status)
        }
    }

    fun cancel() {
        Log.d(tag, "Requested cancellation")
        isCancelled = true
    }

    private fun getLogcatPath(): OutputPath {
        return outputPath.let {
            val path = it.value.mapIndexed { i, p ->
                p + if (i == it.value.size - 1) { ".log" } else { "" }
            }

            it.copy(value = path, redacted = it.redacted + ".log")
        }
    }

    private fun startLogcat() {
        assert(!this::logcatProcess.isInitialized) { "logcat already started" }

        Log.d(tag, "Starting log file (${BuildConfig.VERSION_NAME})")

        logcatPath = getLogcatPath()
        logcatFile = dirUtils.createFileInDefaultDir(logcatPath.value, MIME_LOGCAT)
        logcatProcess = ProcessBuilder("logcat", "*:V")
            .redirectOutput(logcatFile.uri.toFile())
            .redirectErrorStream(true)
            .start()
    }

    private fun stopLogcat(): OutputFile {
        assert(this::logcatProcess.isInitialized) { "logcat not started" }

        var uri = logcatFile.uri
        var path = logcatPath
        var moveError: Exception? = null

        try {
            try {
                Log.d(tag, "Stopping log file")

                sleep(1000)

                logcatProcess.destroy()
            } finally {
                logcatProcess.waitFor()
            }
        } finally {
            val finalLogcatPath = getLogcatPath()
            try {
                uri = dirUtils.moveToOutputDir(logcatFile, finalLogcatPath.value, MIME_LOGCAT).uri
                path = finalLogcatPath
            } catch (e: Exception) {
                moveError = e
            }
        }

        return OutputFile(
            uri,
            outputFilenameGenerator.redactor.redact(uri),
            path.value.joinToString("/"),
            moveError,
            MIME_LOGCAT,
        )
    }

    private fun writeMetadataFile(path: List<String>, recordingInfo: RecordingInfo?): OutputFile? {
        if (callMetadataCollector == null || !prefs.writeMetadata) {
            Log.i(tag, "Metadata writing is disabled or not applicable")
            return null
        }

        Log.i(tag, "Writing metadata file")

        try {
            val formatJson = FormatJson(
                type = format.name,
                mimeTypeContainer = format.mimeTypeContainer,
                mimeTypeAudio = format.mimeTypeAudio,
                parameterType = ParameterType.fromParamInfo(format.paramInfo),
                parameter = formatParam ?: format.paramInfo.default,
            )
            val recordingJson = recordingInfo?.let {
                RecordingJson(
                    framesTotal = it.framesTotal,
                    framesEncoded = it.framesEncoded,
                    sampleRate = it.sampleRate,
                    channelCount = it.channelCount,
                    durationSecsWall = it.durationSecsWall,
                    durationSecsTotal = it.durationSecsTotal,
                    durationSecsEncoded = it.durationSecsEncoded,
                    bufferFrames = it.bufferFrames,
                    bufferOverruns = it.bufferOverruns,
                    wasEverPaused = it.wasEverPaused,
                    wasEverHolding = it.wasEverHolding,
                )
            }
            val outputJson = OutputJson(
                format = formatJson,
                recording = recordingJson,
            )
            val metadataJson = CallMetadataJson(
                context,
                callMetadataCollector.callMetadata,
                outputJson,
            )
            val metadataBytes = JSON_FORMAT.encodeToString(metadataJson).toByteArray()

            var metadataFile = dirUtils.createFileInDefaultDir(path, MIME_METADATA)
            dirUtils.openFile(metadataFile, write = true, truncate = true).use {
                writeFully(it.fileDescriptor, metadataBytes, 0, metadataBytes.size)
            }

            var moveError: Exception? = null
            try {
                metadataFile = dirUtils.moveToOutputDir(metadataFile, path, MIME_METADATA)
            } catch (e: Exception) {
                moveError = e
            }

            return OutputFile(
                metadataFile.uri,
                outputFilenameGenerator.redactor.redact(metadataFile.uri),
                path.joinToString("/"),
                moveError,
                MIME_METADATA,
            )
        } catch (e: Exception) {
            Log.w(tag, "Failed to write metadata file", e)
            return null
        }
    }

    private fun processRetention() {
        val directory = prefs.outputDirOrDefault.toDocumentFile(context)

        val retention = when (val r = Retention.fromPreferences(prefs)) {
            NoRetention -> {
                Log.i(tag, "Keeping all existing files")
                return
            }
            is DaysRetention -> r.toDuration()
        }
        Log.i(tag, "Retention period is $retention")

        val potentiallyEmptyDirs = mutableListOf<Pair<DocumentFile, List<String>>>()
        val nowTimestamp = callMetadataCollector?.callMetadata?.timestamp ?: ZonedDateTime.now()

        for ((item, itemPath) in directory.listFilesWithPathsRecursively()) {
            if (item.isDirectory) {
                potentiallyEmptyDirs.add(Pair(item, itemPath))
                continue
            }

            val redacted = OutputFilenameGenerator.redactTruncate(itemPath.joinToString("/"))

            val timestamp = outputFilenameGenerator.parseTimestampFromPath(itemPath)
            if (timestamp == null) {
                Log.w(tag, "Ignoring unrecognized path: $redacted")
                continue
            }

            val diff = Duration.between(timestamp, nowTimestamp)

            if (diff > retention) {
                Log.i(tag, "Deleting $redacted ($timestamp)")
                if (!item.delete()) {
                    Log.w(tag, "Failed to delete: $redacted")
                }
            }
        }

        for ((dir, dirPath) in potentiallyEmptyDirs.asReversed()) {
            if (dir.deleteIfEmptyDir()) {
                val redacted = OutputFilenameGenerator.redactTruncate(dirPath.joinToString("/"))
                Log.i(tag, "Deleted empty directory: $redacted")
            }
        }
    }

    private fun findMtkCapBinary(): File {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        if (nativeDir != null) {
            val f = File(nativeDir, "libmtkcap.so")
            if (f.exists()) {
                return f
            }
        }

        val outFile = File(context.filesDir, "mtkcap")
        val apkPath = context.applicationInfo.sourceDir
        ZipFile(apkPath).use { zip ->
            val entry = zip.getEntry("lib/arm64-v8a/libmtkcap.so")
                ?: zip.getEntry("lib/armeabi-v7a/libmtkcap.so")
                ?: throw IllegalStateException("libmtkcap.so not found in $nativeDir or inside APK ($apkPath)")

            if (!outFile.exists() || outFile.length() != entry.size || outFile.lastModified() < File(apkPath).lastModified()) {

                val tmpFile = File(context.filesDir, "mtkcap.tmp")
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (outFile.exists()) {
                    outFile.delete()
                }
                if (!tmpFile.renameTo(outFile)) {
                    throw IOException("Failed to move extracted binary to ${outFile.absolutePath}")
                }
            }
        }

        outFile.setReadable(true, false)
        outFile.setExecutable(true, false)
        try {
            Os.chmod(outFile.absolutePath, 493) // 0755
        } catch (e: Exception) {
            Log.w(tag, "Os.chmod failed on ${outFile.absolutePath}", e)
        }

        Log.i(tag, "Using extracted mtkcap binary at ${outFile.absolutePath} (size=${outFile.length()})")
        return outFile
    }

    private fun recordVoipAlsaUntilCancelled(pfd: ParcelFileDescriptor): RecordingInfo {
        AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_URGENT_AUDIO)

        val helperPath = findMtkCapBinary().absolutePath
        Log.i(tag, "Starting direct ALSA VoIP capture via root helper: $helperPath")

        val process = ProcessBuilder("su", "-c", helperPath)
            .redirectErrorStream(false)
            .start()

        val stderrThread = Thread {
            try {
                process.errorStream.bufferedReader().forEachLine { line ->
                    Log.w(tag, "mtkcap stderr: $line")
                }
            } catch (_: Exception) {}
        }.apply { start() }

        val alsaRate = 48000
        val channels = 2
        val frameSize = BYTES_PER_SAMPLE * channels
        val chunkFrames = 960 // 20ms at 48kHz
        val chunkBytes = chunkFrames * frameSize
        val rawBuf = ByteArray(chunkBytes)
        val outBuf = ByteBuffer.allocateDirect(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)

        var numFramesTotal = 0L
        var numFramesEncoded = 0L
        var wasEverPaused = isPaused
        var wasEverHolding = false
        var wasPureSilence = true

        try {
            val container = format.getContainer(pfd.fileDescriptor)
            try {
                val mediaFormat = format.getMediaFormat(channels, alsaRate.toUInt(), formatParam)
                val encoder = format.getEncoder(mediaFormat, container)
                try {
                    encoder.start()
                    try {
                        val input: InputStream = process.inputStream
                        while (!isCancelled) {
                            var offset = 0
                            while (offset < chunkBytes && !isCancelled) {
                                val read = input.read(rawBuf, offset, chunkBytes - offset)
                                if (read <= 0) {
                                    isCancelled = true
                                    break
                                }
                                offset += read
                            }
                            if (offset == 0) break

                            val framesRead = offset / frameSize
                            val samplesToProcess = framesRead * channels

                            outBuf.clear()
                            var idx = 0
                            while (idx + 1 < samplesToProcess) {
                                val loL = rawBuf[idx * 2].toInt() and 0xFF
                                val hiL = rawBuf[idx * 2 + 1].toInt()
                                val rawLeft = (hiL shl 8) or loL

                                val loR = rawBuf[(idx + 1) * 2].toInt() and 0xFF
                                val hiR = rawBuf[(idx + 1) * 2 + 1].toInt()
                                val rawRight = (hiR shl 8) or loR

                                // Amplify raw hardware mic (x16) and downlink (x8) with soft clamp
                                val ampLeft = (rawLeft * 16).coerceIn(-32768, 32767).toShort()
                                val ampRight = (rawRight * 8).coerceIn(-32768, 32767).toShort()

                                if (wasPureSilence && (ampLeft != 0.toShort() || ampRight != 0.toShort())) {
                                    wasPureSilence = false
                                }

                                outBuf.putShort(ampLeft)
                                outBuf.putShort(ampRight)
                                idx += 2
                            }
                            outBuf.flip()

                            if (!isPaused && !isHolding) {
                                encoder.encode(outBuf, false)
                                numFramesEncoded += framesRead
                            } else {
                                wasEverPaused = wasEverPaused || isPaused
                                wasEverHolding = wasEverHolding || isHolding
                            }
                            numFramesTotal += framesRead

                            val secondsEncoded = numFramesEncoded / alsaRate
                            if (secondsEncoded >= minDuration) {
                                keepRecordingCompareAndSet(KeepState.DISCARD_TOO_SHORT, KeepState.KEEP)
                            }
                        }

                        if (wasPureSilence) {
                            throw PureSilenceException()
                        }

                        Log.d(tag, "Sending EOF to encoder (VoIP ALSA)")
                        outBuf.clear()
                        outBuf.limit(0)
                        encoder.encode(outBuf, true)
                    } finally {
                        encoder.stop()
                    }
                } finally {
                    encoder.release()
                }
            } finally {
                container.release()
            }
        } finally {
            try {
                process.destroy()
            } catch (_: Exception) {}
            try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "pkill -INT -f libmtkcap.so")).waitFor()
            } catch (_: Exception) {}
            try {
                process.waitFor()
            } catch (_: Exception) {}
            stderrThread.join(500)
        }

        val recordingInfo = RecordingInfo(
            System.nanoTime() - wallBeginNanos,
            numFramesTotal,
            numFramesEncoded,
            alsaRate,
            channels,
            chunkFrames.toLong(),
            0,
            wasEverPaused,
            wasEverHolding,
        )
        Log.d(tag, "VoIP ALSA input complete: $recordingInfo")
        return recordingInfo
    }

    @SuppressLint("MissingPermission")
    private fun recordUntilCancelled(pfd: ParcelFileDescriptor): RecordingInfo {
        AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_URGENT_AUDIO)

        val minBufSize = AudioRecord.getMinBufferSize(sampleRate.toInt(), CHANNEL_CONFIG, ENCODING)
        if (minBufSize < 0) {
            throw Exception("Failure when querying minimum buffer size: $minBufSize")
        }
        Log.d(tag, "AudioRecord minimum buffer size: $minBufSize")

        val audioRecords = ArrayList<AudioRecord>(sources.size)

        try {
            for (source in sources) {
                val audioRecord = AudioRecord(
                    source,
                    sampleRate.toInt(),
                    CHANNEL_CONFIG,
                    ENCODING,
                    minBufSize * 6,
                )

                Log.d(tag, "Created AudioRecord instance:")
                Log.d(tag, "- Source: ${audioRecord.audioSource}")
                Log.d(tag, "- Initial buffer size in frames: ${audioRecord.bufferSizeInFrames}")
                Log.d(tag, "- Format: ${audioRecord.format}")

                audioRecords.add(audioRecord)
            }
        } catch (e: Exception) {
            audioRecords.forEach(AudioRecord::release)
            throw e
        }

        try {
            audioRecords.forEach(AudioRecord::startRecording)

            try {
                val container = format.getContainer(pfd.fileDescriptor)

                try {
                    val mediaFormat = format.getMediaFormat(sources.size, sampleRate, formatParam)
                    val encoder = format.getEncoder(mediaFormat, container)

                    try {
                        encoder.start()

                        try {
                            return encodeLoop(audioRecords, encoder, minBufSize)
                        } finally {
                            encoder.stop()
                        }
                    } finally {
                        encoder.release()
                    }
                } finally {
                    container.release()
                }
            } finally {
                audioRecords.forEach(AudioRecord::stop)
            }
        } finally {
            audioRecords.forEach(AudioRecord::release)
        }
    }

    private fun encodeLoop(
        audioRecords: List<AudioRecord>,
        encoder: Encoder,
        bufSize: Int,
    ): RecordingInfo {
        var numFramesTotal = 0L
        var numFramesEncoded = 0L
        var bufferOverruns = 0
        var wasEverPaused = isPaused
        var wasEverHolding = false
        var wasReadSamplesError = false
        var wasPureSilence = true
        val frameSize = BYTES_PER_SAMPLE * audioRecords.size

        val factor = 2
        val baseSize = bufSize * factor

        val buffersIn = audioRecords.map { ByteBuffer.allocateDirect(baseSize) }
        val bufferOut = ByteBuffer.allocate(baseSize * audioRecords.size)
        var buffersFlushed = true
        val bufferFrames = bufferOut.capacity().toLong() / frameSize
        val bufferNs = bufferFrames * 1_000_000_000L / sampleRate.toLong()
        Log.d(tag, "Buffer is ${bufferOut.capacity()} bytes, $bufferFrames frames, ${bufferNs}ns")

        while (!isCancelled || !buffersFlushed) {
            val begin = System.nanoTime()

            if (isCancelled) {
                Log.d(tag, "Skipping recording; flushing buffers only")

                for (buffer in buffersIn) {
                    buffer.flip()
                }
            } else {
                for ((audioRecord, buffer) in audioRecords.asSequence().zip(buffersIn.asSequence())) {
                    val oldPos = buffer.position()
                    val unconsumed = buffer.slice()

                    val nRead = audioRecord.read(
                        unconsumed,
                        unconsumed.remaining(),
                        AudioRecord.READ_NON_BLOCKING,
                    )
                    if (nRead < 0) {
                        Log.e(tag, "Failed to read from source ${audioRecord.audioSource}: $nRead")
                        isCancelled = true
                        wasReadSamplesError = true
                    } else {
                        buffer.position(0)
                        buffer.limit(oldPos + nRead)
                    }
                }
            }

            val recordElapsed = System.nanoTime() - begin

            val interleaveBegin = System.nanoTime()
            buffersFlushed = interleaveChannels(buffersIn, bufferOut, isCancelled)
            val nWritten = bufferOut.limit()
            val interleaveElapsed = System.nanoTime() - interleaveBegin

            if (wasPureSilence) {
                for (i in 0 until nWritten / 2) {
                    if (bufferOut.getShort(2 * i) != 0.toShort()) {
                        wasPureSilence = false
                        break
                    }
                }
            }

            val encodeBegin = System.nanoTime()

            if (!isPaused && !isHolding) {
                encoder.encode(bufferOut, false)
                numFramesEncoded += nWritten / frameSize
            } else {
                wasEverPaused = wasEverPaused || isPaused
                wasEverHolding = wasEverHolding || isHolding
            }

            numFramesTotal += nWritten / frameSize

            val encodeElapsed = System.nanoTime() - encodeBegin

            buffersIn.forEach(ByteBuffer::compact)
            bufferOut.clear()

            val minSamplesToFull = buffersIn.minOf { it.remaining() } / BYTES_PER_SAMPLE
            val minTimeToFullNs = minSamplesToFull * 1_000_000_000L / sampleRate.toLong()

            val totalElapsed = System.nanoTime() - begin
            if (totalElapsed > bufferNs) {
                bufferOverruns += 1
            }

            val secondsEncoded = numFramesEncoded / sampleRate.toInt()
            if (secondsEncoded >= minDuration) {
                keepRecordingCompareAndSet(KeepState.DISCARD_TOO_SHORT, KeepState.KEEP)
            }

            val sleepNs = minTimeToFullNs / 2 - totalElapsed
            if (sleepNs > 0 && !isCancelled) {
                sleep(sleepNs / 1_000_000L)
            }
        }

        if (wasReadSamplesError) {
            throw ReadSamplesException()
        } else if (wasPureSilence) {
            throw PureSilenceException()
        }

        Log.d(tag, "Sending EOF to encoder")
        bufferOut.limit(bufferOut.position())
        encoder.encode(bufferOut, true)

        val recordingInfo = RecordingInfo(
            System.nanoTime() - wallBeginNanos,
            numFramesTotal,
            numFramesEncoded,
            sampleRate.toInt(),
            audioRecords.size,
            bufferFrames,
            bufferOverruns,
            wasEverPaused,
            wasEverHolding,
        )

        Log.d(tag, "Input complete: $recordingInfo")

        return recordingInfo
    }

    companion object {
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        const val BYTES_PER_SAMPLE = 2

        const val MIME_LOGCAT = "text/plain"
        const val MIME_METADATA = "application/json"

        private val JSON_FORMAT = Json {
            prettyPrint = true
        }

        private fun interleaveChannels(
            buffersIn: List<ByteBuffer>,
            bufferOut: ByteBuffer,
            draining: Boolean,
        ): Boolean {
            var minBytesBufferIn = buffersIn[0].remaining()
            var maxBytesBufferIn = buffersIn[0].remaining()
            for (i in 1 until buffersIn.size) {
                minBytesBufferIn = min(minBytesBufferIn, buffersIn[i].remaining())
                maxBytesBufferIn = max(maxBytesBufferIn, buffersIn[i].remaining())
            }

            val bytesToCopy = min(
                if (draining) maxBytesBufferIn else minBytesBufferIn,
                bufferOut.remaining() / buffersIn.size,
            )
            val framesToCopy = bytesToCopy / BYTES_PER_SAMPLE

            repeat(framesToCopy) {
                for (bufferIn in buffersIn) {
                    if (bufferIn.hasRemaining()) {
                        val data = bufferIn.getShort()
                        bufferOut.putShort(data)
                    } else {
                        bufferOut.putShort(0)
                    }
                }
            }

            bufferOut.flip()

            return bytesToCopy == maxBytesBufferIn
        }
    }

    private data class RecordingInfo(
        val wallDurationNanos: Long,
        val framesTotal: Long,
        val framesEncoded: Long,
        val sampleRate: Int,
        val channelCount: Int,
        val bufferFrames: Long,
        val bufferOverruns: Int,
        val wasEverPaused: Boolean,
        val wasEverHolding: Boolean,
    ) {
        val durationSecsWall = wallDurationNanos.toDouble() / 1_000_000_000.0
        val durationSecsTotal = framesTotal.toDouble() / sampleRate
        val durationSecsEncoded = framesEncoded.toDouble() / sampleRate

        override fun toString() = buildString {
            append("Wall: ${"%.1f".format(durationSecsWall)}s")
            append(", Total: $framesTotal frames (${"%.1f".format(durationSecsTotal)}s)")
            append(", Encoded: $framesEncoded frames (${"%.1f".format(durationSecsEncoded)}s)")
            append(", Sample rate: $sampleRate")
            append(", Channel count: $channelCount")
            append(", Buffer frames: $bufferFrames")
            append(", Buffer overruns: $bufferOverruns")
            append(", Was ever paused: $wasEverPaused")
            append(", Was ever holding: $wasEverHolding")
        }
    }

    private class ReadSamplesException(cause: Throwable? = null)
        : Exception("Failed to read audio samples", cause)

    private class PureSilenceException(cause: Throwable? = null)
        : Exception("Audio contained pure silence", cause)

    class LostOutputDirPermissionsException(cause: Throwable? = null)
        : Exception("Lost permissions to output directory", cause)

    sealed interface FailureComponent {
        data class AndroidMedia(val stackFrame: StackTraceElement) : FailureComponent

        data object Other : FailureComponent
    }

    sealed interface DiscardReason {
        data object Intentional : DiscardReason

        data class Silence(val callPackage: String) : DiscardReason
    }

    sealed interface Status {
        data object Succeeded : Status

        data class Failed(val component: FailureComponent, val exception: Exception?) : Status

        data class Discarded(val reason: DiscardReason) : Status

        data object Cancelled : Status
    }

    interface OnRecordingCompletedListener {
        fun onRecordingStateChanged(thread: RecorderThread)

        fun onRecordingCompleted(
            thread: RecorderThread,
            file: OutputFile?,
            additionalFiles: List<OutputFile>,
            status: Status,
        )
    }
}
