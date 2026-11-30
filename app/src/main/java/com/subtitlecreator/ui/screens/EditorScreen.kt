package com.subtitlecreator.ui.screens

import android.graphics.Typeface as AndroidTypeface
import android.view.LayoutInflater
import android.widget.Toast
import com.subtitlecreator.R
import androidx.media3.exoplayer.SeekParameters
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.CallMerge
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.subtitlecreator.model.Subtitle
import com.subtitlecreator.service.PipelineStore
import com.subtitlecreator.service.TranslationService
import com.subtitlecreator.ui.AppViewModel
import com.subtitlecreator.util.FileUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun EditorScreen(
    state: com.subtitlecreator.ui.UiState,
    vm: AppViewModel,
    onExportMp4: () -> Unit,
    onExportMkv: () -> Unit
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showTranslateDialog by remember { mutableStateOf(false) }
    var pendingWordCountConfirm by remember { mutableStateOf<Int?>(null) }

    val player = remember(state.videoFile) {
        ExoPlayer.Builder(context).build().apply {
            setSeekParameters(SeekParameters.EXACT)
            state.videoFile?.let {
                setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(it)))
                prepare()
            }
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }

    var positionMs by remember { mutableLongStateOf(0L) }
    var isPlaying by remember { mutableStateOf(false) }
    var selectedSubtitleIndex by remember { mutableIntStateOf(0) }

    LaunchedEffect(player) {
        while (true) {
            positionMs = player.currentPosition
            val playingNow = player.isPlaying
            isPlaying = playingNow
            delay(if (playingNow) 30L else 120L)
        }
    }

    val currentSpokenIndex = remember(state.subtitles, positionMs) {
        val subs = state.subtitles
        if (subs.isEmpty()) -1
        else subs.indices.firstOrNull { idx ->
            val s = subs[idx]
            if (positionMs < s.startMs) false
            else {
                val next = subs.getOrNull(idx + 1)
                if (next != null && next.startMs <= s.endMs) positionMs < next.startMs
                else positionMs <= s.endMs
            }
        } ?: -1
    }

    LaunchedEffect(currentSpokenIndex) {
        if (currentSpokenIndex >= 0) {
            selectedSubtitleIndex = currentSpokenIndex
        }
    }

    // When playing: show the actively spoken subtitle.
    // When paused/stopped: show selected subtitle so user can preview and style it.
    val activeIndex = when {
        currentSpokenIndex >= 0 -> currentSpokenIndex
        !isPlaying && state.subtitles.isNotEmpty() -> selectedSubtitleIndex.coerceIn(0, state.subtitles.lastIndex)
        else -> -1
    }
    val activeText = state.subtitles.getOrNull(activeIndex)?.text ?: ""

    val listState = rememberLazyListState()
    LaunchedEffect(currentSpokenIndex) {
        if (currentSpokenIndex >= 0) listState.animateScrollToItem(currentSpokenIndex)
    }

    val montserratFamily = remember {
        val tf = runCatching { AndroidTypeface.createFromAsset(context.assets, "fonts/Montserrat-Bold.ttf") }
            .getOrElse { AndroidTypeface.DEFAULT_BOLD }
        FontFamily(androidx.compose.ui.text.font.Typeface(tf))
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
        // Video Preview Player Box
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.48f)
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx ->
                    val pv = LayoutInflater.from(ctx).inflate(R.layout.player_view_texture, null, false) as PlayerView
                    pv.player = player
                    pv
                },
                modifier = Modifier.fillMaxSize()
            )

            // Dynamic Subtitle Overlay fitted to actual video display area
            if (activeText.isNotEmpty()) {
                val density = LocalDensity.current
                val containerWidth = maxWidth
                val containerHeight = maxHeight

                val videoAspect = if (state.videoWidthPx > 0 && state.videoHeightPx > 0) {
                    state.videoWidthPx.toFloat() / state.videoHeightPx.toFloat()
                } else {
                    16f / 9f
                }
                val containerAspect = containerWidth / containerHeight

                val (videoDisplayWidth, videoDisplayHeight) = if (containerAspect > videoAspect) {
                    // Pillarboxed (e.g. vertical 9:16 video): constrained by height
                    Pair(containerHeight * videoAspect, containerHeight)
                } else {
                    // Letterboxed (e.g. horizontal 16:9 video): constrained by width
                    Pair(containerWidth, containerWidth / videoAspect)
                }

                val videoDisplayWidthPx = with(density) { videoDisplayWidth.toPx() }.coerceAtLeast(1f)
                val baseVideoWidth = state.videoWidthPx.takeIf { it > 0 }?.toFloat() ?: 1080f
                val burnFontPx = (state.subtitleFontSize * (baseVideoWidth / 1080f) * 1.5f).coerceIn(24f, 150f)
                val previewFontPx = burnFontPx * (videoDisplayWidthPx / baseVideoWidth)
                val fontSizeSp = with(density) { previewFontPx.toSp() }
                val shadowRadiusPx = previewFontPx * 0.10f
                val shadowDxPx = previewFontPx * 0.035f
                val shadowDyPx = previewFontPx * 0.065f
                val shadowBlurPx = shadowRadiusPx.coerceAtLeast(1f)

                Box(
                    modifier = Modifier
                        .size(videoDisplayWidth, videoDisplayHeight)
                        .align(Alignment.Center)
                ) {
                    val boxHeightPx = with(density) { videoDisplayHeight.toPx() }
                    val yOffset = with(density) {
                        (boxHeightPx * state.subtitlePositionFraction).toDp()
                    }

                    val displayText = if (state.isUppercase) activeText.uppercase() else activeText
                    val subtitleColor = remember(state.subtitleColorHex) {
                        runCatching { Color(android.graphics.Color.parseColor(state.subtitleColorHex)) }
                            .getOrDefault(Color(0xFF, 0xD4, 0x00))
                    }

                    Text(
                        text = displayText,
                        color = subtitleColor,
                        fontFamily = montserratFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = fontSizeSp,
                        lineHeight = fontSizeSp * 1.15f,
                        textAlign = TextAlign.Center,
                        style = TextStyle(
                            shadow = Shadow(
                                color = Color(0, 0, 0, 128),
                                offset = Offset(shadowDxPx, shadowDyPx),
                                blurRadius = shadowBlurPx
                            ),
                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                        ),
                        modifier = Modifier
                            .widthIn(max = videoDisplayWidth * 0.88f)
                            .align(Alignment.TopCenter)
                            .offset(y = yOffset)
                            .pointerInput(boxHeightPx) {
                                detectVerticalDragGestures { change, dy ->
                                    change.consume()
                                    val cur = PipelineStore.current().subtitlePositionFraction
                                    vm.setSubtitlePosition(cur + dy / boxHeightPx)
                                }
                            }
                    )
                }
            }
        }

        // Action Toolbar
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val isVertical = state.videoHeightPx >= state.videoWidthPx && state.videoHeightPx > 0
            val orientBadge = if (isVertical) "📱 Vertikal" else "🖥️ Horizontal"
            Text(
                "${state.subtitles.size} subtitle • $orientBadge",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )

            // Tombol Terjemahkan
            OutlinedButton(
                onClick = { showTranslateDialog = true },
                enabled = state.subtitles.isNotEmpty() && !state.isTranslating,
                contentPadding = PaddingValues(horizontal = 10.dp)
            ) {
                Icon(Icons.Default.Translate, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Translate", style = MaterialTheme.typography.labelMedium)
            }

            // Tombol Simpan .SRT Langsung
            OutlinedButton(
                onClick = {
                    val baseName = state.videoFile?.name ?: "subtitle_${System.currentTimeMillis()}.mp4"
                    val uri = FileUtils.saveSrtToDownloads(context, state.subtitles, baseName)
                    if (uri != null) {
                        Toast.makeText(context, "File .srt disimpan di folder Downloads!", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(context, "Gagal menyimpan file .srt", Toast.LENGTH_SHORT).show()
                    }
                },
                enabled = state.subtitles.isNotEmpty() && !state.isTranslating,
                contentPadding = PaddingValues(horizontal = 10.dp)
            ) {
                Icon(Icons.Default.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(2.dp))
                Text(".SRT", style = MaterialTheme.typography.labelMedium)
            }

            // Tombol Bagikan .SRT
            IconButton(
                onClick = {
                    val baseName = state.videoFile?.name ?: "subtitle_${System.currentTimeMillis()}.mp4"
                    FileUtils.shareSrtFile(context, state.subtitles, baseName)
                },
                enabled = state.subtitles.isNotEmpty() && !state.isTranslating,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(Icons.Default.Share, contentDescription = "Bagikan .SRT", modifier = Modifier.size(18.dp))
            }

            // Tombol Embed MKV (Softsub Cepat)
            OutlinedButton(
                onClick = onExportMkv,
                enabled = state.subtitles.isNotEmpty() && !state.isTranslating,
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) {
                Text("MKV Softsub", style = MaterialTheme.typography.labelMedium)
            }

            // Tombol Burn Video (MP4 Hardsub)
            Button(
                onClick = onExportMp4,
                enabled = state.subtitles.isNotEmpty() && !state.isTranslating,
                contentPadding = PaddingValues(horizontal = 10.dp)
            ) {
                Text("Burn MP4", style = MaterialTheme.typography.labelMedium)
            }
        }

        // Styling controls: Colors, CAPS toggle, and Font Size
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Color choices
                val colorOptions = listOf(
                    "#FFD400" to Color(0xFF, 0xD4, 0x00),
                    "#FFFFFF" to Color.White,
                    "#00FF66" to Color(0x00, 0xFF, 0x66),
                    "#00E5FF" to Color(0x00, 0xE5, 0xFF)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    colorOptions.forEach { (hex, c) ->
                        val isSelected = state.subtitleColorHex.equals(hex, ignoreCase = true)
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .background(c, CircleShape)
                                .clickable { vm.setSubtitleColor(hex) }
                                .then(
                                    if (isSelected) {
                                        Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                                    } else Modifier
                                )
                        )
                    }
                }

                Spacer(Modifier.width(4.dp))

                // Uppercase Toggle Chip
                FilterChip(
                    selected = state.isUppercase,
                    onClick = { vm.setUppercase(!state.isUppercase) },
                    label = { Text("CAPS", style = MaterialTheme.typography.labelSmall) }
                )

                // Font Size Slider
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f).padding(start = 4.dp)
                ) {
                    Text("Size", style = MaterialTheme.typography.labelSmall)
                    Slider(
                        value = state.subtitleFontSize.toFloat(),
                        onValueChange = { vm.setFontSize(it.toInt()) },
                        valueRange = 16f..64f,
                        modifier = Modifier.weight(1f)
                    )
                    Text("${state.subtitleFontSize}", style = MaterialTheme.typography.labelSmall)
                }
            }

            // Kontrol cepat jumlah kata per subtitle langsung di Editor
            if (state.rawWords.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Kata:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    listOf(1, 2, 3, 4, 5, 7).forEach { count ->
                        FilterChip(
                            selected = state.maxWordsPerSubtitle == count,
                            onClick = {
                                if (state.hasManualSubtitleEdits) {
                                    pendingWordCountConfirm = count
                                } else {
                                    vm.setMaxWordsPerSubtitle(count, applyToCurrent = true)
                                }
                            },
                            enabled = !state.isTranslating,
                            label = {
                                Text(
                                    text = if (count == 3) "3 (Drama)" else "$count",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }
                }
            }
        }

        // List editor kata per kata
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            itemsIndexed(state.subtitles) { idx, sub ->
                SubtitleRow(
                    sub = sub,
                    isActive = idx == activeIndex,
                    canMerge = idx < state.subtitles.lastIndex,
                    onClick = {
                        selectedSubtitleIndex = idx
                        player.seekTo(sub.startMs + 50L)
                    },
                    onTextChange = { vm.updateSubtitle(idx, text = it) },
                    onDelete = {
                        val deleted = vm.deleteSubtitle(idx)
                        if (deleted != null) {
                            scope.launch {
                                val res = snackbarHostState.showSnackbar(
                                    message = "\"${deleted.text}\" dihapus",
                                    actionLabel = "BATAL",
                                    duration = SnackbarDuration.Short
                                )
                                if (res == SnackbarResult.ActionPerformed) {
                                    vm.undoDeleteSubtitle()
                                }
                            }
                        }
                    },
                    onAdd = { vm.addSubtitle(idx) },
                    onMerge = { vm.mergeWithNextSubtitle(idx) },
                    onShiftTime = { delta -> vm.shiftSubtitleTime(idx, delta) }
                )
            }
        }
    }
}

    // Modal Pilihan Bahasa Terjemahan
    if (showTranslateDialog) {
        AlertDialog(
            onDismissRequest = { showTranslateDialog = false },
            title = {
                Text("Terjemahkan Subtitle", style = MaterialTheme.typography.titleLarge)
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Pilih bahasa tujuan (menggunakan Google Translate Web):",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    TranslationService.SUPPORTED_LANGUAGES.forEach { lang ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showTranslateDialog = false
                                    vm.translateSubtitles(
                                        targetLang = lang.code,
                                        onDone = {
                                            Toast.makeText(context, "Berhasil diterjemahkan ke ${lang.name}!", Toast.LENGTH_SHORT).show()
                                        },
                                        onError = { err ->
                                            Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                        }
                                    )
                                },
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(lang.flag, fontSize = 20.sp)
                                Text(lang.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTranslateDialog = false }) {
                    Text("Batal")
                }
            }
        )
    }

    // Dialog Loading saat Proses Translasi Berjalan
    if (state.isTranslating) {
        AlertDialog(
            onDismissRequest = { /* non-cancelable */ },
            title = {
                Text("Menerjemahkan Subtitle...", style = MaterialTheme.typography.titleMedium)
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Menerjemahkan subtitle ${state.translationProgress} dari ${state.translationTotal}...",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LinearProgressIndicator(
                        progress = {
                            if (state.translationTotal > 0)
                                (state.translationProgress.toFloat() / state.translationTotal.toFloat()).coerceIn(0f, 1f)
                            else 0f
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {}
        )
    }

    pendingWordCountConfirm?.let { targetCount ->
        AlertDialog(
            onDismissRequest = { pendingWordCountConfirm = null },
            title = { Text("Ubah ke Maks. $targetCount Kata?") },
            text = {
                Text("Anda sudah mengedit teks/waktu secara manual. Mengubah jumlah kata akan menyusun ulang kartu subtitle dari word-level timestamp.")
            },
            confirmButton = {
                Button(onClick = {
                    vm.setMaxWordsPerSubtitle(targetCount, applyToCurrent = true)
                    pendingWordCountConfirm = null
                }) {
                    Text("Terapkan")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingWordCountConfirm = null }) {
                    Text("Batal")
                }
            }
        )
    }
}

