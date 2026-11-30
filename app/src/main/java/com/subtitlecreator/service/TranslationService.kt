package com.subtitlecreator.service

import android.util.Log
import com.subtitlecreator.model.Subtitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/**
 * Translates subtitles using Google Translate Web (client=dict-chrome-ex) at full
 * sentence granularity for natural grammar, then distributes translated words across
 * the original timeline and re-chunks them to match the user's [maxWordsPerSubtitle].
 */
class TranslationService {

    data class Language(val code: String, val name: String, val flag: String)

    data class TranslationOutput(
        val subtitles: List<Subtitle>,
        val words: List<Subtitle>
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private data class SentenceBlock(
        val itemCount: Int,
        val sentenceText: String,
        val startMs: Long,
        val endMs: Long
    )

    suspend fun translateSubtitles(
        subtitles: List<Subtitle>,
        targetLang: String,
        sourceLang: String = "auto",
        maxWordsPerSubtitle: Int = 3,
        isVertical: Boolean = true,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): List<Subtitle> {
        return translateWithWords(
            items = subtitles,
            targetLang = targetLang,
            sourceLang = sourceLang,
            maxWordsPerSubtitle = maxWordsPerSubtitle,
            isVertical = isVertical,
            onProgress = onProgress
        ).subtitles
    }

    suspend fun translateWithWords(
        items: List<Subtitle>,
        targetLang: String,
        sourceLang: String = "auto",
        maxWordsPerSubtitle: Int = 3,
        isVertical: Boolean = true,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): TranslationOutput = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext TranslationOutput(emptyList(), emptyList())

        val sentences = groupIntoSentences(items)
        val allTranslatedWords = ArrayList<Subtitle>(items.size)
        val batchSize = 15
        val chunks = sentences.chunked(batchSize)
        val normalizedSource = normalizeGoogleLang(sourceLang)

        var processedCount = 0

        for ((chunkIdx, chunk) in chunks.withIndex()) {
            val texts = chunk.map { it.sentenceText }
            val translatedTexts = translateBatchPost(texts, targetLang, normalizedSource)

            for (i in chunk.indices) {
                val block = chunk[i]
                val translated = translatedTexts.getOrNull(i)?.ifEmpty { null } ?: block.sentenceText
                val distributed = SubtitleChunker.distributeTranslatedTokens(
                    translatedSentence = translated,
                    startMs = block.startMs,
                    endMs = block.endMs,
                    targetLang = targetLang
                )
                if (distributed.isNotEmpty()) {
                    allTranslatedWords.addAll(distributed)
                } else {
                    allTranslatedWords.add(Subtitle(translated, block.startMs, block.endMs))
                }

                processedCount += block.itemCount
                onProgress(processedCount.coerceAtMost(items.size), items.size)
            }

            if (chunkIdx < chunks.size - 1) {
                delay(120)
            }
        }

        val rechunked = SubtitleChunker.groupWords(
            words = allTranslatedWords,
            maxWords = maxWordsPerSubtitle,
            isVertical = isVertical
        )

        onProgress(items.size, items.size)
        TranslationOutput(subtitles = rechunked, words = allTranslatedWords)
    }

