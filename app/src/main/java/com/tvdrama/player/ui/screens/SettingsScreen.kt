package com.tvdrama.player.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tvdrama.player.data.model.AspectMode
import com.tvdrama.player.data.model.SourceType
import com.tvdrama.player.data.model.VideoQuality
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.theme.TvColors
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    repository: DramaRepository,
    onSourcesChanged: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val customSources by repository.observeCustomSources().collectAsState(initial = emptyList())

    var speed by remember { mutableFloatStateOf(repository.prefs.playbackSpeed) }
    var aspectMode by remember { mutableStateOf(repository.prefs.aspectMode) }
    var preferredQuality by remember { mutableStateOf(repository.prefs.preferredQuality) }
    var autoNext by remember { mutableStateOf(repository.prefs.autoNextEpisode) }
    var demoEnabled by remember { mutableStateOf(repository.prefs.demoSourceEnabled) }
    var hongguoEnabled by remember { mutableStateOf(repository.prefs.hongguoSourceEnabled) }
    var deviceId by remember { mutableStateOf(repository.getHongguoDeviceId()) }
    var rotatingDevice by remember { mutableStateOf(false) }

    var newSourceName by remember { mutableStateOf("") }
    var newSourceEndpoint by remember { mutableStateOf("") }
    var newSourceType by remember { mutableStateOf(SourceType.JSON_API) }
    var tipMessage by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Text(
            text = "片源管理与播放设置",
            color = TvColors.TextPrimary,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )

        // 1. 播放偏好
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(TvColors.Surface)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("播放偏好（TCL 电视大屏优化）", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("默认倍速：", color = TvColors.TextSecondary, fontSize = 15.sp)
                listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { s ->
                    TvPillButton(
                        label = "${s}x",
                        selected = speed == s,
                        onClick = {
                            speed = s
                            repository.prefs.playbackSpeed = s
                        }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("默认清晰度：", color = TvColors.TextSecondary, fontSize = 15.sp)
                VideoQuality.entries.forEach { q ->
                    TvPillButton(
                        label = q.label,
                        selected = preferredQuality == q,
                        onClick = {
                            preferredQuality = q
                            repository.prefs.preferredQuality = q
                        }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("竖屏画面：", color = TvColors.TextSecondary, fontSize = 15.sp)
                AspectMode.entries.forEach { mode ->
                    TvPillButton(
                        label = mode.label,
                        selected = aspectMode == mode,
                        onClick = {
                            aspectMode = mode
                            repository.prefs.aspectMode = mode
                        }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("自动连播：", color = TvColors.TextSecondary, fontSize = 15.sp)
                TvPillButton(
                    label = if (autoNext) "已开启（播完自动切下一集）" else "已关闭",
                    selected = autoNext,
                    onClick = {
                        autoNext = !autoNext
                        repository.prefs.autoNextEpisode = autoNext
                    }
                )
            }
        }

        // 2. 添加自定义片源
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(TvColors.Surface)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("可插拔片源管理", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = "支持标准 JSON 剧单 API（含静态 .json 或 REST 接口）以及电视本地/U 盘目录（如 /storage/emulated/0/Movies/Dramas）。",
                color = TvColors.TextSecondary,
                fontSize = 13.sp
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                TvPillButton(
                    label = if (hongguoEnabled) "红果单机原生源：已启用" else "红果单机原生源：已停用",
                    selected = hongguoEnabled,
                    accent = hongguoEnabled,
                    onClick = {
                        hongguoEnabled = !hongguoEnabled
                        repository.prefs.hongguoSourceEnabled = hongguoEnabled
                        onSourcesChanged()
                    }
                )
                TvPillButton(
                    label = if (rotatingDevice) "正在更换设备..." else "更换红果匿名设备",
                    onClick = {
                        if (rotatingDevice) return@TvPillButton
                        rotatingDevice = true
                        tipMessage = "正在注册全新匿名设备..."
                        scope.launch {
                            runCatching { repository.rotateHongguoDevice() }
                                .onSuccess { newId ->
                                    deviceId = newId
                                    tipMessage = "匿名设备已刷新：$newId"
                                    onSourcesChanged()
                                }
                                .onFailure { err ->
                                    tipMessage = "更换设备失败：${err.message}"
                                }
                            rotatingDevice = false
                        }
                    }
                )
            }
            Text(
                text = "当前红果匿名设备 ID：$deviceId（若遇到播放空响应或风控，可点击上方按钮一键刷新设备）",
                color = TvColors.TextSecondary,
                fontSize = 13.sp
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                TvPillButton(
                    label = if (demoEnabled) "内置体验源：已启用" else "内置体验源：已停用",
                    selected = demoEnabled,
                    onClick = {
                        demoEnabled = !demoEnabled
                        repository.prefs.demoSourceEnabled = demoEnabled
                        onSourcesChanged()
                    }
                )
                TvPillButton(
                    label = "类型：JSON 剧单接口",
                    selected = newSourceType == SourceType.JSON_API,
                    onClick = { newSourceType = SourceType.JSON_API }
                )
                TvPillButton(
                    label = "类型：本地/U盘目录",
                    selected = newSourceType == SourceType.LOCAL_DIR,
                    onClick = { newSourceType = SourceType.LOCAL_DIR }
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = newSourceName,
                    onValueChange = { newSourceName = it },
                    singleLine = true,
                    placeholder = { Text("片源名称（如：客厅NAS短剧）", color = TvColors.TextSecondary) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TvColors.BorderFocused,
                        unfocusedBorderColor = TvColors.BorderIdle,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = TvColors.TextPrimary
                    ),
                    modifier = Modifier.weight(0.35f)
                )
                OutlinedTextField(
                    value = newSourceEndpoint,
                    onValueChange = { newSourceEndpoint = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            if (newSourceType == SourceType.JSON_API) "http://192.168.1.10:8080/catalog.json"
                            else "/storage/emulated/0/Movies/Dramas",
                            color = TvColors.TextSecondary
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TvColors.BorderFocused,
                        unfocusedBorderColor = TvColors.BorderIdle,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = TvColors.TextPrimary
                    ),
                    modifier = Modifier.weight(0.65f)
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                TvPillButton(
                    label = "添加并启用片源",
                    accent = true,
                    onClick = {
                        if (newSourceName.isBlank() || newSourceEndpoint.isBlank()) {
                            tipMessage = "请填写片源名称和地址/路径"
                            return@TvPillButton
                        }
                        scope.launch {
                            repository.addCustomSource(newSourceName, newSourceType, newSourceEndpoint)
                            newSourceName = ""
                            newSourceEndpoint = ""
                            tipMessage = "已添加并生效，返回大厅即可查看"
                            onSourcesChanged()
                        }
                    }
                )
                if (tipMessage.isNotBlank()) {
                    Text(tipMessage, color = TvColors.Success, fontSize = 14.sp)
                }
            }

            if (customSources.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text("已添加的自定义片源：", color = TvColors.TextSecondary, fontSize = 14.sp)
                customSources.forEach { src ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(TvColors.SurfaceElevated)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${src.name}  [${src.type}]", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text(src.endpoint, color = TvColors.TextSecondary, fontSize = 12.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TvPillButton(
                                label = if (src.enabled) "已启用" else "已禁用",
                                selected = src.enabled,
                                onClick = {
                                    scope.launch {
                                        repository.toggleCustomSource(src)
                                        onSourcesChanged()
                                    }
                                }
                            )
                            TvPillButton(
                                label = "删除",
                                onClick = {
                                    scope.launch {
                                        repository.deleteCustomSource(src.id)
                                        onSourcesChanged()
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
