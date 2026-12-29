package com.tvdrama.player.ui.player

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.tvdrama.player.data.model.AspectMode
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaSeason
import com.tvdrama.player.data.model.VideoQuality
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.theme.TvColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
@Composable
fun TvPlayerScreen(
    detail: DramaDetail,
    initialEpisodeIndex: Int,
    initialPositionMs: Long,
    repository: DramaRepository,
    onSwitchSeason: (DramaDetail) -> Unit = {},
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playerFocusRequester = remember { FocusRequester() }
    val controlsPrimaryFocus = remember { FocusRequester() }
    val drawerCloseFocus = remember { FocusRequester() }
    val currentEpisodeFocus = remember { FocusRequester() }
    val qualityCloseFocus = remember { FocusRequester() }
    val currentQualityFocus = remember { FocusRequester() }
    val drawerGridState = rememberLazyGridState()

    val episodes = detail.episodes
    var currentEpIndex by remember {
        mutableIntStateOf(
            episodes.indexOfFirst { it.index == initialEpisodeIndex }.coerceAtLeast(0)
        )
    }
    var lineIndex by remember { mutableIntStateOf(0) }
    var speed by remember { mutableFloatStateOf(repository.prefs.playbackSpeed) }
    var aspectMode by remember { mutableStateOf(repository.prefs.aspectMode) }
    var quality by remember { mutableStateOf(repository.prefs.preferredQuality) }
    var autoNext by remember { mutableStateOf(repository.prefs.autoNextEpisode) }

    var nextSeason by remember { mutableStateOf<DramaSeason?>(null) }
    var switchingSeason by remember { mutableStateOf(false) }

    var showControls by remember { mutableStateOf(true) }
    var showEpisodeDrawer by remember { mutableStateOf(false) }
    var showQualityDrawer by remember { mutableStateOf(false) }
    var controlsActivityTick by remember { mutableIntStateOf(0) }
    var isBuffering by remember { mutableStateOf(true) }
    var isPlaying by remember { mutableStateOf(true) }
    var positionMs by remember { mutableLongStateOf(initialPositionMs) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var toastText by remember { mutableStateOf<String?>(null) }

    val currentEpisode = episodes.getOrNull(currentEpIndex)

    val exoPlayer = remember {
        val playerClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        val httpFactory = OkHttpDataSource.Factory(playerClient)
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                playWhenReady = true
                playbackParameters = PlaybackParameters(speed)
            }
    }

    fun persistProgress() {
        val ep = episodes.getOrNull(currentEpIndex) ?: return
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val dur = exoPlayer.duration.coerceAtLeast(0L)
        scope.launch {
            repository.saveProgress(detail.series, ep.index, pos, dur)
        }
    }

    fun showToast(msg: String) {
        toastText = msg
    }

    fun switchToNextSeason(autoTriggered: Boolean) {
        val target = nextSeason ?: return
        if (switchingSeason) return
        switchingSeason = true
        isBuffering = true
        showEpisodeDrawer = false
        showToast(
            if (autoTriggered) "本季已播完，正在自动跳转 ${target.label} 第1集..."
            else "正在加载 ${target.label}..."
        )
        scope.launch {
            val nextDetail = runCatching { repository.getDetail(target.series) }.getOrNull()
            if (nextDetail != null && nextDetail.episodes.isNotEmpty()) {
                if (autoTriggered) delay(800L)
                onSwitchSeason(nextDetail)
            } else {
                switchingSeason = false
                isBuffering = false
                showControls = true
                showToast("未能获取到 ${target.label} 的可播放分集")
            }
        }
    }

    fun loadCurrentEpisode(
        seekMs: Long = 0L,
        targetLine: Int = 0,
        targetQuality: VideoQuality = quality
    ) {
        val ep = episodes.getOrNull(currentEpIndex) ?: return
        val allUrls = listOf(ep.playUrl) + ep.backupUrls
        val rawUrl = allUrls.getOrNull(targetLine) ?: ep.playUrl
        val resolvedUrl = applyQualityParam(rawUrl, targetQuality)
        lineIndex = targetLine
        isBuffering = true
        exoPlayer.setMediaItem(MediaItem.fromUri(resolvedUrl), seekMs)
        exoPlayer.playbackParameters = PlaybackParameters(speed)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    // 初始化首集播放
    LaunchedEffect(Unit) {
        loadCurrentEpisode(seekMs = initialPositionMs, targetLine = 0)
        runCatching { playerFocusRequester.requestFocus() }
    }

    // 后台静默探测是否存在下一季（没有则保持 null，不做任何额外打扰）
    LaunchedEffect(detail.series.id) {
        nextSeason = runCatching { repository.getNextSeason(detail.series) }.getOrNull()
    }

    // 监听播放器状态、结束自动连播（含自动跳下一季）、异常线路容错
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                }
                if (state == Player.STATE_ENDED) {
                    persistProgress()
                    if (autoNext && currentEpIndex + 1 < episodes.size) {
                        currentEpIndex += 1
                        showToast("自动连播 第${episodes[currentEpIndex].index}集")
                        loadCurrentEpisode(seekMs = 0L, targetLine = 0)
                    } else if (autoNext && nextSeason != null) {
                        switchToNextSeason(autoTriggered = true)
                    } else {
                        showControls = true
                        showToast("已播放至最后一集")
                    }
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                val ep = episodes.getOrNull(currentEpIndex)
                val allUrls = if (ep != null) listOf(ep.playUrl) + ep.backupUrls else emptyList()
                if (lineIndex + 1 < allUrls.size) {
                    val nextLine = lineIndex + 1
                    showToast("主线路加载失败，已自动切换线路 ${nextLine + 1}")
                    loadCurrentEpisode(seekMs = exoPlayer.currentPosition.coerceAtLeast(0L), targetLine = nextLine)
                } else {
                    isBuffering = false
                    showControls = true
                    showToast("播放失败：${error.errorCodeName}，请按确认键重试或切换选集")
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            persistProgress()
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    // 定时同步进度条与 SQLite 断点
    LaunchedEffect(exoPlayer) {
        var tick = 0
        while (true) {
            delay(500)
            positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            durationMs = exoPlayer.duration.coerceAtLeast(0L)
            tick++
            if (tick % 6 == 0 && exoPlayer.isPlaying) {
                persistProgress()
            }
        }
    }

    // 控制浮层自动隐藏（遥控器每次交互刷新倒计时）
    LaunchedEffect(showControls, showEpisodeDrawer, showQualityDrawer, isPlaying, controlsActivityTick) {
        if (showControls && !showEpisodeDrawer && !showQualityDrawer && isPlaying) {
            delay(5000)
            showControls = false
        }
    }

    // 浮层与播放画面的焦点自动流转，确保遥控器方向键永远有明确焦点
    LaunchedEffect(showEpisodeDrawer, showQualityDrawer, showControls) {
        when {
            showQualityDrawer -> {
                delay(80L)
                val focusedCurrent = runCatching {
                    currentQualityFocus.requestFocus()
                    true
                }.getOrDefault(false)
                if (!focusedCurrent) {
                    runCatching { qualityCloseFocus.requestFocus() }
                }
            }
            showEpisodeDrawer -> {
                if (episodes.isNotEmpty()) {
                    val targetScroll = currentEpIndex.coerceIn(0, episodes.lastIndex)
                    runCatching { drawerGridState.scrollToItem(targetScroll) }
                }
                delay(80L)
                val focusedCurrent = runCatching {
                    currentEpisodeFocus.requestFocus()
                    true
                }.getOrDefault(false)
                if (!focusedCurrent) {
                    runCatching { drawerCloseFocus.requestFocus() }
                }
            }
            showControls -> {
                delay(80L)
                runCatching { controlsPrimaryFocus.requestFocus() }
            }
            else -> {
                delay(40L)
                runCatching { playerFocusRequester.requestFocus() }
            }
        }
    }

    // Toast 自动消失
    LaunchedEffect(toastText) {
        if (toastText != null) {
            delay(2600)
            toastText = null
        }
    }

    BackHandler {
        when {
            showQualityDrawer -> {
                showQualityDrawer = false
            }
            showEpisodeDrawer -> {
                showEpisodeDrawer = false
            }
            showControls -> {
                showControls = false
            }
            else -> {
                persistProgress()
                onExit()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(playerFocusRequester)
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (showQualityDrawer) {
                    if (ev.key == Key.Menu) {
                        showQualityDrawer = false
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                if (showEpisodeDrawer) {
                    if (ev.key == Key.Menu) {
                        showEpisodeDrawer = false
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                if (showControls) {
                    controlsActivityTick += 1
                    if (ev.key == Key.Menu) {
                        showControls = false
                        showEpisodeDrawer = true
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                when (ev.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.MediaPlayPause -> {
                        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                        showControls = true
                        true
                    }
                    Key.DirectionRight -> {
                        val target = (exoPlayer.currentPosition + 10_000L).coerceAtMost(exoPlayer.duration.coerceAtLeast(0L))
                        exoPlayer.seekTo(target)
                        showToast("快进 +10s（${formatTime(target)}）")
                        true
                    }
                    Key.DirectionLeft -> {
                        val target = (exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L)
                        exoPlayer.seekTo(target)
                        showToast("快退 -10s（${formatTime(target)}）")
                        true
                    }
                    Key.DirectionDown -> {
                        showControls = true
                        true
                    }
                    Key.DirectionUp, Key.Menu -> {
                        showControls = false
                        showEpisodeDrawer = true
                        true
                    }
                    else -> false
                }
            }
            .focusable(enabled = !showEpisodeDrawer && !showQualityDrawer && !showControls)
    ) {
        // 竖屏短剧大屏氛围背景（仅在 FIT_BLUR 模式下显示柔和暗化背景）
        if (aspectMode == AspectMode.FIT_BLUR && detail.series.coverUrl.isNotBlank()) {
            AsyncImage(
                model = detail.series.coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(0.22f)
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x99000000))
            )
        }

        // Media3 ExoPlayer 画面视图（显式禁用焦点，避免遥控器方向键被视频视图吸走）
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    player = exoPlayer
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                }
            },
            update = { view ->
                view.resizeMode = when (aspectMode) {
                    AspectMode.FIT_BLUR, AspectMode.FIT_CENTER -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    AspectMode.FILL_CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // 加载缓冲圈
        if (isBuffering) {
            CircularProgressIndicator(
                color = TvColors.Accent,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // 轻量提示条
        AnimatedVisibility(
            visible = toastText != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 28.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xCC111622))
                    .padding(horizontal = 20.dp, vertical = 8.dp)
            ) {
                Text(text = toastText.orEmpty(), color = Color.White, fontSize = 15.sp)
            }
        }

        // 顶部与底部控制栏
        AnimatedVisibility(
            visible = showControls && !showEpisodeDrawer && !showQualityDrawer,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            val isQualityAdjustable = currentEpisode?.playUrl?.let { isProxyStreamUrl(it) } == true
            Box(modifier = Modifier.fillMaxSize()) {
                // 顶部标题条
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Brush.verticalGradient(listOf(Color(0xDD000000), Color.Transparent)))
                        .padding(horizontal = 36.dp, vertical = 22.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "${detail.series.title}  ·  ${currentEpisode?.title ?: ""}",
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "按【上/菜单】选集 · 【左/右】快进快退 · 【确定】暂停/播放 · 【返回】收起或退出",
                            color = TvColors.TextSecondary,
                            fontSize = 13.sp
                        )
                    }
                    Text(
                        text = buildString {
                            if (isQualityAdjustable) append("${quality.label}  |  ")
                            append("${speed}x  |  ${aspectMode.label}")
                        },
                        color = TvColors.Accent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                // 底部进度与快捷控制按钮
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE000000))))
                        .padding(horizontal = 36.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(formatTime(positionMs), color = Color.White, fontSize = 14.sp)
                        Text(formatTime(durationMs), color = TvColors.TextSecondary, fontSize = 14.sp)
                    }
                    LinearProgressIndicator(
                        progress = {
                            if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = TvColors.Accent,
                        trackColor = TvColors.BorderIdle
                    )

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        item("play_pause") {
                            TvPillButton(
                                label = if (isPlaying) "暂停" else "播放",
                                accent = true,
                                modifier = Modifier.focusRequester(controlsPrimaryFocus),
                                onClick = {
                                    controlsActivityTick += 1
                                    if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                                }
                            )
                        }
                        item("prev_ep") {
                            TvPillButton(
                                label = "上一集",
                                onClick = {
                                    controlsActivityTick += 1
                                    if (currentEpIndex > 0) {
                                        persistProgress()
                                        currentEpIndex -= 1
                                        loadCurrentEpisode(0L, 0)
                                    } else showToast("已经是第 1 集")
                                }
                            )
                        }
                        item("next_ep") {
                            TvPillButton(
                                label = "下一集",
                                onClick = {
                                    controlsActivityTick += 1
                                    if (currentEpIndex + 1 < episodes.size) {
                                        persistProgress()
                                        currentEpIndex += 1
                                        loadCurrentEpisode(0L, 0)
                                    } else showToast("已经是最后一集")
                                }
                            )
                        }
                        item("episodes") {
                            TvPillButton(
                                label = "选集 (${currentEpIndex + 1}/${episodes.size})",
                                onClick = {
                                    showControls = false
                                    showEpisodeDrawer = true
                                }
                            )
                        }
                        if (isQualityAdjustable) {
                            item("quality") {
                                TvPillButton(
                                    label = "清晰度 ${quality.label}",
                                    onClick = {
                                        showControls = false
                                        showQualityDrawer = true
                                    }
                                )
                            }
                        }
                        val upcomingSeason = nextSeason
                        if (upcomingSeason != null) {
                            item("next_season") {
                                TvPillButton(
                                    label = if (switchingSeason) "切换中..." else "下一季 (${upcomingSeason.label})",
                                    onClick = {
                                        controlsActivityTick += 1
                                        persistProgress()
                                        switchToNextSeason(autoTriggered = false)
                                    }
                                )
                            }
                        }
                        item("speed") {
                            TvPillButton(
                                label = "倍速 ${speed}x",
                                onClick = {
                                    controlsActivityTick += 1
                                    val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
                                    val next = speeds[(speeds.indexOf(speed) + 1) % speeds.size]
                                    speed = next
                                    repository.prefs.playbackSpeed = next
                                    exoPlayer.playbackParameters = PlaybackParameters(next)
                                    showToast("已切换播放速度：${next}x")
                                }
                            )
                        }
                        item("aspect") {
                            TvPillButton(
                                label = aspectMode.label,
                                onClick = {
                                    controlsActivityTick += 1
                                    val modes = AspectMode.entries
                                    val next = modes[(modes.indexOf(aspectMode) + 1) % modes.size]
                                    aspectMode = next
                                    repository.prefs.aspectMode = next
                                    showToast("画面模式：${next.label}")
                                }
                            )
                        }
                        item("exit") {
                            TvPillButton(
                                label = "退出播放",
                                onClick = {
                                    persistProgress()
                                    onExit()
                                }
                            )
                        }
                    }
                }
            }
        }

        // 右侧全集选集抽屉
        AnimatedVisibility(
            visible = showEpisodeDrawer,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(420.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xEE111622))
                    .padding(24.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "全集选集（共 ${episodes.size} 集）",
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    TvPillButton(
                        label = "关闭",
                        modifier = Modifier.focusRequester(drawerCloseFocus),
                        onClick = {
                            showEpisodeDrawer = false
                        }
                    )
                }
                val drawerNextSeason = nextSeason
                if (drawerNextSeason != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    TvPillButton(
                        label = if (switchingSeason) "正在加载下一季..." else "跳至下一季（${drawerNextSeason.label}）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            persistProgress()
                            switchToNextSeason(autoTriggered = false)
                        }
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                LazyVerticalGrid(
                    state = drawerGridState,
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(episodes, key = { it.index }) { ep ->
                        val isCurrent = episodes.getOrNull(currentEpIndex)?.index == ep.index
                        TvPillButton(
                            label = "第${ep.index}集",
                            selected = isCurrent,
                            accent = isCurrent,
                            modifier = if (isCurrent) Modifier.focusRequester(currentEpisodeFocus) else Modifier,
                            onClick = {
                                persistProgress()
                                val targetIdx = episodes.indexOfFirst { it.index == ep.index }
                                if (targetIdx >= 0) {
                                    currentEpIndex = targetIdx
                                    loadCurrentEpisode(0L, 0)
                                    showEpisodeDrawer = false
                                    showControls = false
                                }
                            }
                        )
                    }
                }
            }
        }

        // 右侧清晰度选择抽屉
        AnimatedVisibility(
            visible = showQualityDrawer,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(340.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xEE111622))
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "切换清晰度",
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    TvPillButton(
                        label = "关闭",
                        modifier = Modifier.focusRequester(qualityCloseFocus),
                        onClick = { showQualityDrawer = false }
                    )
                }
                Text(
                    text = "切换后将在当前进度自动无缝续播",
                    color = TvColors.TextSecondary,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                VideoQuality.entries.forEach { q ->
                    val isCurrent = q == quality
                    TvPillButton(
                        label = if (isCurrent) "${q.label}（当前）" else q.label,
                        selected = isCurrent,
                        accent = isCurrent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (isCurrent) Modifier.focusRequester(currentQualityFocus) else Modifier),
                        onClick = {
                            if (q == quality) {
                                showQualityDrawer = false
                            } else {
                                val resumePos = exoPlayer.currentPosition.coerceAtLeast(0L)
                                quality = q
                                repository.prefs.preferredQuality = q
                                showQualityDrawer = false
                                showControls = false
                                showToast("正在切换清晰度：${q.label}")
                                loadCurrentEpisode(seekMs = resumePos, targetLine = 0, targetQuality = q)
                            }
                        }
                    )
                }
            }
        }
    }
}

private fun isProxyStreamUrl(url: String): Boolean =
    url.startsWith("http://127.0.0.1:") && url.contains("/stream/")

private fun applyQualityParam(rawUrl: String, quality: VideoQuality): String {
    if (!isProxyStreamUrl(rawUrl)) return rawUrl
    val qRegex = Regex("([?&])q=[^&]*")
    return if (qRegex.containsMatchIn(rawUrl)) {
        qRegex.replace(rawUrl, "$1q=${quality.code}")
    } else if (rawUrl.contains('?')) {
        "$rawUrl&q=${quality.code}"
    } else {
        "$rawUrl?q=${quality.code}"
    }
}

private fun formatTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%02d:%02d".format(min, sec)
}
