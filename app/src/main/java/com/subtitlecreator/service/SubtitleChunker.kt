package com.subtitlecreator.service

import com.subtitlecreator.jni.WhisperLib
import com.subtitlecreator.model.Subtitle
import kotlin.math.ceil

/**
 * Shared subtitle word sanitization, balanced phrase chunking, and translated-token
 * distribution engine. Tuned for both short-form vertical videos / short dramas
 * (1–3 words, snappy pacing) and standard sentence captions.
 */
object SubtitleChunker {

    data class CaptionConfig(
        val maxWords: Int = 3,
        val maxChars: Int = 24,
        val maxDurationMs: Long = 2800L,
        val pauseThresholdMs: Long = 320L,
        val minDurationMs: Long = 550L
    )

    fun configFor(maxWords: Int, isVertical: Boolean = true): CaptionConfig {
        val w = maxWords.coerceIn(1, 10)
        return when {
            w == 1 -> CaptionConfig(
                maxWords = 1,
                maxChars = if (isVertical) 18 else 24,
                maxDurationMs = 1800L,
                pauseThresholdMs = 260L,
                minDurationMs = 280L
            )
            w in 2..3 -> CaptionConfig(
                maxWords = w,
                maxChars = if (isVertical) (w * 8).coerceIn(18, 26) else (w * 10).coerceIn(22, 32),
                maxDurationMs = 2400L + (w - 2) * 400L,
                pauseThresholdMs = 320L,
                minDurationMs = 550L
            )
            w in 4..5 -> CaptionConfig(
                maxWords = w,
                maxChars = if (isVertical) 30 else 38,
                maxDurationMs = 3400L,
                pauseThresholdMs = 350L,
                minDurationMs = 750L
            )
            else -> CaptionConfig(
                maxWords = w,
                maxChars = if (isVertical) (w * 5 + 2).coerceIn(34, 44) else (w * 6 + 4).coerceIn(40, 54),
                maxDurationMs = 4200L,
                pauseThresholdMs = 380L,
                minDurationMs = 900L
            )
        }
    }

    private val NON_SPEECH_REGEX = Regex("""^(\[.*]|\(.*\)|\*.*\*|[♪♫♩♬\s]+)$""")

    private val WEAK_TRAILING_WORDS = setOf(
        // Indonesian / Malay
        "yang", "dan", "atau", "di", "ke", "dari", "untuk", "dengan", "pada", "dalam", "sebuah", "sang", "para",
        // English
        "a", "an", "the", "to", "in", "on", "at", "of", "for", "with", "and", "or", "but", "by", "from"
    )

    private fun isNonSpeech(txt: String): Boolean {
        if (txt.isBlank()) return true
        if (NON_SPEECH_REGEX.matches(txt)) return true
        val upper = txt.uppercase()
        return upper == "[BLANK_AUDIO]" || upper == "[MUSIC]" || upper == "[APPLAUSE]" || upper == "[LAUGHTER]"
    }

    private fun isClosingPunctOrSuffix(txt: String): Boolean {
        if (txt.isEmpty()) return false
        if (txt == "-" || txt == "—") return false
        if (txt.startsWith("'") || txt.startsWith("’")) return true
        val first = txt.first()
        if (first == '-' && txt.length > 1 && txt[1].isLetterOrDigit()) return true
        return txt.all { ch ->
            !ch.isLetterOrDigit() && ch != '(' && ch != '[' && ch != '"' && ch != '“' && ch != '「' && ch != '『'
        }
    }

