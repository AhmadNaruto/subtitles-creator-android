package com.subtitlecreator.service

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

private val Context.userPrefsDataStore by preferencesDataStore(name = "user_preferences")

/**
 * Persists user transcription, caption word-count, and subtitle styling preferences
 * across app restarts using Jetpack DataStore.
 */
class UserPreferences(private val context: Context) {

    data class Snapshot(
        val selectedModelId: String = "base-q5_1",
        val sourceLanguage: String = "auto",
        val maxWordsPerSubtitle: Int = 3,
        val subtitleFontSize: Int = 32,
        val subtitlePositionFraction: Float = 0.72f,
        val subtitleColorHex: String = "#FFD400",
        val isUppercase: Boolean = false,
        val batchTargetLanguage: String = "none"
    )

    suspend fun read(): Snapshot {
        val prefs = context.userPrefsDataStore.data.first()
        return Snapshot(
            selectedModelId = prefs[KEY_MODEL_ID] ?: "base-q5_1",
            sourceLanguage = prefs[KEY_SOURCE_LANG] ?: "auto",
            maxWordsPerSubtitle = (prefs[KEY_MAX_WORDS] ?: 3).coerceIn(1, 10),
            subtitleFontSize = (prefs[KEY_FONT_SIZE] ?: 32).coerceIn(16, 80),
            subtitlePositionFraction = (prefs[KEY_POS_FRACTION] ?: 0.72f).coerceIn(0f, 0.95f),
            subtitleColorHex = prefs[KEY_COLOR_HEX] ?: "#FFD400",
            isUppercase = prefs[KEY_UPPERCASE] ?: false,
            batchTargetLanguage = prefs[KEY_BATCH_TARGET_LANG] ?: "none"
        )
    }

    fun readBlocking(): Snapshot = runBlocking(Dispatchers.IO) { read() }

    suspend fun setModelId(modelId: String) {
        context.userPrefsDataStore.edit { it[KEY_MODEL_ID] = modelId }
    }

    suspend fun setSourceLanguage(lang: String) {
        context.userPrefsDataStore.edit { it[KEY_SOURCE_LANG] = lang }
    }

    suspend fun setMaxWordsPerSubtitle(maxWords: Int) {
        context.userPrefsDataStore.edit { it[KEY_MAX_WORDS] = maxWords.coerceIn(1, 10) }
    }

    suspend fun setFontSize(size: Int) {
        context.userPrefsDataStore.edit { it[KEY_FONT_SIZE] = size.coerceIn(16, 80) }
    }

    suspend fun setPositionFraction(fraction: Float) {
        context.userPrefsDataStore.edit { it[KEY_POS_FRACTION] = fraction.coerceIn(0f, 0.95f) }
    }

    suspend fun setColorHex(hex: String) {
        context.userPrefsDataStore.edit { it[KEY_COLOR_HEX] = hex }
    }

    suspend fun setUppercase(enabled: Boolean) {
        context.userPrefsDataStore.edit { it[KEY_UPPERCASE] = enabled }
    }

    suspend fun setBatchTargetLanguage(lang: String) {
        context.userPrefsDataStore.edit { it[KEY_BATCH_TARGET_LANG] = lang }
    }

    private companion object {
        val KEY_MODEL_ID = stringPreferencesKey("selected_model_id")
        val KEY_SOURCE_LANG = stringPreferencesKey("source_language")
        val KEY_MAX_WORDS = intPreferencesKey("max_words_per_subtitle")
        val KEY_FONT_SIZE = intPreferencesKey("subtitle_font_size")
        val KEY_POS_FRACTION = floatPreferencesKey("subtitle_position_fraction")
        val KEY_COLOR_HEX = stringPreferencesKey("subtitle_color_hex")
        val KEY_UPPERCASE = booleanPreferencesKey("is_uppercase")
        val KEY_BATCH_TARGET_LANG = stringPreferencesKey("batch_target_language")
    }
}
