package com.tvdrama.player.data.source

import com.tvdrama.player.data.model.DramaCategory
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaEpisode
import com.tvdrama.player.data.model.DramaSeries

/**
 * 内置公开测试片源（使用标准开源/公开测试流，确保 TCL 电视安装后立即可验证播放、选集、连播与进度记录）。
 */
class DemoDramaSource : DramaSource {
    override val id: String = SOURCE_ID
    override val displayName: String = "内置体验源"

    private val categories = listOf(
        DramaCategory("all", "全部推荐"),
        DramaCategory("suspense", "悬疑反转"),
        DramaCategory("urban", "都市热血"),
        DramaCategory("ancient", "古装轻喜"),
        DramaCategory("scifi", "科幻短篇")
    )

    private val sampleStreams = listOf(
        "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerBlazes.mp4",
        "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerEscapes.mp4",
        "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerFun.mp4",
        "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerJoyrides.mp4",
        "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerMeltdowns.mp4",
        "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
    )

    private val catalog: List<DramaSeries> = listOf(
        DramaSeries(
            id = "demo_01",
            sourceId = SOURCE_ID,
            title = "午夜反转档案",
            coverUrl = "https://images.unsplash.com/photo-1518676590629-3dcbd9c5a5c9?w=540&q=80",
            categoryId = "suspense",
            categoryName = "悬疑反转",
            totalEpisodes = 12,
            description = "每集两分钟高能悬疑短剧演示。测试选集抽屉、遥控器快进快退与自动连播下一集。",
            score = "9.6",
            tags = listOf("悬疑", "高能", "已完结"),
            isPortrait = true
        ),
        DramaSeries(
            id = "demo_02",
            sourceId = SOURCE_ID,
            title = "霓虹外卖员的秘密",
            coverUrl = "https://images.unsplash.com/photo-1519501025264-65ba15a82390?w=540&q=80",
            categoryId = "urban",
            categoryName = "都市热血",
            totalEpisodes = 10,
            description = "现代都市逆袭题材示例，演示多线路容错与竖屏柔化背景大屏填充模式。",
            score = "9.4",
            tags = listOf("都市", "逆袭", "热播"),
            isPortrait = true
        ),
        DramaSeries(
            id = "demo_03",
            sourceId = SOURCE_ID,
            title = "长安账房先生",
            coverUrl = "https://images.unsplash.com/photo-1528360983277-13d401cdc186?w=540&q=80",
            categoryId = "ancient",
            categoryName = "古装轻喜",
            totalEpisodes = 8,
            description = "轻松下饭的古风短剧示例，演示追剧收藏与 SQLite 断点续播功能。",
            score = "9.3",
            tags = listOf("古装", "轻喜", "下饭"),
            isPortrait = true
        ),
        DramaSeries(
            id = "demo_04",
            sourceId = SOURCE_ID,
            title = "轨道信号 404",
            coverUrl = "https://images.unsplash.com/photo-1451187580459-43490279c0fa?w=540&q=80",
            categoryId = "scifi",
            categoryName = "科幻短篇",
            totalEpisodes = 6,
            description = "包含 HLS (M3U8) 与 MP4 混合线路的演示剧集，验证 ExoPlayer 硬件解码与倍速播放。",
            score = "9.7",
            tags = listOf("科幻", "HLS", "4K演示"),
            isPortrait = false
        ),
        DramaSeries(
            id = "demo_05",
            sourceId = SOURCE_ID,
            title = "楼下咖啡馆的第七位客人",
            coverUrl = "https://images.unsplash.com/photo-1495474472287-4d71bcdd2085?w=540&q=80",
            categoryId = "urban",
            categoryName = "都市热血",
            totalEpisodes = 16,
            description = "都市治愈系短剧模板，演示大屏 5 列海报墙焦点切换与遥控器快速检索。",
            score = "9.2",
            tags = listOf("治愈", "情感", "连载中"),
            isPortrait = true
        ),
        DramaSeries(
            id = "demo_06",
            sourceId = SOURCE_ID,
            title = "失落胶片修复室",
            coverUrl = "https://images.unsplash.com/photo-1485846234645-a62644f84728?w=540&q=80",
            categoryId = "suspense",
            categoryName = "悬疑反转",
            totalEpisodes = 9,
            description = "围绕老式胶片展开的单元悬疑短剧示例。",
            score = "9.5",
            tags = listOf("单元剧", "悬疑"),
            isPortrait = true
        )
    )

    override suspend fun getCategories(): List<DramaCategory> = categories

    override suspend fun getSeriesByCategory(categoryId: String, page: Int): List<DramaSeries> {
        if (page > 1) return emptyList()
        return if (categoryId == "all" || categoryId.isBlank()) catalog
        else catalog.filter { it.categoryId == categoryId }
    }

    override suspend fun search(keyword: String): List<DramaSeries> {
        val q = keyword.trim()
        if (q.isEmpty()) return catalog
        return catalog.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.categoryName.contains(q, ignoreCase = true) ||
                it.tags.any { tag -> tag.contains(q, ignoreCase = true) }
        }
    }

    override suspend fun getDetail(seriesId: String): DramaDetail? {
        val series = catalog.find { it.id == seriesId } ?: return null
        val episodes = (1..series.totalEpisodes).map { ep ->
            val primary = sampleStreams[(ep - 1) % sampleStreams.size]
            val backup = sampleStreams[ep % sampleStreams.size]
            DramaEpisode(
                index = ep,
                title = "第${ep}集",
                playUrl = primary,
                backupUrls = listOf(backup),
                durationSec = 15L
            )
        }
        return DramaDetail(series = series, episodes = episodes)
    }

    companion object {
        const val SOURCE_ID = "builtin_demo"
    }
}