    /**
     * Cleans raw word-level units from Whisper:
     * 1) Strips non-speech hallucination markers ([MUSIC], (sigh), ♪)
     * 2) Merges stray punctuation/contraction fragments without inserting extra spaces
     * 3) Enforces valid, monotonic timestamps without masking natural pauses
     */
    fun sanitizeRawWords(raw: List<WhisperLib.RawSegment>): List<Subtitle> {
        if (raw.isEmpty()) return emptyList()

        val merged = ArrayList<Subtitle>(raw.size)
        for (seg in raw) {
            val txt = seg.text.replace("♪", "").replace("♫", "").trim()
            if (isNonSpeech(txt)) continue

            if (isClosingPunctOrSuffix(txt) && merged.isNotEmpty()) {
                val last = merged.removeAt(merged.size - 1)
                merged.add(
                    last.copy(
                        text = (last.text + txt).trim(),
                        endMs = maxOf(last.endMs, seg.endMs)
                    )
                )
            } else {
                merged.add(Subtitle(text = txt, startMs = seg.startMs, endMs = seg.endMs))
            }
        }

        val out = ArrayList<Subtitle>(merged.size)
        var lastValidStart = 0L

        for (i in merged.indices) {
            val cur = merged[i]
            val text = cur.text.trim()
            if (text.isEmpty()) continue

            val cleanStart = maxOf(lastValidStart, maxOf(0L, cur.startMs))
            lastValidStart = cleanStart

            // Allow natural short duration for 1-syllable words (350ms min cap instead of 600ms)
            // so brief breath pauses between words remain detectable.
            val maxWordDuration = (200 + text.length * 90).toLong().coerceIn(350L, 2200L)
            var cleanEnd = minOf(cur.endMs, cleanStart + maxWordDuration)

            val nextSub = merged.getOrNull(i + 1)
            if (nextSub != null && nextSub.startMs > cleanStart) {
                cleanEnd = minOf(cleanEnd, nextSub.startMs)
            }

            if (cleanEnd <= cleanStart) {
                cleanEnd = cleanStart + 120L
            }

            out.add(Subtitle(text = text, startMs = cleanStart, endMs = cleanEnd))
        }
        return out
    }

    /**
     * Groups word-level subtitles into balanced phrases matching [maxWords] and screen geometry.
     */
    fun groupWords(
        words: List<Subtitle>,
        maxWords: Int = 3,
        isVertical: Boolean = true
    ): List<Subtitle> {
        if (words.isEmpty()) return emptyList()
        val cfg = configFor(maxWords, isVertical)
        val cleanWords = words.filter { it.text.isNotBlank() }
        if (cleanWords.isEmpty()) return emptyList()

        if (cfg.maxWords == 1) {
            return buildList(cleanWords.size) {
                for (i in cleanWords.indices) {
                    val w = cleanWords[i]
                    val start = maxOf(0L, w.startMs)
                    var end = maxOf(w.endMs, start + cfg.minDurationMs)
                    val nextStart = cleanWords.getOrNull(i + 1)?.startMs
                    if (nextStart != null && nextStart > start) {
                        end = minOf(end, nextStart)
                    }
                    if (end <= start) end = start + 120L
                    add(Subtitle(text = w.text.trim(), startMs = start, endMs = end))
                }
            }
        }

        val clauses = splitIntoClauses(cleanWords, cfg)
        val chunks = ArrayList<List<Subtitle>>(clauses.size * 2)
        for (clause in clauses) {
            chunks.addAll(balanceSplitClause(clause, cfg))
        }

        val out = ArrayList<Subtitle>(chunks.size)
        for (i in chunks.indices) {
            val group = chunks[i]
            if (group.isEmpty()) continue
            val phraseText = joinTokensSmart(group)
            if (phraseText.isEmpty()) continue

            val start = maxOf(0L, group.first().startMs)
            var end = maxOf(group.last().endMs, start + cfg.minDurationMs)

            val nextStart = chunks.getOrNull(i + 1)?.firstOrNull()?.startMs
            if (nextStart != null && nextStart > start) {
                end = minOf(end, nextStart)
            }
            if (end <= start) {
                end = start + 150L
            }
            out.add(Subtitle(text = phraseText, startMs = start, endMs = end))
        }
        return out
    }

