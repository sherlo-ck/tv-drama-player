package com.tvdrama.player.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.player.TvPlayerScreen
import com.tvdrama.player.ui.theme.TvColors
import kotlinx.coroutines.launch

private enum class TvNavTab(val label: String) {
    HOME("短剧大厅"),
    SEARCH("搜索"),
    LIBRARY("追剧 / 历史"),
    SETTINGS("片源与设置")
}

private sealed class TvRoute {
    data object Shell : TvRoute()
    data class Detail(val series: DramaSeries) : TvRoute()
    data class Player(val detail: DramaDetail, val episodeIndex: Int, val positionMs: Long) : TvRoute()
}

@Composable
fun MainTvShell(repository: DramaRepository) {
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableStateOf(TvNavTab.HOME) }
    var route by remember { mutableStateOf<TvRoute>(TvRoute.Shell) }
    var refreshKey by remember { mutableIntStateOf(0) }

    when (val current = route) {
        is TvRoute.Player -> {
            key(current.detail.series.id) {
                TvPlayerScreen(
                    detail = current.detail,
                    initialEpisodeIndex = current.episodeIndex,
                    initialPositionMs = current.positionMs,
                    repository = repository,
                    onSwitchSeason = { nextDetail ->
                        route = TvRoute.Player(nextDetail, 1, 0L)
                    },
                    onExit = {
                        route = TvRoute.Detail(current.detail.series)
                    }
                )
            }
            return
        }

        is TvRoute.Detail -> {
            BackHandler { route = TvRoute.Shell }
            DetailScreen(
                series = current.series,
                repository = repository,
                onBack = { route = TvRoute.Shell },
                onSelectSeries = { targetSeries ->
                    route = TvRoute.Detail(targetSeries)
                },
                onPlay = { detail, epIdx, posMs ->
                    route = TvRoute.Player(detail, epIdx, posMs)
                }
            )
            return
        }

        TvRoute.Shell -> {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .background(TvColors.BgDark)
            ) {
                // 左侧 TV 导航栏
                Column(
                    modifier = Modifier
                        .width(210.dp)
                        .fillMaxHeight()
                        .background(TvColors.Surface)
                        .padding(horizontal = 18.dp, vertical = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "剧享 TV",
                        color = TvColors.Accent,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                    Text(
                        text = "TCL 大屏短剧版",
                        color = TvColors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                    Spacer(modifier = Modifier.height(14.dp))

                    TvNavTab.entries.forEach { tab ->
                        TvPillButton(
                            label = tab.label,
                            selected = activeTab == tab,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { activeTab = tab }
                        )
                    }

                    Spacer(modifier = Modifier.weight(1f))
                    Text(
                        text = "方向键导航\nOK 键进入\n返回键回退",
                        color = TvColors.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }

                // 右侧内容区
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    when (activeTab) {
                        TvNavTab.HOME -> HomeScreen(
                            repository = repository,
                            refreshKey = refreshKey,
                            onSelectSeries = { s -> route = TvRoute.Detail(s) },
                            onResumeRecord = { rec ->
                                scope.launch {
                                    val d = repository.getDetail(rec.series)
                                    if (d != null && d.episodes.isNotEmpty()) {
                                        route = TvRoute.Player(d, rec.episodeIndex, rec.positionMs)
                                    } else {
                                        route = TvRoute.Detail(rec.series)
                                    }
                                }
                            }
                        )

                        TvNavTab.SEARCH -> SearchScreen(
                            repository = repository,
                            onSelectSeries = { s -> route = TvRoute.Detail(s) }
                        )

                        TvNavTab.LIBRARY -> LibraryScreen(
                            repository = repository,
                            onSelectSeries = { s -> route = TvRoute.Detail(s) },
                            onResumeRecord = { rec ->
                                scope.launch {
                                    val d = repository.getDetail(rec.series)
                                    if (d != null && d.episodes.isNotEmpty()) {
                                        route = TvRoute.Player(d, rec.episodeIndex, rec.positionMs)
                                    } else {
                                        route = TvRoute.Detail(rec.series)
                                    }
                                }
                            }
                        )

                        TvNavTab.SETTINGS -> SettingsScreen(
                            repository = repository,
                            onSourcesChanged = { refreshKey += 1 }
                        )
                    }
                }
            }
        }
    }
}
