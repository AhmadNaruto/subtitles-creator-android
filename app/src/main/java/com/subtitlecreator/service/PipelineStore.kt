package com.subtitlecreator.service

import android.content.Context
import android.net.Uri
import com.subtitlecreator.model.Subtitle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

/**
 * Singleton holder for pipeline state, shared between the UI layer (AppViewModel)
 * and the background foreground service (PipelineService). Lives for the life of
 * the process so heavy work started in the service keeps publishing progress
 * even when the activity is destroyed.
 */
object PipelineStore {

    data class UiState(
        val modelReady: Boolean = false,
        val selectedModelId: String = "base-q5_1",
        val sourceLanguage: String = "auto",
        val detectedLanguage: String = "auto",
        val maxWordsPerSubtitle: Int = 3,
        val downloadedModelIds: Set<String> = emptySet(),
        val modelDownloadMb: Int = 0,
        val modelTotalMb: Int = 0,
        val videoFile: File? = null,
        val videoWidthPx: Int = 1920,
        val videoHeightPx: Int = 1080,
        val transcribeProgress: Int = 0,
        val transcribeStage: String = "",
        val transcribeDetail: String = "",
        val transcribing: Boolean = false,
        val rawWords: List<Subtitle> = emptyList(),
        val subtitles: List<Subtitle> = emptyList(),
        val hasManualSubtitleEdits: Boolean = false,
        val isTranslating: Boolean = false,
        val translationProgress: Int = 0,
        val translationTotal: Int = 0,
        val exporting: Boolean = false,
        val exportProgress: Int = 0,
        val exportType: String = "mp4", // "mp4" or "mkv"
        val exportDetail: String = "",
        val exportedFile: File? = null,
        val savedUri: Uri? = null,
        val subtitleFontSize: Int = 32,
        // Fraction-from-top for the TOP of the subtitle text (0 = very top, 1 = very bottom).
        val subtitlePositionFraction: Float = 0.72f,
        val subtitleColorHex: String = "#FFD400",
        val isUppercase: Boolean = false,
        val error: String? = null,
        val batchItems: List<com.subtitlecreator.model.BatchItem> = emptyList(),
        val batchRunning: Boolean = false,
        val batchTargetLanguage: String = "none",
        val batchCurrentIndex: Int = 0
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile
    private var initializedFromPrefs = false

    fun ensureInitialized(context: Context) {
        if (initializedFromPrefs) return
        synchronized(this) {
            if (initializedFromPrefs) return
            val snap = UserPreferences(context.applicationContext).readBlocking()
            _state.update {
                it.copy(
                    selectedModelId = snap.selectedModelId,
                    sourceLanguage = snap.sourceLanguage,
                    maxWordsPerSubtitle = snap.maxWordsPerSubtitle,
                    subtitleFontSize = snap.subtitleFontSize,
                    subtitlePositionFraction = snap.subtitlePositionFraction,
                    subtitleColorHex = snap.subtitleColorHex,
                    isUppercase = snap.isUppercase,
                    batchTargetLanguage = snap.batchTargetLanguage
                )
            }
            initializedFromPrefs = true
        }
    }

    fun update(transform: (UiState) -> UiState) = _state.update(transform)
    fun current(): UiState = _state.value
}
