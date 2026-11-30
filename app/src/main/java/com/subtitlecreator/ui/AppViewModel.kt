package com.subtitlecreator.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.subtitlecreator.model.Subtitle
import com.subtitlecreator.service.ModelDownloadService
import com.subtitlecreator.service.PipelineService
import com.subtitlecreator.service.PipelineStore
import com.subtitlecreator.service.SubtitleChunker
import com.subtitlecreator.service.TranslationService
import com.subtitlecreator.service.UserPreferences
import com.subtitlecreator.util.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Thin UI-layer wrapper over [PipelineStore]. Long-running operations are
 * delegated to [PipelineService] (foreground service) so they survive the app
 * going to background or the screen turning off.
 */
typealias UiState = PipelineStore.UiState

class AppViewModel(app: Application) : AndroidViewModel(app) {

    val modelDl = ModelDownloadService(app)
    val translator = TranslationService()
    private val prefs = UserPreferences(app)

    val state: StateFlow<PipelineStore.UiState> = PipelineStore.state

    init {
        PipelineStore.ensureInitialized(app)
        refreshModelStatus()
    }

    fun refreshModelStatus() {
        val curId = PipelineStore.current().selectedModelId
        val spec = modelDl.getModelById(curId)
        val downloaded = modelDl.getDownloadedModelIds()
        PipelineStore.update {
            it.copy(
                modelReady = modelDl.isDownloaded(spec),
                downloadedModelIds = downloaded
            )
        }
    }

    fun selectModel(modelId: String) {
        val spec = modelDl.getModelById(modelId)
        val isReady = modelDl.isDownloaded(spec)
        PipelineStore.update {
            it.copy(
                selectedModelId = modelId,
                modelReady = isReady,
                downloadedModelIds = modelDl.getDownloadedModelIds()
            )
        }
        viewModelScope.launch { prefs.setModelId(modelId) }
    }

    fun addCustomModel(url: String, name: String? = null) {
        val spec = modelDl.addCustomModel(url, name)
        selectModel(spec.id)
    }

    fun removeCustomModel(id: String) {
        val spec = modelDl.getModelById(id)
        com.subtitlecreator.service.WhisperService.getInstance(getApplication()).releaseIfModel(modelDl.modelFile(spec))
        modelDl.removeCustomModel(id)
        if (state.value.selectedModelId == id) {
            selectModel(ModelDownloadService.BASE_Q5.id)
        } else {
            refreshModelStatus()
        }
    }

    fun deleteDownloadedModel(modelId: String) {
        val spec = modelDl.getModelById(modelId)
        com.subtitlecreator.service.WhisperService.getInstance(getApplication()).releaseIfModel(modelDl.modelFile(spec))
        modelDl.deleteModelFile(spec)
        if (spec.isCustom && state.value.selectedModelId == modelId) {
            selectModel(ModelDownloadService.BASE_Q5.id)
        } else {
            refreshModelStatus()
        }
    }

