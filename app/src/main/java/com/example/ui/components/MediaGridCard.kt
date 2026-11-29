package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text as Material3Text
import com.example.ui.components.AppText as Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import com.example.data.model.MediaItem
import com.example.ui.theme.AccentRed
import com.example.ui.theme.CyanPrimary

/**
 * iOS 26 Liquid Glass Translucent Media Card
 */
@Composable
fun MediaGridCard(
    item: MediaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onFavorite: (() -> Unit)? = null,
    onRename: (() -> Unit)? = null,
    onVisible: (() -> Unit)? = null
) {
    LaunchedEffect(item.id, item.thumbnailUrl, item.title) { onVisible?.invoke() }
    val context = LocalContext.current
    val thumbnailRequest = remember(context, item.thumbnailUrl) {
        ImageRequest.Builder(context)
            .data(item.thumbnailUrl)
            // Posters are displayed in a 16:9 card; avoid decoding full-resolution
            // Telegram/remote originals when a 640x360 image is sufficient.
            .size(640, 360)
            .crossfade(false)
            .build()
    }
    val interactionSource = remember { MutableInteractionSource() }
    val isUnavailable = item.availabilityStatus == "UNAVAILABLE"
    var captionExpanded by remember(item.id) { mutableStateOf(false) }
    var captionHasOverflow by remember(item.id) { mutableStateOf(false) }
    val captionNeedsExpansion = captionHasOverflow

    Box(
        modifier = modifier
            .fillMaxWidth()
            .liquidGlassTvFocusable(
                shape = RoundedCornerShape(18.dp),
                scaleFocused = 1.025f,
                interactionSource = interactionSource
            )
            // Avoid per-card dual blurred shadows: many simultaneous shadows
            // cause frame drops while rapidly scrolling a dense poster grid.
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(18.dp))
            .border(
                0.65.dp,
                MaterialTheme.colorScheme.outline.copy(alpha = 0.22f),
                RoundedCornerShape(18.dp)
            )
            .clip(RoundedCornerShape(18.dp))
            .clickable(enabled = !isUnavailable, interactionSource = interactionSource, indication = null) { onClick() }
            .testTag("media_card_${item.id.take(6)}")
    ) {
        Column(modifier = Modifier.padding(6.dp)) {
            // Poster / Thumbnail Container
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    // Explicit tap target for poster; card body stays clickable too.
                    .clickable(enabled = !isUnavailable, interactionSource = interactionSource, indication = null) { onClick() }
            ) {
                if (item.thumbnailUrl.isNotEmpty()) {
                    AsyncImage(
                        model = thumbnailRequest,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Gradient Sheen Overlay
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)),
                                startY = 30f
                            )
                        )
                )

                onRename?.let { rename ->
                    IconButton(
                        onClick = rename,
                        modifier = Modifier.align(Alignment.TopStart).padding(4.dp).size(22.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Ubah nama media",
                            tint = Color.White.copy(alpha = 0.94f),
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }

                // Favorite control: compact icon only, without an outer pill/background.
                IconButton(
                    onClick = { onFavorite?.invoke() ?: onLongClick?.invoke() },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(22.dp)
                ) {
                    Icon(
                        imageVector = if (item.isFavorite) Icons.Default.Favorite else Icons.Outlined.FavoriteBorder,
                        contentDescription = "Favorit",
                        tint = if (item.isFavorite) AccentRed else Color.White.copy(alpha = 0.92f),
                        modifier = Modifier.size(13.dp)
                    )
                }

                if (isUnavailable) {
                    Material3Text(
                        text = "TIDAK TERSEDIA",
                        modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                            .background(Color.Black.copy(alpha = 0.82f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        color = Color.White,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Center Liquid Crystal Play Orb
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f))
                        .border(
                            1.dp,
                            Brush.linearGradient(listOf(Color.White.copy(alpha = 0.85f), Color.Transparent)),
                            CircleShape
                        )
                        .align(Alignment.Center),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when (item.type) {
                            "PHOTO" -> Icons.Default.Photo
                            "STREAM" -> Icons.Default.LiveTv
                            else -> Icons.Default.PlayArrow
                        },
                        contentDescription = "Play",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Progress Bar at bottom of thumbnail
                if (item.durationMs > 0 && item.progressMs > 0) {
                    val progressRatio = (item.progressMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { progressRatio },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.5.dp)
                            .align(Alignment.BottomCenter),
                        color = CyanPrimary,
                        trackColor = Color.White.copy(alpha = 0.2f)
                    )
                }
            }

            // Info Section inside Glass
            Column(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
            ) {
                Text(
                    text = item.title,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (item.caption.isNotBlank()) {
                    Material3Text(
                        text = item.caption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 9.sp,
                        maxLines = if (captionExpanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (it.hasVisualOverflow) captionHasOverflow = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (captionNeedsExpansion) Modifier.clickable { captionExpanded = !captionExpanded } else Modifier)
                    )
                    if (captionNeedsExpansion) {
                        Material3Text(
                            text = if (captionExpanded) "Tampilkan lebih sedikit" else "Lihat selengkapnya",
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clickable { captionExpanded = !captionExpanded }
                                .padding(top = 2.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = item.category,
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        onDownload?.let { dl ->
                            IconButton(
                                onClick = dl,
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f))
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = "Unduh",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }
                        onDelete?.let { del ->
                            IconButton(
                                onClick = del,
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.08f))
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "Hapus",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
