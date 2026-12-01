package com.example.iomus

import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage

@Composable
fun IOMusVinylIcon(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val center = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height / 2f)
        val radius = size.minDimension / 2f
        drawCircle(Color(0xFF10141B), radius, center)
        drawCircle(Color(0xFF333A46), radius * .82f, center, style = androidx.compose.ui.graphics.drawscope.Stroke(width = radius * .055f))
        drawCircle(Color(0xFF252B35), radius * .63f, center, style = androidx.compose.ui.graphics.drawscope.Stroke(width = radius * .045f))
        drawCircle(Color(0xFF3E4652), radius * .43f, center, style = androidx.compose.ui.graphics.drawscope.Stroke(width = radius * .04f))
        drawCircle(Color(0xFF45C9E8), radius * .22f, center)
        drawCircle(Color(0xFF17202B), radius * .075f, center)
    }
}

@Composable
fun IOMusVinylButton(
    modifier: Modifier = Modifier,
    diameter: androidx.compose.ui.unit.Dp = 38.dp,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier.size(diameter).clickable(onClick = onClick),
        shape = CircleShape,
        color = Color.Black.copy(alpha = .36f),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = .28f)),
        shadowElevation = 3.dp
    ) {
        Box(contentAlignment = Alignment.Center) {
            IOMusVinylIcon(Modifier.size(diameter * .78f))
        }
    }
}

