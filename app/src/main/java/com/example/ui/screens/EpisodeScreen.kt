package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.AnimeSource
import com.example.ui.AnimeViewModel
import com.example.ui.VlcVideoPlayer
import com.example.ui.UiState
import com.example.ui.components.ErrorStateView
import com.example.ui.components.MetaTagChip
import com.example.utils.FormatUtils

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EpisodeScreen(viewModel: AnimeViewModel) {
    val episodeDetailState by viewModel.episodeDetail.collectAsStateWithLifecycle()
    val episodeChapters by viewModel.episodeChapters.collectAsStateWithLifecycle()
    val animeDetailState by viewModel.animeDetail.collectAsStateWithLifecycle()
    val selectedEpisodeUrl by viewModel.selectedEpisodeUrl.collectAsStateWithLifecycle()
    val playbackPrefs by viewModel.playbackPreferences.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val activeEpisodeUrl = selectedEpisodeUrl.orEmpty()
    val source = remember(activeEpisodeUrl) { AnimeSource.fromUrl(activeEpisodeUrl) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
    ) {
        when (val state = episodeDetailState) {
            is UiState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Memuat server streaming...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            is UiState.Success -> {
                val detail = state.data
                val normalizedEmbeds = remember(detail.streamEmbeds) {
                    FormatUtils.normalizeServerEmbeds(detail.streamEmbeds)
                }
                val initialEmbed = remember(normalizedEmbeds, playbackPrefs.preferredServer) {
                    val pref = playbackPrefs.preferredServer.trim()
                    if (!pref.startsWith("Auto", ignoreCase = true) && pref.isNotBlank()) {
                        normalizedEmbeds.find { it.serverName.equals(pref, ignoreCase = true) }
                            ?: normalizedEmbeds.firstOrNull()
                    } else {
                        normalizedEmbeds.firstOrNull()
                    }
                }

                var activeEmbedServer by remember(activeEpisodeUrl, initialEmbed) {
                    mutableStateOf(initialEmbed?.serverName.orEmpty())
                }
                var activeIframeUrl by remember(activeEpisodeUrl, initialEmbed) {
                    mutableStateOf(initialEmbed?.iframeUrl.orEmpty())
                }
                var manualServerSelectionTick by remember(activeEpisodeUrl) { mutableLongStateOf(0L) }
                var autoFastestTriggerTick by remember(activeEpisodeUrl) { mutableLongStateOf(0L) }
                var showUnifiedDownloadDialog by remember(activeEpisodeUrl) { mutableStateOf(false) }

                val animeDetail = (animeDetailState as? UiState.Success)?.data
                val episodesList = animeDetail?.episodes ?: emptyList()
                val currentEpisodeIndex = remember(episodesList, activeEpisodeUrl, detail.title) {
                    episodesList.indexOfFirst {
                        it.link == activeEpisodeUrl || detail.title.contains(it.title, ignoreCase = true)
                    }.coerceAtLeast(0)
                }

                // Tentukan indeks episode sebelumnya & berikutnya secara cerdas (terlepas urutan ASC/DESC di situs sumber)
                val isNewestFirst = remember(episodesList) {
                    if (episodesList.size <= 1) false
                    else {
                        val firstNum = Regex("""(\d+)""").find(episodesList.first().title)?.groupValues?.get(1)?.toIntOrNull()
                        val lastNum = Regex("""(\d+)""").find(episodesList.last().title)?.groupValues?.get(1)?.toIntOrNull()
                        firstNum != null && lastNum != null && firstNum > lastNum
                    }
                }
                val prevEpisodeIndex = remember(episodesList, currentEpisodeIndex, isNewestFirst) {
                    if (episodesList.size <= 1) null
                    else {
                        val candidate = if (isNewestFirst) currentEpisodeIndex + 1 else currentEpisodeIndex - 1
                        candidate.takeIf { it in episodesList.indices }
                    }
                }
                val nextEpisodeIndex = remember(episodesList, currentEpisodeIndex, isNewestFirst) {
                    if (episodesList.size <= 1) null
                    else {
                        val candidate = if (isNewestFirst) currentEpisodeIndex - 1 else currentEpisodeIndex + 1
                        candidate.takeIf { it in episodesList.indices }
                    }
                }
                val nextEpisodeItem = nextEpisodeIndex?.let { episodesList.getOrNull(it) }

                val savedResumePos = remember(activeEpisodeUrl) {
                    viewModel.getPlaybackPosition(activeEpisodeUrl)
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                ) {
                    // Minimal Top Theater Header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { viewModel.goBack() },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("episode_back_btn")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Kembali",
                                tint = MaterialTheme.colorScheme.onBackground
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = animeDetail?.title ?: source.displayName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = FormatUtils.formatEpisodeTitle(detail.title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        MetaTagChip(text = source.displayName)
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    // Video Player Stage
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .background(Color.Black)
                            .clipToBounds(),
                        contentAlignment = Alignment.Center
                    ) {
                        key(activeEpisodeUrl) {
                            VlcVideoPlayer(
                                title = detail.title,
                                streamUrl = activeIframeUrl,
                                streamEmbeds = normalizedEmbeds,
                                currentEpisodeIndex = currentEpisodeIndex,
                                totalEpisodes = episodesList.size,
                                hasPrevEpisode = prevEpisodeIndex != null,
                                hasNextEpisode = nextEpisodeIndex != null,
                                nextEpisodeTitle = nextEpisodeItem?.let { FormatUtils.formatEpisodeShort(it.title) },
                                onPrevEpisode = {
                                    prevEpisodeIndex?.let { idx ->
                                        episodesList.getOrNull(idx)?.let { viewModel.selectEpisode(it.link) }
                                    }
                                },
                                onNextEpisode = {
                                    nextEpisodeItem?.let { viewModel.selectEpisode(it.link) }
                                },
                                onEpisodeChange = { index ->
                                    episodesList.getOrNull(index)?.let { viewModel.selectEpisode(it.link) }
                                },
                                onBack = { viewModel.goBack() },
                                initialPositionMs = savedResumePos,
                                hardwareAccel = playbackPrefs.hardwareAccel,
                                dataSaver = playbackPrefs.dataSaver,
                                autoPlayNext = playbackPrefs.autoPlayNext,
                                subtitleStyle = playbackPrefs.subtitleStyle,
                                preferredQuality = playbackPrefs.defaultQuality,
                                graphicsProfile = playbackPrefs.graphicsProfile,
                                sourcePageUrl = activeEpisodeUrl,
                                chapters = episodeChapters,
                                preferredServer = playbackPrefs.preferredServer,
                                manualServerSelectionTick = manualServerSelectionTick,
                                autoFastestTriggerTick = autoFastestTriggerTick,
                                onActiveServerChanged = { serverName, iframeUrl ->
                                    if (serverName.isNotBlank()) activeEmbedServer = serverName
                                    if (iframeUrl.isNotBlank()) activeIframeUrl = iframeUrl
                                },
                                onSaveProgress = { posMs, durMs ->
                                    viewModel.saveEpisodeProgress(activeEpisodeUrl, detail.title, posMs, durMs)
                                },
                                onPlaybackEnded = {
                                    nextEpisodeItem?.let { nextEp ->
                                        Toast.makeText(
                                            context,
                                            "Melanjutkan ke ${FormatUtils.formatEpisodeShort(nextEp.title)}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        viewModel.selectEpisode(nextEp.link)
                                    }
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(20.dp))

                    // Server Switcher (Server 1, Server 2, ... + Auto Tercepat)
                    Column(modifier = Modifier.padding(horizontal = 20.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Pilih Server Putar",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            if (normalizedEmbeds.size > 1) {
                                OutlinedButton(
                                    onClick = { autoFastestTriggerTick++ },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("episode_auto_fastest_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Bolt,
                                        contentDescription = "Auto Tercepat",
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Auto Tercepat",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            normalizedEmbeds.forEachIndexed { idx, server ->
                                val isSelected = activeEmbedServer == server.serverName ||
                                    (activeEmbedServer.isBlank() && activeIframeUrl == server.iframeUrl)
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(
                                            if (isSelected) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.surfaceContainer
                                        )
                                        .border(
                                            1.dp,
                                            if (isSelected) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.outline,
                                            RoundedCornerShape(10.dp)
                                        )
                                        .clickable {
                                            activeEmbedServer = server.serverName
                                            activeIframeUrl = server.iframeUrl
                                            manualServerSelectionTick++
                                        }
                                        .padding(horizontal = 14.dp, vertical = 10.dp)
                                        .testTag("episode_server_$idx"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = server.serverName,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (isSelected) Color.White else MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }

                    // Episode Switcher Strip
                    if (episodesList.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(24.dp))
                        Text(
                            text = "Daftar Episode",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(horizontal = 20.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 20.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            itemsIndexed(episodesList, key = { idx, it -> "${idx}_${it.link}" }) { idx, epItem ->
                                val isCurrentEp = epItem.link == activeEpisodeUrl || detail.title.contains(epItem.title, ignoreCase = true)
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(
                                            if (isCurrentEp) MaterialTheme.colorScheme.primaryContainer
                                            else MaterialTheme.colorScheme.surfaceContainer
                                        )
                                        .border(
                                            1.dp,
                                            if (isCurrentEp) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.outline,
                                            RoundedCornerShape(10.dp)
                                        )
                                        .clickable {
                                            if (!isCurrentEp) viewModel.selectEpisode(epItem.link)
                                        }
                                        .padding(horizontal = 16.dp, vertical = 12.dp)
                                        .testTag("episode_item_$idx"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = FormatUtils.formatEpisodeShort(epItem.title),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (isCurrentEp) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(28.dp))

                    // Unified Download Action Card
                    UnifiedDownloadSection(
                        sourceDisplayName = source.displayName,
                        downloads = detail.downloads,
                        onOpenDownloadDialog = { showUnifiedDownloadDialog = true }
                    )

                    Spacer(modifier = Modifier.height(40.dp))
                }

                if (showUnifiedDownloadDialog && detail.downloads.isNotEmpty()) {
                    UnifiedDownloadDialog(
                        downloads = detail.downloads,
                        preferredQuality = playbackPrefs.defaultQuality,
                        onDismiss = { showUnifiedDownloadDialog = false }
                    )
                }
            }

            is UiState.Error -> {
                ErrorStateView(
                    message = state.message,
                    onRetry = { viewModel.retryEpisodeDetail() },
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            else -> {}
        }
    }
}

@Composable
internal fun UnifiedDownloadSection(
    sourceDisplayName: String,
    downloads: List<com.example.data.DownloadGroup>,
    onOpenDownloadDialog: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.padding(horizontal = 20.dp)) {
        Text(
            text = "Unduh Episode • $sourceDisplayName",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(10.dp))

        if (downloads.isEmpty()) {
            Text(
                text = "Tautan unduh tidak tersedia untuk episode ini.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val availableResText = remember(downloads) {
                downloads.joinToString(", ") { it.resolution }
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Tersedia ${downloads.size} pilihan resolusi",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = availableResText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onOpenDownloadDialog,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("episode_download_unified_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = "Download Video",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Download Video", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedDownloadDialog(
    downloads: List<com.example.data.DownloadGroup>,
    preferredQuality: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val defaultResIndex = remember(downloads, preferredQuality) {
        val pref = preferredQuality.trim()
        val idx = if (pref.isNotBlank() && !pref.equals("Auto", ignoreCase = true)) {
            downloads.indexOfFirst { it.resolution.contains(pref, ignoreCase = true) }
        } else -1
        if (idx >= 0) idx else 0
    }
    var selectedResIndex by remember(downloads) { mutableIntStateOf(defaultResIndex) }
    val safeResIndex = selectedResIndex.coerceIn(0, downloads.lastIndex)
    val selectedGroup = downloads[safeResIndex]

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.testTag("episode_download_dialog"),
        title = {
            Text(
                text = "Mau resolusi berapa?",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Pilih Resolusi",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    downloads.forEachIndexed { rIdx, group ->
                        val isChosen = rIdx == safeResIndex
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isChosen) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.surfaceContainer
                                )
                                .border(
                                    1.dp,
                                    if (isChosen) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outline,
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable { selectedResIndex = rIdx }
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .testTag("download_res_option_$rIdx"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = group.resolution,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isChosen) Color.White else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Text(
                    text = "Pilih Server Unduh (${selectedGroup.resolution} • ${selectedGroup.format})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (selectedGroup.links.isEmpty()) {
                    Text(
                        text = "Belum ada tautan mirror untuk resolusi ini.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    selectedGroup.links.forEachIndexed { mIdx, linkItem ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = linkItem.host,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    IconButton(
                                        onClick = {
                                            try {
                                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                clipboard.setPrimaryClip(ClipData.newPlainText("Download Link", linkItem.url))
                                                Toast.makeText(
                                                    context,
                                                    "Tautan ${linkItem.host} (${selectedGroup.resolution}) disalin",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            } catch (_: Exception) {
                                            }
                                        },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("download_mirror_copy_$mIdx")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.ContentCopy,
                                            contentDescription = "Salin tautan ${linkItem.host}",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            val url = linkItem.url.trim()
                                            if (url.startsWith("https://", ignoreCase = true) ||
                                                url.startsWith("http://", ignoreCase = true)
                                            ) {
                                                runCatching {
                                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                                    context.startActivity(intent)
                                                    onDismiss()
                                                }.onFailure {
                                                    Toast.makeText(context, "Tidak ada browser untuk membuka tautan", Toast.LENGTH_SHORT).show()
                                                }
                                            } else {
                                                Toast.makeText(context, "Tautan unduh tidak valid", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 48.dp)
                                            .testTag("download_mirror_open_$mIdx")
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                            contentDescription = "Buka tautan ${linkItem.host}",
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Unduh", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minHeight = 48.dp)
            ) {
                Text("Tutup")
            }
        }
    )
}
