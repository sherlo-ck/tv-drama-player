package com.tvdrama.player.data.source

import com.tvdrama.player.data.model.DramaCategory
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaSeason
import com.tvdrama.player.data.model.DramaSeries

/**
 * 标准可插拔片源接口。
 * 新增任意合法后端、NAS/WebDAV 或本地目录来源时，只需实现该接口并在 DramaRepository 注册即可。
 */
interface DramaSource {
    val id: String
    val displayName: String

    suspend fun getCategories(): List<DramaCategory>
    suspend fun getSeriesByCategory(categoryId: String, page: Int = 1): List<DramaSeries>
    suspend fun search(keyword: String): List<DramaSeries>
    suspend fun getDetail(seriesId: String): DramaDetail?
    suspend fun getSeasons(series: DramaSeries): List<DramaSeason> = emptyList()
}
