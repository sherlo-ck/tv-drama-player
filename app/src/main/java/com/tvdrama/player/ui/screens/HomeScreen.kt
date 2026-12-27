package com.tvdrama.player.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tvdrama.player.data.model.DramaCategory
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.model.WatchRecord
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.ContinueWatchCard
import com.tvdrama.player.ui.components.DramaPosterCard
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.theme.TvColors
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    repository: DramaRepository,
    refreshKey: Int,
    onSelectSeries: (DramaSeries) -> Unit,
    onResumeRecord: (WatchRecord) -> Unit
) {
    val scope = rememberCoroutineScope()
    val history by repository.observeHistory().collectAsState(initial = emptyList())
    var categories by remember { mutableStateOf<List<DramaCategory>>(emptyList()) }
    var selectedCategory by remember { mutableStateOf("all") }
    var seriesList by remember { mutableStateOf<List<DramaSeries>>(emptyList()) }
    var currentPage by remember { mutableIntStateOf(1) }
    var hasMore by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }

    LaunchedEffect(refreshKey) {
        categories = repository.getCategories()
        if (categories.none { it.id == selectedCategory }) {
            selectedCategory = categories.firstOrNull()?.id ?: "all"
        }
    }

    LaunchedEffect(selectedCategory, refreshKey) {
        loading = true
        currentPage = 1
        val firstPage = repository.getSeries(selectedCategory, page = 1)
        seriesList = firstPage.distinctBy { it.id }
        hasMore = firstPage.isNotEmpty()
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 20.dp)
    ) {
        Text(
            text = "短剧大厅",
            color = TvColors.TextPrimary,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(14.dp))

        if (history.isNotEmpty()) {
            Text(
                text = "继续观看",
                color = TvColors.TextSecondary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(end = 16.dp)
            ) {
                items(history.take(8), key = { it.series.id }) { rec ->
                    ContinueWatchCard(record = rec, onClick = { onResumeRecord(rec) })
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(end = 16.dp)
        ) {
            items(categories, key = { it.id }) { cat ->
                TvPillButton(
                    label = cat.name,
                    selected = cat.id == selectedCategory,
                    onClick = { selectedCategory = cat.id }
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (loading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = TvColors.Accent)
            }
        } else if (seriesList.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "当前片源暂无剧集，请在左侧“片源与设置”中添加 JSON 剧单或本地目录。",
                    color = TvColors.TextSecondary,
                    fontSize = 16.sp
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(5),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                contentPadding = PaddingValues(bottom = 28.dp),
                modifier = Modifier.fillMaxWidth().weight(1f)
            ) {
                items(seriesList, key = { it.id }) { item ->
                    DramaPosterCard(series = item, onClick = { onSelectSeries(item) })
                }
                if (hasMore) {
                    item(span = { GridItemSpan(5) }) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            TvPillButton(
                                label = if (loadingMore) "正在加载第 ${currentPage + 1} 页..." else "加载更多（当前第 $currentPage 页）",
                                onClick = {
                                    if (loadingMore) return@TvPillButton
                                    loadingMore = true
                                    val nextPage = currentPage + 1
                                    scope.launch {
                                        val extra = repository.getSeries(selectedCategory, page = nextPage)
                                        val existingIds = seriesList.mapTo(HashSet()) { it.id }
                                        val fresh = extra.filter { existingIds.add(it.id) }
                                        if (fresh.isNotEmpty()) {
                                            seriesList = seriesList + fresh
                                            currentPage = nextPage
                                        } else {
                                            hasMore = false
                                        }
                                        loadingMore = false
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
