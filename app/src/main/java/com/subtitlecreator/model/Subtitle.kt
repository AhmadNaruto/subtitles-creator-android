package com.subtitlecreator.model

import kotlinx.serialization.Serializable

/**
 * One on-screen word/phrase with its start & end time in ms.
 */
@Serializable
data class Subtitle(
    val text: String,
    val startMs: Long,
    val endMs: Long
) {
    val durationMs: Long get() = endMs - startMs
}

@Serializable
data class TranscriptionResult(
    val language: String,
    val subtitles: List<Subtitle>,
    val rawWords: List<Subtitle> = emptyList()
)

object SubtitleDefaults {
    /** Whisper can emit very short segments — clamp below this and they flash unreadably. */
    const val MIN_DURATION_MS: Long = 120
}