@Composable
fun IOMusMiniPanel(
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
    onOpenSearch: () -> Unit
) {
    val context = LocalContext.current
    val state by IOMusRuntime.state.collectAsState()
    LaunchedEffect(Unit) {
        IOMusRuntime.initialize(context)
    }
    Surface(
        modifier = modifier.widthIn(min = 245.dp, max = 292.dp).heightIn(max = 390.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = .96f),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .55f)),
        shadowElevation = 18.dp
    ) {
        Column(
            Modifier.padding(12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IOMusVinylIcon(Modifier.size(25.dp))
                Text("iOMus", Modifier.weight(1f).padding(start = 8.dp), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                IconButton(onClick = onClose, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Tutup", modifier = Modifier.size(18.dp))
                }
            }
            Text(
                state.currentTrack?.title ?: "Belum ada musik dipilih",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                state.currentTrack?.artist?.ifBlank { "YouTube Music" } ?: "Cari lagu untuk mulai memutar",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (state.durationMs > 0L) {
                Slider(
                    value = (state.currentPositionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f),
                    onValueChange = { IOMusRuntime.seekTo((it * state.durationMs).toLong()) }
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { IOMusRuntime.previous() }) { Icon(Icons.Default.SkipPrevious, "Sebelumnya") }
                IconButton(onClick = {
                    if (state.currentTrack != null) {
                        IOMusRuntime.togglePlayPause()
                    } else {
                        val readyPlaylist = state.playlists.firstOrNull { it.tracks.isNotEmpty() }
                        if (readyPlaylist != null) {
                            IOMusRuntime.playPlaylist(readyPlaylist.id)
                        } else {
                            Toast.makeText(context, "Playlist belum diatur", Toast.LENGTH_SHORT).show()
                            onOpenSearch()
                        }
                    }
                }) {
                    Icon(
                        if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (state.isPlaying) "Jeda musik" else "Putar musik",
                        modifier = Modifier.size(28.dp)
                    )
                }
                IconButton(onClick = { IOMusRuntime.next() }) { Icon(Icons.Default.SkipNext, "Berikutnya") }
                IconButton(onClick = { IOMusRuntime.toggleShuffle() }) { Icon(Icons.Default.Shuffle, "Acak") }
                IconButton(onClick = { IOMusRuntime.toggleRepeat() }) { Icon(Icons.Default.Repeat, "Ulangi") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Antrean berikutnya", Modifier.weight(1f), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = onOpenSearch) { Text("Cari", fontSize = 10.sp) }
            }
            val upcoming = state.queue.drop((state.queueIndex + 1).coerceAtLeast(0)).take(4)
            if (upcoming.isEmpty()) {
                Text("Belum ada lagu di antrean.", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                upcoming.forEach { track ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
                            .clickable { IOMusRuntime.playTrack(track) }.padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AsyncImage(track.thumbnailUrl, null, Modifier.size(34.dp).clip(RoundedCornerShape(6.dp)))
                        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                            Text(track.title, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(track.artist, fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
            Text("Playlist saya", fontSize = 11.sp, fontWeight = FontWeight.Bold)
            if (state.playlists.isEmpty()) {
                Text("Belum ada playlist. Buka pencarian untuk membuat playlist pertama.", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                state.playlists.take(4).forEach { playlist ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
                            .clickable { IOMusRuntime.playPlaylist(playlist.id) }
                            .padding(horizontal = 7.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.MusicNote, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(playlist.name, Modifier.weight(1f).padding(start = 7.dp), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${playlist.tracks.size}", fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (state.error != null) Text(state.error!!, color = MaterialTheme.colorScheme.error, fontSize = 10.sp)
            Button(onClick = onOpenSearch, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Search, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Buka iOMus / Pencarian")
            }
        }
    }
}

@Composable
fun IOMusDualVolumePanel(
    videoVolume: Float,
    musicVolume: Float,
    systemVolume: Float,
    onVideoVolumeChange: (Float) -> Unit,
    onMusicVolumeChange: (Float) -> Unit,
    onSystemVolumeChange: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val accent = Color(0xFF8ADCF2)
    Surface(
        modifier = Modifier.width(if (expanded) 190.dp else 76.dp)
            .animateContentSize(),
        shape = RoundedCornerShape(22.dp),
        color = Color(0xE91A1D24),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = .16f)),
        shadowElevation = 20.dp
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(22.dp)) {
                    Icon(Icons.Default.Close, "Tutup panel volume", tint = Color.White.copy(alpha = .72f), modifier = Modifier.size(14.dp))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                VolumeVerticalControl(
                    value = systemVolume,
                    icon = { Icon(Icons.Default.VolumeUp, "Volume sistem", tint = Color.White.copy(alpha = .9f), modifier = Modifier.size(17.dp)) },
                    accent = accent,
                    onValueChange = onSystemVolumeChange
                )
                if (expanded) {
                    VolumeVerticalControl(
                        value = musicVolume,
                        icon = { Icon(Icons.Default.MusicNote, "Volume iOMus", tint = Color.White.copy(alpha = .9f), modifier = Modifier.size(17.dp)) },
                        accent = accent,
                        onValueChange = onMusicVolumeChange
                    )
                    VolumeVerticalControl(
                        value = videoVolume,
                        icon = { Icon(Icons.Default.VideoLibrary, "Volume video", tint = Color.White.copy(alpha = .9f), modifier = Modifier.size(17.dp)) },
                        accent = accent,
                        onValueChange = onVideoVolumeChange
                    )
                }
            }
            IconButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    if (expanded) "Sembunyikan volume iOMus dan video" else "Tampilkan volume iOMus dan video",
                    tint = Color.White.copy(alpha = .88f),
                    modifier = Modifier.size(21.dp)
                )
            }
        }
    }
}

@Composable
private fun VolumeVerticalControl(
    value: Float,
    icon: @Composable () -> Unit,
    accent: Color,
    onValueChange: (Float) -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { icon() }
        val updateVolume: (Float, Float) -> Unit = { y, height ->
        onValueChange((1f - (y / height.coerceAtLeast(1f))).coerceIn(0f, 1f))
    }
    Canvas(
            modifier = Modifier
                .width(34.dp)
                .height(116.dp)
                .pointerInput(onValueChange) {
                    detectTapGestures { updateVolume(it.y, size.height.toFloat()) }
                }
                .pointerInput(onValueChange) {
                    detectDragGestures(
                        onDragStart = { updateVolume(it.y, size.height.toFloat()) },
                        onDrag = { change, _ ->
                            updateVolume(change.position.y, size.height.toFloat())
                            change.consume()
                        }
                    )
                }
        ) {
            val x = size.width / 2f
            val top = 5.dp.toPx()
            val bottom = size.height - 5.dp.toPx()
            val fraction = value.coerceIn(0f, 1f)
            val knobY = bottom - ((bottom - top) * fraction)
            drawLine(
                color = Color.White.copy(alpha = .22f),
                start = androidx.compose.ui.geometry.Offset(x, top),
                end = androidx.compose.ui.geometry.Offset(x, bottom),
                strokeWidth = 2.dp.toPx(),
                cap = androidx.compose.ui.graphics.StrokeCap.Round
            )
            drawLine(
                color = accent,
                start = androidx.compose.ui.geometry.Offset(x, knobY),
                end = androidx.compose.ui.geometry.Offset(x, bottom),
                strokeWidth = 2.5.dp.toPx(),
                cap = androidx.compose.ui.graphics.StrokeCap.Round
            )
            drawCircle(
                color = Color.White,
                radius = 4.dp.toPx(),
                center = androidx.compose.ui.geometry.Offset(x, knobY)
            )
            drawCircle(
                color = accent.copy(alpha = .22f),
                radius = 7.dp.toPx(),
                center = androidx.compose.ui.geometry.Offset(x, knobY)
            )
        }
    }
}

@Composable
fun IOMusScreen(
    onClose: () -> Unit,
    initialOpenSearch: Boolean = false
) {
    val context = LocalContext.current
    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) { IOMusRuntime.initialize(context) }
    val state by IOMusRuntime.state.collectAsState()
    val focusRequester = remember { FocusRequester() }
    var showCreatePlaylist by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }
    var pendingTrack by remember { mutableStateOf<IOMusTrack?>(null) }
    var showChoosePlaylist by remember { mutableStateOf(false) }
    var selectedPlaylistTrack by remember { mutableStateOf<IOMusTrack?>(null) }

    LaunchedEffect(initialOpenSearch) {
        if (initialOpenSearch) runCatching { focusRequester.requestFocus() }
    }

    fun requestAddTrack(track: IOMusTrack) {
        if (state.playlists.isEmpty()) {
            pendingTrack = track
            newPlaylistName = ""
            showCreatePlaylist = true
        } else {
            selectedPlaylistTrack = track
            showChoosePlaylist = true
        }
    }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Kembali") }
            IOMusVinylIcon(Modifier.size(30.dp))
            Text("iOMus", Modifier.weight(1f).padding(start = 8.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = { showCreatePlaylist = true; pendingTrack = null }) { Text("Playlist +") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            OutlinedTextField(
                value = state.query,
                onValueChange = IOMusRuntime::updateQuery,
                modifier = Modifier.weight(1f).focusRequester(focusRequester),
                singleLine = true,
                placeholder = { Text("Cari lagu, penyanyi, album, playlist") },
                leadingIcon = { Icon(Icons.Default.Search, null) }
            )
            IconButton(onClick = { IOMusRuntime.search() }) { Icon(Icons.Default.Search, "Cari musik") }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("SONGS" to "Lagu", "ARTISTS" to "Penyanyi", "ALBUMS" to "Album", "PLAYLISTS" to "Playlist").forEach { (key, label) ->
                FilterChip(
                    selected = state.searchType == key,
                    onClick = { IOMusRuntime.selectSearchType(key) },
                    label = { Text(label, fontSize = 11.sp) }
                )
            }
        }
        if (state.isSearching || state.isResolving) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                Text(if (state.isSearching) "Mencari di YouTube Music..." else "Menyiapkan stream musik...", fontSize = 11.sp)
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Hasil pencarian", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Text("${state.results.size} item", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            state.results.forEach { result ->
                val track = IOMusTrack(result.id, result.url, result.title, result.subtitle, result.thumbnailUrl, result.durationMs)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f))
                        .clickable { IOMusRuntime.openSearchResult(result) }
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AsyncImage(result.thumbnailUrl, null, Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)))
                    Column(Modifier.weight(1f).padding(horizontal = 9.dp)) {
                        Text(result.title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(result.subtitle, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    if (result.kind == "STREAM") {
                        IconButton(onClick = { requestAddTrack(track) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Add, "Tambahkan ke playlist", modifier = Modifier.size(19.dp))
                        }
                    }
                }
            }
            if (state.results.isEmpty() && !state.isSearching) {
                Text("Cari lagu atau penyanyi. Pilih hasil untuk memutar atau gunakan tombol + untuk menyimpan ke playlist.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            Text("Playlist tersimpan", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            if (state.playlists.isEmpty()) {
                Text("Belum ada playlist. Buat playlist lalu tambahkan lagu dari hasil pencarian.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                state.playlists.forEach { playlist ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .4f))
                            .padding(horizontal = 9.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).clickable { IOMusRuntime.playPlaylist(playlist.id) }) {
                            Text(playlist.name, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Text("${playlist.tracks.size} lagu", fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { IOMusRuntime.playPlaylist(playlist.id) }) { Icon(Icons.Default.PlayArrow, "Putar playlist") }
                        IconButton(onClick = { IOMusRuntime.deletePlaylist(playlist.id) }) { Icon(Icons.Default.Delete, "Hapus playlist") }
                    }
                }
            }
            Text("Antrean musik", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            state.queue.forEachIndexed { index, track ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
                        .clickable { IOMusRuntime.playQueueIndex(index) }.padding(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(if (index == state.queueIndex) "▶" else "${index + 1}.", Modifier.width(24.dp), fontSize = 10.sp)
                    Text(track.title, Modifier.weight(1f), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { IOMusRuntime.moveQueueItem(index,(index-1).coerceAtLeast(0)) }, enabled = index>0, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.KeyboardArrowUp,"Naikkan antrean",modifier=Modifier.size(17.dp)) }
                    IconButton(onClick = { IOMusRuntime.moveQueueItem(index,(index+1).coerceAtMost(state.queue.lastIndex)) }, enabled = index<state.queue.lastIndex, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.KeyboardArrowDown,"Turunkan antrean",modifier=Modifier.size(17.dp)) }
                    IconButton(onClick = { IOMusRuntime.removeQueueItem(index) }, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.Close,"Hapus dari antrean",modifier=Modifier.size(15.dp)) }
                }
            }
        }
        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .65f)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(state.currentTrack?.title ?: "Belum ada musik diputar", fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.durationMs > 0L) {
                        Slider(
                            value = (state.currentPositionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f),
                            onValueChange = { IOMusRuntime.seekTo((it * state.durationMs).toLong()) }
                        )
                    }
                }
                IconButton(onClick = { IOMusRuntime.previous() }) { Icon(Icons.Default.SkipPrevious, "Sebelumnya") }
                IconButton(onClick = {
                    if (!IOMusRuntime.togglePlayPause()) Toast.makeText(context, "Pilih lagu melalui pencarian terlebih dahulu.", Toast.LENGTH_SHORT).show()
                }) { Icon(if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Putar / jeda") }
                IconButton(onClick = { IOMusRuntime.next() }) { Icon(Icons.Default.SkipNext, "Berikutnya") }
                IconButton(onClick = { IOMusRuntime.toggleShuffle() }) { Icon(Icons.Default.Shuffle, "Acak") }
                IconButton(onClick = { IOMusRuntime.toggleRepeat() }) { Icon(Icons.Default.Repeat, "Ulangi") }
            }
        }
    }

    if (showCreatePlaylist) {
        AlertDialog(
            onDismissRequest = { showCreatePlaylist = false; pendingTrack = null },
            title = { Text("Buat playlist") },
            text = {
                OutlinedTextField(value = newPlaylistName, onValueChange = { newPlaylistName = it }, singleLine = true, label = { Text("Nama playlist") })
            },
            confirmButton = {
                TextButton(onClick = {
                    val created = IOMusRuntime.createPlaylist(newPlaylistName)
                    if (created == null) Toast.makeText(context, "Nama playlist kosong atau sudah digunakan.", Toast.LENGTH_SHORT).show()
                    else {
                        pendingTrack?.let { IOMusRuntime.addTrackToPlaylist(it, created.id) }
                        showCreatePlaylist = false
                        pendingTrack = null
                    }
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { showCreatePlaylist = false; pendingTrack = null }) { Text("Batal") } }
        )
    }

    if (showChoosePlaylist && selectedPlaylistTrack != null) {
        AlertDialog(
            onDismissRequest = { showChoosePlaylist = false; selectedPlaylistTrack = null },
            title = { Text("Tambahkan ke playlist") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    state.playlists.forEach { playlist ->
                        TextButton(onClick = {
                            selectedPlaylistTrack?.let { IOMusRuntime.addTrackToPlaylist(it, playlist.id) }
                            showChoosePlaylist = false
                            selectedPlaylistTrack = null
                        }) { Text(playlist.name) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showChoosePlaylist = false; selectedPlaylistTrack = null }) { Text("Tutup") } }
        )
    }
}
