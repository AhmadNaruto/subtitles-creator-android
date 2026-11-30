package com.subtitlecreator.service

import android.content.Context
import android.util.Log
import com.subtitlecreator.jni.WhisperLib
import com.subtitlecreator.model.TranscriptionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orchestrates model load → RIFF/WAV PCM decode → native Silero VAD
 * → whisper.cpp call → word sanitization & configurable phrase chunking.
 *
 * Shared as a process singleton so consecutive short-video transcriptions reuse the
 * loaded Whisper model and native Silero VAD context without reloading from flash.
 */
class WhisperService(context: Context? = null) {

    private var ctxPtr: Long = 0L
    private var loadedModelPath: String? = null
    private var appContext: Context? = context?.applicationContext
    private val mutex = Mutex()
    private val busy = AtomicBoolean(false)

    fun setContext(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    fun isBusy(): Boolean = busy.get()

    private fun getNativeVadModelPath(): String? {
        val ctx = appContext ?: return null
        val target = File(ctx.filesDir, "models/ggml-silero-v6.2.0.bin")
        if (!target.exists() || target.length() == 0L) {
            target.parentFile?.mkdirs()
            try {
                ctx.assets.open("models/ggml-silero-v6.2.0.bin").use { input ->
                    target.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                Log.i(TAG, "Extracted native VAD model to ${target.absolutePath} (${target.length()} bytes)")
            } catch (e: Exception) {
                Log.w(TAG, "Native VAD model not found in assets or failed to extract: ${e.message}")
                return null
            }
        }
        return if (target.exists() && target.length() > 0) target.absolutePath else null
    }

    suspend fun ensureLoaded(modelFile: File) = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (ctxPtr != 0L && loadedModelPath == modelFile.absolutePath) return@withContext
            if (ctxPtr != 0L) {
                WhisperLib.free(ctxPtr)
                ctxPtr = 0L
                loadedModelPath = null
            }
            require(modelFile.exists()) { "Model file missing: ${modelFile.absolutePath}" }
            ctxPtr = WhisperLib.init(modelFile.absolutePath)
            loadedModelPath = modelFile.absolutePath
            Log.i(TAG, "Loaded: ${modelFile.name} (${modelFile.length() / 1024 / 1024} MB)")
        }
    }

    fun releaseIfModel(modelFile: File): Boolean {
        if (loadedModelPath != modelFile.absolutePath) return false
        return releaseIfIdle()
    }

    fun releaseIfIdle(): Boolean {
        if (busy.get()) return false
        if (!mutex.tryLock()) return false
        try {
            if (ctxPtr != 0L && !busy.get()) {
                WhisperLib.free(ctxPtr)
                ctxPtr = 0L
                loadedModelPath = null
                Log.i(TAG, "Released idle Whisper context from memory")
                return true
            }
            return false
        } finally {
            mutex.unlock()
        }
    }

    fun release() {
        if (mutex.tryLock()) {
            try {
                if (ctxPtr != 0L) {
                    WhisperLib.free(ctxPtr)
                    ctxPtr = 0L
                    loadedModelPath = null
                }
            } finally {
                mutex.unlock()
            }
        }
    }

