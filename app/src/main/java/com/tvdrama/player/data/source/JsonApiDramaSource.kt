package com.tvdrama.player.data.source

import com.google.gson.Gson
import com.tvdrama.player.data.model.DramaCategory
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaEpisode
import com.tvdrama.player.data.model.DramaSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 标准 JSON 剧单接口适配器。
 *
 * 服务端只需暴露以下任意标准 REST JSON 响应格式即可直接接入本 TV 播放器：
 * 1) 静态聚合剧单 JSON（endpoint 指向一个 .json 文件）：
 *    {
 *      "categories": [{"id": "hot", "name": "热播"}],
 *      "series": [
 *        {
 *          "id": "s1", "title": "剧名", "coverUrl": "https://...",
 *          "categoryId": "hot", "categoryName": "热播",
 *          "description": "简介", "score": "9.5", "isPortrait": true,
 *          "episodes": [{"index": 1, "title": "第1集", "playUrl": "https://.../1.m3u8", "backupUrls": []}]
 *        }
 *      ]
 *    }
 * 2) 动态 REST API（endpoint 为基础 URL，如 http://192.168.1.10:8080/api）：
 *    GET {base}/categories
 *    GET {base}/series?category={id}&page={page}
 *    GET {base}/search?q={keyword}
 *    GET {base}/series/{id}
 */
class JsonApiDramaSource(
    override val id: String,
    override val displayName: String,
    private val endpoint: String,
    private val client: OkHttpClient = defaultClient(),
    private val gson: Gson = Gson()
) : DramaSource {

    private val isStaticCatalog: Boolean
        get() = endpoint.trimEnd('/').endsWith(".json", ignoreCase = true)

    @Volatile
    private var cachedStatic: StaticCatalogPayload? = null

    data class StaticCatalogPayload(
        val categories: List<DramaCategory>? = null,
        val series: List<SeriesWithEpisodes>? = null
    )

    data class SeriesWithEpisodes(
        val id: String = "",
        val title: String = "",
        val coverUrl: String = "",
        val categoryId: String = "all",
        val categoryName: String = "默认",
        val totalEpisodes: Int = 0,
        val description: String = "",
        val score: String = "9.0",
        val tags: List<String>? = null,
        val isPortrait: Boolean = true,
        val episodes: List<DramaEpisode>? = null
    ) {
        fun toSeries(sourceId: String): DramaSeries = DramaSeries(
            id = "${sourceId}__$id",
            sourceId = sourceId,
            title = title,
            coverUrl = coverUrl,
            categoryId = categoryId,
            categoryName = categoryName,
            totalEpisodes = if (totalEpisodes > 0) totalEpisodes else (episodes?.size ?: 0),
            description = description,
            score = score,
            tags = tags.orEmpty(),
            isPortrait = isPortrait
        )
    }

    data class CategoriesResponse(val categories: List<DramaCategory>? = null)
    data class SeriesListResponse(val items: List<SeriesWithEpisodes>? = null, val series: List<SeriesWithEpisodes>? = null)

    private suspend fun fetchText(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull()
    }

    private suspend fun loadStaticCatalog(): StaticCatalogPayload? {
        cachedStatic?.let { return it }
        val body = fetchText(endpoint) ?: return null
        return runCatching { gson.fromJson(body, StaticCatalogPayload::class.java) }
            .getOrNull()
            ?.also { cachedStatic = it }
    }

    override suspend fun getCategories(): List<DramaCategory> {
        if (isStaticCatalog) {
            return loadStaticCatalog()?.categories.orEmpty()
        }
        val base = endpoint.trimEnd('/')
        val body = fetchText("$base/categories") ?: return emptyList()
        return runCatching {
            gson.fromJson(body, CategoriesResponse::class.java)?.categories.orEmpty()
        }.getOrDefault(emptyList())
    }

    override suspend fun getSeriesByCategory(categoryId: String, page: Int): List<DramaSeries> {
        if (isStaticCatalog) {
            if (page > 1) return emptyList()
            val all = loadStaticCatalog()?.series.orEmpty().map { it.toSeries(id) }
            return if (categoryId == "all" || categoryId.isBlank()) all
            else all.filter { it.categoryId == categoryId }
        }
        val base = endpoint.trimEnd('/')
        val encodedCat = withContext(Dispatchers.IO) { URLEncoder.encode(categoryId, "UTF-8") }
        val body = fetchText("$base/series?category=$encodedCat&page=$page") ?: return emptyList()
        return runCatching {
            val parsed = gson.fromJson(body, SeriesListResponse::class.java)
            (parsed?.items ?: parsed?.series).orEmpty().map { it.toSeries(id) }
        }.getOrDefault(emptyList())
    }

    override suspend fun search(keyword: String): List<DramaSeries> {
        if (isStaticCatalog) {
            val q = keyword.trim()
            val all = loadStaticCatalog()?.series.orEmpty().map { it.toSeries(id) }
            if (q.isEmpty()) return all
            return all.filter { it.title.contains(q, ignoreCase = true) || it.description.contains(q, ignoreCase = true) }
        }
        val base = endpoint.trimEnd('/')
        val encodedQ = withContext(Dispatchers.IO) { URLEncoder.encode(keyword, "UTF-8") }
        val body = fetchText("$base/search?q=$encodedQ") ?: return emptyList()
        return runCatching {
            val parsed = gson.fromJson(body, SeriesListResponse::class.java)
            (parsed?.items ?: parsed?.series).orEmpty().map { it.toSeries(id) }
        }.getOrDefault(emptyList())
    }

    override suspend fun getDetail(seriesId: String): DramaDetail? {
        val rawId = seriesId.removePrefix("${id}__")
        if (isStaticCatalog) {
            val found = loadStaticCatalog()?.series.orEmpty().find { it.id == rawId } ?: return null
            return DramaDetail(
                series = found.toSeries(id),
                episodes = found.episodes.orEmpty().sortedBy { it.index }
            )
        }
        val base = endpoint.trimEnd('/')
        val encodedId = withContext(Dispatchers.IO) { URLEncoder.encode(rawId, "UTF-8") }
        val body = fetchText("$base/series/$encodedId") ?: return null
        return runCatching {
            val found = gson.fromJson(body, SeriesWithEpisodes::class.java)
            DramaDetail(
                series = found.toSeries(id),
                episodes = found.episodes.orEmpty().sortedBy { it.index }
            )
        }.getOrNull()
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
