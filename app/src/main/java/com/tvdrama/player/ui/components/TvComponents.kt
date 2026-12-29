package com.tvdrama.player.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.model.WatchRecord
import com.tvdrama.player.ui.theme.TvColors

@Composable
fun TvPillButton(
    label: String,
    selected: Boolean = false,
    accent: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    var centerKeyPressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.05f else 1f, label = "pillScale")

    val bg = when {
        focused && accent -> TvColors.Accent
        focused -> TvColors.SurfaceFocused
        accent -> TvColors.Accent.copy(alpha = 0.85f)
        selected -> TvColors.AccentSoft
        else -> TvColors.SurfaceElevated
    }
    val borderColor = when {
        focused -> TvColors.BorderFocused
        selected -> TvColors.Accent
        else -> TvColors.BorderIdle
    }

    Surface(
        modifier = modifier
            .scale(scale)
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) centerKeyPressed = false
            }
            .onPreviewKeyEvent { ev ->
                val isConfirmKey = ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter
                if (!isConfirmKey) return@onPreviewKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        centerKeyPressed = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        if (centerKeyPressed) {
                            centerKeyPressed = false
                            onClick()
                        }
                        true
                    }
                    else -> false
                }
            }
            .focusable()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = bg,
        border = BorderStroke(if (focused) 2.5.dp else 1.dp, borderColor)
    ) {
        Text(
            text = label,
            color = if (focused || accent || selected) Color.White else TvColors.TextPrimary,
            fontSize = 15.sp,
            fontWeight = if (focused || selected || accent) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
        )
    }
}

@Composable
fun DramaPosterCard(
    series: DramaSeries,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    var centerKeyPressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, label = "posterScale")

    Column(
        modifier = modifier
            .scale(scale)
            .clip(RoundedCornerShape(14.dp))
            .background(if (focused) TvColors.SurfaceFocused else TvColors.Surface)
            .border(
                width = if (focused) 3.dp else 1.dp,
                color = if (focused) TvColors.BorderFocused else TvColors.BorderIdle,
                shape = RoundedCornerShape(14.dp)
            )
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) centerKeyPressed = false
            }
            .onPreviewKeyEvent { ev ->
                val isConfirmKey = ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter
                if (!isConfirmKey) return@onPreviewKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        centerKeyPressed = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        if (centerKeyPressed) {
                            centerKeyPressed = false
                            onClick()
                        }
                        true
                    }
                    else -> false
                }
            }
            .focusable()
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f)
                .background(TvColors.SurfaceElevated)
        ) {
            if (series.coverUrl.isNotBlank()) {
                AsyncImage(
                    model = series.coverUrl,
                    contentDescription = series.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = series.title.take(2),
                        color = TvColors.TextSecondary,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color(0xCC000000))
                        )
                    )
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "共${series.totalEpisodes}集",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = series.score,
                    color = TvColors.Accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(
                text = series.title,
                color = if (focused) Color.White else TvColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = series.categoryName,
                color = TvColors.TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun ContinueWatchCard(
    record: WatchRecord,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    var centerKeyPressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.05f else 1f, label = "historyScale")

    Row(
        modifier = Modifier
            .width(300.dp)
            .height(92.dp)
            .scale(scale)
            .clip(RoundedCornerShape(14.dp))
            .background(if (focused) TvColors.SurfaceFocused else TvColors.Surface)
            .border(
                width = if (focused) 2.5.dp else 1.dp,
                color = if (focused) TvColors.BorderFocused else TvColors.BorderIdle,
                shape = RoundedCornerShape(14.dp)
            )
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) centerKeyPressed = false
            }
            .onPreviewKeyEvent { ev ->
                val isConfirmKey = ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter
                if (!isConfirmKey) return@onPreviewKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        centerKeyPressed = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        if (centerKeyPressed) {
                            centerKeyPressed = false
                            onClick()
                        }
                        true
                    }
                    else -> false
                }
            }
            .focusable()
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(56.dp)
                .height(72.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(TvColors.SurfaceElevated)
        ) {
            if (record.series.coverUrl.isNotBlank()) {
                AsyncImage(
                    model = record.series.coverUrl,
                    contentDescription = record.series.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = record.series.title,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "已看至 第${record.episodeIndex}集",
                color = TvColors.Accent,
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { record.progressRatio },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = TvColors.Accent,
                trackColor = TvColors.BorderIdle
            )
        }
    }
}
