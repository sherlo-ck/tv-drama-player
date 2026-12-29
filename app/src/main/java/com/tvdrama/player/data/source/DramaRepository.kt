package com.tvdrama.player.data.source

import com.google.gson.Gson
import com.tvdrama.player.data.local.AppPrefs
import com.tvdrama.player.data.local.DramaDao
import com.tvdrama.player.data.local.FavoriteEntity
import com.tvdrama.player.data.local.SourceConfigEntity
import com.tvdrama.player.data.local.WatchHistoryEntity
import com.tvdrama.player.data.model.DramaCategory
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaSeason
import com.tvdrama.player.data.model.DramaSeries
import com.tvdrama.player.data.model.SourceType
import com.tvdrama.player.data.model.WatchRecord
import com.tvdrama.player.data.source.hongguo.HongguoDramaSource
import com.tvdrama.player.util.SeasonMatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

class DramaRepository(
    private val dao: DramaDao,
    val prefs: AppPrefs,
    private val hongguoSource: HongguoDramaSource? = null,
    private val gson: Gson = Gson()
) {
    private val demoSource = DemoDramaSource()

    private suspend fun activeSources(): List<DramaSource> {
        val sources = mutableListOf<DramaSource>()
        if (prefs.hongguoSourceEnabled && hongguoSource != null) {
            sources += hongguoSource
        }
        if (prefs.demoSourceEnabled) {
            sources += demoSource
        }
        val customConfigs = dao.getEnabledSources()
        for (cfg in customConfigs) {
            when (runCatching { SourceType.valueOf(cfg.type) }.getOrNull()) {
                SourceType.JSON_API -> sources += JsonApiDramaSource(cfg.id, cfg.name, cfg.endpoint)
                SourceType.LOCAL_DIR -> sources += LocalDirectoryDramaSource(cfg.id, cfg.name, cfg.endpoint)
                else -> Unit
            }
        }
        return sources
    }

    suspend fun getCategories(): List<DramaCategory> {
        val merged = linkedMapOf("all" to DramaCategory("all", "全部推荐"))
        for (src in activeSources()) {
            for (cat in src.getCategories()) {
                merged.putIfAbsent(cat.id, cat)
            }
        }
        return merged.values.toList()
    }

    suspend fun getSeries(categoryId: String = "all", page: Int = 1): List<DramaSeries> {
        val list = mutableListOf<DramaSeries>()
        for (src in activeSources()) {
            list += src.getSeriesByCategory(categoryId, page)
        }
        return list
    }

    suspend fun search(keyword: String): List<DramaSeries> {
        val list = mutableListOf<DramaSeries>()
        for (src in activeSources()) {
            list += src.search(keyword)
        }
        return list
    }

    // 搜索历史
    fun getSearchHistory(): List<String> = prefs.getSearchHistory()
    fun addSearchHistory(keyword: String): List<String> = prefs.addSearchHistory(keyword)
    fun removeSearchHistory(keyword: String): List<String> = prefs.removeSearchHistory(keyword)
    fun clearSearchHistory(): List<String> = prefs.clearSearchHistory()

    suspend fun getDetail(series: DramaSeries): DramaDetail? {
        val src = activeSources().find { it.id == series.sourceId }
            ?: when (series.sourceId) {
                HongguoDramaSource.SOURCE_ID -> hongguoSource
                DemoDramaSource.SOURCE_ID -> demoSource
                else -> null
            }
        return src?.getDetail(series.id)
    }

    suspend fun getSeasons(series: DramaSeries): List<DramaSeason> {
        val src = activeSources().find { it.id == series.sourceId }
            ?: when (series.sourceId) {
                HongguoDramaSource.SOURCE_ID -> hongguoSource
                DemoDramaSource.SOURCE_ID -> demoSource
                else -> null
            }
        val fromSource = runCatching { src?.getSeasons(series).orEmpty() }.getOrDefault(emptyList())
        if (fromSource.size >= 2) return fromSource

        // 非红果片源（如 JSON 剧单或本地目录源）也自动支持按基础剧名发现多季
        if (src != null && src.id != HongguoDramaSource.SOURCE_ID) {
            val parsed = SeasonMatcher.parseSeasonTitle(series.title)
            if (parsed.baseTitle.length >= 2) {
                val candidates = runCatching { src.search(parsed.baseTitle.take(10)) }.getOrDefault(emptyList())
                return SeasonMatcher.matchSameSeries(series, candidates)
            }
        }
        return emptyList()
    }

    suspend fun getNextSeason(series: DramaSeries): DramaSeason? {
        val seasons = getSeasons(series)
        return SeasonMatcher.findNextSeason(seasons, series.id)
    }

    fun getHongguoDeviceId(): String = hongguoSource?.getCurrentDeviceId() ?: "未启用"

    suspend fun rotateHongguoDevice(): String =
        hongguoSource?.rotateDevice() ?: throw IllegalStateException("红果原生源未初始化")

    fun shutdown() {
        hongguoSource?.shutdown()
    }

    // 观看进度与历史
    fun observeHistory(): Flow<List<WatchRecord>> = dao.observeHistory(50).map { entities ->
        entities.mapNotNull { entity ->
            runCatching {
                val series = gson.fromJson(entity.seriesJson, DramaSeries::class.java)
                WatchRecord(
                    series = series,
                    episodeIndex = entity.episodeIndex,
                    positionMs = entity.positionMs,
                    durationMs = entity.durationMs,
                    updatedAt = entity.updatedAt
                )
            }.getOrNull()
        }
    }

    suspend fun getProgress(seriesId: String): WatchHistoryEntity? = dao.getHistory(seriesId)

    suspend fun saveProgress(series: DramaSeries, episodeIndex: Int, positionMs: Long, durationMs: Long) {
        dao.upsertHistory(
            WatchHistoryEntity(
                seriesId = series.id,
                sourceId = series.sourceId,
                seriesJson = gson.toJson(series),
                episodeIndex = episodeIndex,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deleteHistory(seriesId: String) = dao.deleteHistory(seriesId)
    suspend fun clearHistory() = dao.clearHistory()

    // 追剧收藏
    fun observeFavorites(): Flow<List<DramaSeries>> = dao.observeFavorites().map { entities ->
        entities.mapNotNull { runCatching { gson.fromJson(it.seriesJson, DramaSeries::class.java) }.getOrNull() }
    }

    fun observeIsFavorite(seriesId: String): Flow<Boolean> = dao.observeIsFavorite(seriesId)

    suspend fun toggleFavorite(series: DramaSeries): Boolean {
        return if (dao.isFavorite(series.id)) {
            dao.deleteFavorite(series.id)
            false
        } else {
            dao.upsertFavorite(
                FavoriteEntity(
                    seriesId = series.id,
                    sourceId = series.sourceId,
                    seriesJson = gson.toJson(series),
                    createdAt = System.currentTimeMillis()
                )
            )
            true
        }
    }

    // 自定义数据源管理
    fun observeCustomSources(): Flow<List<SourceConfigEntity>> = dao.observeSources()

    suspend fun addCustomSource(name: String, type: SourceType, endpoint: String) {
        dao.upsertSource(
            SourceConfigEntity(
                id = "src_${UUID.randomUUID().toString().take(8)}",
                name = name.trim(),
                type = type.name,
                endpoint = endpoint.trim(),
                enabled = true,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun toggleCustomSource(entity: SourceConfigEntity) {
        dao.upsertSource(entity.copy(enabled = !entity.enabled, updatedAt = System.currentTimeMillis()))
    }

    suspend fun deleteCustomSource(id: String) = dao.deleteSource(id)
}