    suspend fun transcribe(
        wav16kMono: File,
        language: String = "auto",
        nThreads: Int = 4,
        useVad: Boolean = true,
        maxWordsPerSubtitle: Int = 3,
        isVertical: Boolean = true,
        onStatusUpdate: (String) -> Unit = {},
        onProgress: (Int) -> Unit = {}
    ): TranscriptionResult = mutex.withLock {
        withContext(Dispatchers.Default) {
            check(ctxPtr != 0L) { "Model not loaded — call ensureLoaded() first" }
            busy.set(true)
            try {
                onStatusUpdate("Membaca & decode data audio WAV...")
                val pcm = readWavPcmFloat(wav16kMono)
                val totalSec = (pcm.size / 16000.0).toInt()
                val min = totalSec / 60
                val sec = totalSec % 60
                val durStr = if (min > 0) "${min}m ${sec}s" else "${sec}s"
                Log.i(TAG, "Decoded ${pcm.size} samples ($durStr)")

                val vadPath = if (useVad) getNativeVadModelPath() else null
                if (vadPath != null) {
                    onStatusUpdate("Mentranskripsi dengan Whisper AI + Native Silero VAD ($durStr audio)...")
                    Log.i(TAG, "Transcribing with native whisper.cpp VAD ($vadPath)")
                } else {
                    onStatusUpdate("Menjalankan Whisper AI pada $durStr audio...")
                    Log.i(TAG, "Transcribing continuous audio without VAD")
                }

                val vadLabel = if (vadPath != null) " (Silero VAD)" else ""
                val raw = WhisperLib.transcribe(
                    ctxPtr = ctxPtr,
                    pcm = pcm,
                    language = language,
                    nThreads = nThreads,
                    translate = false,
                    vadModelPath = vadPath,
                    onProgress = { p ->
                        onProgress(p)
                        onStatusUpdate("Mentranskripsi $durStr audio$vadLabel: $p%")
                    }
                )

                val detectedLang = if (language == "auto") {
                    WhisperLib.detectedLanguage(ctxPtr)?.takeIf { it.isNotBlank() } ?: "auto"
                } else {
                    language
                }

                val sanitizedWords = SubtitleChunker.sanitizeRawWords(raw)
                val phrases = SubtitleChunker.groupWords(
                    words = sanitizedWords,
                    maxWords = maxWordsPerSubtitle,
                    isVertical = isVertical
                )

                TranscriptionResult(
                    language = detectedLang,
                    subtitles = phrases,
                    rawWords = sanitizedWords
                )
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * Decode a 16kHz mono PCM16 WAV file into a float32 array normalized to [-1, 1],
     * scanning RIFF chunks properly so non-44-byte headers (LIST/INFO/JUNK) never corrupt PCM.
     */
    private fun readWavPcmFloat(wav: File): FloatArray {
        RandomAccessFile(wav, "r").use { raf ->
            val fileLen = raf.length()
            require(fileLen >= 44L) { "WAV file too small: $fileLen bytes" }

            val riff = ByteArray(12)
            raf.readFully(riff)
            val rb = ByteBuffer.wrap(riff).order(ByteOrder.LITTLE_ENDIAN)
            require(rb.getInt(0) == 0x46464952) { "Not a RIFF/WAV file" }
            require(rb.getInt(8) == 0x45564157) { "Not a WAVE file" }

            var foundFmt = false
            var dataOffset = -1L
            var dataSize = 0L

            val chunkHeader = ByteArray(8)
            val hb = ByteBuffer.wrap(chunkHeader).order(ByteOrder.LITTLE_ENDIAN)

            while (raf.filePointer + 8L <= fileLen) {
                raf.readFully(chunkHeader)
                val chunkId = hb.getInt(0)
                val chunkSize = hb.getInt(4).toLong() and 0xFFFF_FFFFL
                val payloadStart = raf.filePointer

                when (chunkId) {
                    0x20746D66 -> { // "fmt "
                        require(chunkSize >= 16L) { "Invalid fmt chunk size: $chunkSize" }
                        val fmt = ByteArray(16)
                        raf.readFully(fmt)
                        val fb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        val audioFormat = fb.getShort(0).toInt() and 0xFFFF
                        val numChannels = fb.getShort(2).toInt() and 0xFFFF
                        val sampleRate = fb.getInt(4)
                        val bitsPerSample = fb.getShort(14).toInt() and 0xFFFF
                        require(audioFormat == 1) { "Expected PCM format (1), got $audioFormat" }
                        require(sampleRate == 16000) { "Expected 16kHz WAV, got ${sampleRate}Hz" }
                        require(numChannels == 1) { "Expected mono WAV, got $numChannels channels" }
                        require(bitsPerSample == 16) { "Expected PCM16, got $bitsPerSample bps" }
                        foundFmt = true
                        val skipRest = payloadStart + chunkSize + (chunkSize and 1L)
                        raf.seek(minOf(skipRest, fileLen))
                    }
                    0x61746164 -> { // "data"
                        dataOffset = payloadStart
                        dataSize = minOf(chunkSize, fileLen - payloadStart)
                        break
                    }
                    else -> {
                        val nextPos = payloadStart + chunkSize + (chunkSize and 1L)
                        if (nextPos <= payloadStart || nextPos > fileLen) break
                        raf.seek(nextPos)
                    }
                }
            }

            require(foundFmt && dataOffset >= 0L) { "Invalid WAV: missing fmt or data chunk" }

            raf.seek(dataOffset)
            val totalBytes = dataSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() and -2
            val totalSamples = totalBytes / 2
            val out = FloatArray(totalSamples)

            val chunkBytes = ByteArray(32768)
            val chunkBuffer = ByteBuffer.wrap(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
            var sampleIdx = 0
            var remaining = totalBytes

            while (remaining > 0) {
                val toRead = minOf(remaining, chunkBytes.size)
                raf.readFully(chunkBytes, 0, toRead)
                chunkBuffer.position(0)
                val samplesInChunk = toRead / 2
                for (i in 0 until samplesInChunk) {
                    out[sampleIdx++] = chunkBuffer.short.toFloat() / 32768f
                }
                remaining -= toRead
            }
            return out
        }
    }

    companion object {
        private const val TAG = "WhisperService"

        @Volatile
        private var sharedInstance: WhisperService? = null

        fun getInstance(context: Context): WhisperService {
            val existing = sharedInstance
            if (existing != null) {
                existing.setContext(context)
                return existing
            }
            return synchronized(this) {
                sharedInstance ?: WhisperService(context.applicationContext).also { sharedInstance = it }
            }
        }
    }
}