    private fun splitIntoClauses(words: List<Subtitle>, cfg: CaptionConfig): List<List<Subtitle>> {
        val clauses = ArrayList<List<Subtitle>>()
        var current = ArrayList<Subtitle>()
        val maxClauseDuration = cfg.maxDurationMs * 2L

        for (w in words) {
            if (current.isEmpty()) {
                current.add(w)
                continue
            }
            val prev = current.last()
            val gap = w.startMs - prev.endMs
            val clauseDur = w.endMs - current.first().startMs
            val prevTxt = prev.text.trim()

            val isPause = gap >= cfg.pauseThresholdMs
            val isTerminal = isTerminalPunctuation(prevTxt)
            val isLongClauseBreak = clauseDur > maxClauseDuration && current.size >= 2

            if (isPause || isTerminal || isLongClauseBreak) {
                clauses.add(current)
                current = ArrayList()
            }
            current.add(w)
        }
        if (current.isNotEmpty()) clauses.add(current)
        return clauses
    }

    private fun balanceSplitClause(clause: List<Subtitle>, cfg: CaptionConfig): List<List<Subtitle>> {
        val n = clause.size
        if (n <= 1) return listOf(clause)

        val wholeText = joinTokensSmart(clause)
        val wholeDur = clause.last().endMs - clause.first().startMs
        if (n <= cfg.maxWords && wholeText.length <= cfg.maxChars && wholeDur <= cfg.maxDurationMs) {
            return listOf(clause)
        }

        // Compute ideal balanced chunk size so e.g. 4 words with maxWords=3 splits 2+2 instead of 3+1.
        val minChunksByWords = ceil(n.toDouble() / cfg.maxWords.toDouble()).toInt().coerceAtLeast(2)
        val minChunksByChars = ceil(wholeText.length.toDouble() / cfg.maxChars.toDouble()).toInt().coerceAtLeast(1)
        val targetChunks = maxOf(minChunksByWords, minChunksByChars)
        val idealWords = n.toDouble() / targetChunks.toDouble()

        val dp = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
        val nextIdx = IntArray(n + 1) { -1 }
        dp[n] = 0.0

        for (i in n - 1 downTo 0) {
            val maxEnd = minOf(n, i + cfg.maxWords)
            var charsSoFar = 0
            for (j in i + 1..maxEnd) {
                val added = clause[j - 1].text.trim()
                charsSoFar += if (j == i + 1) added.length else (if (isCjkBoundary(clause[j - 2].text, added)) added.length else added.length + 1)
                val dur = clause[j - 1].endMs - clause[i].startMs

                // Allow single-word chunk even if that single word exceeds maxChars/maxDurationMs
                val len = j - i
                if (len > 1 && (charsSoFar > cfg.maxChars || dur > cfg.maxDurationMs)) {
                    break
                }

                var cost = 100.0 + 18.0 * (len - idealWords) * (len - idealWords)

                // Avoid 1-word orphan chunks when splitting a multi-word clause
                if (len == 1 && cfg.maxWords >= 2) {
                    cost += 140.0
                }

                // Prefer breaking after clause punctuation or micro-pauses, avoid weak trailing words
                if (j < n) {
                    val lastTok = clause[j - 1].text.trim()
                    if (isClausePunctuation(lastTok)) {
                        cost -= 95.0
                    }
                    val microGap = (clause[j].startMs - clause[j - 1].endMs).coerceIn(0L, 400L)
                    cost -= microGap * 0.22

                    val bare = lastTok.trimEnd('.', ',', '!', '?', ';', ':', '-', '—', '。', '、', '！', '？', '，')
                        .lowercase()
                    if (bare in WEAK_TRAILING_WORDS) {
                        cost += 28.0
                    }
                }

                val total = cost + dp[j]
                if (total < dp[i]) {
                    dp[i] = total
                    nextIdx[i] = j
                }
            }
        }

        val result = ArrayList<List<Subtitle>>()
        var cur = 0
        while (cur < n) {
            val nxt = nextIdx[cur].let { if (it > cur) it else cur + 1 }
            result.add(clause.subList(cur, nxt))
            cur = nxt
        }
        return result
    }

