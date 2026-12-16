package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import com.example.ui.components.AniLabIcons
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.AnimeDetail
import com.example.data.model.AudioType
import com.example.data.model.DetectedQualityOption
import com.example.data.model.EpisodeItem
import com.example.data.model.StreamDownloadOptions
import com.example.data.model.VideoQuality
import com.example.ui.components.AsyncPosterImage
import com.example.ui.theme.AniLabButtonGray
import com.example.ui.theme.AniLabCard
import com.example.ui.theme.AniLabChipInactive
import com.example.ui.theme.AniLabDialog
import com.example.ui.theme.AniLabRed
import com.example.ui.theme.AniLabTextMuted
import com.example.ui.theme.AniLabTextSecondary

/**
 * Matches AniLab bottom_sheet_download.xml + item_select_episode.xml + expandable Advanced Settings
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadEpisodesBottomSheet(
    anime: AnimeDetail,
    downloadedNumbers: Set<Int>,
    initialAudio: AudioType,
    initialQuality: VideoQuality,
    downloadOptions: StreamDownloadOptions,
    onProbeOptions: (episodeNumber: Int, serverId: String) -> Unit,
    onDismiss: () -> Unit,
    onConfirmDownload: (
        episodes: List<EpisodeItem>,
        serverId: String,
        audioType: String,
        subtitleLanguage: String,
        qualityLabel: String,
        targetHeight: Int
    ) -> Unit
) {
    var selectedTab by remember { mutableStateOf(initialAudio) }
    var searchEp by remember { mutableStateOf("") }
    var selectedQualityLabel by remember { mutableStateOf(initialQuality.label) }
    var selectedQualityHeight by remember {
        mutableIntStateOf(
            when (initialQuality) {
                VideoQuality.P1080 -> 1080
                VideoQuality.P720 -> 720
                VideoQuality.P480 -> 480
                VideoQuality.P360 -> 360
                VideoQuality.AUTO -> 0
            }
        )
    }
    var selectedServerId by remember { mutableStateOf(downloadOptions.selectedServerId) }
    var selectedAudioLabel by remember { mutableStateOf(initialAudio.label) }
    var selectedSubtitleLang by remember { mutableStateOf("English") }
    var qualityMenuOpen by remember { mutableStateOf(false) }
    var advancedExpanded by remember { mutableStateOf(false) }

    val hasDubAvailable = remember(anime.dubEpisodes, downloadOptions.servers) {
        anime.dubEpisodes > 0 || downloadOptions.servers.any { it.audioType.equals("Dub", ignoreCase = true) }
    }
    var serverMenuOpen by remember { mutableStateOf(false) }

    val selectedNumbers = remember {
        mutableStateListOf<Int>().apply {
            anime.episodes.firstOrNull { it.number !in downloadedNumbers }?.let { add(it.number) }
        }
    }

    val firstSelectedEp = selectedNumbers.firstOrNull() ?: anime.episodes.firstOrNull()?.number ?: 1
    LaunchedEffect(firstSelectedEp) {
        onProbeOptions(firstSelectedEp, selectedServerId)
    }

    LaunchedEffect(hasDubAvailable) {
        if (!hasDubAvailable && selectedTab == AudioType.DUB) {
            selectedTab = AudioType.SUB
            selectedAudioLabel = AudioType.SUB.label
        }
    }

    val serversForTab = remember(downloadOptions.servers, selectedTab) {
        val byTab = downloadOptions.servers.filter {
            it.audioType.equals(selectedTab.label, ignoreCase = true)
        }
        byTab.ifEmpty { downloadOptions.servers }
    }

    LaunchedEffect(downloadOptions, selectedTab) {
        val matchingPool = serversForTab
        if (matchingPool.isNotEmpty() && matchingPool.none { it.id == selectedServerId }) {
            selectedServerId = matchingPool.first().id
        } else if (selectedServerId.isBlank() && downloadOptions.selectedServerId.isNotBlank()) {
            selectedServerId = downloadOptions.selectedServerId
        }
        if (downloadOptions.qualities.isNotEmpty() &&
            downloadOptions.qualities.none { it.label == selectedQualityLabel }
        ) {
            val firstQ = downloadOptions.qualities.first()
            selectedQualityLabel = firstQ.label
            selectedQualityHeight = firstQ.height
        }
        if (downloadOptions.subtitles.isNotEmpty() &&
            downloadOptions.subtitles.none { it.label.equals(selectedSubtitleLang, ignoreCase = true) }
        ) {
            selectedSubtitleLang = downloadOptions.subtitles
                .firstOrNull { !it.label.equals("Off", ignoreCase = true) }?.label
                ?: downloadOptions.subtitles.first().label
        }
    }

    val filtered = remember(anime.episodes, searchEp) {
        if (searchEp.isBlank()) anime.episodes
        else anime.episodes.filter { it.number.toString().contains(searchEp.trim()) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = AniLabDialog,
        contentColor = Color.White,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 8.dp, bottom = 6.dp)
                    .width(38.dp)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(AniLabButtonGray)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .testTag("download_bottom_sheet"),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Download",
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                ),
                color = Color.White
            )
            Spacer(modifier = Modifier.height(14.dp))

            // Sub / Dub Tabs (Dub hidden/omitted when unavailable)
            Row(modifier = Modifier.fillMaxWidth()) {
                val visibleTabs = if (hasDubAvailable) {
                    listOf(AudioType.SUB, AudioType.DUB)
                } else {
                    listOf(AudioType.SUB)
                }
                visibleTabs.forEach { tab ->
                    val active = selectedTab == tab
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable {
                                selectedTab = tab
                                selectedAudioLabel = tab.label
                                val tabServer = downloadOptions.servers.firstOrNull {
                                    it.audioType.equals(tab.label, ignoreCase = true)
                                }
                                if (tabServer != null && tabServer.id != selectedServerId) {
                                    selectedServerId = tabServer.id
                                    onProbeOptions(firstSelectedEp, tabServer.id)
                                }
                            },
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = tab.label,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (active) AniLabRed else AniLabTextSecondary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(if (active) 3.dp else 1.dp)
                                .background(if (active) AniLabRed else AniLabButtonGray)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Search episode + Quality spinner
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(100.dp))
                        .background(AniLabCard)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (searchEp.isEmpty()) {
                            Text("Search episode", fontSize = 13.sp, color = AniLabTextMuted)
                        }
                        BasicTextField(
                            value = searchEp,
                            onValueChange = { searchEp = it },
                            singleLine = true,
                            cursorBrush = SolidColor(AniLabRed),
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = Color.White,
                                fontSize = 13.sp
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Image(
                        painter = painterResource(id = R.drawable.ic_search),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        colorFilter = ColorFilter.tint(AniLabTextMuted)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                val qualityList = remember(downloadOptions.qualities) {
                    downloadOptions.qualities.ifEmpty {
                        listOf(
                            DetectedQualityOption("1080P", 1080),
                            DetectedQualityOption("720P", 720),
                            DetectedQualityOption("480P", 480),
                            DetectedQualityOption("360P", 360),
                            DetectedQualityOption("AUTO", 0)
                        )
                    }
                }

                Box {
                    Row(
                        modifier = Modifier
                            .height(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(AniLabCard)
                            .clickable { qualityMenuOpen = true }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = selectedQualityLabel,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Icon(
                            imageVector = AniLabIcons.ArrowDropDown,
                            contentDescription = "Quality",
                            tint = Color.White
                        )
                    }
                    DropdownMenu(
                        expanded = qualityMenuOpen,
                        onDismissRequest = { qualityMenuOpen = false },
                        containerColor = AniLabCard
                    ) {
                        qualityList.forEach { q ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        q.label,
                                        color = if (q.label == selectedQualityLabel) AniLabRed else Color.White,
                                        fontWeight = FontWeight.Bold
                                    )
                                },
                                onClick = {
                                    selectedQualityLabel = q.label
                                    selectedQualityHeight = q.height
                                    qualityMenuOpen = false
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Prominent Server Selector Bar (always visible directly in Download sheet)
            val activeServerObj = remember(serversForTab, selectedServerId) {
                serversForTab.firstOrNull { it.id == selectedServerId } ?: serversForTab.firstOrNull()
            }
            if (serversForTab.isNotEmpty() || downloadOptions.isProbing) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(AniLabCard)
                            .clickable(enabled = serversForTab.isNotEmpty()) { serverMenuOpen = true }
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                            .testTag("download_server_selector"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Download Server",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AniLabTextSecondary
                            )
                            Text(
                                text = when {
                                    activeServerObj != null ->
                                        "${activeServerObj.name} (${activeServerObj.audioType} • ${activeServerObj.quality})"
                                    downloadOptions.isProbing -> "Detecting available servers..."
                                    else -> "Auto (Best Server)"
                                },
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = AniLabIcons.ArrowDropDown,
                            contentDescription = "Choose server",
                            tint = Color.White
                        )
                    }
                    DropdownMenu(
                        expanded = serverMenuOpen,
                        onDismissRequest = { serverMenuOpen = false },
                        containerColor = AniLabCard
                    ) {
                        serversForTab.forEach { srv ->
                            val isActive = srv.id == selectedServerId
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "${srv.name} (${srv.audioType} • ${srv.quality})",
                                        color = if (isActive) AniLabRed else Color.White,
                                        fontWeight = FontWeight.Bold
                                    )
                                },
                                onClick = {
                                    selectedServerId = srv.id
                                    serverMenuOpen = false
                                    onProbeOptions(firstSelectedEp, srv.id)
                                },
                                modifier = Modifier.testTag("download_server_opt_${srv.id}")
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            // Expandable Advanced Settings header with Arrow icon
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(AniLabCard)
                    .clickable { advancedExpanded = !advancedExpanded }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("download_advanced_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Advanced Settings",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = if (downloadOptions.isProbing) {
                            "Detecting stream formats & resolutions..."
                        } else {
                            "Audio: $selectedAudioLabel • Sub: $selectedSubtitleLang • $selectedQualityLabel"
                        },
                        fontSize = 11.sp,
                        color = AniLabTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = if (advancedExpanded) AniLabIcons.KeyboardArrowUp else AniLabIcons.KeyboardArrowDown,
                    contentDescription = "Toggle advanced download settings",
                    tint = Color.White
                )
            }

            if (advancedExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(AniLabCard)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val servers = downloadOptions.servers
                    if (servers.isNotEmpty()) {
                        Text("Server", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = AniLabTextSecondary)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(servers.size) { idx ->
                                val srv = servers[idx]
                                val active = srv.id == selectedServerId
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(100.dp))
                                        .background(if (active) AniLabRed else AniLabChipInactive)
                                        .clickable {
                                            selectedServerId = srv.id
                                            onProbeOptions(firstSelectedEp, srv.id)
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = "${srv.name} (${srv.audioType})",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }

                    val audioOptions = downloadOptions.audioOptions
                    if (audioOptions.isNotEmpty()) {
                        Text("Audio Track", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = AniLabTextSecondary)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(audioOptions.size) { idx ->
                                val opt = audioOptions[idx]
                                val active = selectedAudioLabel.equals(opt.label, ignoreCase = true)
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(100.dp))
                                        .background(if (active) AniLabRed else AniLabChipInactive)
                                        .clickable {
                                            selectedAudioLabel = opt.label
                                            selectedTab = if (opt.audioType.equals("Dub", ignoreCase = true)) {
                                                AudioType.DUB
                                            } else {
                                                AudioType.SUB
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = opt.label,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }

                    val subs = downloadOptions.subtitles
                    if (subs.isNotEmpty()) {
                        Text("Subtitle Language", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = AniLabTextSecondary)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(subs.size) { idx ->
                                val sub = subs[idx]
                                val active = selectedSubtitleLang.equals(sub.label, ignoreCase = true)
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(100.dp))
                                        .background(if (active) AniLabRed else AniLabChipInactive)
                                        .clickable { selectedSubtitleLang = sub.label }
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = sub.label,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 150x113dp selectable episode cards (item_select_episode.xml)
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                itemsIndexed(filtered, key = { index, ep -> "dl_ep_${ep.number}_$index" }) { _, ep ->
                    val isSelected = ep.number in selectedNumbers
                    val alreadyDownloaded = ep.number in downloadedNumbers
                    Box(
                        modifier = Modifier
                            .width(150.dp)
                            .height(113.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(AniLabCard)
                            .then(
                                if (isSelected) Modifier.border(2.dp, AniLabRed, RoundedCornerShape(12.dp))
                                else Modifier
                            )
                            .clickable {
                                if (isSelected) selectedNumbers.remove(ep.number)
                                else selectedNumbers.add(ep.number)
                            }
                            .testTag("download_select_ep_${ep.number}")
                    ) {
                        AsyncPosterImage(
                            posterKeyOrUrl = anime.bannerKey,
                            contentDescription = "Episode ${ep.number}",
                            targetWidthPx = 360,
                            targetHeightPx = 270,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, Color(0xCC121318))
                                    )
                                )
                        )
                        if (isSelected) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color(0x55121318)),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.ic_tick_red),
                                    contentDescription = "Selected",
                                    modifier = Modifier.size(38.dp)
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Ep ${ep.number}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            if (alreadyDownloaded) {
                                Text(
                                    text = "Saved",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AniLabRed
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = AniLabButtonGray, thickness = 1.dp)
            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = onDismiss,
                    colors = ButtonDefaults.buttonColors(containerColor = AniLabButtonGray, contentColor = Color.White),
                    shape = RoundedCornerShape(100.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                ) {
                    Text("Cancel", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = {
                        val picked = anime.episodes.filter { it.number in selectedNumbers }
                        if (picked.isNotEmpty()) {
                            val effectiveAudio = if (selectedTab == AudioType.DUB) "Dub" else selectedAudioLabel
                            onConfirmDownload(
                                picked,
                                selectedServerId,
                                effectiveAudio,
                                selectedSubtitleLang,
                                selectedQualityLabel,
                                selectedQualityHeight
                            )
                        }
                        onDismiss()
                    },
                    enabled = selectedNumbers.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = AniLabRed, contentColor = Color.White),
                    shape = RoundedCornerShape(100.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("download_confirm_button")
                ) {
                    Text("Download", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(modifier = Modifier.height(22.dp))
        }
    }
}

/**
 * Matches AniLab bottom_sheet_rating.xml
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RatingBottomSheet(
    anime: AnimeDetail,
    onDismiss: () -> Unit,
    onSubmitRating: (Int) -> Unit
) {
    var userStars by remember { mutableIntStateOf(5) }
    val outOfFive = (anime.rating / 2.0).coerceIn(1.0, 5.0)
    val bars = listOf(5 to 0.72f, 4 to 0.18f, 3 to 0.06f, 2 to 0.03f, 1 to 0.01f)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = AniLabDialog,
        contentColor = Color.White,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 8.dp, bottom = 6.dp)
                    .width(38.dp)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(AniLabButtonGray)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .testTag("rating_bottom_sheet"),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Give Rating",
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                ),
                color = Color.White
            )
            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = AniLabButtonGray, thickness = 1.dp)
            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(0.42f),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = "%.1f".format(outOfFive),
                            fontSize = 42.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = "/5",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = AniLabTextSecondary,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        repeat(5) { idx ->
                            Icon(
                                imageVector = Icons.Rounded.Star,
                                contentDescription = null,
                                tint = if (idx < outOfFive.toInt()) AniLabRed else AniLabButtonGray,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "(${anime.totalEpisodes * 84 + 312} votes)",
                        fontSize = 11.sp,
                        color = AniLabTextSecondary
                    )
                }

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(92.dp)
                        .background(AniLabButtonGray)
                )

                Column(
                    modifier = Modifier
                        .weight(0.58f)
                        .padding(start = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    bars.forEach { (star, pct) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "$star",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                modifier = Modifier.width(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            LinearProgressIndicator(
                                progress = { pct },
                                color = AniLabRed,
                                trackColor = AniLabButtonGray,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = AniLabButtonGray, thickness = 1.dp)
            Spacer(modifier = Modifier.height(14.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                (1..5).forEach { star ->
                    IconButton(
                        onClick = { userStars = star },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            imageVector = if (star <= userStars) Icons.Rounded.Star else AniLabIcons.StarBorder,
                            contentDescription = "Rate $star stars",
                            tint = AniLabRed,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = onDismiss,
                    colors = ButtonDefaults.buttonColors(containerColor = AniLabButtonGray, contentColor = Color.White),
                    shape = RoundedCornerShape(100.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                ) {
                    Text("Cancel", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = {
                        onSubmitRating(userStars)
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AniLabRed, contentColor = Color.White),
                    shape = RoundedCornerShape(100.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("rating_submit_button")
                ) {
                    Text("Submit", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(modifier = Modifier.height(22.dp))
        }
    }
}

/**
 * Matches AniLab dialog_full_detail.xml
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullDetailBottomSheet(
    title: String,
    synopsis: String,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = AniLabDialog,
        contentColor = Color.White,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 8.dp, bottom = 6.dp)
                    .width(38.dp)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(AniLabButtonGray)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = Color.White
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = synopsis,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 13.sp,
                    lineHeight = 20.sp
                ),
                color = Color.White
            )
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
