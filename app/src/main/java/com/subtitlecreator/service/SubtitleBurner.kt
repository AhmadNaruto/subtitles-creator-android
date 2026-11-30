package com.subtitlecreator.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.util.Log
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import com.subtitlecreator.model.Subtitle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Burns subtitles into a video using AndroidX Media3 Transformer + a custom
 * [BitmapOverlay] that renders each word with a real [TextPaint] on a
 * correctly-sized bitmap.
 *
 * Why not [androidx.media3.effect.TextOverlay]:
 *   TextOverlay internally builds a [android.text.StaticLayout] with a width
 *   measured from a *default* TextPaint (≈16sp) — even when the span has a
 *   larger AbsoluteSizeSpan. The spanned text is then laid out inside that
 *   tiny frame and wrapped mid-word ("donne" → "donn\ne"). By drawing the
 *   bitmap ourselves we control the paint, measure the width correctly, and
 *   never wrap.
 */
class SubtitleBurner(private val context: Context) {

    private val montserrat: Typeface by lazy {
        runCatching { Typeface.createFromAsset(context.assets, "fonts/Montserrat-Bold.ttf") }
            .getOrElse {
                Log.w(TAG, "Could not load Montserrat-Bold.ttf, falling back to system bold")
                Typeface.DEFAULT_BOLD
            }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    suspend fun burn(
        videoIn: File,
        subtitles: List<Subtitle>,
        videoOut: File,
        fontSize: Int = 48,
        positionFraction: Float = 0.72f,
        colorHex: String = "#FFD400",
        isUppercase: Boolean = false,
        onProgress: (Int) -> Unit = {}
    ): File = withContext(Dispatchers.Main) {
        if (videoOut.exists()) videoOut.delete()

        val orientation = com.subtitlecreator.util.FileUtils.getVideoOrientation(videoIn)
        Log.i(TAG, "Checking video orientation before burn: raw=${orientation.rawWidth}x${orientation.rawHeight}, rot=${orientation.rotationDegrees}, display=${orientation.displayWidth}x${orientation.displayHeight}, isVertical=${orientation.isVertical}")

        val overlay = SubtitleBitmapOverlay(
            subs = subtitles,
            fontSizePx = fontSize,
            typeface = montserrat,
            positionFraction = positionFraction,
            colorHex = colorHex,
            isUppercase = isUppercase,
            videoWidth = orientation.displayWidth
        )
        val overlayEffect: Effect = OverlayEffect(ImmutableList.of<androidx.media3.effect.TextureOverlay>(overlay))

        val edited = EditedMediaItem.Builder(MediaItem.fromUri(videoIn.toURI().toString()))
            .setEffects(Effects(emptyList(), listOf(overlayEffect)))
            .build()

        val sequence = EditedMediaItemSequence.Builder(edited).build()
        val composition = Composition.Builder(listOf(sequence)).build()

        val done = CompletableDeferred<File>()

        val transformerBuilder = Transformer.Builder(context)
            .setEncoderFactory(DefaultEncoderFactory.Builder(context).build())

        // Ensure vertical video output remains vertical
        if (orientation.isVertical) {
            transformerBuilder.setPortraitEncodingEnabled(true)
        }

        val transformer = transformerBuilder
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, result: ExportResult) {
                    val outOrientation = com.subtitlecreator.util.FileUtils.getVideoOrientation(videoOut)
                    Log.i(TAG, "Export done: ${videoOut.length() / 1024} KB. Output orientation: display=${outOrientation.displayWidth}x${outOrientation.displayHeight}, rot=${outOrientation.rotationDegrees}, isVertical=${outOrientation.isVertical}")
                    if (orientation.isVertical && !outOrientation.isVertical) {
                        Log.w(TAG, "WARNING: Input was vertical but output is not vertical!")
                    }
                    onProgress(100)
                    done.complete(videoOut)
                }

                override fun onError(composition: Composition, result: ExportResult, exception: ExportException) {
                    Log.e(TAG, "Export failed: ${exception.message}", exception)
                    done.completeExceptionally(exception)
                }
            })
            .build()

        transformer.start(composition, videoOut.absolutePath)

        val holder = androidx.media3.transformer.ProgressHolder()
        while (!done.isCompleted) {
            val state = transformer.getProgress(holder)
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress.coerceIn(0, 99))
            kotlinx.coroutines.delay(250)
        }
        done.await()
    }

    /**
     * One BitmapOverlay for all subtitles — returns a freshly-rendered bitmap
     * for the currently active word, or a 1×1 transparent placeholder during
     * silences. Bitmaps are cached by text so we don't redraw for every frame.
     */
    @androidx.media3.common.util.UnstableApi
    private class SubtitleBitmapOverlay(
        private val subs: List<Subtitle>,
        private val fontSizePx: Int,
        private val typeface: Typeface,
        private val positionFraction: Float,
        private val colorHex: String = "#FFD400",
        private val isUppercase: Boolean = false,
        private val videoWidth: Int = 1080
    ) : BitmapOverlay() {

        // positionFraction = 0 → top of video, 1 → bottom. Media3 anchor Y is NDC (1=top, -1=bottom).
        // We pin the top of the overlay bitmap at the fraction; since the bitmap has a tiny top
        // padding (0.05 × fontSize) to protect the shadow from clipping, the glyph top ends up
        // only ~0.5% of frame height below the user-chosen position — visually indistinguishable
        // from the Compose preview.
        private val overlaySettings = OverlaySettings.Builder()
            .setOverlayFrameAnchor(0f, 1f)
            .setBackgroundFrameAnchor(0f, (1f - 2f * positionFraction).coerceIn(-1f, 1f))
            .build()

        private val emptyBitmap: Bitmap by lazy {
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }

        private val cache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
        private val cacheMax = 64

        // Match the subtitles-creator Python project: Montserrat Bold with a
        // soft semi-transparent black drop shadow — customizable color.
        private val paint: TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = this@SubtitleBitmapOverlay.typeface
            textSize = fontSizePx.toFloat()
            val parsed = runCatching { Color.parseColor(colorHex) }.getOrDefault(Color.rgb(0xFF, 0xD4, 0x00))
            color = parsed
            setShadowLayer(
                /* radius = */ fontSizePx * 0.10f,
                /* dx     = */ fontSizePx * 0.035f,
                /* dy     = */ fontSizePx * 0.065f,
                /* color  = */ Color.argb(0x80, 0, 0, 0) // 50% black
            )
        }

        private var pointerIndex = 0

        private fun isActiveAt(index: Int, ms: Long): Boolean {
            val s = subs[index]
            if (ms < s.startMs) return false
            val next = subs.getOrNull(index + 1)
            return if (next != null && next.startMs <= s.endMs) {
                ms < next.startMs
            } else {
                ms <= s.endMs
            }
        }

        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            if (subs.isEmpty()) return emptyBitmap
            val ms = presentationTimeUs / 1000L

            // O(1) fast-path tracking: time increases monotonically during video export
            var sub: Subtitle? = null
            if (pointerIndex in subs.indices && isActiveAt(pointerIndex, ms)) {
                sub = subs[pointerIndex]
            } else {
                while (pointerIndex < subs.size && ms >= subs[pointerIndex].startMs && !isActiveAt(pointerIndex, ms)) {
                    pointerIndex++
                }
                if (pointerIndex in subs.indices && isActiveAt(pointerIndex, ms)) {
                    sub = subs[pointerIndex]
                } else if (pointerIndex >= subs.size || (pointerIndex > 0 && ms < subs[pointerIndex].startMs)) {
                    // Fallback to binary search if seeked backward or out of bounds
                    var lo = 0
                    var hi = subs.lastIndex
                    var found = -1
                    while (lo <= hi) {
                        val mid = (lo + hi) ushr 1
                        when {
                            isActiveAt(mid, ms) -> {
                                found = mid
                                break
                            }
                            ms < subs[mid].startMs -> hi = mid - 1
                            else -> lo = mid + 1
                        }
                    }
                    if (found >= 0) {
                        pointerIndex = found
                        sub = subs[found]
                    }
                }
            }

            var text = sub?.text?.trim().orEmpty()
            if (text.isEmpty()) return emptyBitmap
            if (isUppercase) {
                text = text.uppercase()
            }

            cache[text]?.let { return it }

            // Horizontal padding accommodates the shadow's dx + blur on both sides.
            val paddingX = (fontSizePx * 0.35f).toInt()
            val paddingTop = (fontSizePx * 0.05f).toInt().coerceAtLeast(2)
            val paddingBottom = (fontSizePx * 0.35f).toInt()

            val maxLineWidth = (videoWidth * 0.88f).coerceAtLeast(200f)
            val lines = wrapTextToLines(text, paint, maxLineWidth)
            val maxLineMeasuredWidth = lines.maxOfOrNull { paint.measureText(it) } ?: 0f
            val textWidth = (maxLineMeasuredWidth + paddingX * 2).toInt().coerceAtLeast(2)

            val fm = paint.fontMetrics
            val lineHeight = (fm.descent - fm.ascent) * 1.15f
            val textHeight = (lineHeight * lines.size + paddingTop + paddingBottom).toInt().coerceAtLeast(2)

            val bitmap = Bitmap.createBitmap(textWidth, textHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)

            for (i in lines.indices) {
                val line = lines[i]
                val lineWidth = paint.measureText(line)
                val lineX = paddingX + (maxLineMeasuredWidth - lineWidth) / 2f
                val lineY = paddingTop - fm.ascent + (i * lineHeight)
                canvas.drawText(line, lineX, lineY, paint)
            }

            if (cache.size >= cacheMax) cache.entries.iterator().next().let { cache.remove(it.key) }
            cache[text] = bitmap
            return bitmap
        }

        private fun wrapTextToLines(text: String, paint: TextPaint, maxWidth: Float): List<String> {
            if (paint.measureText(text) <= maxWidth || !text.contains(" ")) {
                return listOf(text)
            }
            val words = text.split("\\s+".toRegex()).filter { it.isNotEmpty() }
            val lines = mutableListOf<String>()
            var currentLine = StringBuilder()

            for (word in words) {
                if (currentLine.isEmpty()) {
                    currentLine.append(word)
                } else {
                    val candidate = "$currentLine $word"
                    if (paint.measureText(candidate) <= maxWidth) {
                        currentLine.append(" ").append(word)
                    } else {
                        lines.add(currentLine.toString())
                        currentLine = StringBuilder(word)
                    }
                }
            }
            if (currentLine.isNotEmpty()) {
                lines.add(currentLine.toString())
            }
            return lines
        }

        @androidx.media3.common.util.UnstableApi
        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = overlaySettings
    }

    companion object { private const val TAG = "SubtitleBurner" }
}
