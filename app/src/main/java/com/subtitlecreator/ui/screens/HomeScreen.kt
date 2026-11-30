package com.subtitlecreator.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.subtitlecreator.service.TranslationService
import com.subtitlecreator.ui.AppViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: com.subtitlecreator.ui.UiState,
    vm: AppViewModel,
    onStartTranscribe: () -> Unit,
    onStartBatch: () -> Unit = {}
) {
    val context = LocalContext.current
    var showModelDialog by remember { mutableStateOf(false) }
    var showAddCustomDialog by remember { mutableStateOf(false) }
    var customUrlInput by remember { mutableStateOf("") }
    var customNameInput by remember { mutableStateOf("") }
    var selectedModeTab by remember { mutableStateOf(if (state.batchRunning || state.batchItems.isNotEmpty()) 1 else 0) }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let(vm::onVideoPicked)
    }

    val multiVideoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        vm.onMultipleVideosPicked(uris)
    }

    val modelFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            Toast.makeText(context, "Sedang mengimpor model...", Toast.LENGTH_SHORT).show()
            vm.importModelFromStorage(
                uri = it,
                onDone = { spec ->
                    Toast.makeText(context, "Model '${spec.displayName}' siap digunakan!", Toast.LENGTH_LONG).show()
                    showModelDialog = false
                },
                onError = { err ->
                    Toast.makeText(context, "Gagal impor: $err", Toast.LENGTH_LONG).show()
                }
            )
        }
    }


    val currentSpec = remember(state.selectedModelId) {
        vm.modelDl.getModelById(state.selectedModelId)
    }

    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Spacer(Modifier.height(16.dp))

        Text(
            text = "Subtitles Creator",
            style = MaterialTheme.typography.displayMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "On-device AI Subtitle Generator",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // 1. Model Card
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (state.modelReady) {
                            Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                            Text("Model Ready", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        } else {
                            Icon(Icons.Default.CloudDownload, null, tint = MaterialTheme.colorScheme.secondary)
                            Text("Model Belum Diunduh", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    TextButton(onClick = { showModelDialog = true }) {
                        Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Pilih Model")
                    }
                }

                // Info Model Aktif
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = currentSpec.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = modelDescription(currentSpec.id, currentSpec.url),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (!state.modelReady) {
                    if (state.modelTotalMb > 0) {
                        LinearProgressIndicator(
                            progress = { (state.modelDownloadMb.toFloat() / state.modelTotalMb.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "Mengunduh: ${state.modelDownloadMb} / ${state.modelTotalMb} MB",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Button(
                        onClick = { vm.downloadModel() },
                        enabled = state.modelTotalMb == 0,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val sizeText = if (currentSpec.sizeMb > 0) " (${currentSpec.sizeMb} MB)" else ""
                        Text("Download Model$sizeText")
                    }
                }
            }
        }

        // Banner jika Batch sedang berjalan
        if (state.batchRunning) {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onStartBatch() }
            ) {
                Row(
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("⚡ Antrean Batch Sedang Berjalan", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            "Memproses video ${state.batchCurrentIndex + 1} dari ${state.batchItems.size}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Button(onClick = onStartBatch) {
                        Text("Lihat")
                    }
                }
            }
        }

        // Kontrol Jumlah Kata per Subtitle (berlaku untuk Video Tunggal & Batch)
        WordCountSelectorCard(
            maxWords = state.maxWordsPerSubtitle,
            onMaxWordsChange = { vm.setMaxWordsPerSubtitle(it, applyToCurrent = false) }
        )

        // Mode Switcher (Single Video vs Batch Antrean)
        TabRow(
            selectedTabIndex = selectedModeTab,
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.clip(RoundedCornerShape(12.dp))
        ) {
            Tab(
                selected = selectedModeTab == 0,
                onClick = { selectedModeTab = 0 },
                text = { Text("Video Tunggal") },
                icon = { Icon(Icons.Default.Movie, contentDescription = null, modifier = Modifier.size(20.dp)) }
            )
            Tab(
                selected = selectedModeTab == 1,
                onClick = { selectedModeTab = 1 },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Batch Antrean")
                        if (state.batchItems.isNotEmpty()) {
                            Badge { Text("${state.batchItems.size}") }
                        }
                    }
                },
                icon = { Icon(Icons.Default.VideoLibrary, contentDescription = null, modifier = Modifier.size(20.dp)) }
            )
        }

        if (selectedModeTab == 0) {
            // MODE VIDEO TUNGGAL

            // 2. Video Card
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Default.VideoLibrary, null)
                        Text("Pilih Video", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            state.videoFile?.name ?: "Belum ada video yang dipilih",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (state.videoFile != null && state.videoWidthPx > 0 && state.videoHeightPx > 0) {
                            val isVertical = state.videoHeightPx >= state.videoWidthPx
                            Text(
                                text = "${state.videoWidthPx} × ${state.videoHeightPx} • ${if (isVertical) "📱 Orientasi Vertikal (Portrait)" else "🖥️ Orientasi Horizontal (Landscape)"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            videoPicker.launch(
                                androidx.activity.result.PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.VideoOnly
                                )
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (state.videoFile == null) "Pilih Video dari Galeri" else "Ganti Video")
                    }
                }
            }

            // 3. Language Selector Card
            SourceLanguageCard(
                selectedLanguage = state.sourceLanguage,
                description = "Memilih bahasa secara manual membuat transkripsi lebih cepat (~20%) dan mencegah salah deteksi di awal klip.",
                onSelectLanguage = vm::setSourceLanguage
            )

            Spacer(Modifier.height(8.dp))

            Button(
                onClick = onStartTranscribe,
                enabled = state.modelReady && state.videoFile != null && !state.transcribing,
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) {
                Text("Mulai Transkripsi Video", style = MaterialTheme.typography.titleMedium)
            }

        } else {
            // MODE BATCH ANTREAN

            // 1. Batch Video Selector Card
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.VideoLibrary, null)
                            Text(
                                "Antrean Video (${state.batchItems.size})",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        if (state.batchItems.isNotEmpty() && !state.batchRunning) {
                            TextButton(onClick = { vm.clearBatch() }) {
                                Text("Kosongkan", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }

                    if (state.batchItems.isEmpty()) {
                        Text(
                            text = "Belum ada video di antrean. Anda dapat memilih beberapa video sekaligus dari galeri untuk diproses secara otomatis berurutan.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            state.batchItems.forEachIndexed { idx, item ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "${idx + 1}. ${item.displayName}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (!state.batchRunning) {
                                            IconButton(
                                                onClick = { vm.removeBatchItem(item.id) },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.DeleteOutline,
                                                    contentDescription = "Hapus",
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            multiVideoPicker.launch(
                                androidx.activity.result.PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.VideoOnly
                                )
                            )
                        },
                        enabled = !state.batchRunning,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("+ Tambah Video (Pilih Banyak dari Galeri)")
                    }
                }
            }

            // 2. Audio Source Language Selector
            SourceLanguageCard(
                selectedLanguage = state.sourceLanguage,
                description = "Pilih bahasa percakapan dalam video agar deteksi Whisper lebih cepat dan akurat.",
                onSelectLanguage = vm::setSourceLanguage
            )

            // 3. Batch Target Translation Language Selector
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Terjemahan Otomatis (Opsional)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Otomatis menerjemahkan subtitle ke bahasa target untuk setiap video dalam antrean sebelum disimpan ke galeri.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = state.batchTargetLanguage == "none",
                            onClick = { vm.setBatchTargetLanguage("none") },
                            label = { Text("🚫 Tanpa Terjemahan (Asli)") }
                        )

                        TranslationService.SUPPORTED_LANGUAGES.forEach { lang ->
                            FilterChip(
                                selected = state.batchTargetLanguage == lang.code,
                                onClick = { vm.setBatchTargetLanguage(lang.code) },
                                label = { Text("${lang.flag} ${lang.name}") }
                            )
                        }
                    }
                }
            }

            // 4. Batch Info Note
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "⚡ Format Output MKV Super Cepat",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Setiap video batch akan dimuxing ke format MKV menggunakan FFmpeg Stream-Copy (hanya 2-5 detik per video) dengan soft subtitle, menjaga kualitas video asli 100% dan langsung tersimpan di folder Movies/SubtitlesCreator di Galeri.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Button(
                onClick = {
                    vm.startBatchProcess()
                    onStartBatch()
                },
                enabled = state.modelReady && state.batchItems.isNotEmpty() && !state.batchRunning,
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) {
                Text(
                    text = if (state.batchItems.isEmpty()) "Tambahkan Video ke Antrean" else "Mulai Proses Batch (${state.batchItems.size} Video)",
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }

        state.error?.let { err ->
            Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }

    // Modal Dialog Pilihan Model
    if (showModelDialog) {
        AlertDialog(
            onDismissRequest = { showModelDialog = false },
            title = {
                Text("Pilih Model Whisper", style = MaterialTheme.typography.titleLarge)
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Tombol Impor File Model dari File HP (.bin)
                    OutlinedButton(
                        onClick = {
                            modelFilePicker.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("📁 Impor Model dari File HP (.bin)")
                    }

                    // Tombol Tambah Model Manual dari URL / Hugging Face
                    OutlinedButton(
                        onClick = {
                            showModelDialog = false
                            showAddCustomDialog = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.AddLink, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("+ Tambah Model dari Hugging Face / URL")
                    }

                    Text(
                        "Model yang tersedia:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    vm.modelDl.getAllModels().forEach { spec ->
                        val isSelected = state.selectedModelId == spec.id
                        val isDownloaded = state.downloadedModelIds.contains(spec.id) || vm.modelDl.isDownloaded(spec)

                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    vm.selectModel(spec.id)
                                    showModelDialog = false
                                },
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surface
                                }
                            ),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = spec.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        modifier = Modifier.weight(1f)
                                    )

                                    if (isDownloaded) {
                                        Text(
                                            text = "Tersimpan",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 4.dp)
                                        )

                                        IconButton(
                                            onClick = {
                                                vm.deleteDownloadedModel(spec.id)
                                                Toast.makeText(context, "File model '${spec.displayName}' telah dihapus dari HP", Toast.LENGTH_SHORT).show()
                                            },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.DeleteOutline,
                                                contentDescription = "Hapus file model",
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    } else if (spec.isCustom) {
                                        IconButton(
                                            onClick = {
                                                vm.removeCustomModel(spec.id)
                                                Toast.makeText(context, "Model custom dihapus", Toast.LENGTH_SHORT).show()
                                            },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.DeleteOutline,
                                                contentDescription = "Hapus",
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }

                                Text(
                                    text = modelDescription(spec.id, spec.url),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelDialog = false }) {
                    Text("Tutup")
                }
            }
        )
    }

    // Modal Input Custom Model URL
    if (showAddCustomDialog) {
        AlertDialog(
            onDismissRequest = { showAddCustomDialog = false },
            title = {
                Text("Tambah Model Whisper", style = MaterialTheme.typography.titleLarge)
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        "Masukkan link download langsung file GGML Whisper (.bin), misalnya dari Hugging Face repository.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = customUrlInput,
                        onValueChange = { customUrlInput = it },
                        label = { Text("Link URL Model (.bin)") },
                        placeholder = { Text("https://huggingface.co/.../ggml-model.bin") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = customNameInput,
                        onValueChange = { customNameInput = it },
                        label = { Text("Nama Model (Opsional)") },
                        placeholder = { Text("Contoh: Whisper Indo FineTuned") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Text(
                            text = "💡 Tips: Link Hugging Face berformat '/blob/' akan otomatis diubah menjadi direct download '/resolve/'. Pastikan file berformat GGML Whisper (.bin).",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val url = customUrlInput.trim()
                        if (url.startsWith("http://") || url.startsWith("https://")) {
                            vm.addCustomModel(url, customNameInput.ifEmpty { null })
                            showAddCustomDialog = false
                            customUrlInput = ""
                            customNameInput = ""
                            Toast.makeText(context, "Model kustom berhasil ditambahkan!", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "URL harus diawali dengan http:// atau https://", Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = customUrlInput.isNotBlank()
                ) {
                    Text("Simpan & Pilih")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddCustomDialog = false }) {
                    Text("Batal")
                }
            }
        )
    }
}

private fun modelDescription(id: String, url: String): String = when (id) {
    "tiny-q5_1" -> "⚡ Paling ringan & hemat RAM — cocok untuk semua HP (~32 MB)"
    "tiny-q8_0" -> "⚡ Ringan + KleidiAI DOTPROD — lebih akurat dari Q5 (~43 MB)"
    "base-q5_1" -> "⭐ Rekomendasi HP menengah (Helio G96, dll.) — cepat & seimbang (~59 MB)"
    "base-q8_0" -> "⭐ KleidiAI DOTPROD + akurasi setara FP16 — sangat bagus untuk base (~81 MB)"
    "small-q5_1" -> "🎯 Akurasi tinggi untuk dialog cepat / drama (~190 MB)"
    "small-q8_0" -> "🎯 KleidiAI DOTPROD + akurasi terbaik kelas Small (~264 MB)"
    "medium-q5" -> "🔍 Presisi ekstra untuk audio menantang, lebih lambat di CPU (~539 MB)"
    "large-v3-turbo-q5" -> "🚀 Akurasi maksimal, disarankan chipset flagship (~574 MB)"
    "large-v3-turbo-q8_0" -> "🚀 Akurasi tertinggi + KleidiAI, butuh RAM besar (~874 MB)"
    else -> "🔗 Model Custom: ${url.take(50)}"
}

@Composable
private fun WordCountSelectorCard(
    maxWords: Int,
    onMaxWordsChange: (Int) -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Jumlah Kata per Subtitle",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "Maks. $maxWords kata",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Text(
                text = "Untuk video pendek / short drama, 2–3 kata paling pas agar dialog cepat terbaca dan tidak menumpuk di layar vertikal.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val presets = listOf(
                1 to "1 Kata (Dinamis)",
                3 to "2–3 Kata • Short Drama",
                5 to "4–5 Kata (Rapi)",
                7 to "6–7 Kata (Kalimat)"
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                presets.forEach { (value, label) ->
                    val isSelected = when (value) {
                        1 -> maxWords == 1
                        3 -> maxWords in 2..3
                        5 -> maxWords in 4..5
                        else -> maxWords >= 6
                    }
                    FilterChip(
                        selected = isSelected,
                        onClick = { onMaxWordsChange(value) },
                        label = { Text(label) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Atur batas tepat (bisa diubah lagi di Editor):",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalIconButton(
                        onClick = { onMaxWordsChange((maxWords - 1).coerceAtLeast(1)) },
                        enabled = maxWords > 1,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(Icons.Default.Remove, contentDescription = "Kurangi kata", modifier = Modifier.size(16.dp))
                    }
                    Text(
                        text = "$maxWords",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    FilledTonalIconButton(
                        onClick = { onMaxWordsChange((maxWords + 1).coerceAtMost(10)) },
                        enabled = maxWords < 10,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Tambah kata", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceLanguageCard(
    selectedLanguage: String,
    description: String,
    onSelectLanguage: (String) -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Bahasa Audio Sumber",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val languages = listOf(
                "auto" to "🌐 Otomatis",
                "id" to "🇮🇩 Indonesia",
                "en" to "🇬🇧 English",
                "ja" to "🇯🇵 日本語",
                "ar" to "🇸🇦 العربية",
                "ko" to "🇰🇷 한국어",
                "zh" to "🇨🇳 中文",
                "ms" to "🇲🇾 Melayu",
                "es" to "🇪🇸 Español",
                "fr" to "🇫🇷 Français",
                "de" to "🇩🇪 Deutsch",
                "ru" to "🇷🇺 Русский"
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                languages.forEach { (code, label) ->
                    FilterChip(
                        selected = selectedLanguage == code,
                        onClick = { onSelectLanguage(code) },
                        label = { Text(label) }
                    )
                }
            }
        }
    }
}
