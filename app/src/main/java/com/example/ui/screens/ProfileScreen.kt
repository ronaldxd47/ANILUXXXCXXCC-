package com.example.ui.screens

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.ReleaseNotificationManager
import com.example.models.ProfileAvatar
import com.example.ui.AnimeViewModel
import com.example.ui.Screen
import com.example.ui.components.AvatarPickerDialog
import com.example.ui.components.ConfirmDestructiveDialog
import com.example.ui.components.EditProfileDialog
import com.example.ui.components.OptionPickerDialog
import com.example.ui.components.ProfileStatCard
import com.example.ui.components.SettingNavRow
import com.example.ui.components.SettingSwitchRow
import com.example.ui.theme.AmberGold
import com.example.ui.theme.SkyAccent

@Composable
fun ProfileScreen(viewModel: AnimeViewModel) {
    val context = LocalContext.current
    val bookmarks by viewModel.bookmarkedAnime.collectAsStateWithLifecycle()
    val history by viewModel.historyAnime.collectAsStateWithLifecycle()
    val userProfile by viewModel.userProfile.collectAsStateWithLifecycle()
    val playbackPrefs by viewModel.playbackPreferences.collectAsStateWithLifecycle()
    val cacheSize by viewModel.cacheSize.collectAsStateWithLifecycle()
    val lastCacheClearResult by viewModel.lastCacheClearResult.collectAsStateWithLifecycle()

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.setNotifyUpdates(true)
            Toast.makeText(context, "Pemberitahuan rilis diaktifkan", Toast.LENGTH_SHORT).show()
        } else {
            viewModel.setNotifyUpdates(false)
            Toast.makeText(context, "Izin notifikasi diperlukan untuk pengingat rilis", Toast.LENGTH_SHORT).show()
        }
    }

    var showEditProfileDialog by remember { mutableStateOf(false) }
    var showAvatarPickerDialog by remember { mutableStateOf(false) }
    var showServerPickerDialog by remember { mutableStateOf(false) }
    var showQualityPickerDialog by remember { mutableStateOf(false) }
    var showSubtitlePickerDialog by remember { mutableStateOf(false) }
    var showGraphicsProfilePickerDialog by remember { mutableStateOf(false) }
    var showClearHistoryDialog by remember { mutableStateOf(false) }
    var showClearFavoritesDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.calculateCacheSize()
    }

    LaunchedEffect(lastCacheClearResult) {
        val result = lastCacheClearResult ?: return@LaunchedEffect
        val message = if (result.failedPaths.isEmpty()) {
            "Cache dibersihkan (${result.clearedLabel}, ${result.deletedFilesCount} file). Tersisa: ${result.remainingLabel}"
        } else {
            "Cache dibersihkan (${result.clearedLabel}), ${result.failedPaths.size} item gagal dihapus. Tersisa: ${result.remainingLabel}"
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        viewModel.consumeCacheClearResult()
    }

    val avatarPresets = remember {
        listOf(
            ProfileAvatar(0, "Crimson", "Kolektor Anime", listOf(Color(0xFFE11D48), Color(0xFF9F1239)), Color(0xFFE11D48)),
            ProfileAvatar(1, "Amber", "Penggemar Donghua", listOf(Color(0xFFF59E0B), Color(0xFFB45309)), Color(0xFFF59E0B)),
            ProfileAvatar(2, "Skyline", "Pencinta Mecha", listOf(Color(0xFF0284C7), Color(0xFF1D4ED8)), Color(0xFF38BDF8)),
            ProfileAvatar(3, "Jade", "Penjelajah Sekai", listOf(Color(0xFF10B981), Color(0xFF047857)), Color(0xFF10B981)),
            ProfileAvatar(4, "Obsidian", "Maraton Sub Indo", listOf(Color(0xFF52525B), Color(0xFF27272A)), Color(0xFFA1A1AA)),
            ProfileAvatar(5, "Gold", "Kultivator Senior", listOf(Color(0xFFD97706), Color(0xFF92400E)), Color(0xFFFBBF24))
        )
    }

    val currentAvatar = avatarPresets.getOrElse(
        userProfile.avatarId.coerceAtLeast(0) % avatarPresets.size
    ) { avatarPresets[0] }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(modifier = Modifier.statusBarsPadding())
        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Profil & Setelan",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "Preferensi pemutar NIMEKO dan koleksi lokal",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(
                onClick = { showEditProfileDialog = true },
                modifier = Modifier
                    .size(48.dp)
                    .testTag("profile_edit_btn")
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = "Edit Profil",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(currentAvatar.gradient))
                        .border(2.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                        .clickable { showAvatarPickerDialog = true }
                        .testTag("profile_avatar_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = "Pilih Avatar",
                        tint = Color.White,
                        modifier = Modifier.size(36.dp)
                    )
                }

                Spacer(modifier = Modifier.width(16.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = userProfile.name,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = userProfile.title,
                        style = MaterialTheme.typography.labelLarge,
                        color = currentAvatar.accentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = userProfile.email,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ProfileStatCard(
                label = "Favorit",
                value = "${bookmarks.size}",
                icon = Icons.Filled.Bookmark,
                accent = MaterialTheme.colorScheme.primary,
                onClick = { viewModel.navigateTo(Screen.Library) },
                modifier = Modifier.weight(1f)
            )
            ProfileStatCard(
                label = "Riwayat",
                value = "${history.size}",
                icon = Icons.Filled.History,
                accent = SkyAccent,
                onClick = { viewModel.navigateTo(Screen.Library) },
                modifier = Modifier.weight(1f)
            )
            ProfileStatCard(
                label = "Resolusi",
                value = playbackPrefs.defaultQuality.substringBefore(" "),
                icon = Icons.Filled.HighQuality,
                accent = AmberGold,
                onClick = { showQualityPickerDialog = true },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = "Grafik & Performa Pemutaran",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(10.dp))

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                SettingNavRow(
                    title = "Profil Grafik & Decoder",
                    subtitle = "Mengatur decoder hardware/software dan buffer network-caching LibVLC",
                    valueText = playbackPrefs.graphicsProfile,
                    valueColor = MaterialTheme.colorScheme.primary,
                    rowTag = "profile_graphics_row",
                    onClick = { showGraphicsProfilePickerDialog = true }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingSwitchRow(
                    title = "Akselerasi Hardware LibVLC",
                    subtitle = "Gunakan decoder hardware perangkat (matikan bila video layar hitam)",
                    checked = playbackPrefs.hardwareAccel,
                    switchTag = "profile_extension_decoder_switch",
                    onCheckedChange = { viewModel.setHardwareAccel(it) }
                )
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        Text(
            text = "Preferensi Pemutaran",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(10.dp))

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                SettingNavRow(
                    title = "Server Utama",
                    subtitle = "Prioritas sumber stream saat membuka episode",
                    valueText = playbackPrefs.preferredServer,
                    valueColor = MaterialTheme.colorScheme.secondary,
                    rowTag = "profile_server_row",
                    onClick = { showServerPickerDialog = true }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingNavRow(
                    title = "Kualitas Bawaan",
                    subtitle = "Target resolusi otomatis untuk pemilihan stream & varian HLS",
                    valueText = playbackPrefs.defaultQuality,
                    valueColor = MaterialTheme.colorScheme.primary,
                    rowTag = "profile_quality_row",
                    onClick = { showQualityPickerDialog = true }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingSwitchRow(
                    title = "Auto-Play Episode Selanjutnya",
                    subtitle = "Otomatis memutar episode berikutnya setelah selesai",
                    checked = playbackPrefs.autoPlayNext,
                    switchTag = "profile_autoplay_switch",
                    onCheckedChange = { viewModel.setAutoPlayNext(it) }
                )
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        Text(
            text = "Tampilan & Jaringan",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(10.dp))

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                SettingNavRow(
                    title = "Gaya Subtitle",
                    subtitle = "Warna & kontras subtitle LibVLC saat memutar video",
                    valueText = playbackPrefs.subtitleStyle,
                    valueColor = AmberGold,
                    rowTag = "profile_subtitle_row",
                    onClick = { showSubtitlePickerDialog = true }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingSwitchRow(
                    title = "Mode Hemat Kuota",
                    subtitle = "Prioritaskan stream 480p dengan buffer network hemat data",
                    checked = playbackPrefs.dataSaver,
                    switchTag = "profile_datasaver_switch",
                    onCheckedChange = { viewModel.setDataSaver(it) }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingSwitchRow(
                    title = "Pemberitahuan Rilis",
                    subtitle = "Periksa berkala rilis episode baru dari daftar favorit via JobScheduler",
                    checked = playbackPrefs.notifyUpdates,
                    switchTag = "profile_notify_switch",
                    onCheckedChange = { enable ->
                        if (enable) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !ReleaseNotificationManager.hasNotificationPermission(context)
                            ) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                viewModel.setNotifyUpdates(true)
                                Toast.makeText(context, "Pemberitahuan rilis diaktifkan", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            viewModel.setNotifyUpdates(false)
                        }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        Text(
            text = "Penyimpanan & Data Lokal",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(10.dp))

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Cache Gambar & Jaringan",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Ukuran tersimpan: $cacheSize",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("profile_cache_size_label")
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                OutlinedButton(
                    onClick = { viewModel.clearAppCache() },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("profile_clear_cache_btn")
                ) {
                    Text("Bersihkan", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = { showClearHistoryDialog = true },
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("profile_clear_history_btn")
            ) {
                Text("Hapus Riwayat", style = MaterialTheme.typography.labelLarge)
            }

            OutlinedButton(
                onClick = { showClearFavoritesDialog = true },
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("profile_clear_favorites_btn")
            ) {
                Text("Hapus Favorit", style = MaterialTheme.typography.labelLarge)
            }
        }

        Spacer(modifier = Modifier.height(28.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "NIMEKO",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("profile_brand_footer")
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Sumber: Samehadaku • Anichin • Donghub",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }

        Spacer(modifier = Modifier.height(36.dp))
    }

    if (showEditProfileDialog) {
        EditProfileDialog(
            userProfile = userProfile,
            onSave = { name, title, email ->
                viewModel.updateProfile(
                    name = name,
                    title = title,
                    email = email,
                    avatarId = userProfile.avatarId
                )
                Toast.makeText(context, "Profil disimpan", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showEditProfileDialog = false }
        )
    }

    if (showAvatarPickerDialog) {
        AvatarPickerDialog(
            avatarPresets = avatarPresets,
            selectedAvatarId = userProfile.avatarId,
            onSelect = { preset ->
                viewModel.updateProfile(
                    name = userProfile.name,
                    title = preset.title,
                    email = userProfile.email,
                    avatarId = preset.id
                )
                showAvatarPickerDialog = false
            },
            onDismiss = { showAvatarPickerDialog = false }
        )
    }

    if (showServerPickerDialog) {
        OptionPickerDialog(
            title = "Pilih Server Utama",
            options = listOf(
                "Auto (Tercepat & Terbaik)",
                "Server 1",
                "Server 2",
                "Server 3",
                "Server 4"
            ),
            selectedOption = playbackPrefs.preferredServer,
            onSelect = {
                viewModel.setPreferredServer(it)
                showServerPickerDialog = false
            },
            onDismiss = { showServerPickerDialog = false }
        )
    }

    if (showQualityPickerDialog) {
        OptionPickerDialog(
            title = "Pilih Kualitas Bawaan",
            options = listOf("Auto", "1080p", "720p", "480p", "360p"),
            selectedOption = playbackPrefs.defaultQuality,
            onSelect = {
                viewModel.setDownloadQuality(it)
                showQualityPickerDialog = false
            },
            onDismiss = { showQualityPickerDialog = false }
        )
    }

    if (showSubtitlePickerDialog) {
        OptionPickerDialog(
            title = "Pilih Gaya Subtitle",
            options = listOf("Kuning Sinematik", "Putih Bersih", "Kontras Tinggi"),
            selectedOption = playbackPrefs.subtitleStyle,
            onSelect = {
                viewModel.setSubtitleStyle(it)
                showSubtitlePickerDialog = false
            },
            onDismiss = { showSubtitlePickerDialog = false }
        )
    }

    if (showGraphicsProfilePickerDialog) {
        OptionPickerDialog(
            title = "Pilih Profil Grafik & Performa",
            options = listOf(
                "Performa Tinggi (Hardware)",
                "Seimbang (Optimized)",
                "Kompatibilitas Penuh (Software)"
            ),
            selectedOption = playbackPrefs.graphicsProfile,
            onSelect = {
                viewModel.setGraphicsProfile(it)
                showGraphicsProfilePickerDialog = false
                Toast.makeText(context, "Profil grafik diperbarui ke $it", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showGraphicsProfilePickerDialog = false }
        )
    }

    if (showClearHistoryDialog) {
        ConfirmDestructiveDialog(
            title = "Hapus Semua Riwayat?",
            message = "Seluruh catatan riwayat menonton akan dihapus permanen dari perangkat ini.",
            onConfirm = {
                viewModel.clearHistoryOnly()
                showClearHistoryDialog = false
                Toast.makeText(context, "Riwayat dibersihkan", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showClearHistoryDialog = false }
        )
    }

    if (showClearFavoritesDialog) {
        ConfirmDestructiveDialog(
            title = "Hapus Semua Favorit?",
            message = "Seluruh daftar anime & donghua tersimpan akan dihapus permanen.",
            onConfirm = {
                viewModel.clearFavoritesOnly()
                showClearFavoritesDialog = false
                Toast.makeText(context, "Daftar favorit dibersihkan", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showClearFavoritesDialog = false }
        )
    }
}