    fun importModelFromStorage(
        uri: Uri,
        onDone: (ModelDownloadService.ModelSpec) -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val spec = modelDl.importModelFromUri(uri)
                selectModel(spec.id)
                refreshModelStatus()
                onDone(spec)
            } catch (t: Throwable) {
                onError(t.message ?: "Gagal mengimpor file model")
            }
        }
    }

    fun downloadModel(modelId: String? = null) {
        val target = modelId ?: state.value.selectedModelId
        startService(action = PipelineService.ACTION_DOWNLOAD, modelId = target)
    }

    fun onVideoPicked(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val (file, dims) = withContext(Dispatchers.IO) {
                val safeName = FileUtils.sanitizeFileName(FileUtils.getFileName(app, uri))
                val copied = FileUtils.copyUriToAppStorage(app, uri, safeName, cleanOld = true)
                val d = FileUtils.videoDimensions(copied)
                copied to d
            }
            PipelineStore.update {
                it.copy(
                    videoFile = file,
                    videoWidthPx = dims.widthPx,
                    videoHeightPx = dims.heightPx,
                    rawWords = emptyList(),
                    subtitles = emptyList(),
                    detectedLanguage = "auto",
                    hasManualSubtitleEdits = false,
                    exportedFile = null,
                    savedUri = null,
                    error = null
                )
            }
        }
    }

    fun setSourceLanguage(lang: String) {
        PipelineStore.update { it.copy(sourceLanguage = lang) }
        viewModelScope.launch { prefs.setSourceLanguage(lang) }
    }

    fun setMaxWordsPerSubtitle(maxWords: Int, applyToCurrent: Boolean = true) {
        val clamped = maxWords.coerceIn(1, 10)
        PipelineStore.update { cur ->
            val canRechunk = applyToCurrent && cur.rawWords.isNotEmpty()
            val isVert = cur.videoHeightPx >= cur.videoWidthPx && cur.videoHeightPx > 0
            val nextSubs = if (canRechunk) {
                SubtitleChunker.groupWords(
                    words = cur.rawWords,
                    maxWords = clamped,
                    isVertical = isVert
                )
            } else {
                cur.subtitles
            }
            cur.copy(
                maxWordsPerSubtitle = clamped,
                subtitles = nextSubs,
                hasManualSubtitleEdits = if (canRechunk) false else cur.hasManualSubtitleEdits
            )
        }
        viewModelScope.launch { prefs.setMaxWordsPerSubtitle(clamped) }
    }

    fun startTranscription() {
        val video = state.value.videoFile ?: return
        startService(
            action = PipelineService.ACTION_TRANSCRIBE,
            videoPath = video.absolutePath,
            language = state.value.sourceLanguage
        )
    }

    fun updateSubtitle(index: Int, text: String? = null, startMs: Long? = null, endMs: Long? = null) {
        PipelineStore.update { s ->
            val list = s.subtitles.toMutableList()
            val cur = list.getOrNull(index) ?: return@update s
            list[index] = cur.copy(
                text = text ?: cur.text,
                startMs = startMs ?: cur.startMs,
                endMs = endMs ?: cur.endMs
            )
            s.copy(subtitles = list, hasManualSubtitleEdits = true)
        }
    }

    private var lastDeletedSubtitle: Pair<Int, Subtitle>? = null

    fun deleteSubtitle(index: Int): Subtitle? {
        var removed: Subtitle? = null
        PipelineStore.update { s ->
            val list = s.subtitles.toMutableList()
            if (index in list.indices) {
                removed = list.removeAt(index)
                lastDeletedSubtitle = index to removed!!
            }
            s.copy(subtitles = list, hasManualSubtitleEdits = true)
        }
        return removed
    }

    fun undoDeleteSubtitle() {
        val last = lastDeletedSubtitle ?: return
        PipelineStore.update { s ->
            val list = s.subtitles.toMutableList()
            val insertIndex = last.first.coerceIn(0, list.size)
            list.add(insertIndex, last.second)
            lastDeletedSubtitle = null
            s.copy(subtitles = list, hasManualSubtitleEdits = true)
        }
    }

    fun mergeWithNextSubtitle(index: Int) {
        PipelineStore.update { s ->
            val list = s.subtitles.toMutableList()
            if (index in 0 until list.lastIndex) {
                val cur = list[index]
                val next = list[index + 1]
                val mergedText = "${cur.text} ${next.text}".trim()
                val mergedSub = cur.copy(text = mergedText, endMs = next.endMs)
                list[index] = mergedSub
                list.removeAt(index + 1)
                s.copy(subtitles = list, hasManualSubtitleEdits = true)
            } else s
        }
    }

    fun addSubtitle(afterIndex: Int) {
        PipelineStore.update { s ->
            val list = s.subtitles.toMutableList()
            val prev = list.getOrNull(afterIndex)
            val start = prev?.endMs ?: 0L
            list.add(afterIndex + 1, Subtitle("new", start, start + 800))
            s.copy(subtitles = list, hasManualSubtitleEdits = true)
        }
    }

    fun translateSubtitles(targetLang: String, onDone: () -> Unit = {}, onError: (String) -> Unit = {}) {
        val curState = state.value
        if (curState.isTranslating) return
        val sourceItems = if (!curState.hasManualSubtitleEdits && curState.rawWords.isNotEmpty()) {
            curState.rawWords
        } else {
            curState.subtitles
        }
        if (sourceItems.isEmpty()) return

        val sourceLangHint = curState.detectedLanguage.takeIf { it.isNotBlank() && it != "auto" }
            ?: curState.sourceLanguage
        val isVert = curState.videoHeightPx >= curState.videoWidthPx && curState.videoHeightPx > 0

        viewModelScope.launch {
            PipelineStore.update {
                it.copy(
                    isTranslating = true,
                    translationProgress = 0,
                    translationTotal = sourceItems.size
                )
            }
            try {
                val out = translator.translateWithWords(
                    items = sourceItems,
                    targetLang = targetLang,
                    sourceLang = sourceLangHint,
                    maxWordsPerSubtitle = curState.maxWordsPerSubtitle,
                    isVertical = isVert
                ) { current, total ->
                    PipelineStore.update {
                        it.copy(translationProgress = current, translationTotal = total)
                    }
                }
                PipelineStore.update {
                    it.copy(
                        rawWords = out.words,
                        subtitles = out.subtitles,
                        detectedLanguage = targetLang,
                        hasManualSubtitleEdits = false,
                        isTranslating = false
                    )
                }
                onDone()
            } catch (t: Throwable) {
                PipelineStore.update { it.copy(isTranslating = false) }
                onError(t.message ?: "Gagal menerjemahkan subtitle")
            }
        }
    }

    fun export(exportType: String = PipelineService.EXPORT_TYPE_MP4) {
        val cur = state.value
        if (cur.exporting) return
        val video = cur.videoFile ?: return
        if (cur.subtitles.isEmpty()) return

        val isMkv = exportType.equals(PipelineService.EXPORT_TYPE_MKV, ignoreCase = true)
        val typeTag = if (isMkv) PipelineService.EXPORT_TYPE_MKV else PipelineService.EXPORT_TYPE_MP4
        PipelineStore.update {
            it.copy(
                exporting = true,
                exportProgress = 0,
                exportType = typeTag,
                exportDetail = if (isMkv) "Menyiapkan muxing MKV softsub..." else "Menyiapkan render MP4...",
                exportedFile = null,
                savedUri = null,
                error = null
            )
        }
        startService(
            action = PipelineService.ACTION_EXPORT,
            videoPath = video.absolutePath,
            exportType = typeTag
        )
    }

    fun cancel() {
        startService(PipelineService.ACTION_CANCEL)
    }

    fun shiftSubtitleTime(index: Int, deltaMs: Long) {
        PipelineStore.update { s ->
            val list = s.subtitles.toMutableList()
            val cur = list.getOrNull(index) ?: return@update s
            val dur = cur.durationMs.coerceAtLeast(120L)
            val newStart = maxOf(0L, cur.startMs + deltaMs)
            val newEnd = newStart + dur
            list[index] = cur.copy(startMs = newStart, endMs = newEnd)
            s.copy(subtitles = list, hasManualSubtitleEdits = true)
        }
    }

    fun snapSubtitleToTime(index: Int, playbackMs: Long) {
        PipelineStore.update { s ->
            val list = s.subtitles.toMutableList()
            val cur = list.getOrNull(index) ?: return@update s
            val dur = cur.durationMs.coerceAtLeast(120L)
            val newStart = maxOf(0L, playbackMs)
            list[index] = cur.copy(startMs = newStart, endMs = newStart + dur)
            s.copy(subtitles = list, hasManualSubtitleEdits = true)
        }
    }

    fun setFontSize(size: Int) {
        val clamped = size.coerceIn(16, 80)
        PipelineStore.update { it.copy(subtitleFontSize = clamped) }
        viewModelScope.launch { prefs.setFontSize(clamped) }
    }

    fun setSubtitlePosition(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 0.95f)
        PipelineStore.update { it.copy(subtitlePositionFraction = clamped) }
        viewModelScope.launch { prefs.setPositionFraction(clamped) }
    }

    fun setSubtitleColor(hex: String) {
        PipelineStore.update { it.copy(subtitleColorHex = hex) }
        viewModelScope.launch { prefs.setColorHex(hex) }
    }

    fun setUppercase(enabled: Boolean) {
        PipelineStore.update { it.copy(isUppercase = enabled) }
        viewModelScope.launch { prefs.setUppercase(enabled) }
    }

    fun onMultipleVideosPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            val items = withContext(Dispatchers.IO) {
                uris.mapIndexed { idx, uri ->
                    val displayName = FileUtils.getFileName(app, uri)
                    val safeName = "batch_${System.currentTimeMillis()}_$idx.mp4"
                    val file = FileUtils.copyUriToAppStorage(app, uri, safeName, cleanOld = false)
                    com.subtitlecreator.model.BatchItem(
                        file = file,
                        displayName = displayName
                    )
                }
            }
            PipelineStore.update { it.copy(batchItems = it.batchItems + items) }
        }
    }

    fun removeBatchItem(id: String) {
        PipelineStore.update { st ->
            st.copy(batchItems = st.batchItems.filter { it.id != id })
        }
    }

    fun clearBatch() {
        PipelineStore.update {
            it.copy(batchItems = emptyList(), batchCurrentIndex = 0)
        }
    }

    fun setBatchTargetLanguage(lang: String) {
        PipelineStore.update { it.copy(batchTargetLanguage = lang) }
        viewModelScope.launch { prefs.setBatchTargetLanguage(lang) }
    }

    fun startBatchProcess() {
        if (state.value.batchItems.isEmpty()) return
        startService(
            action = PipelineService.ACTION_BATCH_START,
            language = state.value.sourceLanguage,
            targetLanguage = state.value.batchTargetLanguage
        )
    }

    fun clearError() = PipelineStore.update { it.copy(error = null) }

    private fun startService(
        action: String,
        videoPath: String? = null,
        modelId: String? = null,
        language: String? = null,
        targetLanguage: String? = null,
        exportType: String? = null
    ) {
        val app = getApplication<Application>()
        val intent = Intent(app, PipelineService::class.java).apply {
            this.action = action
            videoPath?.let { putExtra(PipelineService.EXTRA_VIDEO_PATH, it) }
            modelId?.let { putExtra(PipelineService.EXTRA_MODEL_ID, it) }
            language?.let { putExtra(PipelineService.EXTRA_LANGUAGE, it) }
            targetLanguage?.let { putExtra(PipelineService.EXTRA_TARGET_LANGUAGE, it) }
            exportType?.let { putExtra(PipelineService.EXTRA_EXPORT_TYPE, it) }
        }
        ContextCompat.startForegroundService(app, intent)
    }
}
