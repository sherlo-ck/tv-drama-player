// SPDX-License-Identifier: GPL-3.0-only
package com.tvdrama.player.data.source.hongguo

import android.content.Context
import android.util.Log
import com.tvdrama.player.data.model.DramaCategory
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaEpisode
import com.tvdrama.player.data.model.DramaSeason
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.source.DramaSource
import com.tvdrama.player.util.SeasonMatcher

/**
 * 红果短剧单机原生片源（实现标准 DramaSource 接口）。
 * 无需外部电脑/NAS 网关，直接在 Android TV 本机完成：
 * 匿名设备注册 -> 协议签名请求 -> 官网/App 双通道分集 -> 本地回环 CENC AES-CTR 实时解密播放。
 */
class HongguoDramaSource(context: Context) : DramaSource {

    override val id: String = SOURCE_ID
    override val displayName: String = "红果短剧（单机原生）"

    private val deviceManager = HongguoDeviceManager(context)
    private val apiClient = HongguoApiClient(deviceManager)
    private val proxyServer = LocalCencProxyServer(apiClient)

    override suspend fun getCategories(): List<DramaCategory> = CATEGORIES

    override suspend fun getSeriesByCategory(categoryId: String, page: Int): List<DramaSeries> {
        val mappedCat = if (categoryId == "all" || categoryId.isBlank()) "hot-drama" else categoryId
        val catName = CATEGORIES.firstOrNull { it.id == mappedCat }?.name ?: "热门榜单"
        val cards = runCatching { apiClient.browseCatalog(mappedCat, page) }.getOrDefault(emptyList())
        return cards.map { it.toDramaSeries(mappedCat, catName) }
    }

    override suspend fun search(keyword: String): List<DramaSeries> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        val cards = runCatching { apiClient.search(kw, page = 1) }.getOrDefault(emptyList())
        return cards.map { it.toDramaSeries("hot-drama", "搜索结果") }
    }

    override suspend fun getDetail(seriesId: String): DramaDetail? {
        val rawId = seriesId.removePrefix("${SOURCE_ID}__")
        val data = runCatching { apiClient.fetchEpisodeList(rawId) }
            .onFailure { Log.w("HongguoDramaSource", "获取剧集分集失败 seriesId=$rawId: ${it.message}") }
            .getOrNull() ?: return null
        val series = DramaSeries(
            id = "${SOURCE_ID}__${data.seriesId}",
            sourceId = SOURCE_ID,
            title = data.title,
            coverUrl = data.cover,
            categoryId = "hot-drama",
            categoryName = "红果短剧",
            totalEpisodes = data.total,
            description = data.intro,
            score = data.score,
            tags = data.tags,
            isPortrait = true
        )
        // 主线路允许 HEVC 硬解，备用线路回退 H.264，且均带 next_vid 触发后台预热
        val episodes = data.episodes.mapIndexed { idx, ep ->
            val nextVid = data.episodes.getOrNull(idx + 1)?.vid
            DramaEpisode(
                index = ep.index,
                title = ep.title,
                playUrl = proxyServer.streamUrl(ep.vid, allowHevc = true, nextVid = nextVid),
                backupUrls = listOf(proxyServer.streamUrl(ep.vid, allowHevc = false, nextVid = nextVid)),
                durationSec = ep.durationSec
            )
        }
        return DramaDetail(series = series, episodes = episodes)
    }

    override suspend fun getSeasons(series: DramaSeries): List<DramaSeason> {
        val rawId = series.id.removePrefix("${SOURCE_ID}__")

        // 1) 优先使用红果官方同 IP 系列剧接口 (single_col_same_ip_series)
        // 过滤掉 episodeCount == 0 的“即将上线/待播”占位季，避免自动连播跳到无分集的预告季
        val officialCards = runCatching { apiClient.fetchSeriesSeasons(rawId) }
            .getOrDefault(emptyList())
            .filter { it.episodeCount > 0 || it.seriesId == rawId }
        if (officialCards.size >= 2) {
            val mapped = officialCards.mapIndexed { pos, card ->
                val fullId = "${SOURCE_ID}__${card.seriesId}"
                val itemSeries = if (fullId == series.id) {
                    series.copy(
                        coverUrl = series.coverUrl.ifBlank { card.cover },
                        totalEpisodes = if (series.totalEpisodes > 0) series.totalEpisodes else card.episodeCount
                    )
                } else {
                    DramaSeries(
                        id = fullId,
                        sourceId = SOURCE_ID,
                        title = card.title,
                        coverUrl = card.cover,
                        categoryId = series.categoryId,
                        categoryName = series.categoryName,
                        totalEpisodes = card.episodeCount,
                        description = "",
                        score = series.score,
                        tags = series.tags,
                        isPortrait = true
                    )
                }
                val parsedIdx = SeasonMatcher.parseSeasonTitle(card.title).seasonIndex
                val idx = when {
                    card.seasonIndex > 0 -> card.seasonIndex
                    parsedIdx != null && parsedIdx > 0 -> parsedIdx
                    else -> pos + 1
                }
                DramaSeason(
                    series = itemSeries,
                    seasonIndex = idx,
                    label = "第${idx}季"
                )
            }.sortedWith(compareBy<DramaSeason> { it.seasonIndex }.thenBy { it.series.id })
                .distinctBy { it.series.id }

            if (mapped.size >= 2 && mapped.any { it.series.id == series.id }) {
                return mapped
            }
        }

        // 2) 兜底：基于基础剧名搜索同系列其他季，精准匹配归组
        val parsed = SeasonMatcher.parseSeasonTitle(series.title)
        if (parsed.baseTitle.length < 2) return emptyList()
        val searchKw = parsed.baseTitle.take(10)
        val candidates = runCatching { search(searchKw) }.getOrDefault(emptyList())
        return SeasonMatcher.matchSameSeries(series, candidates)
    }

    fun getCurrentDeviceId(): String =
        deviceManager.getCurrentDeviceOrNull()?.deviceId ?: "尚未注册（首次加载自动注册）"

    suspend fun rotateDevice(): String {
        val dev = deviceManager.rotateDevice(apiClient.httpClient)
        apiClient.clearPlayCache()
        return dev.deviceId
    }

    fun shutdown() {
        proxyServer.shutdown()
    }

    private fun HongguoApiClient.CatalogCard.toDramaSeries(catId: String, catName: String): DramaSeries =
        DramaSeries(
            id = "${SOURCE_ID}__$seriesId",
            sourceId = SOURCE_ID,
            title = title,
            coverUrl = cover,
            categoryId = catId,
            categoryName = catName,
            totalEpisodes = episodeCount,
            description = description,
            score = "9.5",
            tags = tags,
            isPortrait = true
        )

    companion object {
        const val SOURCE_ID = "hongguo_native"

        private val CATEGORIES = listOf(
            DramaCategory("hot-drama", "红果热榜"),
            DramaCategory("real-drama", "真人短剧"),
            DramaCategory("comic-drama", "精品漫剧"),
            DramaCategory("ai-drama", "AI短剧"),
            DramaCategory("hot-real-drama", "真人热榜"),
            DramaCategory("hot-comic-drama", "漫剧热榜"),
            DramaCategory("hot-ai-drama", "AI热榜")
        )
    }
}
