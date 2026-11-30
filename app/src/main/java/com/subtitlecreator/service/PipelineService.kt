package com.subtitlecreator.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.subtitlecreator.model.BatchStatus
import com.subtitlecreator.jni.WhisperLib
import com.subtitlecreator.util.FileUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Foreground service that owns the long-running pipeline operations
 * (model download, transcription, export) so they survive screen-off,
 * Doze mode, and the activity being destroyed.
 *
 * Communication with the UI is one-way via [PipelineStore] (StateFlow).
 */
class PipelineService : Service() {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val whisper by lazy { WhisperService.getInstance(applicationContext) }
    private val translator = TranslationService()
    private lateinit var ffmpeg: FFmpegService
    private lateinit var burner: SubtitleBurner
    private lateinit var modelDl: ModelDownloadService
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        PipelineStore.ensureInitialized(applicationContext)
        whisper.setContext(applicationContext)
        ffmpeg = FFmpegService(applicationContext)
        burner = SubtitleBurner(applicationContext)
        modelDl = ModelDownloadService(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat("Ready", 0)
        when (intent?.action) {
            ACTION_DOWNLOAD  -> startDownload(intent.getStringExtra(EXTRA_MODEL_ID))
            ACTION_TRANSCRIBE -> startTranscribe(
                videoPath = intent.getStringExtra(EXTRA_VIDEO_PATH) ?: return stopAndReturn(),
                language = intent.getStringExtra(EXTRA_LANGUAGE)
            )
            ACTION_EXPORT     -> startExport(
                videoPath = intent.getStringExtra(EXTRA_VIDEO_PATH) ?: return stopAndReturn(),
                exportType = intent.getStringExtra(EXTRA_EXPORT_TYPE) ?: EXPORT_TYPE_MP4
            )
            ACTION_BATCH_START -> startBatch(
                language = intent.getStringExtra(EXTRA_LANGUAGE),
                targetLanguage = intent.getStringExtra(EXTRA_TARGET_LANGUAGE)
            )
            ACTION_CANCEL     -> cancelActive()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    // --- operations -------------------------------------------------------

    private fun startDownload(modelId: String? = null) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            acquireWakeLock()
            try {
                val targetId = modelId ?: PipelineStore.current().selectedModelId
                val spec = modelDl.getModelById(targetId)
                updateNotification("Downloading ${spec.displayName}…", 0)
                modelDl.download(spec) { done, total ->
                    PipelineStore.update { it.copy(modelDownloadMb = done, modelTotalMb = total) }
                    val pct = if (total > 0) (done * 100 / total) else 0
                    updateNotification("Downloading ${spec.displayName} $done / $total MB", pct)
                }
                PipelineStore.update {
                    it.copy(
                        modelReady = true,
                        downloadedModelIds = modelDl.getDownloadedModelIds(),
                        modelDownloadMb = 0,
                        modelTotalMb = 0
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "download failed", t)
                PipelineStore.update { it.copy(error = "Model download failed: ${t.message}", modelDownloadMb = 0, modelTotalMb = 0) }
            } finally {
                releaseWakeLock()
                stopSelf()
            }
        }
    }

    private fun startTranscribe(videoPath: String, language: String? = null) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            acquireWakeLock()
            try {
                val video = File(videoPath)
                val spec = modelDl.getModelById(PipelineStore.current().selectedModelId)

                // Tahap 1: Ekstraksi Audio
                PipelineStore.update {
                    it.copy(
                        transcribing = true,
                        transcribeProgress = 0,
                        transcribeStage = "Tahap 1/3: Mengekstrak Audio",
                        transcribeDetail = "Membaca video dan mengekstrak audio ke 16kHz PCM (FFmpeg)...",
                        error = null
                    )
                }
                updateNotification("Mengekstrak audio video…", 0)

                val wav = File(video.parentFile, video.nameWithoutExtension + ".wav")
                ffmpeg.extractAudio16kMono(video, wav)

                // Tahap 2: Memuat Model
                PipelineStore.update {
                    it.copy(
                        transcribeStage = "Tahap 2/3: Memuat Model Whisper",
                        transcribeDetail = "Memuat ${spec.displayName} ke memori RAM..."
                    )
                }
                updateNotification("Memuat model Whisper…", 0)
                whisper.ensureLoaded(modelDl.modelFile(spec))

                // Tahap 3: Transkripsi AI
                PipelineStore.update {
                    it.copy(
                        transcribeStage = "Tahap 3/3: Transkripsi Whisper AI",
                        transcribeDetail = "Menjalankan neural network Whisper di CPU..."
                    )
                }
                updateNotification("Mentranskripsi dengan Whisper AI…", 0)

                val optimalThreads = detectOptimalThreads()
                val curState = PipelineStore.current()
                val chosenLang = language ?: curState.sourceLanguage
                val orientation = FileUtils.getVideoOrientation(video)

                val result = whisper.transcribe(
                    wav16kMono = wav,
                    language = chosenLang,
                    nThreads = optimalThreads,
                    useVad = true,
                    maxWordsPerSubtitle = curState.maxWordsPerSubtitle,
                    isVertical = orientation.isVertical,
                    onStatusUpdate = { status ->
                        PipelineStore.update { it.copy(transcribeDetail = status) }
                    },
                    onProgress = { p ->
                        PipelineStore.update { it.copy(transcribeProgress = p) }
                        updateNotification("Mentranskripsi: $p%", p)
                    }
                )

                // Cleanup temporary WAV to free up storage
                runCatching { if (wav.exists()) wav.delete() }

                PipelineStore.update {
                    it.copy(
                        transcribing = false,
                        rawWords = result.rawWords,
                        subtitles = result.subtitles,
                        detectedLanguage = result.language,
                        hasManualSubtitleEdits = false,
                        transcribeProgress = 100,
                        transcribeStage = "Selesai",
                        transcribeDetail = "Transkripsi berhasil dibuat!"
                    )
                }
                updateNotification("Transkripsi selesai!", 100)
            } catch (t: Throwable) {
                if (t is java.util.concurrent.CancellationException || t is kotlinx.coroutines.CancellationException || t.message?.contains("cancel", ignoreCase = true) == true) {
                    Log.i(TAG, "Transkripsi dibatalkan oleh pengguna")
                    PipelineStore.update {
                        it.copy(
                            transcribing = false,
                            transcribeProgress = 0,
                            transcribeStage = "",
                            transcribeDetail = ""
                        )
                    }
                } else {
                    Log.e(TAG, "transcribe failed", t)
                    PipelineStore.update {
                        it.copy(
                            transcribing = false,
                            error = "Gagal transkripsi: ${t.message}"
                        )
                    }
                }
            } finally {
                runCatching {
                    val video = File(videoPath)
                    val wav = File(video.parentFile, video.nameWithoutExtension + ".wav")
                    if (wav.exists()) wav.delete()
                }
                releaseWakeLock()
                stopSelf()
            }
        }
    }

    private fun startExport(videoPath: String, exportType: String = EXPORT_TYPE_MP4) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            acquireWakeLock()
            try {
                val curState = PipelineStore.current()
                val subs = curState.subtitles
                if (subs.isEmpty()) {
                    PipelineStore.update { it.copy(exporting = false) }
                    stopSelf()
                    return@launch
                }

                val isMkv = exportType.equals(EXPORT_TYPE_MKV, ignoreCase = true)
                val typeTag = if (isMkv) EXPORT_TYPE_MKV else EXPORT_TYPE_MP4
                val detailMsg = if (isMkv) {
                    "Menggabungkan soft subtitle ke kontainer MKV (FFmpeg stream copy)..."
                } else {
                    "Membakar subtitle ke dalam frame video MP4 (Media3)..."
                }

                PipelineStore.update {
                    it.copy(
                        exporting = true,
                        exportProgress = 0,
                        exportType = typeTag,
                        exportDetail = detailMsg,
                        exportedFile = null,
                        savedUri = null,
                        error = null
                    )
                }
                updateNotification(if (isMkv) "Embedding MKV subtitles…" else "Burning subtitles…", 0)

                val video = File(videoPath)
                val orientation = FileUtils.getVideoOrientation(video)
                val orientDesc = if (orientation.isVertical) "Vertikal (${orientation.displayWidth}×${orientation.displayHeight})" else "Horizontal (${orientation.displayWidth}×${orientation.displayHeight})"
                Log.i(TAG, "Starting export. Input video orientation: $orientDesc, rot=${orientation.rotationDegrees}")

                val out = if (isMkv) {
                    FileUtils.outputMkvFile(applicationContext, sourceFileName = video.name)
                } else {
                    FileUtils.outputVideoFile(applicationContext)
                }

                if (isMkv) {
                    val subLang = curState.detectedLanguage.takeIf { it.isNotBlank() && it != "auto" }
                        ?: curState.sourceLanguage
                    PipelineStore.update { it.copy(exportProgress = 25, exportDetail = "Membuat softsub SRT & multiplexing MKV ($orientDesc)...") }
                    ffmpeg.embedSrtToMkv(videoIn = video, subtitles = subs, mkvOut = out, subtitleLang = subLang)
                    PipelineStore.update { it.copy(exportProgress = 90, exportDetail = "Menyimpan file MKV ke galeri...") }
                } else {
                    val cur = PipelineStore.current()
                    val fontSize = cur.subtitleFontSize
                    val baseDim = orientation.displayWidth.takeIf { it > 0 } ?: 1080
                    val pxSize = (fontSize * (baseDim / 1080f) * 1.5f).toInt().coerceIn(24, 150)
                    burner.burn(
                        videoIn = video,
                        subtitles = subs,
                        videoOut = out,
                        fontSize = pxSize,
                        positionFraction = cur.subtitlePositionFraction,
                        colorHex = cur.subtitleColorHex,
                        isUppercase = cur.isUppercase
                    ) { p ->
                        PipelineStore.update { it.copy(exportProgress = p, exportDetail = "Merender video $orientDesc dengan subtitle: $p%") }
                        updateNotification("Exporting MP4 $p%", p)
                    }
                }

                val uri = FileUtils.saveToGallery(applicationContext, out, out.name, replaceExisting = isMkv)
                // Retain out file so the preview player and direct sharing can access it reliably.
                // Older temp files are safely pruned by cleanupTempFiles (keeps latest 2).
                FileUtils.cleanupTempFiles(applicationContext, maxKeep = 2)

                PipelineStore.update {
                    it.copy(
                        exporting = false,
                        exportedFile = out,
                        savedUri = uri,
                        exportProgress = 100,
                        exportDetail = if (isMkv) "File MKV dengan soft subtitle berhasil disimpan!" else "Video MP4 dengan subtitle berhasil disimpan!"
                    )
                }
                updateNotification("Export done — saved to gallery", 100)
            } catch (t: Throwable) {
                Log.e(TAG, "export failed", t)
                PipelineStore.update { it.copy(exporting = false, error = "Export failed: ${t.message}") }
            } finally {
                releaseWakeLock()
                stopSelf()
            }
        }
    }

    private fun startBatch(language: String? = null, targetLanguage: String? = null) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            acquireWakeLock()
            PipelineStore.update { it.copy(batchRunning = true, error = null) }
            try {
                val spec = modelDl.getModelById(PipelineStore.current().selectedModelId)
                updateNotification("Memuat model Whisper...", 0)
                whisper.ensureLoaded(modelDl.modelFile(spec))

                val optimalThreads = detectOptimalThreads()

                val curPrefs = PipelineStore.current()
                val chosenLang = language ?: curPrefs.sourceLanguage
                val targetLang = targetLanguage ?: curPrefs.batchTargetLanguage
                val maxWords = curPrefs.maxWordsPerSubtitle

                val totalCount = PipelineStore.current().batchItems.size
                val usedBatchOutputNames = HashSet<String>()
                for (index in 0 until totalCount) {
                    val currentItem = PipelineStore.current().batchItems.getOrNull(index) ?: break
                    if (currentItem.status == BatchStatus.COMPLETED) continue

                    PipelineStore.update {
                        it.copy(
                            batchCurrentIndex = index,
                            batchItems = it.batchItems.mapIndexed { idx, item ->
                                if (idx == index) item.copy(status = BatchStatus.EXTRACTING, stageDetail = "Mengekstrak audio (FFmpeg)...", progress = 0)
                                else item
                            }
                        )
                    }
                    updateNotification("Batch (${index + 1}/$totalCount): ${currentItem.displayName} - Audio", 0)

                    val video = currentItem.file
                    val orientation = FileUtils.getVideoOrientation(video)
                    val wav = File(video.parentFile, "${video.nameWithoutExtension}_temp.wav")
                    var outMkv: File? = null

                    try {
                        // 1. Ekstraksi audio
                        ffmpeg.extractAudio16kMono(video, wav)

                        // 2. Transkripsi Whisper AI
                        PipelineStore.update {
                            it.copy(
                                batchItems = it.batchItems.mapIndexed { idx, item ->
                                    if (idx == index) item.copy(status = BatchStatus.TRANSCRIBING, stageDetail = "Mentranskripsi Whisper AI...")
                                    else item
                                }
                            )
                        }

                        val result = whisper.transcribe(
                            wav16kMono = wav,
                            language = chosenLang,
                            nThreads = optimalThreads,
                            useVad = true,
                            maxWordsPerSubtitle = maxWords,
                            isVertical = orientation.isVertical,
                            onStatusUpdate = { status ->
                                PipelineStore.update { st ->
                                    st.copy(
                                        batchItems = st.batchItems.mapIndexed { idx, item ->
                                            if (idx == index) item.copy(stageDetail = status) else item
                                        }
                                    )
                                }
                            },
                            onProgress = { p ->
                                PipelineStore.update { st ->
                                    st.copy(
                                        batchItems = st.batchItems.mapIndexed { idx, item ->
                                            if (idx == index) item.copy(progress = p) else item
                                        }
                                    )
                                }
                                updateNotification("Batch (${index + 1}/$totalCount): Whisper $p%", p)
                            }
                        )

                        runCatching { if (wav.exists()) wav.delete() }

                        var finalSubs = result.subtitles

                        // 3. Terjemahan (opsional)
                        if (!targetLang.isNullOrBlank() && targetLang != "none") {
                            PipelineStore.update {
                                it.copy(
                                    batchItems = it.batchItems.mapIndexed { idx, item ->
                                        if (idx == index) item.copy(status = BatchStatus.TRANSLATING, stageDetail = "Menerjemahkan bahasa...")
                                        else item
                                    }
                                )
                            }
                            updateNotification("Batch (${index + 1}/$totalCount): Menerjemahkan...", 50)
                            val sourceItems = result.rawWords.ifEmpty { finalSubs }
                            finalSubs = translator.translateWithWords(
                                items = sourceItems,
                                targetLang = targetLang,
                                sourceLang = result.language,
                                maxWordsPerSubtitle = maxWords,
                                isVertical = orientation.isVertical,
                                onProgress = { curr, tot ->
                                    val pct = if (tot > 0) (curr * 100 / tot) else 0
                                    PipelineStore.update { st ->
                                        st.copy(
                                            batchItems = st.batchItems.mapIndexed { idx, item ->
                                                if (idx == index) item.copy(progress = pct, stageDetail = "Menerjemahkan $curr/$tot unit...") else item
                                            }
                                        )
                                    }
                                }
                            ).subtitles
                        }

                        // 4. Muxing soft subtitle ke MKV (Fast stream-copy)
                        PipelineStore.update {
                            it.copy(
                                batchItems = it.batchItems.mapIndexed { idx, item ->
                                    if (idx == index) item.copy(status = BatchStatus.MUXING, stageDetail = "Muxing MKV softsub...")
                                    else item
                                }
                            )
                        }
                        updateNotification("Batch (${index + 1}/$totalCount): Muxing MKV...", 85)

                        val outMkvFile = FileUtils.outputMkvFile(
                            context = applicationContext,
                            sourceFileName = currentItem.displayName,
                            avoidNames = usedBatchOutputNames
                        )
                        outMkv = outMkvFile
                        val isFirstWithThisName = usedBatchOutputNames.add(outMkvFile.name)

                        val subLang = if (!targetLang.isNullOrBlank() && targetLang != "none") targetLang else result.language
                        ffmpeg.embedSrtToMkv(videoIn = video, subtitles = finalSubs, mkvOut = outMkvFile, subtitleLang = subLang)

                        // 5. Simpan ke Galeri
                        FileUtils.saveToGallery(
                            context = applicationContext,
                            source = outMkvFile,
                            displayName = outMkvFile.name,
                            replaceExisting = isFirstWithThisName
                        )

                        PipelineStore.update {
                            it.copy(
                                batchItems = it.batchItems.mapIndexed { idx, item ->
                                    if (idx == index) item.copy(
                                        status = BatchStatus.COMPLETED,
                                        progress = 100,
                                        stageDetail = "Selesai & tersimpan di Galeri!",
                                        outputFile = outMkv
                                    ) else item
                                }
                            )
                        }

                    } catch (t: Throwable) {
                        if (t is java.util.concurrent.CancellationException || t is kotlinx.coroutines.CancellationException || t.message?.contains("cancel", ignoreCase = true) == true) {
                            throw t
                        }
                        Log.e(TAG, "Batch item ${currentItem.displayName} error", t)
                        PipelineStore.update {
                            it.copy(
                                batchItems = it.batchItems.mapIndexed { idx, item ->
                                    if (idx == index) item.copy(
                                        status = BatchStatus.FAILED,
                                        stageDetail = "Gagal: ${t.message}",
                                        error = t.message
                                    ) else item
                                }
                            )
                        }
                    } finally {
                        runCatching { if (wav.exists()) wav.delete() }
                    }
                }

                updateNotification("Semua proses batch selesai!", 100)
            } catch (t: Throwable) {
                if (t is java.util.concurrent.CancellationException || t is kotlinx.coroutines.CancellationException || t.message?.contains("cancel", ignoreCase = true) == true) {
                    Log.i(TAG, "Batch dibatalkan oleh pengguna")
                } else {
                    Log.e(TAG, "Batch process error", t)
                    PipelineStore.update { it.copy(error = "Batch error: ${t.message}") }
                }
            } finally {
                PipelineStore.update { it.copy(batchRunning = false) }
                releaseWakeLock()
                stopSelf()
            }
        }
    }

    private fun cancelActive() {
        WhisperLib.cancel()
        activeJob?.cancel()
        PipelineStore.update {
            it.copy(
                transcribing = false,
                exporting = false,
                batchRunning = false,
                transcribeProgress = 0,
                exportProgress = 0
            )
        }
        stopSelf()
    }

    /**
     * Detects big/performance core count from sysfs (cpu_capacity / cpuinfo_max_freq)
     * so 8-core SoCs pick the right thread count:
     * - Flagships with 5-6 big cores (e.g. Snapdragon 8 Gen 2/3) -> 5-6 threads
     * - Mid-range 2+6 (e.g. MediaTek Helio G96: 2x A76 + 6x A55) -> 4 threads
     */
    private fun detectOptimalThreads(): Int {
        val totalCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val capacities = (0 until totalCores).mapNotNull { cpu ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$cpu/cpu_capacity").readText().trim().toIntOrNull()
            }.getOrNull()
        }
        if (capacities.size == totalCores && capacities.isNotEmpty()) {
            val maxCap = capacities.max()
            val minCap = capacities.min()
            if (maxCap > minCap * 1.35) {
                val bigCores = capacities.count { it >= maxCap * 0.70 }
                return when {
                    bigCores >= 4 -> bigCores.coerceIn(4, 6)
                    totalCores >= 8 -> 4 // e.g. 2x A76 + 6x A55 (Helio G96): 4 threads balances throughput & barrier cost
                    else -> maxOf(2, bigCores)
                }
            }
        }
        return when {
            totalCores >= 8 -> 4
            totalCores in 6..7 -> 4
            totalCores in 4..5 -> (totalCores - 1).coerceAtLeast(2)
            else -> 2
        }
    }

    private fun stopAndReturn(): Int {
        stopSelf()
        return START_NOT_STICKY
    }

    // --- notification + wake lock ----------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, "Transcription", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background audio/video processing"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String, progress: Int): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Subtitles Creator")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (progress in 1..99) b.setProgress(100, progress, false)
        else if (progress == 0) b.setProgress(0, 0, true) // indeterminate
        return b.build()
    }

    private fun startForegroundCompat(text: String, progress: Int) {
        val notif = buildNotification(text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String, progress: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, progress))
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SubtitlesCreator:Pipeline").apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L) // 30 min safety ceiling
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    companion object {
        private const val TAG = "PipelineService"
        private const val CHANNEL_ID = "pipeline"
        private const val NOTIF_ID = 42

        const val ACTION_DOWNLOAD = "com.subtitlecreator.ACTION_DOWNLOAD"
        const val ACTION_TRANSCRIBE = "com.subtitlecreator.ACTION_TRANSCRIBE"
        const val ACTION_EXPORT = "com.subtitlecreator.ACTION_EXPORT"
        const val ACTION_BATCH_START = "com.subtitlecreator.ACTION_BATCH_START"
        const val ACTION_CANCEL = "com.subtitlecreator.ACTION_CANCEL"
        const val EXTRA_VIDEO_PATH = "videoPath"
        const val EXTRA_MODEL_ID = "modelId"
        const val EXTRA_LANGUAGE = "language"
        const val EXTRA_TARGET_LANGUAGE = "targetLanguage"
        const val EXTRA_EXPORT_TYPE = "exportType"
        const val EXPORT_TYPE_MP4 = "mp4"
        const val EXPORT_TYPE_MKV = "mkv"
    }
}