    /**
     * Distributes a translated sentence into word-level tokens mapped proportionally across
     * [startMs, endMs] so translated subtitles can still be re-chunked to any [maxWords].
     */
    fun distributeTranslatedTokens(
        translatedSentence: String,
        startMs: Long,
        endMs: Long,
        targetLang: String
    ): List<Subtitle> {
        val raw = translatedSentence.trim()
        if (raw.isEmpty()) return emptyList()

        val tokens = if ((targetLang == "ja" || targetLang.startsWith("zh")) && !raw.contains(" ")) {
            splitCjkSentence(raw)
        } else {
            raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
        }
        if (tokens.isEmpty()) return emptyList()

        val safeStart = maxOf(0L, startMs)
        val totalDuration = maxOf(tokens.size * 120L, endMs - safeStart)
        val weights = tokens.map { maxOf(2, it.length) }
        val totalWeight = weights.sum().coerceAtLeast(1)

        val out = ArrayList<Subtitle>(tokens.size)
        var cursor = safeStart
        val targetEnd = safeStart + totalDuration

        for (i in tokens.indices) {
            val w = weights[i]
            val remainingTokens = tokens.lastIndex - i
            val dur = if (i == tokens.lastIndex) {
                maxOf(120L, targetEnd - cursor)
            } else {
                val maxAllowed = (targetEnd - cursor) - (remainingTokens * 120L)
                val prop = ((w.toDouble() / totalWeight.toDouble()) * totalDuration).toLong()
                prop.coerceIn(120L, maxOf(120L, maxAllowed))
            }
            val tokenEnd = cursor + dur
            out.add(Subtitle(text = tokens[i], startMs = cursor, endMs = tokenEnd))
            cursor = tokenEnd
        }
        return out
    }

    private fun splitCjkSentence(text: String): List<String> {
        val parts = mutableListOf<String>()
        val buf = StringBuilder()
        for (ch in text) {
            if (isCjkPunctuationChar(ch)) {
                if (parts.isNotEmpty() && buf.isEmpty()) {
                    parts[parts.lastIndex] = parts.last() + ch
                } else {
                    buf.append(ch)
                    parts.add(buf.toString())
                    buf.clear()
                }
            } else {
                buf.append(ch)
                if (buf.length >= 2) {
                    parts.add(buf.toString())
                    buf.clear()
                }
            }
        }
        if (buf.isNotEmpty()) parts.add(buf.toString())
        return parts.ifEmpty { listOf(text) }
    }

    fun joinTokensSmart(tokens: List<Subtitle>): String {
        if (tokens.isEmpty()) return ""
        val sb = StringBuilder()
        var prevText = ""
        for (tok in tokens) {
            val t = tok.text.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty()) {
                if (!isCjkBoundary(prevText, t)) {
                    sb.append(' ')
                }
            }
            sb.append(t)
            prevText = t
        }
        return sb.toString().trim()
    }

    private fun isCjkBoundary(left: String, right: String): Boolean {
        val l = left.lastOrNull() ?: return false
        val r = right.firstOrNull() ?: return false
        return isCjkChar(l) && (isCjkChar(r) || isCjkPunctuationChar(r))
    }

    private fun isCjkChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x3040..0x30FF) || (code in 0x3400..0x4DBF) || (code in 0x4E00..0x9FFF) || (code in 0xF900..0xFAFF)
    }

    private fun isCjkPunctuationChar(ch: Char): Boolean {
        return ch == '。' || ch == '、' || ch == '！' || ch == '？' || ch == '，' || ch == '；' || ch == '：' || ch == '」' || ch == '』'
    }

    private fun isTerminalPunctuation(txt: String): Boolean {
        return txt.endsWith(".") || txt.endsWith("?") || txt.endsWith("!") ||
            txt.endsWith("...") || txt.endsWith("…") ||
            txt.endsWith("。") || txt.endsWith("？") || txt.endsWith("！")
    }

    private fun isClausePunctuation(txt: String): Boolean {
        return txt.endsWith(",") || txt.endsWith(";") || txt.endsWith(":") ||
            txt.endsWith("-") || txt.endsWith("—") ||
            txt.endsWith("，") || txt.endsWith("、") || txt.endsWith("；") || txt.endsWith("：")
    }
}
