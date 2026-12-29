// SPDX-License-Identifier: GPL-3.0-only
package com.tvdrama.player.data.source.hongguo

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 红果原生协议客户端（单机版）。
 * 整合移植自：
 * - cover.js / search-relevance.js / catalog.js
 * - hongguo-app-catalog.js / hongguo-search.js / hongguo-app-search.js
 * - hongguo.js (官网 SSR 分集解析 + App video_detail 降级)
 * - app-source.js (video_tab 播放取址 + spade 密钥/URL 解密 + 编码选流)
 */
class HongguoApiClient(
    val deviceManager: HongguoDeviceManager,
    private val gson: Gson = Gson()
) {
    data class CatalogCard(
        val seriesId: String,
        val title: String,
        val cover: String,
        val episodeCount: Int,
        val description: String,
        val tags: List<String>
    )

    data class EpisodeItem(
        val vid: String,
        val index: Int,
        val title: String,
        val cover: String,
        val durationSec: Long = 0L
    )

    data class SeriesDetailData(
        val seriesId: String,
        val title: String,
        val cover: String,
        val total: Int,
        val intro: String,
        val tags: List<String>,
        val score: String,
        val episodes: List<EpisodeItem>
    )

    data class SeasonCard(
        val seriesId: String,
        val title: String,
        val cover: String,
        val episodeCount: Int,
        val seasonIndex: Int
    )

    data class PlayVariant(
        val url: String,
        val contentKey: ByteArray?,
        val codec: String,
        val quality: String,
        val width: Int,
        val height: Int,
        val userAgent: String
    )

    data class PlayInfo(
        val vid: String,
        val primary: PlayVariant,
        val variants: List<PlayVariant>,
        val durationSec: Double
    )

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(deviceManager.cookieJar)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    // 目录分页游标会话: category -> (page -> Cursor)
    private data class CatalogCursor(val offset: Int, val sessionId: String)
    private data class CatalogSession(
        val expiresAt: Long,
        val cursors: ConcurrentHashMap<Int, CatalogCursor> = ConcurrentHashMap(),
        val pages: ConcurrentHashMap<Int, List<CatalogCard>> = ConcurrentHashMap()
    )

    private val catalogSessions = ConcurrentHashMap<String, CatalogSession>()

    // App 搜索游标缓存
    private data class SearchCursor(val searchId: String, val passback: String, val nextOffset: Int?)
    private data class SearchSession(val expiresAt: Long, val cursors: ConcurrentHashMap<Int, SearchCursor> = ConcurrentHashMap())
    private val searchSessions = ConcurrentHashMap<String, SearchSession>()

    // 详情与播放条目短期缓存
    private data class CachedEntry<T>(val value: T, val expiresAt: Long)
    private val detailCache = ConcurrentHashMap<String, CachedEntry<SeriesDetailData>>()
    private val seasonsCache = ConcurrentHashMap<String, CachedEntry<List<SeasonCard>>>()
    private val videoModelCache = ConcurrentHashMap<String, CachedEntry<JsonObject>>()
    private val preferredTabByDevice = ConcurrentHashMap<String, String>()
    private val cooldownByDevice = ConcurrentHashMap<String, Long>()

    @Volatile
    private var webOpaqueUntil = 0L

    @Volatile
    private var lastAutoRotateAt = 0L

    // ==================== 1. 封面与搜索相关性工具 ====================

    fun normalizeCover(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        return try {
            val uri = URI(text)
            val scheme = uri.scheme?.lowercase() ?: return text
            if (scheme != "http" && scheme != "https") return text
            val host = uri.host?.lowercase() ?: return text
            val path = uri.rawPath ?: return text
            val trusted = host == "fqnovelpic.com" || host.endsWith(".fqnovelpic.com") ||
                host == "byteimg.com" || host.endsWith(".byteimg.com")
            if (!trusted || !path.startsWith("/novel-pic/")) return text
            val basePath = path.substringBefore('~').replace(Regex("\\.(heic|jpeg|jpg|png|webp)$", RegexOption.IGNORE_CASE), "")
            "https://p3-novel.byteimg.com$basePath~tplv-shrink:640:0.image"
        } catch (_: Throwable) {
            text
        }
    }

    private fun cleanText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return raw
            .replace(Regex("<[^>]*>"), "")
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .replace("&#039;", "'", ignoreCase = true)
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun cleanEscapedUrl(raw: String?): String =
        raw.orEmpty()
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\/", "/")
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("&amp;", "&")
            .trim()

    private fun normText(raw: String?): String =
        Normalizer.normalize(cleanText(raw), Normalizer.Form.NFKC).lowercase()

    private fun matchesSearchKeyword(keyword: String, vararg fields: String?): Boolean {
        val terms = normText(keyword).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return true
        val combined = fields.joinToString(" ") { normText(it) }
        return terms.all { combined.contains(it) }
    }

    // ==================== 2. App 目录与榜单 (hongguo-app-catalog.js) ====================

    suspend fun browseCatalog(category: String = "hot-drama", page: Int = 1): List<CatalogCard> = withContext(Dispatchers.IO) {
        val pg = page.coerceIn(1, 50)
        val cat = if (category == "all" || category.isBlank()) "hot-drama" else category
        val isRank = RANKS.containsKey(cat)
        if (!isRank && !CATEGORIES.containsKey(cat)) return@withContext emptyList()

        val now = System.currentTimeMillis()
        var session = catalogSessions[cat]
        if (session == null || session.expiresAt <= now) {
            session = CatalogSession(expiresAt = now + 120_000L).apply {
                cursors[1] = CatalogCursor(0, "")
            }
            catalogSessions[cat] = session
        }

        // 若跳过前面页，先顺序补齐游标
        if (pg > 1 && !session.cursors.containsKey(pg)) {
            for (p in 1 until pg) {
                if (!session.cursors.containsKey(p + 1)) {
                    val step = runCatching { fetchCatalogPage(cat, p, session) }.getOrNull().orEmpty()
                    if (step.isEmpty()) break
                }
            }
        }

        val cached = session.pages[pg]
        if (cached != null) return@withContext cached

        try {
            val res = fetchCatalogPage(cat, pg, session)
            if (res.isNotEmpty()) return@withContext res
        } catch (e: Throwable) {
            Log.w(TAG, "App 目录获取失败 category=$cat page=$pg: ${e.message}")
        }

        // 热门总榜降级到“热播”搜索兜底
        if (cat == "hot-drama") {
            return@withContext runCatching { search("热播", pg) }.getOrDefault(emptyList())
        }
        emptyList()
    }

    private suspend fun fetchCatalogPage(cat: String, pg: Int, session: CatalogSession): List<CatalogCard> {
        val cursor = session.cursors[pg] ?: return emptyList()
        val device = deviceManager.getOrRegisterDevice(httpClient)
        val ranking = RANKS[cat]
        val baseDeviceParams = baseMetadataDeviceParams(device)

        val apiPath: String
        val queryParams = LinkedHashMap<String, String>()
        var postBody: ByteArray? = null

        if (ranking != null) {
            apiPath = "/reading/bookapi/bookmall/cell/change/v"
            queryParams["tab_type"] = if (pg == 1) "26" else "18"
            queryParams["client_req_type"] = "2"
            queryParams["client_template"] = "2"
            queryParams["background_selected_items"] = ""
            queryParams["category_id"] = "0"
            queryParams["limit"] = "20"
            queryParams["cell_sub_id"] = "0"
            queryParams["gender"] = "2"
            queryParams["cell_id"] = "7470092475068071998"
            queryParams["selected_items"] = ranking.first
            queryParams["sub_selected_items"] = ranking.second
            queryParams["panel_selected_items"] = ""
            queryParams["offset"] = cursor.offset.toString()
            queryParams["session_id"] = cursor.sessionId
            queryParams["filter_ids"] = ""
            queryParams["unlimited_selector_change_type"] = "0"
        } else {
            val catPair = CATEGORIES[cat]!!
            apiPath = "/reading/distribution/category/landpage/v/"
            val selectItems = JsonObject().apply {
                add("genre", JsonArray().apply { add(catPair.second) })
                add("sort", JsonArray().apply { add("hot_score") })
                add("category_dim_theme", JsonArray())
                add("category_dim_role", JsonArray())
                add("category_dim_epoch", JsonArray())
                add("gender", JsonArray())
                add("online_time", JsonArray())
                add("creation_status", JsonArray())
            }
            val bodyObj = JsonObject().apply {
                addProperty("filter_ids", "")
                addProperty("req_scene", catPair.first)
                addProperty("offset", cursor.offset)
                addProperty("need_selector_panel", pg == 1)
                addProperty("limit", 15)
                add("select_items", selectItems)
                addProperty("session_id", cursor.sessionId)
                addProperty("req_type", if (pg == 1) "default" else "only_content")
                addProperty("client_req_type", 3)
            }
            postBody = gson.toJson(bodyObj).toByteArray(Charsets.UTF_8)
        }
        queryParams.putAll(baseDeviceParams)

        val signed = HongguoSigners.V3Signer.signV3Request(
            baseUrl = "https://api5-normal-sinfonlineb.fqnovel.com$apiPath",
            params = queryParams,
            body = postBody,
            deviceId = device.deviceId,
            versionName = "7.3.5.32",
            userAgent = METADATA_UA,
            extraHeaders = mapOf(
                "Accept-Encoding" to "identity",
                "x-ss-dp" to "8662",
                "x-tt-store-region" to "cn",
                "x-tt-store-region-src" to "did"
            )
        )

        val root = executeJson(signed, method = if (ranking != null) "GET" else "POST", guardKeys = listOf("series_id", "vid"))
        if (root.intOrDefault("code", -1) != 0) throw IllegalStateException("App 目录返回错误码")
        val data = root.objOrNull("data") ?: throw IllegalStateException("App 目录缺少 data")

        val rows = mutableListOf<JsonObject>()
        var hasMore = false
        var nextOffset = -1
        var nextSessionId = ""

        if (ranking != null) {
            val view = data.objOrNull("cell_view") ?: throw IllegalStateException("App 榜单结构异常")
            val cells = view.arrayOrNull("cell_data") ?: JsonArray()
            for (cellEl in cells) {
                val cell = cellEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val vd = cell.get("video_data") ?: continue
                when {
                    vd.isJsonArray -> vd.asJsonArray.forEach { el -> if (el.isJsonObject) rows += el.asJsonObject }
                    vd.isJsonObject -> rows += vd.asJsonObject
                }
            }
            hasMore = (data.boolOrNull("has_more") ?: view.boolOrNull("has_more")) == true
            nextOffset = data.intOrDefault("next_offset", view.intOrDefault("next_offset", -1))
            nextSessionId = data.strOrEmpty("session_id").ifEmpty { view.strOrEmpty("session_id") }
        } else {
            val vArr = data.arrayOrNull("video_data") ?: JsonArray()
            for (el in vArr) if (el.isJsonObject) rows += el.asJsonObject
            hasMore = data.boolOrNull("has_more") == true
            nextOffset = data.intOrDefault("next_offset", -1)
            nextSessionId = data.strOrEmpty("session_id")
        }

        val liveAction = cat == "real-drama" || cat == "hot-real-drama"
        val allowedTypes = when {
            cat == "hot-drama" -> setOf(1, 1004)
            liveAction -> setOf(1)
            else -> setOf(1004)
        }

        val seen = HashSet<String>()
        val cards = mutableListOf<CatalogCard>()
        for (v in rows) {
            val id = v.strOrEmpty("series_id")
            val title = cleanText(v.strOrEmpty("title").ifEmpty { v.strOrEmpty("series_title") }.ifEmpty { v.strOrEmpty("series_name") })
            val contentType = v.intOrDefault("content_type", -1)
            if (!Regex("^\\d{1,30}$").matches(id) || title.isEmpty() || !seen.add(id) || !allowedTypes.contains(contentType)) {
                continue
            }
            val tags = v.arrayOrNull("sub_title_list")
                ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject?.strOrEmpty("content")?.let(::cleanText) }
                ?.filter { it.isNotEmpty() }
                ?.take(4)
                .orEmpty()
            cards += CatalogCard(
                seriesId = id,
                title = title,
                cover = normalizeCover(v.strOrEmpty("cover")),
                episodeCount = v.intOrDefault("episode_cnt", 0),
                description = cleanText(v.strOrEmpty("video_desc").ifEmpty { v.strOrEmpty("series_intro") }),
                tags = tags
            )
        }

        session.pages[pg] = cards
        if (hasMore && nextOffset > cursor.offset && nextSessionId.isNotEmpty() && pg < 50) {
            session.cursors[pg + 1] = CatalogCursor(nextOffset, nextSessionId)
        }
        return cards
    }

    // ==================== 3. 搜索：官网优先 + App 降级 ====================

    suspend fun search(keyword: String, page: Int = 1): List<CatalogCard> = withContext(Dispatchers.IO) {
        val kw = Normalizer.normalize(keyword.trim(), Normalizer.Form.NFKC)
        if (kw.isEmpty()) return@withContext emptyList()
        val pg = page.coerceIn(1, 50)

        // 通道 1: 官网 JSON 搜索接口
        runCatching { searchWeb(kw, pg) }
            .onSuccess { if (it.isNotEmpty()) return@withContext it }
            .onFailure { Log.w(TAG, "官网搜索失败，降级 App 搜索: ${it.message}") }

        // 通道 2: App 签名搜索接口
        runCatching { searchApp(kw, pg) }
            .onFailure { Log.w(TAG, "App 搜索失败: ${it.message}") }
            .getOrDefault(emptyList())
    }

    private fun searchWeb(keyword: String, page: Int): List<CatalogCard> {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val url = "$SITE_ORIGIN/api/search/result?aid=8662&query=$encoded&page=$page"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Referer", "$SITE_ORIGIN/")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || raw.isBlank()) throw IllegalStateException("官网搜索 HTTP ${resp.code}")
            val guarded = HongguoDeviceManager.guardBigIds(raw, listOf("series_id"))
            val obj = gson.fromJson(guarded, JsonObject::class.java)
            val list = obj.arrayOrNull("searchList") ?: throw IllegalStateException("缺少 searchList")

            val seen = HashSet<String>()
            val out = mutableListOf<CatalogCard>()
            for (el in list) {
                val item = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val vd = item.objOrNull("video_data")?.takeIf { it.size() > 0 } ?: item
                val id = vd.strOrEmpty("series_id").ifEmpty { item.strOrEmpty("series_id") }.ifEmpty { item.strOrEmpty("keyword") }
                val title = cleanText(
                    vd.strOrEmpty("series_name")
                        .ifEmpty { vd.strOrEmpty("series_title") }
                        .ifEmpty { item.strOrEmpty("name") }
                        .ifEmpty { vd.strOrEmpty("title") }
                )
                if (!Regex("^\\d{6,}$").matches(id) || title.isEmpty() || !seen.add(id)) continue
                val intro = cleanText(vd.strOrEmpty("series_intro"))
                val tags = extractTagStrings(vd)
                val celNames = vd.arrayOrNull("celebrities")
                    ?.mapNotNull { it.takeIf { c -> c.isJsonObject }?.asJsonObject?.strOrEmpty("nickname") }
                    ?.joinToString(" ")
                if (!matchesSearchKeyword(keyword, title, item.strOrEmpty("name"), vd.strOrEmpty("alias_name"), intro, tags.joinToString(" "), celNames)) {
                    continue
                }
                val epCount = vd.intOrDefault("episode_cnt", 0).takeIf { it > 0 }
                    ?: Regex("(\\d+)\\s*集").find(vd.strOrEmpty("episode_right_text"))?.groupValues?.get(1)?.toIntOrNull()
                    ?: 0
                out += CatalogCard(
                    seriesId = id,
                    title = title,
                    cover = normalizeCover(cleanEscapedUrl(vd.strOrEmpty("series_cover").ifEmpty { vd.strOrEmpty("cover") })),
                    episodeCount = epCount,
                    description = intro,
                    tags = tags
                )
            }
            return out
        }
    }

    private suspend fun searchApp(keyword: String, page: Int): List<CatalogCard> {
        val device = deviceManager.getOrRegisterDevice(httpClient)
        val now = System.currentTimeMillis()
        var session = searchSessions[keyword]
        if (page == 1 || session == null || session.expiresAt <= now) {
            session = SearchSession(expiresAt = now + 120_000L)
            searchSessions[keyword] = session
        }
        val cursor = session.cursors[page]
        val params = linkedMapOf<String, String>()
        params.putAll(baseSearchDeviceParams(device))
        params["query"] = keyword.take(80)
        params["count"] = "20"
        params["tab_type"] = "29"
        params["bookshelf_search_plan"] = "4"
        params["search_source"] = "1"
        params["tab_name"] = "feed"
        params["bookstore_tab"] = "16"
        params["use_correct"] = "true"
        params["user_is_login"] = "0"
        if (!cursor?.searchId.isNullOrEmpty()) params["search_id"] = cursor!!.searchId
        if (!cursor?.passback.isNullOrEmpty()) params["passback"] = cursor!!.passback
        params["offset"] = (cursor?.nextOffset ?: ((page - 1) * 20)).toString()

        val signed = HongguoSigners.V3Signer.signV3Request(
            baseUrl = "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            params = params,
            body = null,
            deviceId = device.deviceId,
            versionName = "7.3.9.32",
            userAgent = SEARCH_UA,
            extraHeaders = mapOf(
                "Accept" to "application/json; charset=utf-8,application/x-protobuf",
                "x-tt-request-tag" to "t=0;n=0",
                "passport-sdk-version" to "50561"
            )
        )

        val root = executeJson(signed, method = "GET", guardKeys = listOf("series_id", "vid"))
        if (root.intOrDefault("code", 0) != 0) throw IllegalStateException("App 搜索业务错误")
        val tabs = root.arrayOrNull("search_tabs") ?: root.objOrNull("data")?.arrayOrNull("search_tabs")
            ?: throw IllegalStateException("App 搜索缺少 search_tabs")

        val tab = findSearchTab(tabs, 29) ?: findSearchTab(tabs, 11) ?: return emptyList()
        val dataArr = tab.arrayOrNull("data") ?: JsonArray()
        val seen = HashSet<String>()
        val out = mutableListOf<CatalogCard>()

        for (cellEl in dataArr) {
            val cell = cellEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val candidates = extractSearchCandidates(cell)
            for ((srcCell, video) in candidates) {
                if (video.intOrDefault("content_type", 0) == 1003) continue
                val id = video.strOrEmpty("series_id")
                if (!Regex("^\\d{1,30}$").matches(id) || !seen.add(id)) continue
                val hl = srcCell.objOrNull("search_high_light")
                val baseTitle = cleanText(
                    hl?.objOrNull("title")?.strOrEmpty("text")
                        ?.ifEmpty { video.strOrEmpty("title") }
                        ?.ifEmpty { srcCell.strOrEmpty("cell_name") }
                )
                val aliasTitle = cleanText(
                    hl?.objOrNull("alias_name")?.strOrEmpty("text")?.ifEmpty { video.strOrEmpty("alias_name") }
                )
                val title = if (baseTitle.isNotEmpty() && aliasTitle.isNotEmpty() &&
                    (aliasTitle.startsWith(baseTitle) || aliasTitle.endsWith(baseTitle))
                ) aliasTitle else baseTitle
                if (title.isEmpty()) continue

                val intro = cleanText(
                    video.strOrEmpty("series_intro")
                        .ifEmpty { video.strOrEmpty("video_desc") }
                        .ifEmpty { srcCell.strOrEmpty("series_intro") }
                )
                val tags = extractTagStrings(video)
                if (!matchesSearchKeyword(keyword, title, video.strOrEmpty("alias_name"), intro, tags.joinToString(" "))) {
                    continue
                }
                out += CatalogCard(
                    seriesId = id,
                    title = title,
                    cover = normalizeCover(video.strOrEmpty("cover")),
                    episodeCount = video.intOrDefault("episode_cnt", video.intOrDefault("episode_count", 0)),
                    description = intro,
                    tags = tags
                )
            }
        }

        if (tab.boolOrNull("has_more") == true) {
            val nextOff = tab.intOrDefault("next_offset", -1).takeIf { it >= 0 }
            session.cursors[page + 1] = SearchCursor(tab.strOrEmpty("search_id"), tab.strOrEmpty("passback"), nextOff)
        }
        return out
    }

    private fun findSearchTab(tabs: JsonArray, targetType: Int): JsonObject? {
        for (el in tabs) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (obj.intOrDefault("tab_type", -1) == targetType) return obj
        }
        return null
    }

    private fun extractSearchCandidates(cell: JsonObject): List<Pair<JsonObject, JsonObject>> {
        val list = mutableListOf<Pair<JsonObject, JsonObject>>()
        findFirstPlayableVideo(cell)?.let { list += cell to it }
        val lynxEl = cell.get("lynx_data")
        val lynxObj = when {
            lynxEl == null || lynxEl.isJsonNull -> null
            lynxEl.isJsonObject -> lynxEl.asJsonObject
            lynxEl.isJsonPrimitive && lynxEl.asJsonPrimitive.isString ->
                runCatching { gson.fromJson(lynxEl.asString, JsonObject::class.java) }.getOrNull()
            else -> null
        }
        val subCells = lynxObj?.arrayOrNull("cell_data") ?: cell.arrayOrNull("cell_data")
        if (subCells != null) {
            for (sc in subCells) {
                val sub = sc.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                findFirstPlayableVideo(sub)?.let { list += sub to it }
            }
        }
        return list
    }

    private fun findFirstPlayableVideo(cell: JsonObject): JsonObject? {
        val arr = cell.arrayOrNull("video_data") ?: return null
        for (el in arr) {
            val v = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (Regex("^\\d{1,30}$").matches(v.strOrEmpty("series_id"))) return v
        }
        return null
    }

    // ==================== 4. 剧集详情与分集列表：官网 SSR + App v5 降级 ====================

    suspend fun fetchEpisodeList(seriesId: String): SeriesDetailData = withContext(Dispatchers.IO) {
        val sid = seriesId.trim()
        require(Regex("^\\d{1,30}$").matches(sid)) { "无效的剧集编号: $sid" }
        val cached = detailCache[sid]
        if (cached != null && cached.expiresAt > System.currentTimeMillis()) return@withContext cached.value

        var webErr: Throwable? = null
        if (System.currentTimeMillis() >= webOpaqueUntil) {
            try {
                val webDetail = fetchEpisodeListFromWeb(sid)
                detailCache[sid] = CachedEntry(webDetail, System.currentTimeMillis() + 60_000L)
                return@withContext webDetail
            } catch (e: Throwable) {
                webErr = e
                if (e.message?.contains("加密编号") == true) {
                    webOpaqueUntil = System.currentTimeMillis() + 5 * 60_000L
                }
                Log.w(TAG, "官网分集未命中 seriesId=$sid，降级 App video_detail: ${e.message}")
            }
        }

        try {
            val appDetail = fetchEpisodeListFromApp(sid)
            detailCache[sid] = CachedEntry(appDetail, System.currentTimeMillis() + 60_000L)
            return@withContext appDetail
        } catch (appErr: Throwable) {
            throw IllegalStateException("获取分集失败：官网(${webErr?.message ?: "跳过"})；App(${appErr.message})", appErr)
        }
    }

    private suspend fun fetchEpisodeListFromWeb(sid: String): SeriesDetailData = coroutineScope {
        val urls = listOf(
            "$SITE_ORIGIN/player/$sid",
            "$SITE_ORIGIN/detail?series_id=$sid"
        )
        val tasks = urls.map { url ->
            async(Dispatchers.IO) {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", WEB_UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .header("Referer", "$SITE_ORIGIN/")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val html = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || html.isBlank()) throw IllegalStateException("HTTP ${resp.code}")
                    parseEpisodeListHtml(html, sid)
                }
            }
        }
        var lastError: Throwable? = null
        for (task in tasks) {
            try {
                return@coroutineScope task.await()
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("官网分集加载失败")
    }

    private fun readRouterDataJson(html: String): JsonObject {
        val match = Regex("(?:window\\.)?_ROUTER_DATA\\s*=\\s*\\{").find(html)
            ?: throw IllegalStateException("官网页面缺少 _ROUTER_DATA")
        val start = match.range.last
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in start until html.length) {
            val ch = html[i]
            if (quoted) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') quoted = false
            } else when (ch) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> if (--depth == 0) {
                    val jsonStr = HongguoDeviceManager.guardBigIds(html.substring(start, i + 1), listOf("series_id", "vid"))
                    return gson.fromJson(jsonStr, JsonObject::class.java)
                }
            }
        }
        throw IllegalStateException("官网 _ROUTER_DATA 不完整")
    }

    private fun parseEpisodeListHtml(html: String, sid: String): SeriesDetailData {
        val router = readRouterDataJson(html)
        val loaderData = router.objOrNull("loaderData") ?: throw IllegalStateException("缺少 loaderData")
        val pageData = loaderData.objOrNull("player_(series_id)/page")
            ?: loaderData.objOrNull("player_(series_id)/(vid)/page")
            ?: loaderData.objOrNull("detail_page")
            ?: throw IllegalStateException("缺少剧集页数据")
        val detail = pageData.objOrNull("seriesDetail") ?: throw IllegalStateException("缺少 seriesDetail")
        if (detail.strOrEmpty("series_id") != sid) throw IllegalStateException("官网返回的剧集 ID 不一致")

        val vidArr = detail.arrayOrNull("vid_list") ?: throw IllegalStateException("缺少 vid_list")
        val vids = vidArr.map { it.asString.trim() }
        if (vids.any { Regex("^v\\d+_", RegexOption.IGNORE_CASE).containsMatchIn(it) }) {
            throw IllegalStateException("官网分集使用加密编号")
        }
        if (vids.isEmpty() || vids.any { !Regex("^\\d{1,30}$").matches(it) }) {
            throw IllegalStateException("官网分集列表异常")
        }

        val title = detail.strOrEmpty("series_name").ifEmpty { "未命名短剧" }
        val cover = normalizeCover(detail.strOrEmpty("series_cover"))
        val intro = detail.strOrEmpty("series_intro")
        val tags = detail.arrayOrNull("tags")?.mapNotNull { it.asString.trim().takeIf { s -> s.isNotEmpty() } }.orEmpty()
        val rating = pageData.objOrNull("seriesSocialInfo")?.strOrEmpty("rating").orEmpty().ifEmpty { "9.5" }

        val episodes = vids.mapIndexed { idx, vid ->
            EpisodeItem(vid = vid, index = idx + 1, title = "第${idx + 1}集", cover = cover)
        }
        return SeriesDetailData(
            seriesId = sid,
            title = title,
            cover = cover,
            total = episodes.size,
            intro = intro,
            tags = tags,
            score = rating,
            episodes = episodes
        )
    }

    private suspend fun fetchEpisodeListFromApp(sid: String): SeriesDetailData {
        val device = deviceManager.getOrRegisterDevice(httpClient)
        val bizParam = JsonObject().apply {
            addProperty("caller_scene", "single_col")
            addProperty("detail_page_version", 0)
            addProperty("from_video_id", "")
            addProperty("need_all_video_definition", false)
            addProperty("need_mp4_align", false)
            addProperty("source", 4)
            addProperty("video_id_type", 1)
        }
        val bodyJson = JsonObject().apply {
            addProperty("series_id", sid)
            add("biz_param", bizParam)
        }
        val gzBody = HongguoDeviceManager.gzip(gson.toJson(bodyJson).toByteArray(Charsets.UTF_8))

        var lastError: Throwable? = null

        // 1) 优先用真机 V5 签名请求 /novel/player/video_detail/v1/（多机房回退）
        val v5Values = linkedMapOf(
            "aid" to "8662", "app_name" to "novelread",
            "version_code" to "74532", "version_name" to "7.4.5.32",
            "update_version_code" to "74532", "manifest_version_code" to "74532",
            "os" to "android", "ssmix" to "a", "channel" to "update_64",
            "device_platform" to "android", "device_type" to "25053RT47C",
            "device_brand" to "Redmi", "os_version" to "16", "os_api" to "36",
            "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
            "iid" to device.iid, "cdid" to device.cdid, "device_id" to device.deviceId
        )
        for (detailApi in DETAIL_APIS) {
            try {
                val signed = HongguoSigners.V5Signer.signPlaybackV5(detailApi, v5Values, gzBody)
                val headers = LinkedHashMap(signed.headers).apply {
                    put("User-Agent", APP_DETAIL_UA)
                    put("Accept", "application/json")
                    put("Content-Encoding", "gzip")
                }
                val resp = executeJson(signed.copy(headers = headers), method = "POST", guardKeys = listOf("series_id", "vid"))
                return parseAppDetailResponse(sid, resp)
            } catch (e: Throwable) {
                lastError = e
                Log.w(TAG, "App V5 分集请求失败 ($detailApi): ${e.message}")
            }
        }

        // 2) 降级用 V3 签名请求 /novel/player/video_detail/v1/；若新设备遇 110001 则自动回退基准设备兜底
        val candidateDevices = buildList {
            add(device)
            if (device.deviceId != HongguoDeviceManager.DEFAULT_VERIFIED_DEVICE.deviceId) {
                add(HongguoDeviceManager.DEFAULT_VERIFIED_DEVICE)
            }
        }
        for (candDevice in candidateDevices) {
            val isFallbackDevice = candDevice.deviceId != device.deviceId
            for (detailApi in DETAIL_APIS) {
                try {
                    val extraHeaders = linkedMapOf(
                        "Content-Encoding" to "gzip",
                        "x-ss-dp" to "8662",
                        "x-tt-store-region" to "cn",
                        "x-tt-store-region-src" to "did"
                    )
                    if (isFallbackDevice) {
                        extraHeaders["Cookie"] = candDevice.cookie
                    }
                    val signed = HongguoSigners.V3Signer.signV3Request(
                        baseUrl = detailApi,
                        params = baseMetadataDeviceParams(candDevice),
                        body = gzBody,
                        deviceId = candDevice.deviceId,
                        versionName = "7.3.5.32",
                        userAgent = METADATA_UA,
                        extraHeaders = extraHeaders
                    )
                    val resp = executeJson(signed, method = "POST", guardKeys = listOf("series_id", "vid"))
                    return parseAppDetailResponse(sid, resp)
                } catch (e: Throwable) {
                    lastError = e
                    Log.w(TAG, "App V3 分集请求失败 ($detailApi, fallback=$isFallbackDevice): ${e.message}")
                }
            }
        }

        throw lastError ?: IllegalStateException("App 详情分集加载失败")
    }

    private fun parseAppDetailResponse(sid: String, resp: JsonObject): SeriesDetailData {
        val code = resp.intOrDefault("code", resp.intOrDefault("Code", -1))
        if (code != 0) throw IllegalStateException("App 详情返回错误码 $code")
        val videoData = resp.objOrNull("data")?.objOrNull("video_data") ?: throw IllegalStateException("缺少 video_data")
        val rows = videoData.arrayOrNull("video_list") ?: throw IllegalStateException("缺少 video_list")

        val seriesTitle = videoData.strOrEmpty("series_title").ifEmpty { "未命名短剧" }
        val seriesCover = normalizeCover(
            videoData.strOrEmpty("series_cover")
                .ifEmpty { videoData.strOrEmpty("cover_url") }
                .ifEmpty { videoData.strOrEmpty("cover") }
        )
        val seenVids = HashSet<String>()
        val episodes = mutableListOf<EpisodeItem>()
        for (i in 0 until rows.size()) {
            val item = rows[i].takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val vid = item.strOrEmpty("vid")
            if (!Regex("^\\d{1,30}$").matches(vid) || !seenVids.add(vid)) continue
            val idx = item.intOrDefault("vid_index", i + 1).coerceAtLeast(1)
            val rawTitle = cleanText(item.strOrEmpty("title"))
            val epTitle = if (rawTitle.isEmpty() || rawTitle.length > 24) "第${idx}集" else rawTitle
            val epCover = normalizeCover(
                item.strOrEmpty("cover_url")
                    .ifEmpty { item.strOrEmpty("episode_cover") }
                    .ifEmpty { item.strOrEmpty("cover") }
                    .ifEmpty { item.strOrEmpty("series_cover") }
            ).ifEmpty { seriesCover }
            val durSec = item.intOrDefault("duration", 0).toLong().coerceAtLeast(0L)
            episodes += EpisodeItem(vid = vid, index = idx, title = epTitle, cover = epCover, durationSec = durSec)
        }
        episodes.sortBy { it.index }
        if (episodes.isEmpty()) throw IllegalStateException("App 详情分集为空")

        return SeriesDetailData(
            seriesId = sid,
            title = seriesTitle,
            cover = seriesCover.ifEmpty { episodes.first().cover },
            total = episodes.size,
            intro = cleanText(videoData.strOrEmpty("series_intro")),
            tags = emptyList(),
            score = "9.5",
            episodes = episodes
        )
    }

    /**
     * 查询红果官方“同 IP 系列剧（多季）”列表。
     * 接口为 GET /reading/bookapi/plan/v1/ (from=single_col_same_ip_series, show_type=547)。
     * 单季剧返回业务码 101116 或无 547 cell 时返回空列表。
     */
    suspend fun fetchSeriesSeasons(seriesId: String): List<SeasonCard> = withContext(Dispatchers.IO) {
        val sid = seriesId.trim()
        if (!Regex("^\\d{1,30}$").matches(sid)) return@withContext emptyList()
        val now = System.currentTimeMillis()
        seasonsCache[sid]?.let { hit ->
            if (hit.expiresAt > now) return@withContext hit.value
        }

        val device = deviceManager.getOrRegisterDevice(httpClient)
        val candidates = buildList {
            add(device)
            if (device.deviceId != HongguoDeviceManager.DEFAULT_VERIFIED_DEVICE.deviceId) {
                add(HongguoDeviceManager.DEFAULT_VERIFIED_DEVICE)
            }
        }
        val sessionUuid = UUID.randomUUID().toString()

        for (candDevice in candidates) {
            val isFallback = candDevice.deviceId != device.deviceId
            for (planApi in PLAN_APIS) {
                try {
                    val params = LinkedHashMap<String, String>()
                    params.putAll(baseSearchDeviceParams(candDevice))
                    params["book_id"] = sid
                    params["from"] = "single_col_same_ip_series"
                    params["scene"] = "10"
                    params["session_uuid"] = sessionUuid
                    params["user_is_login"] = "0"
                    params["filter_ids"] = sid

                    val extraHeaders = linkedMapOf(
                        "x-ss-dp" to "8662",
                        "x-tt-store-region" to "cn",
                        "x-tt-store-region-src" to "did"
                    )
                    if (isFallback) extraHeaders["Cookie"] = candDevice.cookie

                    val signed = HongguoSigners.V3Signer.signV3Request(
                        baseUrl = planApi,
                        params = params,
                        body = null,
                        deviceId = candDevice.deviceId,
                        versionName = "7.3.9.32",
                        userAgent = SEARCH_UA,
                        extraHeaders = extraHeaders
                    )
                    val root = executeJson(signed, method = "GET", guardKeys = listOf("series_id", "book_id"))
                    val code = root.intOrDefault("code", root.intOrDefault("Code", 0))
                    // 101116 表示该剧没有系列其他季，直接缓存空结果
                    if (code == 101116) {
                        seasonsCache[sid] = CachedEntry(emptyList(), now + 180_000L)
                        return@withContext emptyList()
                    }
                    if (code != 0) continue

                    val dataArr = root.arrayOrNull("data") ?: JsonArray()
                    val seen = HashSet<String>()
                    val result = mutableListOf<SeasonCard>()
                    for (cellEl in dataArr) {
                        val cell = cellEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val showType = cell.intOrDefault("show_type", -1)
                        if (showType != SHOW_TYPE_SERIES_SEASONS) continue
                        val rows = cell.arrayOrNull("video_data") ?: continue
                        for (rowEl in rows) {
                            val row = rowEl.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            val id = row.strOrEmpty("series_id")
                            if (!Regex("^\\d{1,30}$").matches(id) || !seen.add(id)) continue
                            val title = cleanText(
                                row.strOrEmpty("title")
                                    .ifEmpty { row.strOrEmpty("series_title") }
                                    .ifEmpty { row.strOrEmpty("series_name") }
                            )
                            if (title.isEmpty()) continue
                            result += SeasonCard(
                                seriesId = id,
                                title = title,
                                cover = normalizeCover(row.strOrEmpty("cover").ifEmpty { row.strOrEmpty("series_cover") }),
                                episodeCount = row.intOrDefault("episode_cnt", 0),
                                seasonIndex = row.intOrDefault("season_index", 0)
                            )
                        }
                    }
                    seasonsCache[sid] = CachedEntry(result, now + 180_000L)
                    return@withContext result
                } catch (e: Throwable) {
                    Log.w(TAG, "查询官方多季列表失败 ($planApi, fallback=$isFallback): ${e.message}")
                }
            }
        }
        emptyList()
    }

    // ==================== 5. 播放取址与 Spade 解密 (app-source.js) ====================

    suspend fun fetchPlayInfo(
        vid: String,
        allowHevc: Boolean = true,
        quality: String = "auto",
        forceRefresh: Boolean = false
    ): PlayInfo = withContext(Dispatchers.IO) {
        val cleanVid = vid.trim()
        require(Regex("^\\d{1,30}$").matches(cleanVid)) { "无效的分集编号" }

        if (!forceRefresh) {
            val cached = videoModelCache[cleanVid]
            if (cached != null && cached.expiresAt > System.currentTimeMillis()) {
                runCatching { return@withContext parseVideoModel(cleanVid, cached.value, allowHevc, quality) }
                    .onFailure { videoModelCache.remove(cleanVid) }
            }
        } else {
            videoModelCache.remove(cleanVid)
        }

        try {
            val model = resolveVideoModel(cleanVid)
            return@withContext parseVideoModel(cleanVid, model, allowHevc, quality)
        } catch (err: Throwable) {
            val now = System.currentTimeMillis()
            val shouldRotate = (err.message?.contains("空响应") == true || err.message?.contains("风控冷却") == true) &&
                (now - lastAutoRotateAt >= 30_000L)
            if (shouldRotate) {
                lastAutoRotateAt = now
                Log.w(TAG, "播放通道遇设备限流，自动更换匿名设备并重试 vid=$cleanVid")
                runCatching { deviceManager.rotateDevice(httpClient) }
                val retryModel = resolveVideoModel(cleanVid)
                return@withContext parseVideoModel(cleanVid, retryModel, allowHevc, quality)
            }
            throw err
        }
    }

    fun clearPlayCache(vid: String? = null) {
        if (vid != null) videoModelCache.remove(vid)
        else {
            videoModelCache.clear()
            preferredTabByDevice.clear()
            cooldownByDevice.clear()
        }
    }

    private suspend fun resolveVideoModel(vid: String): JsonObject {
        val device = deviceManager.getOrRegisterDevice(httpClient)
        val devKey = device.key()
        val cooldownUntil = cooldownByDevice[devKey] ?: 0L
        if (cooldownUntil > System.currentTimeMillis()) {
            throw IllegalStateException("上游风控冷却中，稍后自动恢复")
        }

        val orderedV5Apis = buildList {
            val pref = preferredTabByDevice[devKey]
            if (pref != null && PLAYBACK_V5_APIS.contains(pref)) add(pref)
            for (api in PLAYBACK_V5_APIS) if (!contains(api)) add(api)
        }
        val orderedTabApis = buildList {
            val pref = preferredTabByDevice[devKey]
            if (pref != null && TAB_APIS.contains(pref)) add(pref)
            for (api in TAB_APIS) if (!contains(api)) add(api)
        }

        var lastError: Throwable? = null
        var allEmpty = true

        suspend fun attemptPlaybackV5(apis: List<String>, targetDevice: HongguoDeviceManager.DeviceIdentity, forceCookie: Boolean = false): JsonObject? {
            val bizParam = JsonObject().apply {
                addProperty("detail_page_version", 0)
                addProperty("device_level", 1)
                addProperty("disable_digg_stat", false)
                addProperty("disable_video_relate_book", false)
                addProperty("need_all_video_definition", true)
                addProperty("need_mp4_align", false)
                addProperty("use_os_player", false)
                addProperty("use_server_dns", false)
                addProperty("video_platform", 1024)
            }
            val mixedMap = JsonObject().apply {
                add("1004", JsonArray().apply { add(vid) })
            }
            val bodyJson = JsonObject().apply {
                add("biz_param", bizParam)
                add("mixed_video_id_map", mixedMap)
                addProperty("dr_scene", "player")
            }
            val gzBody = HongguoDeviceManager.gzip(gson.toJson(bodyJson).toByteArray(Charsets.UTF_8))
            val queryValues = linkedMapOf(
                "device_platform" to "android",
                "os" to "android",
                "ssmix" to "a",
                "_rticket" to "",
                "cdid" to targetDevice.cdid,
                "channel" to "update_64",
                "aid" to "8662",
                "app_name" to "novelread",
                "version_code" to "74332",
                "version_name" to "7.4.3.32",
                "manifest_version_code" to "74332",
                "update_version_code" to "74332",
                "resolution" to "1280*2772",
                "dpi" to "520",
                "device_type" to "25053RT47C",
                "device_brand" to "Redmi",
                "language" to "zh",
                "os_api" to "36",
                "os_version" to "16",
                "ac" to "wifi",
                "host_abi" to "arm64-v8a",
                "dragon_device_type" to "phone",
                "pv_player" to "74332",
                "compliance_status" to "0",
                "need_personal_recommend" to "1",
                "player_so_load" to "1",
                "is_android_pad_screen" to "0",
                "iid" to targetDevice.iid,
                "device_id" to targetDevice.deviceId
            )

            for (apiBase in apis) {
                try {
                    val signed = HongguoSigners.V5Signer.signPlaybackV5(apiBase, queryValues, gzBody)
                    val headers = LinkedHashMap(signed.headers).apply {
                        put("User-Agent", PLAYBACK_V5_UA)
                        put("Accept", "application/json; charset=utf-8,application/x-protobuf")
                        put("x-xs-from-web", "0")
                        put("Content-Encoding", "gzip")
                        if (forceCookie) put("Cookie", targetDevice.cookie)
                    }
                    val root = executeJson(signed.copy(headers = headers), method = "POST")
                    val code = root.intOrDefault("Code", root.intOrDefault("code", 0))
                    if (code != 0) {
                        allEmpty = false
                        continue
                    }
                    val model = extractVideoModel(root, vid)
                    if (model != null) {
                        preferredTabByDevice[devKey] = apiBase
                        cooldownByDevice.remove(devKey)
                        videoModelCache[vid] = CachedEntry(model, System.currentTimeMillis() + 180_000L)
                        return model
                    }
                    allEmpty = false
                } catch (e: Throwable) {
                    lastError = e
                    if (e.message?.contains("空响应") != true) allEmpty = false
                }
            }
            return null
        }

        suspend fun attemptLegacyTab(apis: List<String>, targetDevice: HongguoDeviceManager.DeviceIdentity): JsonObject? {
            for (apiBase in apis) {
                try {
                    val ticket = System.currentTimeMillis()
                    val ts = ticket / 1000L
                    val params = linkedMapOf(
                        "aid" to "8662", "app_name" to "novelread",
                        "version_code" to "74332", "version_name" to "7.4.3.32",
                        "channel" to "vivo_8662_64", "device_platform" to "android",
                        "device_type" to "PGT-AN10", "os_version" to "12",
                        "update_version_code" to "74332",
                        "iid" to targetDevice.iid, "cdid" to targetDevice.cdid, "device_id" to targetDevice.deviceId,
                        "video_id" to vid, "video_id_type" to "0", "device_level" to "1",
                        "need_all_video_definition" to "1", "need_mp4_align" to "0",
                        "use_os_player" to "0", "video_platform" to "1024",
                        "source" to "0", "from_video_id" to "",
                        "ts" to ts.toString(), "_rticket" to ticket.toString()
                    )
                    val query = HongguoSigners.pythonUrlEncode(params)
                    val headers = linkedMapOf(
                        "User-Agent" to VIDEO_UA,
                        "Accept" to "application/json; charset=utf-8,application/x-protobuf",
                        "Content-Type" to "application/json; charset=UTF-8",
                        "sdk-version" to "2",
                        "x-xs-from-web" to "0",
                        "passport-sdk-version" to "5051452",
                        "x-ss-dp" to "8662"
                    )
                    headers.putAll(HongguoSigners.Playback551.signPlayer(query, ts))

                    val root = executeJson(
                        HongguoSigners.SignedRequest(url = "$apiBase?$query", headers = headers),
                        method = "GET"
                    )
                    val code = root.intOrDefault("Code", root.intOrDefault("code", 0))
                    if (code != 0) {
                        allEmpty = false
                        continue
                    }
                    val model = extractVideoModel(root, vid)
                    if (model != null) {
                        preferredTabByDevice[devKey] = apiBase
                        cooldownByDevice.remove(devKey)
                        videoModelCache[vid] = CachedEntry(model, System.currentTimeMillis() + 180_000L)
                        return model
                    }
                    allEmpty = false
                } catch (e: Throwable) {
                    lastError = e
                    if (e.message?.contains("空响应") != true) allEmpty = false
                }
            }
            return null
        }

        // 优先走真机 V5 播放主通道，再降级到 video_tab 551 通道
        attemptPlaybackV5(orderedV5Apis, device)?.let { return it }
        attemptLegacyTab(orderedTabApis, device)?.let { return it }

        // 新设备刚注册完可能还在集群同步中，等待 1.5s 再试一轮
        if (allEmpty && (System.currentTimeMillis() - device.createdAt < 15_000L)) {
            delay(1500L)
            attemptPlaybackV5(PLAYBACK_V5_APIS, device)?.let { return it }
            attemptLegacyTab(TAB_APIS, device)?.let { return it }
        }

        // 兜底使用基准设备再试一次 V5 主通道
        if (device.deviceId != HongguoDeviceManager.DEFAULT_VERIFIED_DEVICE.deviceId) {
            attemptPlaybackV5(PLAYBACK_V5_APIS, HongguoDeviceManager.DEFAULT_VERIFIED_DEVICE, forceCookie = true)?.let { return it }
        }

        if (allEmpty) {
            cooldownByDevice[devKey] = System.currentTimeMillis() + 60_000L
            throw IllegalStateException("上游接口返回空响应，触发风控冷却")
        }
        throw lastError ?: IllegalStateException("未获取到有效播放模型")
    }

    private fun extractVideoModel(response: JsonObject, vid: String): JsonObject? {
        val data = response.objOrNull("data") ?: return null
        val group = data.objOrNull("1004") ?: data.objOrNull("video_model_data") ?: data
        val entry = when {
            group.has("video_model") -> group
            group.objOrNull(vid) != null -> group.objOrNull(vid)!!
            else -> return null
        }
        val rawModel = entry.get("video_model") ?: return null
        val model = when {
            rawModel.isJsonObject -> rawModel.asJsonObject
            rawModel.isJsonPrimitive && rawModel.asJsonPrimitive.isString ->
                runCatching { gson.fromJson(rawModel.asString, JsonObject::class.java) }.getOrNull()
            else -> null
        } ?: return null
        val videoList = model.get("video_list") ?: return null
        val hasItems = (videoList.isJsonArray && videoList.asJsonArray.size() > 0) ||
            (videoList.isJsonObject && videoList.asJsonObject.size() > 0)
        return if (hasItems) model else null
    }

    private fun parseVideoModel(
        vid: String,
        model: JsonObject,
        allowHevc: Boolean,
        requestedQuality: String = "auto"
    ): PlayInfo {
        val rawList = mutableListOf<JsonObject>()
        val vl = model.get("video_list")
        when {
            vl != null && vl.isJsonArray -> vl.asJsonArray.forEach { if (it.isJsonObject) rawList += it.asJsonObject }
            vl != null && vl.isJsonObject -> vl.asJsonObject.entrySet().forEach { if (it.value.isJsonObject) rawList += it.value.asJsonObject }
        }

        data class Candidate(val item: JsonObject, val codec: String, val rank: Int, val pixels: Int, val w: Int, val h: Int, val quality: String)

        val candidates = rawList.mapNotNull { item ->
            val hasUrl = item.strOrEmpty("main_url").isNotEmpty() || item.strOrEmpty("backup_url").isNotEmpty() ||
                (item.arrayOrNull("backup_url_list")?.size() ?: 0) > 0
            if (!hasUrl) return@mapNotNull null

            val meta = item.objOrNull("video_meta")
            val rawCodec = item.strOrEmpty("codec_type").ifEmpty { meta?.strOrEmpty("codec_type").orEmpty() }.lowercase()
            val normCodec = when {
                H264_CODECS.contains(rawCodec) -> "h264"
                HEVC_CODECS.contains(rawCodec) -> "hevc"
                BYTEVC2_CODECS.contains(rawCodec) -> "bytevc2"
                else -> rawCodec
            }
            // Android TV 单机无 FFmpeg，过滤掉 ByteVC2，按 H.264/HEVC 排序
            val rank = when {
                normCodec == "h264" -> 0
                normCodec == "hevc" && allowHevc -> 1
                else -> 9
            }
            if (rank >= 9) return@mapNotNull null

            val w = firstPositive(item.intOrDefault("vwidth", 0), item.intOrDefault("width", 0), meta?.intOrDefault("vwidth", 0) ?: 0, meta?.intOrDefault("width", 0) ?: 0)
            val h = firstPositive(item.intOrDefault("vheight", 0), item.intOrDefault("height", 0), meta?.intOrDefault("vheight", 0) ?: 0, meta?.intOrDefault("height", 0) ?: 0)
            val quality = item.strOrEmpty("quality_desc").ifEmpty { item.strOrEmpty("definition") }.ifEmpty { meta?.strOrEmpty("definition").orEmpty() }
            val pixels = if (w > 0 && h > 0) minOf(w, h) else (Regex("\\d+").find(quality)?.value?.toIntOrNull() ?: 0)
            Candidate(item, normCodec, rank, pixels, w, h, quality.ifEmpty { if (pixels > 0) "${pixels}p" else "auto" })
        }.sortedWith(compareByDescending<Candidate> { it.pixels }.thenBy { it.rank })

        if (candidates.isEmpty()) {
            throw IllegalStateException(if (allowHevc) "本集暂无兼容的 H.264/HEVC 片源" else "本集暂无 H.264 兼容片源")
        }

        val normReq = requestedQuality.trim().lowercase()
        val targetPixels = if (normReq.isEmpty() || normReq == "auto") {
            0
        } else {
            Regex("\\d+").find(normReq)?.value?.toIntOrNull() ?: 0
        }

        val selectedTier: List<Candidate> = if (targetPixels <= 0) {
            val bestPixels = candidates.first().pixels
            if (bestPixels > 0) candidates.filter { it.pixels == bestPixels } else candidates.take(1)
        } else {
            val exact = candidates.filter {
                it.pixels == targetPixels || it.quality.equals(normReq, ignoreCase = true)
            }
            if (exact.isNotEmpty()) {
                exact
            } else {
                // 没有精确匹配档位时，优先选不超过目标清晰度的最高档，否则选全集最低档
                val notAbove = candidates.filter { it.pixels in 1..targetPixels }
                val fallbackPixels = if (notAbove.isNotEmpty()) {
                    notAbove.maxOf { it.pixels }
                } else {
                    candidates.filter { it.pixels > 0 }.minOfOrNull { it.pixels } ?: 0
                }
                if (fallbackPixels > 0) candidates.filter { it.pixels == fallbackPixels } else candidates.take(1)
            }
        }
        val keySeedB64 = model.strOrEmpty("key_seed")
        val keySeed = if (keySeedB64.isNotEmpty()) HongguoSigners.base64Decode(keySeedB64) else null

        val variants = mutableListOf<PlayVariant>()
        val seen = HashSet<String>()

        for (c in selectedTier) {
            val spade = c.item.strOrEmpty("spade_a").ifEmpty { c.item.objOrNull("encrypt_info")?.strOrEmpty("spade_a").orEmpty() }
            val keyBytes = if (spade.isNotEmpty()) deriveContentKey(spade) else null
            val rawUrls = mutableListOf<String>()
            c.item.strOrEmpty("main_url").takeIf { it.isNotEmpty() }?.let { rawUrls += it }
            c.item.strOrEmpty("backup_url").takeIf { it.isNotEmpty() }?.let { rawUrls += it }
            c.item.arrayOrNull("backup_url_list")?.forEach { el ->
                if (el.isJsonPrimitive && el.asJsonPrimitive.isString && el.asString.isNotBlank()) rawUrls += el.asString
            }

            for (rawUrl in rawUrls) {
                val decoded = runCatching {
                    if (keySeed != null) decryptSpadeUrl(rawUrl, keySeed) else cleanEscapedUrl(rawUrl)
                }.getOrNull() ?: continue
                if (!isAllowedVodUrl(decoded)) continue
                val keyHex = keyBytes?.let(HongguoSigners::bytesToHexLower).orEmpty()
                if (!seen.add("$decoded:$keyHex")) continue
                variants += PlayVariant(
                    url = decoded,
                    contentKey = keyBytes,
                    codec = c.codec,
                    quality = c.quality,
                    width = c.w,
                    height = c.h,
                    userAgent = HongguoDeviceManager.PLAYBACK_UA
                )
            }
        }

        if (variants.isEmpty()) throw IllegalStateException("片源地址或密钥无法解析")

        // CDN 智能排序：将容易限速的 v9-reading-video 后置
        val sortedVariants = sortVariantsByCdnPriority(variants)
        val durationSec = runCatching {
            model.get("video_duration")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
        }.getOrDefault(0.0)
        return PlayInfo(vid = vid, primary = sortedVariants.first(), variants = sortedVariants, durationSec = durationSec)
    }

    private fun sortVariantsByCdnPriority(variants: List<PlayVariant>): List<PlayVariant> {
        if (variants.size <= 1) return variants
        val normal = mutableListOf<PlayVariant>()
        val throttled = mutableListOf<PlayVariant>()
        for (v in variants) {
            if (v.url.contains("v9-reading-video", ignoreCase = true)) throttled += v else normal += v
        }
        return normal + throttled
    }

    internal fun deriveContentKey(spadeA: String): ByteArray {
        val raw = HongguoSigners.base64Decode(spadeA.trim().replace('-', '+').replace('_', '/'))
        require(raw.size >= 3) { "spade_a too short" }
        val xor012 = (raw[0].toInt() and 0xFF) xor (raw[1].toInt() and 0xFF) xor (raw[2].toInt() and 0xFF)
        var v8 = raw.size - xor012 + 47
        v8 = minOf(v8, raw.size - 1)
        require(v8 >= 33) { "spade_a key length invalid" }
        val work = raw.copyOfRange(1, 1 + v8)
        var a = 85
        var b = 246
        for (i in 0 until v8) {
            val old = work[i].toInt() and 0xFF
            val previous = if ((i and 1) != 0) a else b
            if ((i and 1) != 0) a = old else b = old
            val pop = Integer.bitCount(i)
            work[i] = ((-21 - pop + (previous xor old)) and 0xFF).toByte()
        }
        val hex = String(work, 1, 32, Charsets.US_ASCII)
        require(Regex("^[0-9a-fA-F]{32}$").matches(hex)) { "App 视频密钥格式无效" }
        return HongguoSigners.hexToBytes(hex)
    }

    internal fun decryptSpadeUrl(encoded: String, seed: ByteArray): String {
        val raw = HongguoSigners.base64Decode(encoded.trim())
        require(raw.size >= 5) { "spade URL ciphertext too short" }
        require((raw[0].toInt() and 0xFF) == 0xa8 && (raw[2].toInt() and 0xFF) == 0x01 && (raw[3].toInt() and 0xFF) == 0x00) {
            "spade URL header format error"
        }
        val cipherLength = ((raw.size - 4) / 16) * 16
        require(cipherLength > 0) { "spade URL has no complete block" }
        val h1 = HongguoSigners.sha512(seed)
        val h2 = HongguoSigners.sha512(h1 + SPADE_URL_CONSTANTS)
        val decipher = Cipher.getInstance("AES/CBC/NoPadding")
        decipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(h2.copyOfRange(0, 16), "AES"),
            IvParameterSpec(h2.copyOfRange(16, 32))
        )
        var plain = decipher.doFinal(raw.copyOfRange(4, 4 + cipherLength))
        if (plain.isNotEmpty()) {
            val padding = plain[plain.size - 1].toInt() and 0xFF
            if (padding in 1..16 && padding <= plain.size) {
                plain = plain.copyOfRange(0, plain.size - padding)
            }
        }
        var end = plain.size
        while (end > 0 && plain[end - 1].toInt() == 0) end--
        return String(plain, 0, end, Charsets.UTF_8)
    }

    private fun isAllowedVodUrl(value: String): Boolean {
        return try {
            val uri = URI(value)
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            scheme == "https" && ALLOWED_VOD_DOMAINS.any { host == it || host.endsWith(".$it") }
        } catch (_: Throwable) {
            false
        }
    }

    // ==================== 6. HTTP 执行与 JSON 辅助 ====================

    private fun executeJson(
        signed: HongguoSigners.SignedRequest,
        method: String,
        guardKeys: List<String> = emptyList()
    ): JsonObject {
        val builder = Request.Builder().url(signed.url)
        for ((k, v) in signed.headers) builder.header(k, v)
        if (method.equals("POST", ignoreCase = true)) {
            val ct = (signed.headers["Content-Type"] ?: "application/json; charset=utf-8").toMediaType()
            builder.post((signed.body ?: ByteArray(0)).toRequestBody(ct))
        } else {
            builder.get()
        }
        httpClient.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("App 接口请求失败 HTTP ${resp.code}")
            if (raw.isBlank()) throw IllegalStateException("App 接口返回空响应")
            val safeJson = if (guardKeys.isNotEmpty()) HongguoDeviceManager.guardBigIds(raw, guardKeys) else raw
            return gson.fromJson(safeJson, JsonObject::class.java)
                ?: throw IllegalStateException("App 接口未返回有效 JSON")
        }
    }

    private fun baseMetadataDeviceParams(device: HongguoDeviceManager.DeviceIdentity): Map<String, String> = linkedMapOf(
        "ac" to "wifi", "channel" to "update_64", "aid" to "8662", "app_name" to "novelread",
        "version_code" to "73532", "version_name" to "7.3.5.32", "device_platform" to "android",
        "os" to "android", "ssmix" to "a", "device_type" to "25053RT47C", "device_brand" to "Redmi",
        "language" to "zh", "os_api" to "36", "os_version" to "16",
        "manifest_version_code" to "73532", "resolution" to "1280*2772", "dpi" to "520",
        "update_version_code" to "73532", "host_abi" to "arm64-v8a",
        "dragon_device_type" to "phone", "pv_player" to "73532",
        "compliance_status" to "0", "need_personal_recommend" to "1",
        "player_so_load" to "1", "is_android_pad_screen" to "0",
        "iid" to device.iid, "device_id" to device.deviceId, "cdid" to device.cdid
    )

    private fun baseSearchDeviceParams(device: HongguoDeviceManager.DeviceIdentity): Map<String, String> =
        baseMetadataDeviceParams(device).toMutableMap().apply {
            put("version_code", "73932")
            put("version_name", "7.3.9.32")
            put("manifest_version_code", "73932")
            put("update_version_code", "73932")
            put("pv_player", "73932")
        }

    private fun extractTagStrings(obj: JsonObject): List<String> {
        val arr = obj.arrayOrNull("tags") ?: obj.arrayOrNull("category_list") ?: return emptyList()
        val tags = mutableListOf<String>()
        for (el in arr) {
            val label = when {
                el.isJsonPrimitive -> el.asString
                el.isJsonObject -> el.asJsonObject.strOrEmpty("name")
                    .ifEmpty { el.asJsonObject.strOrEmpty("tag_name") }
                    .ifEmpty { el.asJsonObject.strOrEmpty("title") }
                else -> ""
            }.trim()
            if (label.isNotEmpty() && !tags.contains(label)) tags += label
            if (tags.size >= 4) break
        }
        return tags
    }

    private fun firstPositive(vararg vals: Int): Int = vals.firstOrNull { it > 0 } ?: 0

    private fun JsonObject.objOrNull(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.arrayOrNull(key: String): JsonArray? =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonObject.strOrEmpty(key: String): String {
        val el: JsonElement = get(key) ?: return ""
        if (el.isJsonNull || !el.isJsonPrimitive) return ""
        return runCatching { el.asString.trim() }.getOrDefault("")
    }

    private fun JsonObject.intOrDefault(key: String, default: Int): Int {
        val el: JsonElement = get(key) ?: return default
        if (el.isJsonNull || !el.isJsonPrimitive) return default
        return runCatching { el.asInt }.getOrElse { el.asString.trim().toIntOrNull() ?: default }
    }

    private fun JsonObject.boolOrNull(key: String): Boolean? {
        val el: JsonElement = get(key) ?: return null
        if (el.isJsonNull || !el.isJsonPrimitive) return null
        return runCatching { el.asBoolean }.getOrNull()
    }

    companion object {
        private const val TAG = "HongguoApiClient"
        private const val SITE_ORIGIN = "https://hongguoduanju.com"
        private const val APP_DETAIL_UA = "okhttp/4.12.0"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        private const val VIDEO_UA =
            "com.phoenix.read/71332 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"
        private const val PLAYBACK_V5_UA =
            "com.phoenix.read/74332 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18)"
        private const val METADATA_UA =
            "com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"
        private const val SEARCH_UA =
            "com.phoenix.read/73932 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"

        private val DETAIL_APIS = listOf(
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_detail/v1/",
            "https://api5-normal-lf.fqnovel.com/novel/player/video_detail/v1/",
            "https://api5-normal-hl.fqnovel.com/novel/player/video_detail/v1/"
        )

        private const val SHOW_TYPE_SERIES_SEASONS = 547

        private val PLAN_APIS = listOf(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/plan/v1/",
            "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/plan/v1/"
        )

        private val PLAYBACK_V5_APIS = listOf(
            "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1",
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/player/v1",
            "https://api5-normal-hl.fqnovel.com/novel/player/multi_video_model/player/v1",
            "https://api5-normal-lf.fqnovel.com/novel/player/multi_video_model/player/v1"
        )

        private val TAB_APIS = listOf(
            "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
            "https://api5-normal-hl.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
            "https://api5-normal-lf.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/"
        )

        private val CATEGORIES = mapOf(
            "real-drama" to ("default" to "short_play"),
            "comic-drama" to ("comic_series" to "comic_series"),
            "ai-drama" to ("ai_series" to "ai_series")
        )
        private val RANKS = mapOf(
            "hot-drama" to ("all" to "ranklist_hot_play_sc"),
            "hot-real-drama" to ("human" to "human_hot_play"),
            "hot-comic-drama" to ("comic_series_rank" to "comic_series_hot_play"),
            "hot-ai-drama" to ("ai_playlet" to "ai_playlet_hot_play")
        )

        private val H264_CODECS = setOf("h264", "avc", "avc1")
        private val HEVC_CODECS = setOf("hevc", "h265", "hvc1", "hev1", "bytevc1")
        private val BYTEVC2_CODECS = setOf("bytevc2", "bvc2")
        private val ALLOWED_VOD_DOMAINS = listOf("qznovelvod.com", "fqnovelvod.com", "douyinvod.com")
        private val SPADE_URL_CONSTANTS = HongguoSigners.hexToBytes(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
        )
    }
}
