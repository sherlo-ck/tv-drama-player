package com.tvdrama.player.ui.screens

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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.model.WatchRecord
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.ContinueWatchCard
import com.tvdrama.player.ui.components.DramaPosterCard
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.theme.TvColors
import kotlinx.coroutines.launch

@Composable
fun LibraryScreen(
    repository: DramaRepository,
    onSelectSeries: (DramaSeries) -> Unit,
    onResumeRecord: (WatchRecord) -> Unit
) {
    val scope = rememberCoroutineScope()
    val favorites by repository.observeFavorites().collectAsState(initial = emptyList())
    val history by repository.observeHistory().collectAsState(initial = emptyList())
    var tab by remember { mutableStateOf(0) } // 0=追剧收藏, 1=观看历史

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvPillButton(
                    label = "追剧收藏 (${favorites.size})",
                    selected = tab == 0,
                    onClick = { tab = 0 }
                )
                TvPillButton(
                    label = "观看历史 (${history.size})",
                    selected = tab == 1,
                    onClick = { tab = 1 }
                )
            }
            if (tab == 1 && history.isNotEmpty()) {
                TvPillButton(
                    label = "清空历史",
                    onClick = { scope.launch { repository.clearHistory() } }
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        if (tab == 0) {
            if (favorites.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("还没有收藏短剧，进入剧集详情页点击“加入追剧”即可收藏。", color = TvColors.TextSecondary, fontSize = 16.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(5),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(favorites, key = { it.id }) { item ->
                        DramaPosterCard(series = item, onClick = { onSelectSeries(item) })
                    }
                }
            }
        } else {
            if (history.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("暂无观看历史。", color = TvColors.TextSecondary, fontSize = 16.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(history, key = { it.series.id }) { rec ->
                        ContinueWatchCard(record = rec, onClick = { onResumeRecord(rec) })
                    }
                }
            }
        }
    }
}
