package com.subtitlecreator.service

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads GGML Whisper models from HuggingFace / custom URLs into app-private storage.
 */
class ModelDownloadService(private val context: Context) {

    @Serializable
    data class ModelSpec(
        val id: String,
        val displayName: String,
        val url: String,
        val sizeMb: Int,
        val fileName: String,
        val isCustom: Boolean = false
    )

    private val prefs = context.getSharedPreferences("whisper_models", Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .build()

    val defaultModel: ModelSpec = BASE_Q5

    fun modelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun modelFile(spec: ModelSpec = defaultModel): File = File(modelsDir(), spec.fileName)

    fun isDownloaded(spec: ModelSpec = defaultModel): Boolean {
        val f = modelFile(spec)
        val minSize = if (spec.sizeMb > 0) spec.sizeMb * 900_000L else 5_000_000L // 5MB minimum check
        return f.exists() && f.length() > minSize
    }

    fun getModelById(id: String): ModelSpec {
        return getAllModels().firstOrNull { it.id == id } ?: defaultModel
    }

    fun getDownloadedModelIds(): Set<String> {
        return getAllModels().filter { isDownloaded(it) }.map { it.id }.toSet()
    }

    fun getAllModels(): List<ModelSpec> {
        return ALL_MODELS + getCustomModels()
    }

    fun getCustomModels(): List<ModelSpec> {
        val raw = prefs.getString("custom_models_json", null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<ModelSpec>>(raw)
        }.getOrDefault(emptyList())
    }

    private fun saveCustomModels(models: List<ModelSpec>) {
        val raw = json.encodeToString(models)
        prefs.edit().putString("custom_models_json", raw).apply()
    }

    /**
     * Fixes HuggingFace web URLs from '/blob/' to '/resolve/' so they directly download binary data.
     */
    fun normalizeModelUrl(rawUrl: String): String {
        var url = rawUrl.trim()
        if (url.contains("huggingface.co") && url.contains("/blob/")) {
            url = url.replace("/blob/", "/resolve/")
        }
        return url
    }

    /**
     * Adds a user-specified custom model URL (e.g. from Hugging Face).
     */
    fun addCustomModel(rawUrl: String, customName: String? = null): ModelSpec {
        val url = normalizeModelUrl(rawUrl)
        val derived = url.substringAfterLast("/").substringBefore("?").ifEmpty { "custom_${System.currentTimeMillis()}.bin" }
        val fileName = if (derived.endsWith(".bin")) derived else "$derived.bin"
        val id = "custom_" + fileName.substringBeforeLast(".")
        val displayName = customName?.trim()?.ifEmpty { null } ?: "Custom ($fileName)"

        val spec = ModelSpec(
            id = id,
            displayName = displayName,
            url = url,
            sizeMb = 0,
            fileName = fileName,
            isCustom = true
        )

        val list = getCustomModels().toMutableList()
        list.removeAll { it.id == id }
        list.add(0, spec)
        saveCustomModels(list)
        return spec
    }

    fun removeCustomModel(id: String) {
        val list = getCustomModels().toMutableList()
        val spec = list.firstOrNull { it.id == id }
        if (spec != null) {
            list.remove(spec)
            saveCustomModels(list)
            runCatching { modelFile(spec).delete() }
        }
    }

    /**
     * Deletes the local binary file of any downloaded model (pre-defined or custom).
     */
    fun deleteModelFile(spec: ModelSpec): Boolean {
        val file = modelFile(spec)
        val deleted = runCatching { if (file.exists()) file.delete() else false }.getOrDefault(false)
        if (spec.isCustom) {
            removeCustomModel(spec.id)
        }
        return deleted
    }

    /**
     * Imports an existing .bin model from external/device storage.
     */
    suspend fun importModelFromUri(uri: Uri): ModelSpec = withContext(Dispatchers.IO) {
        val rawName = queryFileName(uri) ?: "imported_model_${System.currentTimeMillis()}.bin"
        val fileName = if (rawName.endsWith(".bin")) rawName else "$rawName.bin"

        // Check if this fileName matches one of the standard pre-configured models
        val existingPredefined = ALL_MODELS.firstOrNull { it.fileName.equals(fileName, ignoreCase = true) }
        val targetFile = if (existingPredefined != null) {
            modelFile(existingPredefined)
        } else {
            File(modelsDir(), fileName)
        }

        val tmp = File(targetFile.parentFile, targetFile.name + ".tmp")
        tmp.delete()

        context.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: error("Tidak dapat membuka file model dari URI")

        check(tmp.length() > 5_000_000L) {
            tmp.delete()
            "Ukuran file terlalu kecil (< 5MB), pastikan file yang dipilih adalah model GGML Whisper (.bin) yang valid."
        }

        if (targetFile.exists()) targetFile.delete()
        check(tmp.renameTo(targetFile)) { "Gagal menyimpan file model ke direktori aplikasi" }

        val fileSizeMb = (targetFile.length() / 1_000_000L).toInt()
        Log.i(TAG, "Imported model: ${targetFile.name} ($fileSizeMb MB)")

        if (existingPredefined != null) {
            existingPredefined
        } else {
            // Register as custom model
            val id = "imported_" + fileName.substringBeforeLast(".")
            val spec = ModelSpec(
                id = id,
                displayName = "Lokal ($fileName, ~$fileSizeMb MB)",
                url = "file://${targetFile.absolutePath}",
                sizeMb = fileSizeMb,
                fileName = fileName,
                isCustom = true
            )
            val list = getCustomModels().toMutableList()
            list.removeAll { it.id == id || it.fileName == fileName }
            list.add(0, spec)
            saveCustomModels(list)
            spec
        }
    }

    private fun queryFileName(uri: Uri): String? {
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1 && cursor.moveToFirst()) {
                    return cursor.getString(nameIndex)
                }
            }
        }
        return uri.path?.substringAfterLast('/')
    }

    suspend fun download(
        spec: ModelSpec = defaultModel,
        onProgress: (downloadedMb: Int, totalMb: Int) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val target = modelFile(spec)
        if (isDownloaded(spec)) {
            Log.i(TAG, "Model already present: ${target.name}")
            return@withContext target
        }
        val tmp = File(target.parentFile, target.name + ".part")
        tmp.delete()

        val req = Request.Builder().url(spec.url).build()
        client.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Download gagal: HTTP ${resp.code}. Periksa link URL model." }
            val body = resp.body ?: error("Empty body")
            val total = body.contentLength().takeIf { it > 0 } ?: (if (spec.sizeMb > 0) spec.sizeMb * 1_000_000L else 0L)

            body.byteStream().use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read: Int
                    var sum = 0L
                    var lastMb = -1
                    while (input.read(buf).also { read = it } != -1) {
                        output.write(buf, 0, read)
                        sum += read
                        val mb = (sum / 1_000_000L).toInt()
                        if (mb != lastMb) {
                            lastMb = mb
                            val totalMb = if (total > 0) (total / 1_000_000L).toInt() else 0
                            onProgress(mb, totalMb)
                        }
                    }
                }
            }
        }
        check(tmp.renameTo(target)) { "Rename ${tmp.name} → ${target.name} failed" }

        // Update actual size if custom
        if (spec.isCustom) {
            val actualMb = (target.length() / 1_000_000L).toInt().coerceAtLeast(1)
            val updated = spec.copy(sizeMb = actualMb)
            val list = getCustomModels().map { if (it.id == spec.id) updated else it }
            saveCustomModels(list)
        }

        Log.i(TAG, "Downloaded: ${target.name} (${target.length() / 1024 / 1024} MB)")
        target
    }

    companion object {
        private const val TAG = "ModelDownload"

        val TINY_Q5 = ModelSpec(
            id = "tiny-q5_1",
            displayName = "Whisper tiny (Q5_1, ~32 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin",
            sizeMb = 32,
            fileName = "ggml-tiny-q5_1.bin"
        )

        val TINY_Q8 = ModelSpec(
            id = "tiny-q8_0",
            displayName = "Whisper tiny (Q8_0 KleidiAI, ~43 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q8_0.bin",
            sizeMb = 43,
            fileName = "ggml-tiny-q8_0.bin"
        )

        val BASE_Q5 = ModelSpec(
            id = "base-q5_1",
            displayName = "Whisper base (Q5_1, ~59 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin",
            sizeMb = 59,
            fileName = "ggml-base-q5_1.bin"
        )

        val BASE_Q8 = ModelSpec(
            id = "base-q8_0",
            displayName = "Whisper base (Q8_0 KleidiAI, ~81 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q8_0.bin",
            sizeMb = 81,
            fileName = "ggml-base-q8_0.bin"
        )

        val SMALL_Q5 = ModelSpec(
            id = "small-q5_1",
            displayName = "Whisper small (Q5_1, ~190 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin",
            sizeMb = 190,
            fileName = "ggml-small-q5_1.bin"
        )

        val SMALL_Q8 = ModelSpec(
            id = "small-q8_0",
            displayName = "Whisper small (Q8_0 KleidiAI, ~264 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q8_0.bin",
            sizeMb = 264,
            fileName = "ggml-small-q8_0.bin"
        )

        val MEDIUM_Q5 = ModelSpec(
            id = "medium-q5",
            displayName = "Whisper medium (Q5_0, ~539 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-medium-q5_0.bin",
            sizeMb = 539,
            fileName = "ggml-medium-q5_0.bin"
        )

        val LARGE_V3_TURBO_Q5 = ModelSpec(
            id = "large-v3-turbo-q5",
            displayName = "Whisper large-v3-turbo (Q5_0, ~574 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin",
            sizeMb = 574,
            fileName = "ggml-large-v3-turbo-q5_0.bin"
        )

        val LARGE_V3_TURBO_Q8 = ModelSpec(
            id = "large-v3-turbo-q8_0",
            displayName = "Whisper large-v3-turbo (Q8_0 KleidiAI, ~874 MB)",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q8_0.bin",
            sizeMb = 874,
            fileName = "ggml-large-v3-turbo-q8_0.bin"
        )

        val ALL_MODELS = listOf(
            TINY_Q5,
            TINY_Q8,
            BASE_Q5,
            BASE_Q8,
            SMALL_Q5,
            SMALL_Q8,
            MEDIUM_Q5,
            LARGE_V3_TURBO_Q5,
            LARGE_V3_TURBO_Q8
        )
    }
}
