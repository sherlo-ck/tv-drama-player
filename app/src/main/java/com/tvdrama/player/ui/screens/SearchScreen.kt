package com.tvdrama.player.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.source.DramaRepository
import com.tvdrama.player.ui.components.DramaPosterCard
import com.tvdrama.player.ui.components.TvPillButton
import com.tvdrama.player.ui.theme.TvColors
import com.tvdrama.player.util.LanInputServer
import com.tvdrama.player.util.QrCodeGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SearchScreen(
    repository: DramaRepository,
    onSelectSeries: (DramaSeries) -> Unit
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var searchTrigger by remember { mutableIntStateOf(0) }
    var results by remember { mutableStateOf<List<DramaSeries>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(repository.getSearchHistory()) }
    var managingHistory by remember { mutableStateOf(false) }
    var inputFocused by remember { mutableStateOf(false) }
    var editTextRef by remember { mutableStateOf<EditText?>(null) }

    // 手机扫码输字弹窗状态
    var showQrModal by remember { mutableStateOf(false) }
    var qrUrl by remember { mutableStateOf<String?>(null) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var qrError by remember { mutableStateOf<String?>(null) }
    var qrStatusTip by remember { mutableStateOf<String?>(null) }
    val qrCloseFocus = remember { FocusRequester() }

    val hotKeywords = remember { listOf("战神", "重生", "逆袭", "神医", "豪门", "甜宠", "离婚", "千金") }

    fun hideKeyboard() {
        val et = editTextRef ?: return
        val imm = et.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(et.windowToken, 0)
    }

    fun submitSearch(rawKeyword: String, closeQr: Boolean = false) {
        val clean = rawKeyword.replace('\r', ' ').replace('\n', ' ').trim()
        if (clean.isEmpty()) return
        query = clean
        history = repository.addSearchHistory(clean)
        managingHistory = false
        if (closeQr) showQrModal = false
        hideKeyboard()
        searchTrigger += 1
    }

    // 局域网手机扫码输字服务，随弹窗启停并随页面销毁释放
    val lanServer = remember {
        LanInputServer(
            historyProvider = { repository.getSearchHistory() },
            onTextReceived = { received ->
                scope.launch(Dispatchers.Main) {
                    qrStatusTip = "已收到手机输入：$received"
                    submitSearch(received, closeQr = true)
                }
            }
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            lanServer.stop()
        }
    }

    LaunchedEffect(showQrModal) {
        if (showQrModal) {
            qrError = null
            qrStatusTip = null
            val startedUrl = withContext(Dispatchers.IO) {
                runCatching { lanServer.start() }.getOrNull()
            }
            if (startedUrl == null) {
                qrUrl = null
                qrBitmap = null
                qrError = "未检测到电视局域网 IP，请检查 Wi-Fi 或网线连接"
            } else {
                qrUrl = startedUrl
                qrBitmap = withContext(Dispatchers.Default) {
                    runCatching { QrCodeGenerator.generateBitmap(startedUrl, pixelSize = 440) }.getOrNull()
                }
            }
            delay(80L)
            runCatching { qrCloseFocus.requestFocus() }
        }
    }

    LaunchedEffect(query, searchTrigger) {
        val clean = query.trim()
        if (clean.isEmpty()) {
            results = emptyList()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(300L)
        results = repository.search(clean).distinctBy { it.id }
        searching = false
    }

    BackHandler(enabled = showQrModal) {
        showQrModal = false
    }

    Box(modifier = Modifier.fillMaxSize()) {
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
                Text(
                    text = "搜索短剧",
                    color = TvColors.TextPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold
                )
                if (qrStatusTip != null) {
                    Text(
                        text = qrStatusTip.orEmpty(),
                        color = TvColors.Success,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))

            // 使用原生 EditText 完整兼容电视系统输入法（含 TCL/讯飞/搜狗 TV 扫码传字与语音输入）
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (inputFocused) TvColors.SurfaceFocused else TvColors.Surface)
                        .border(
                            width = if (inputFocused) 2.5.dp else 1.dp,
                            color = if (inputFocused) TvColors.BorderFocused else TvColors.BorderIdle,
                            shape = RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    AndroidView(
                        factory = { ctx ->
                            EditText(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                background = null
                                gravity = Gravity.CENTER_VERTICAL
                                setTextColor(Color.White.toArgb())
                                setHintTextColor(TvColors.TextSecondary.toArgb())
                                hint = "输入剧名、标签，或点右侧“手机扫码输入”"
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                                isSingleLine = true
                                maxLines = 1
                                isFocusable = true
                                isFocusableInTouchMode = true
                                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                                imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                                setPadding(0, 0, 0, 0)

                                setOnFocusChangeListener { _, hasFocus ->
                                    inputFocused = hasFocus
                                }

                                setOnKeyListener { view, keyCode, event ->
                                    if (event.action == KeyEvent.ACTION_DOWN) {
                                        when (keyCode) {
                                            KeyEvent.KEYCODE_DPAD_CENTER -> {
                                                view.requestFocus()
                                                val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                                                imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                                                return@setOnKeyListener true
                                            }
                                            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                                submitSearch(text?.toString().orEmpty())
                                                return@setOnKeyListener true
                                            }
                                        }
                                    }
                                    false
                                }

                                setOnEditorActionListener { _, actionId, event ->
                                    val isSubmitAction = actionId == EditorInfo.IME_ACTION_SEARCH ||
                                        actionId == EditorInfo.IME_ACTION_DONE ||
                                        actionId == EditorInfo.IME_ACTION_GO ||
                                        actionId == EditorInfo.IME_ACTION_SEND ||
                                        actionId == EditorInfo.IME_ACTION_NEXT ||
                                        (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                                    if (isSubmitAction) {
                                        submitSearch(text?.toString().orEmpty())
                                        true
                                    } else {
                                        false
                                    }
                                }

                                addTextChangedListener(object : TextWatcher {
                                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                                    override fun afterTextChanged(s: Editable?) {
                                        if (tag == "syncing") return
                                        val raw = s?.toString().orEmpty()
                                        if (raw.contains('\n') || raw.contains('\r')) {
                                            val cleaned = raw.replace('\r', ' ').replace('\n', ' ').trim()
                                            tag = "syncing"
                                            setText(cleaned)
                                            setSelection(cleaned.length)
                                            tag = null
                                            if (cleaned.isNotEmpty()) {
                                                submitSearch(cleaned)
                                            } else {
                                                query = ""
                                            }
                                        } else if (raw != query) {
                                            query = raw
                                        }
                                    }
                                })
                                editTextRef = this
                            }
                        },
                        update = { et ->
                            editTextRef = et
                            val cur = et.text?.toString().orEmpty()
                            if (cur != query) {
                                et.tag = "syncing"
                                et.setText(query)
                                et.setSelection(query.length)
                                et.tag = null
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                TvPillButton(
                    label = "搜索",
                    accent = true,
                    onClick = { submitSearch(query) }
                )
                TvPillButton(
                    label = "手机扫码输入",
                    selected = showQrModal,
                    onClick = {
                        hideKeyboard()
                        showQrModal = true
                    }
                )
                TvPillButton(
                    label = "清空",
                    onClick = {
                        query = ""
                        qrStatusTip = null
                    }
                )
            }

            // 搜索历史记录区域
            if (history.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (managingHistory) "搜索历史（按确认键删除单条）" else "搜索历史",
                        color = TvColors.TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvPillButton(
                            label = if (managingHistory) "完成管理" else "管理历史",
                            selected = managingHistory,
                            onClick = { managingHistory = !managingHistory }
                        )
                        TvPillButton(
                            label = "清空历史",
                            onClick = {
                                history = repository.clearSearchHistory()
                                managingHistory = false
                            }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(history, key = { it }) { item ->
                        TvPillButton(
                            label = if (managingHistory) "$item ×" else item,
                            selected = !managingHistory && query == item,
                            onClick = {
                                if (managingHistory) {
                                    history = repository.removeSearchHistory(item)
                                    if (history.isEmpty()) managingHistory = false
                                } else {
                                    submitSearch(item)
                                }
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "热词",
                    color = TvColors.TextSecondary,
                    fontSize = 13.sp
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(hotKeywords) { kw ->
                        TvPillButton(
                            label = kw,
                            selected = query == kw,
                            onClick = { submitSearch(kw) }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            if (searching) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = TvColors.Accent)
                }
            } else if (results.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (query.isBlank()) "请输入剧名、使用“手机扫码输入”，或点击历史与热词搜索短剧" else "未找到匹配的剧集",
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
                        DramaPosterCard(
                            series = item,
                            onClick = {
                                val clean = query.trim()
                                if (clean.isNotEmpty()) {
                                    history = repository.addSearchHistory(clean)
                                }
                                onSelectSeries(item)
                            }
                        )
                    }
                }
            }
        }

        // 手机扫码输入浮层弹窗
        if (showQrModal) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xCC060910))
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(TvColors.Surface)
                        .border(1.5.dp, TvColors.BorderFocused, RoundedCornerShape(20.dp))
                        .padding(32.dp),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(230.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White),
                        contentAlignment = Alignment.Center
                    ) {
                        val bmp = qrBitmap
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "手机扫码输入二维码",
                                modifier = Modifier.fillMaxSize().padding(8.dp)
                            )
                        } else if (qrError != null) {
                            Text(
                                text = "无法生成二维码",
                                color = Color.DarkGray,
                                fontSize = 14.sp
                            )
                        } else {
                            CircularProgressIndicator(color = TvColors.Accent)
                        }
                    }

                    Column(
                        modifier = Modifier.width(340.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "手机扫码打字传到电视",
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "1. 确保手机与电视连接同一个 Wi-Fi / 路由器\n2. 用手机微信或浏览器扫描左侧二维码\n3. 在手机网页输入剧名并点击发送，电视自动搜索",
                            color = TvColors.TextSecondary,
                            fontSize = 14.sp,
                            lineHeight = 22.sp
                        )
                        if (qrUrl != null) {
                            Text(
                                text = "局域网地址：${qrUrl}",
                                color = TvColors.Accent,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        if (qrError != null) {
                            Text(
                                text = qrError.orEmpty(),
                                color = TvColors.Accent,
                                fontSize = 14.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        TvPillButton(
                            label = "关闭（按返回键也可关闭）",
                            accent = true,
                            modifier = Modifier.focusRequester(qrCloseFocus),
                            onClick = { showQrModal = false }
                        )
                    }
                }
            }
        }
    }
}