    /**
     * Groups either word-level or phrase-level subtitles into natural sentence clauses
     * using real word counts (not item counts) so already-grouped phrases don't bloat.
     */
    private fun groupIntoSentences(items: List<Subtitle>): List<SentenceBlock> {
        if (items.isEmpty()) return emptyList()
        val blocks = ArrayList<SentenceBlock>()
        val currentGroup = ArrayList<Subtitle>()
        var currentWordCount = 0
        var currentCharCount = 0

        fun flush() {
            if (currentGroup.isEmpty()) return
            val joined = SubtitleChunker.joinTokensSmart(currentGroup)
            if (joined.isNotEmpty()) {
                val start = maxOf(0L, currentGroup.first().startMs)
                val end = maxOf(start + 200L, currentGroup.last().endMs)
                blocks.add(
                    SentenceBlock(
                        itemCount = currentGroup.size,
                        sentenceText = joined,
                        startMs = start,
                        endMs = end
                    )
                )
            }
            currentGroup.clear()
            currentWordCount = 0
            currentCharCount = 0
        }

        for (item in items) {
            val txt = item.text.trim()
            if (txt.isEmpty()) continue

            val itemWords = countWords(txt)
            if (currentGroup.isEmpty()) {
                currentGroup.add(item)
                currentWordCount = itemWords
                currentCharCount = txt.length
            } else {
                val prev = currentGroup.last()
                val gap = item.startMs - prev.endMs
                val prevTxt = prev.text.trim()
                val isTerminal = prevTxt.endsWith(".") || prevTxt.endsWith("?") ||
                    prevTxt.endsWith("!") || prevTxt.endsWith(";") ||
                    prevTxt.endsWith("。") || prevTxt.endsWith("？") || prevTxt.endsWith("！")
                val groupDuration = item.endMs - currentGroup.first().startMs

                if (gap > 550L ||
                    isTerminal ||
                    currentWordCount + itemWords > 14 ||
                    currentCharCount + txt.length > 95 ||
                    groupDuration > 6000L
                ) {
                    flush()
                }
                currentGroup.add(item)
                currentWordCount += itemWords
                currentCharCount += txt.length + 1
            }
        }
        flush()
        return blocks
    }

    private fun countWords(txt: String): Int {
        if (!txt.contains(' ')) return 1
        var count = 1
        var inSpace = false
        for (ch in txt) {
            if (ch.isWhitespace()) {
                inSpace = true
            } else if (inSpace) {
                count++
                inSpace = false
            }
        }
        return count
    }

    private fun normalizeGoogleLang(lang: String): String {
        val clean = lang.trim()
        if (clean.isEmpty() || clean == "auto") return "auto"
        return when (clean) {
            "zh" -> "zh-CN"
            else -> clean
        }
    }

    private fun translateBatchPost(
        sentences: List<String>,
        targetLang: String,
        sourceLang: String
    ): List<String> {
        if (sentences.isEmpty()) return emptyList()

        val formBuilder = FormBody.Builder()
        for (s in sentences) {
            formBuilder.add("q", s.ifEmpty { "-" })
        }
        val formBody = formBuilder.build()

        val url = "https://clients5.google.com/translate_a/t".toHttpUrl().newBuilder()
            .addQueryParameter("client", "dict-chrome-ex")
            .addQueryParameter("sl", sourceLang)
            .addQueryParameter("tl", targetLang)
            .build()

        val req = Request.Builder()
            .url(url)
            .post(formBody)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36")
            .build()

        client.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "HTTP ${resp.code}: Gagal menerjemahkan teks" }
            val bodyStr = resp.body?.string().orEmpty()
            return parseGoogleTranslateBatchResponse(bodyStr, sentences)
        }
    }

    private fun parseGoogleTranslateBatchResponse(jsonStr: String, fallbacks: List<String>): List<String> {
        val out = mutableListOf<String>()
        try {
            val root = JSONArray(jsonStr)
            for (i in 0 until root.length()) {
                val item = root.optJSONArray(i)
                val translated = item?.optString(0).orEmpty().trim()
                out.add(translated.ifEmpty { fallbacks.getOrElse(i) { "" } })
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Gagal parse respons translasi batch: $jsonStr", t)
        }
        while (out.size < fallbacks.size) {
            out.add(fallbacks[out.size])
        }
        return out
    }

    companion object {
        private const val TAG = "TranslationService"

        val SUPPORTED_LANGUAGES = listOf(
            Language("id", "Indonesia", "🇮🇩"),
            Language("en", "Inggris (English)", "🇬🇧"),
            Language("ja", "Jepang (日本語)", "🇯🇵"),
            Language("ko", "Korea (한국어)", "🇰🇷"),
            Language("ar", "Arab (العربية)", "🇸🇦"),
            Language("zh-CN", "Mandarin (简体中文)", "🇨🇳"),
            Language("es", "Spanyol (Español)", "🇪🇸"),
            Language("fr", "Prancis (Français)", "🇫🇷"),
            Language("de", "Jerman (Deutsch)", "🇩🇪"),
            Language("ru", "Rusia (Русский)", "🇷🇺")
        )
    }
}
