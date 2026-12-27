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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.DramaPosterCard
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.theme.TvColors
import kotlinx.coroutines.delay

@Composable
fun SearchScreen(
    repository: DramaRepository,
    onSelectSeries: (DramaSeries) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<DramaSeries>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    val hotKeywords = listOf("战神", "重生", "逆袭", "神医", "豪门", "甜宠", "离婚", "千金")

    LaunchedEffect(query) {
        val clean = query.trim()
        if (clean.isEmpty()) {
            results = emptyList()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(350L)
        results = repository.search(clean).distinctBy { it.id }
        searching = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 20.dp)
    ) {
        Text(
            text = "搜索短剧",
            color = TvColors.TextPrimary,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("输入剧名、标签或点击下方热词", color = TvColors.TextSecondary) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TvColors.BorderFocused,
                    unfocusedBorderColor = TvColors.BorderIdle,
                    focusedTextColor = Color.White,
                    unfocusedTextColor = TvColors.TextPrimary
                ),
                modifier = Modifier.weight(1f)
            )
            TvPillButton(label = "清空", onClick = { query = "" })
        }

        Spacer(modifier = Modifier.height(12.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(hotKeywords) { kw ->
                TvPillButton(
                    label = kw,
                    selected = query == kw,
                    onClick = { query = kw }
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))
        if (searching) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = TvColors.Accent)
            }
        } else if (results.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (query.isBlank()) "请输入剧名或点击上方热词搜索红果短剧" else "未找到匹配的剧集",
                    color = TvColors.TextSecondary,
                    fontSize = 16.sp
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(5),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.fillMaxWidth().weight(1f)
            ) {
                items(results, key = { it.id }) { item ->
                    DramaPosterCard(series = item, onClick = { onSelectSeries(item) })
                }
            }
        }
    }
}