@Composable
private fun SubtitleRow(
    sub: Subtitle,
    isActive: Boolean,
    canMerge: Boolean,
    onClick: () -> Unit,
    onTextChange: (String) -> Unit,
    onDelete: () -> Unit,
    onAdd: () -> Unit,
    onMerge: () -> Unit,
    onShiftTime: (Long) -> Unit
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
            else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.width(76.dp).padding(end = 6.dp)) {
                    TextButton(onClick = onClick, contentPadding = PaddingValues(0.dp)) {
                        Text(
                            formatMs(sub.startMs),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        formatMs(sub.endMs),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = sub.text,
                    onValueChange = onTextChange,
                    modifier = Modifier.weight(1f),
                    singleLine = false,
                    maxLines = 3
                )
                IconButton(onClick = onAdd, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Add, contentDescription = "Add after", modifier = Modifier.size(18.dp))
                }
                if (canMerge) {
                    IconButton(onClick = onMerge, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.AutoMirrored.Filled.CallMerge, contentDescription = "Gabung kata berikutnya", modifier = Modifier.size(18.dp))
                    }
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete", modifier = Modifier.size(18.dp))
                }
            }

            if (isActive) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Geser waktu:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FilledTonalButton(
                        onClick = { onShiftTime(-100L) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("-0.1s", style = MaterialTheme.typography.labelSmall)
                    }
                    FilledTonalButton(
                        onClick = { onShiftTime(100L) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("+0.1s", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    val m = ms / 60_000
    val s = (ms % 60_000) / 1000
    val cs = (ms % 1000) / 10
    return "%d:%02d.%02d".format(m, s, cs)
}
