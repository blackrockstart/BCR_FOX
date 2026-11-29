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
import android.system.Os
import android.system.OsConstants
import android.telecom.Call
import android.telecom.PhoneAccount
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.net.toFile
import androidx.documentfile.provider.DocumentFile
import com.chiller3.bcr.extension.DOCUMENTS_RELAXED_MIME_TYPE
import com.chiller3.bcr.extension.findOrCreateFile
import com.chiller3.bcr.extension.moveTo
import com.chiller3.bcr.extension.openFileDescriptor
import com.chiller3.bcr.extension.toSingleLineString
import com.chiller3.bcr.extension.tryDelete
import com.chiller3.bcr.format.Format
import com.chiller3.bcr.format.NoOpEncoder
import com.chiller3.bcr.format.RiffWaveContainer
import com.chiller3.bcr.format.SampleRate
import com.chiller3.bcr.output.CallMetadata
import com.chiller3.bcr.output.OutputDirUtils
import com.chiller3.bcr.output.OutputFile
import com.chiller3.bcr.output.OutputFilenameGenerator
import com.chiller3.bcr.output.PhoneNumber
import com.chiller3.bcr.output.Retention
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZonedDateTime
import java.util.zip.ZipFile

class RecorderThread(
    private val context: Context,
    private val listener: OnRecordingCompletedListener,
    parentCall: Call?,
    private val isVoip: Boolean = false,
) : Thread(RecorderThread::class.java.simpleName) {
    private val tag = "${RecorderThread::class.java.simpleName}/${id}"
    private val prefs = Preferences(context)
    private val dirUtils = OutputDirUtils(context, prefs)
    private val filenameGenerator = OutputFilenameGenerator(context, parentCall)

    private val isDebug = prefs.isDebugMode
    private val logcatProcess = if (isDebug) {
        Log.d(tag, "Starting log file (${BuildConfig.VERSION_NAME})")
        try {
            ProcessBuilder("logcat", "-d", "-v", "threadtime", "*:V")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            Log.w(tag, "Failed to start logcat", e)
            null
        }
    } else {
        null
    }

    @Volatile
    private var isCancelled = false
    private var captureFailed = false

    private var keepRecording = if (isVoip) {
        KeepState.KEEP
    } else {
        when (prefs.callLogAction) {
            CallLogAction.SAVE -> KeepState.KEEP
            CallLogAction.DELETE -> KeepState.DISCARD
            CallLogAction.IGNORE -> KeepState.KEEP
        }
    }
    private var isPaused = false

    private val sources: Array<Int>
    private val format: Format
    private val formatParam: UInt?
    private val sampleRate: SampleRate

    init {
        Log.i(tag, "Created thread for call: $parentCall (isVoip=$isVoip)")

        onCallDetailsChanged(parentCall)

        val savedFormat = Format.fromPreferences(prefs)
        sources = savedFormat.audioSource.sources
        format = savedFormat.format
        formatParam = savedFormat.param
        sampleRate = if (isVoip) {
            SampleRate(48_000u)
        } else {
            savedFormat.sampleRate
        }
    }

    private fun redactTruncate(msg: String): String = buildString {
        val n = 100
        if (msg.length > n) {
            append(msg.take(n))
            append("...")
        } else {
            append(msg)
        }
    }

    @Synchronized
    fun onCallDetailsChanged(call: Call?) {
        if (call == null) {
            return
        }

        val details = call.details
        val handleUri = details.handle
        val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            details.state
        } else {
            @Suppress("DEPRECATION")
            call.state
        }

        val direction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (details.callDirection) {
                Call.Details.DIRECTION_INCOMING -> "in"
                Call.Details.DIRECTION_OUTGOING -> "out"
                Call.Details.DIRECTION_UNKNOWN -> null
                else -> null
            }
        } else {
            null
        }

        var simSlot: Int? = null
        var networkOperator: String? = null
        var callLogName: String? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val subscriptionManager = context.getSystemService(SubscriptionManager::class.java)
            val telephonyManager = context.getSystemService(TelephonyManager::class.java)

            val accountHandle = details.accountHandle
            if (accountHandle != null) {
                val subId = telephonyManager.getSubscriptionId(accountHandle)
                if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    @SuppressLint("MissingPermission")
                    val subInfo = subscriptionManager.getActiveSubscriptionInfo(subId)
                    if (subInfo != null) {
                        simSlot = subInfo.simSlotIndex + 1
                        networkOperator = subInfo.carrierName?.toString()
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            callLogName = details.contactDisplayName
        }

        val callerName = details.callerDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        val phoneNumber = if (handleUri?.scheme == PhoneAccount.SCHEME_TEL) {
            handleUri.schemeSpecificPart?.trim()?.takeIf { it.isNotEmpty() }?.let {
                PhoneNumber(it)
            }
        } else {
            null
        }

        val creationTime = details.creationTimeMillis.takeIf { it > 0 }?.let {
            ZonedDateTime.ofInstant(
                Instant.ofEpochMilli(it),
                ZonedDateTime.now().zone,
            )
        }
        val connectTime = details.connectTimeMillis.takeIf { it > 0 }?.let {
            ZonedDateTime.ofInstant(
                Instant.ofEpochMilli(it),
                ZonedDateTime.now().zone,
            )
        }

        val redirectionHistory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            details.gatewayInfo?.originalAddress?.schemeSpecificPart?.let {
                listOf(PhoneNumber(it))
            } ?: emptyList()
        } else {
            emptyList()
        }

        val metadata = CallMetadata(
            timestamp = creationTime ?: ZonedDateTime.now(),
            direction = direction,
            simSlot = simSlot,
            networkOperatorName = networkOperator,
            callLogName = callLogName,
            callerName = callerName,
            phoneNumber = phoneNumber,
            redirectionHistory = redirectionHistory,
            connectTimestamp = connectTime,
            state = state,
        )

        filenameGenerator.update(metadata)
    }

    override fun run() {
        var status: Status = Status.Failed(null)
        var file: OutputFile? = null
        val additionalFiles = mutableListOf<OutputFile>()

        try {
            Log.i(tag, "Recording thread started")

            if (isCancelled) {
                Log.i(tag, "Recording cancelled before it began")
                return
            }

            val initialState = keepRecording
            Log.d(tag, "Keep state updated: $initialState")

            val initialPaused = isPaused
            Log.d(tag, "Pause state updated: $initialPaused")

            val tempDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "tmp")
            tempDir.mkdirs()

            val filename = if (isVoip) {
                val ts = OutputFilenameGenerator.FORMATTER.format(ZonedDateTime.now())
                "${ts}_voip"
            } else {
                filenameGenerator.generate()
            }

            val mimeType = format.mimeTypeContainer
            val tempFile = createFileInDir(DocumentFile.fromFile(tempDir), filename, mimeType)
            val outputFile = try {
                val targetDir = dirUtils.getOutputDir()
                val moved = tempFile.moveTo(targetDir)
                OutputFile(moved, OutputFile.Compression.NONE)
            } catch (e: Exception) {
                Log.w(tag, "Failed to move initial file to target dir, keeping in temp dir", e)
                OutputFile(tempFile, OutputFile.Compression.NONE)
            }
            file = outputFile

            if (!isVoip && prefs.writeMetadata) {
                try {
                    val metaFile = createFileInDir(
                        dirUtils.getOutputDir(),
                        filename,
                        "application/json",
                    )
                    metaFile.openFileDescriptor(context, "wt").use { pfd ->
                        FileOutputStream(pfd.fileDescriptor).use { fos ->
                            fos.write(filenameGenerator.metadata.toJson().toByteArray())
                        }
                    }
                    additionalFiles.add(OutputFile(metaFile, OutputFile.Compression.NONE))
                } catch (e: Exception) {
                    Log.w(tag, "Failed to write metadata file", e)
                }
            } else {
                Log.i(tag, "Metadata writing is disabled or not applicable")
            }

            try {
                outputFile.file.openFileDescriptor(context, "wt").use { pfd ->
                    if (isVoip) {
                        recordVoipAlsaUntilCancelled(pfd)
                    } else {
                        recordUntilCancelled(pfd)
                    }
                }
            } finally {
                val finalState = keepRecording
                Log.i(tag, "Keeping all existing files")
                if (finalState == KeepState.DISCARD) {
                    outputFile.file.tryDelete()
                    additionalFiles.forEach { it.file.tryDelete() }
                }
            }

            if (keepRecording == KeepState.KEEP) {
                status = Status.Succeeded
            }
        } catch (e: Exception) {
            Log.e(tag, "Error during recording", e)
            status = Status.Failed(e.message)
        } finally {
            Log.i(tag, "Recording thread completed")

            if (logcatProcess != null) {
                Log.d(tag, "Stopping log file")
                try {
                    val logFilename = if (isVoip) {
                        val ts = OutputFilenameGenerator.FORMATTER.format(ZonedDateTime.now())
                        "${ts}_voip.log"
                    } else {
                        "${filenameGenerator.generate()}.log"
                    }
                    val tempDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "tmp")
                    tempDir.mkdirs()
                    val tempLog = createFileInDir(DocumentFile.fromFile(tempDir), logFilename, "text/plain")
                    tempLog.openFileDescriptor(context, "wt").use { pfd ->
                        FileOutputStream(pfd.fileDescriptor).use { fos ->
                            logcatProcess.inputStream.copyTo(fos)
                        }
                    }
                    logcatProcess.destroy()
                    val movedLog = tempLog.moveTo(dirUtils.getOutputDir())
                    additionalFiles.add(OutputFile(movedLog, OutputFile.Compression.NONE))
                } catch (e: Exception) {
                    Log.w(tag, "Failed to save logcat", e)
                }
            }

            if (!isVoip && prefs.retention != Retention.NO_LIMIT) {
                try {
                    dirUtils.purgeOldFiles()
                } catch (e: Exception) {
                    Log.w(tag, "Failed to purge old files", e)
                }
            }

            listener.onRecordingCompleted(this, file, additionalFiles, status)
        }
    }

    private fun createFileInDir(dir: DocumentFile, filename: String, mimeType: String): DocumentFile {
        return dir.findOrCreateFile(mimeType, filename)
            ?: throw IOException("Failed to create file $filename in ${dir.uri}")
    }

    fun cancel() {
        Log.d(tag, "Requested cancellation")
        isCancelled = true
    }

    fun setKeepState(state: KeepState) {
        Log.d(tag, "Keep state updated: $state")
        keepRecording = state
    }

    fun setPaused(paused: Boolean) {
        Log.d(tag, "Pause state updated: $paused")
        isPaused = paused
    }

    private fun findMtkCapBinary(): File {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        if (nativeDir != null) {
            val f = File(nativeDir, "libmtkcap.so")
            if (f.exists()) {
                return f
            }
        }

        // System priv-app installed via Magisk does not extract JNI libs automatically.
        // Extract lib/arm64-v8a/libmtkcap.so from our own APK into app filesDir.
        val outFile = File(context.filesDir, "mtkcap")
        val apkPath = context.applicationInfo.sourceDir
        ZipFile(apkPath).use { zip ->
            val entry = zip.getEntry("lib/arm64-v8a/libmtkcap.so")
                ?: zip.getEntry("lib/armeabi-v7a/libmtkcap.so")
                ?: throw IllegalStateException("libmtkcap.so not found in $nativeDir or inside APK ($apkPath)")

            if (!outFile.exists() || outFile.length() != entry.size) {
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

    private fun readFully(stream: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size && !isCancelled) {
            val n = stream.read(buffer, total, buffer.size - total)
            if (n <= 0) {
                break
            }
            total += n
        }
        return total
    }

    private fun applyStereoGain(buf: ByteArray, bytesRead: Int, leftGain: Int, rightGain: Int) {
        val sb = ByteBuffer.wrap(buf, 0, bytesRead).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val count = bytesRead / 2
        var i = 0
        while (i + 1 < count) {
            val l = (sb.get(i).toInt() * leftGain).coerceIn(-32768, 32767)
            val r = (sb.get(i + 1).toInt() * rightGain).coerceIn(-32768, 32767)
            sb.put(i, l.toShort())
            sb.put(i + 1, r.toShort())
            i += 2
        }
    }

    private fun recordVoipAlsaUntilCancelled(pfd: ParcelFileDescriptor) {
        val bin = findMtkCapBinary()
        Log.i(tag, "Starting VoIP ALSA capture via ${bin.absolutePath}")

        val process = ProcessBuilder("su", "-c", bin.absolutePath)
            .redirectErrorStream(false)
            .start()

        val stderrThread = Thread {
            try {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { Log.d(tag, "mtkcap: $it") }
                }
            } catch (_: Exception) {
            }
        }.apply {
            isDaemon = true
            start()
        }

        val container = format.getContainer(pfd.fileDescriptor)
        val channelCount = 2u
        val frameSize = channelCount.toInt() * 2 // 16-bit stereo = 4 bytes per frame
        val framesPerChunk = 960 // 20 ms at 48000 Hz
        val chunkBytes = framesPerChunk * frameSize

        val mediaFormat = format.getMediaFormat(channelCount, sampleRate, formatParam)
        val encoder = format.getEncoder(mediaFormat, container)

        val readBuf = ByteArray(chunkBytes)
        val pcmBuf = ByteBuffer.allocateDirect(chunkBytes).order(ByteOrder.nativeOrder())

        try {
            encoder.start()
            val stdout = process.inputStream

            while (!isCancelled) {
                val n = readFully(stdout, readBuf)
                if (n <= 0) {
                    break
                }
                val alignedBytes = n - (n % frameSize)
                if (alignedBytes <= 0) {
                    continue
                }

                if (isPaused) {
                    readBuf.fill(0, 0, alignedBytes)
                } else {
                    // Amplify Left (Mic) x16 and Right (Downlink) x8 with hard clipping protection
                    applyStereoGain(readBuf, alignedBytes, leftGain = 16, rightGain = 8)
                }

                pcmBuf.clear()
                pcmBuf.put(readBuf, 0, alignedBytes)
                pcmBuf.flip()

                encoder.encode(pcmBuf, false)
            }

            pcmBuf.clear()
            pcmBuf.flip()
            encoder.encode(pcmBuf, true)
        } finally {
            try {
                process.outputStream.close()
            } catch (_: Exception) {
            }
            try {
                process.destroy()
            } catch (_: Exception) {
            }
            try {
                encoder.stop()
                encoder.release()
            } catch (e: Exception) {
                Log.w(tag, "Error stopping encoder", e)
            }
            try {
                container.stop()
                container.release()
            } catch (e: Exception) {
                Log.w(tag, "Error stopping container", e)
            }
            stderrThread.join(500)
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordUntilCancelled(pfd: ParcelFileDescriptor) {
        val channelCount = sources.size.toUInt()
        val minBufSize = AudioRecord.getMinBufferSize(
            sampleRate.toInt(),
            CHANNEL_CONFIG,
            ENCODING,
        )
        if (minBufSize < 0) {
            throw IllegalStateException("Failure when querying minimum buffer size: $minBufSize")
        }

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
                audioRecords.add(audioRecord)
            }

            val container = format.getContainer(pfd.fileDescriptor)
            val mediaFormat = format.getMediaFormat(channelCount, sampleRate, formatParam)
            val encoder = format.getEncoder(mediaFormat, container)

            val frameSize = channelCount.toInt() * 2
            val framesPerRead = minBufSize / 2
            val monoBuf = ShortArray(framesPerRead)
            val interleavedBuf = ShortArray(framesPerRead * sources.size)
            val pcmBuf = ByteBuffer.allocateDirect(interleavedBuf.size * 2).order(ByteOrder.nativeOrder())

            try {
                for (ar in audioRecords) {
                    ar.startRecording()
                }
                encoder.start()

                while (!isCancelled) {
                    var minRead = framesPerRead
                    val channelData = Array(sources.size) { ShortArray(framesPerRead) }

                    for (ch in audioRecords.indices) {
                        val read = audioRecords[ch].read(channelData[ch], 0, framesPerRead)
                        if (read < 0) {
                            throw IOException("AudioRecord.read failed: $read")
                        }
                        if (read < minRead) {
                            minRead = read
                        }
                    }

                    if (minRead <= 0) {
                        continue
                    }

                    if (isPaused) {
                        interleavedBuf.fill(0, 0, minRead * sources.size)
                    } else {
                        for (f in 0 until minRead) {
                            for (ch in audioRecords.indices) {
                                interleavedBuf[f * sources.size + ch] = channelData[ch][f]
                            }
                        }
                    }

                    pcmBuf.clear()
                    pcmBuf.asShortBuffer().put(interleavedBuf, 0, minRead * sources.size)
                    pcmBuf.limit(minRead * frameSize)

                    encoder.encode(pcmBuf, false)
                }

                pcmBuf.clear()
                pcmBuf.flip()
                encoder.encode(pcmBuf, true)
            } finally {
                for (ar in audioRecords) {
                    try {
                        ar.stop()
                    } catch (_: Exception) {
                    }
                }
                try {
                    encoder.stop()
                    encoder.release()
                } catch (_: Exception) {
                }
                try {
                    container.stop()
                    container.release()
                } catch (_: Exception) {
                }
            }
        } finally {
            for (ar in audioRecords) {
                ar.release()
            }
        }
    }

    enum class KeepState {
        KEEP,
        DISCARD,
    }

    sealed interface Status {
        data object Succeeded : Status
        data class Failed(val error: String?) : Status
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

    companion object {
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
