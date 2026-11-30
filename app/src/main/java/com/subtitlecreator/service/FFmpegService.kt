package com.subtitlecreator.service

import android.content.Context
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.subtitlecreator.model.Subtitle
import com.subtitlecreator.util.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * FFmpeg wrapper: extract 16kHz mono PCM16 WAV (for Whisper) & mux softsub into MKV container.
 */
class FFmpegService(private val context: Context) {

    suspend fun extractAudio16kMono(videoIn: File, wavOut: File): File = withContext(Dispatchers.IO) {
        if (wavOut.exists()) wavOut.delete()
        // Use aresample=async=1000:first_pts=0 to ensure the audio timeline precisely
        // aligns with video presentation timestamps (PTS=0) and prevents drift over long videos (10+ min).
        // Strip metadata so FFmpeg writes a clean PCM WAV without extra LIST/INFO chunks.
        val cmd = "-y -i \"${videoIn.absolutePath}\" -vn -map_metadata -1 -af \"aresample=async=1000:first_pts=0\" -ac 1 -ar 16000 -c:a pcm_s16le \"${wavOut.absolutePath}\""
        val session = FFmpegKit.execute(cmd)
        if (!ReturnCode.isSuccess(session.returnCode)) {
            val logs = session.allLogsAsString.orEmpty()
            if (logs.contains("does not contain any stream") || logs.contains("Output file is empty") || logs.contains("matches no streams")) {
                error("Video tidak memiliki stream audio atau format audio tidak didukung.")
            }
            error("FFmpeg extract failed rc=${session.returnCode}\n$logs")
        }
        Log.i(TAG, "Extracted ${wavOut.length() / 1024} KB of PCM")
        wavOut
    }

    /**
     * Mux video + audio + softsubtitles into an MKV container using stream copy (-c copy).
     * Explicitly strips any pre-existing subtitle streams in [videoIn] so [subtitles]
     * always replaces prior softsubs as the default active track.
     */
    suspend fun embedSrtToMkv(
        videoIn: File,
        subtitles: List<Subtitle>,
        mkvOut: File,
        subtitleLang: String? = null
    ): File = withContext(Dispatchers.IO) {
        if (mkvOut.exists()) mkvOut.delete()

        val orientation = FileUtils.getVideoOrientation(videoIn)
        Log.i(TAG, "embedSrtToMkv video orientation: raw=${orientation.rawWidth}x${orientation.rawHeight}, rot=${orientation.rotationDegrees}, display=${orientation.displayWidth}x${orientation.displayHeight}, isVertical=${orientation.isVertical}")

        val srtContent = FileUtils.generateSrtContent(subtitles, groupIntoLines = false)
        require(srtContent.isNotBlank()) { "Subtitle kosong — tidak dapat membuat file MKV." }

        val isoLang = toIso639Part2(subtitleLang)
        val tempSrt = File(videoIn.parentFile ?: mkvOut.parentFile, "temp_${System.currentTimeMillis()}.srt")
        try {
            tempSrt.writeText(srtContent, Charsets.UTF_8)

            fun buildMuxCmd(includeDisplayRotation: Boolean): String {
                val rotArgs = when {
                    orientation.rotationDegrees != 0 && includeDisplayRotation ->
                        "-map_metadata 0 -metadata:s:v:0 rotate=${orientation.rotationDegrees} -display_rotation:v:0 ${orientation.rotationDegrees}"
                    orientation.rotationDegrees != 0 ->
                        "-map_metadata 0 -metadata:s:v:0 rotate=${orientation.rotationDegrees}"
                    else -> "-map_metadata 0"
                }
                // Map only primary video (0:v:0) + audio streams (0:a?) + new SRT (1:0),
                // dropping any old embedded subtitles (0:s) or unsupported data tracks (0:d).
                return "-y -i \"${videoIn.absolutePath}\" -i \"${tempSrt.absolutePath}\" " +
                    "-map 0:v:0 -map 0:a? -map 1:0 $rotArgs " +
                    "-c copy -c:s srt -disposition:s:0 default -metadata:s:s:0 language=$isoLang " +
                    "\"${mkvOut.absolutePath}\""
            }

            var session = FFmpegKit.execute(buildMuxCmd(includeDisplayRotation = true))
            if (!ReturnCode.isSuccess(session.returnCode) && orientation.rotationDegrees != 0) {
                session = FFmpegKit.execute(buildMuxCmd(includeDisplayRotation = false))
            }

            if (!ReturnCode.isSuccess(session.returnCode)) {
                val logs = session.allLogsAsString.orEmpty()
                error("FFmpeg embed MKV failed rc=${session.returnCode}\n$logs")
            }

            val outOrientation = FileUtils.getVideoOrientation(mkvOut)
            Log.i(TAG, "Embedded SRT (${subtitles.size} entries, lang=$isoLang) into MKV: ${mkvOut.length() / 1024} KB. Output orientation: display=${outOrientation.displayWidth}x${outOrientation.displayHeight}, isVertical=${outOrientation.isVertical}")
            if (orientation.isVertical && !outOrientation.isVertical) {
                Log.w(TAG, "WARNING: Input video was vertical, but MKV output orientation is not detected as vertical!")
            }

            mkvOut
        } finally {
            runCatching { if (tempSrt.exists()) tempSrt.delete() }
        }
    }

    private fun toIso639Part2(lang: String?): String {
        val code = lang?.trim()?.lowercase().orEmpty()
        return when {
            code == "id" || code == "in" || code == "ind" -> "ind"
            code == "en" || code == "eng" -> "eng"
            code == "ja" || code == "jpn" -> "jpn"
            code == "ko" || code == "kor" -> "kor"
            code == "ar" || code == "ara" -> "ara"
            code.startsWith("zh") || code == "zho" || code == "chi" -> "zho"
            code == "es" || code == "spa" -> "spa"
            code == "fr" || code == "fra" || code == "fre" -> "fra"
            code == "de" || code == "deu" || code == "ger" -> "deu"
            code == "ru" || code == "rus" -> "rus"
            else -> "und"
        }
    }

    companion object {
        private const val TAG = "FFmpegService"
    }
}
