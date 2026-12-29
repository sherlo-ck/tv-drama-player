package com.tvdrama.player.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaSeason
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.theme.TvColors
import com.tvdrama.player.util.SeasonMatcher
import kotlinx.coroutines.launch

@Composable
fun DetailScreen(
    series: DramaSeries,
    repository: DramaRepository,
    onBack: () -> Unit,
    onSelectSeries: (DramaSeries) -> Unit = {},
    onPlay: (DramaDetail, Int, Long) -> Unit
) {
    val scope = rememberCoroutineScope()
    val isFavorite by repository.observeIsFavorite(series.id).collectAsState(initial = false)
    var detail by remember { mutableStateOf<DramaDetail?>(null) }
    var seasons by remember { mutableStateOf<List<DramaSeason>>(emptyList()) }
    var savedEpisode by remember { mutableStateOf(1) }
    var savedPositionMs by remember { mutableStateOf(0L) }
    var loading by remember { mutableStateOf(true) }

    val nextSeason = remember(seasons, series.id) {
        SeasonMatcher.findNextSeason(seasons, series.id)
    }

    LaunchedEffect(series.id) {
        loading = true
        detail = repository.getDetail(series)
        val hist = repository.getProgress(series.id)
        if (hist != null) {
            savedEpisode = hist.episodeIndex
            savedPositionMs = hist.positionMs
        } else {
            savedEpisode = 1
            savedPositionMs = 0L
        }
        loading = false
    }

    // 后台异步加载同系列多季列表，不阻塞分集列表展示
    LaunchedEffect(series.id) {
        seasons = emptyList()
        seasons = runCatching { repository.getSeasons(series) }.getOrDefault(emptyList())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvColors.BgDark)
            .padding(horizontal = 36.dp, vertical = 26.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .width(190.dp)
                    .height(265.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(TvColors.SurfaceElevated)
            ) {
                if (series.coverUrl.isNotBlank()) {
                    AsyncImage(
                        model = series.coverUrl,
                        contentDescription = series.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            Spacer(modifier = Modifier.width(28.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = series.title,
                    color = TvColors.TextPrimary,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "${series.categoryName}  ·  共 ${detail?.episodes?.size ?: series.totalEpisodes} 集  ·  评分 ${series.score}",
                    color = TvColors.Accent,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(12.dp))
                val displayIntro = detail?.series?.description?.takeIf { it.isNotBlank() }
                    ?: series.description
                Text(
                    text = displayIntro.ifBlank { "暂无简介" },
                    color = TvColors.TextSecondary,
                    fontSize = 15.sp,
                    lineHeight = 22.sp,
                    maxLines = 4
                )
                Spacer(modifier = Modifier.height(22.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    TvPillButton(
                        label = if (savedPositionMs > 0L) "继续观看 第${savedEpisode}集" else "立即播放 第1集",
                        accent = true,
                        onClick = {
                            detail?.let { d -> onPlay(d, savedEpisode, savedPositionMs) }
                        }
                    )
                    if (nextSeason != null) {
                        TvPillButton(
                            label = "查看下一季（${nextSeason.label}）",
                            onClick = { onSelectSeries(nextSeason.series) }
                        )
                    }
                    TvPillButton(
                        label = if (isFavorite) "已追剧收藏" else "加入追剧",
                        selected = isFavorite,
                        onClick = {
                            scope.launch { repository.toggleFavorite(series) }
                        }
                    )
                    TvPillButton(
                        label = "返回大厅",
                        onClick = onBack
                    )
                }
            }
        }

        if (seasons.size >= 2) {
            Spacer(modifier = Modifier.height(18.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "系列选季（共 ${seasons.size} 季）",
                    color = TvColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    items(seasons, key = { it.series.id }) { s ->
                        val isCurrent = s.series.id == series.id
                        TvPillButton(
                            label = s.label,
                            selected = isCurrent,
                            accent = isCurrent,
                            onClick = {
                                if (!isCurrent) onSelectSeries(s.series)
                            }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = "选集列表（遥控器方向键选择，按确认键直接播放）",
            color = TvColors.TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(modifier = Modifier.height(12.dp))

        if (loading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = TvColors.Accent)
            }
        } else {
            val eps = detail?.episodes.orEmpty()
            if (eps.isEmpty()) {
                Text(text = "该剧集暂未获取到可播放分集", color = TvColors.TextSecondary, fontSize = 15.sp)
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(8),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f)
                ) {
                    items(eps, key = { it.index }) { ep ->
                        TvPillButton(
                            label = "第${ep.index}集",
                            selected = ep.index == savedEpisode,
                            onClick = {
                                detail?.let { d ->
                                    val resumePos = if (ep.index == savedEpisode) savedPositionMs else 0L
                                    onPlay(d, ep.index, resumePos)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}
