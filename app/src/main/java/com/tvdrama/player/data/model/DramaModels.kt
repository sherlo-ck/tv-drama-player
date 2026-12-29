package com.tvdrama.player.data.model

data class DramaCategory(
    val id: String,
    val name: String
)

data class DramaSeries(
    val id: String,
    val sourceId: String,
    val title: String,
    val coverUrl: String,
    val categoryId: String,
    val categoryName: String,
    val totalEpisodes: Int,
    val description: String = "",
    val score: String = "9.5",
    val tags: List<String> = emptyList(),
    val isPortrait: Boolean = true
)

data class DramaEpisode(
    val index: Int,
    val title: String,
    val playUrl: String,
    val backupUrls: List<String> = emptyList(),
    val durationSec: Long = 0L
)

data class DramaDetail(
    val series: DramaSeries,
    val episodes: List<DramaEpisode>
)

data class DramaSeason(
    val series: DramaSeries,
    val seasonIndex: Int,
    val label: String
)

enum class SourceType {
    DEMO,
    JSON_API,
    LOCAL_DIR
}

enum class AspectMode(val label: String) {
    FIT_BLUR("竖屏柔化背景"),
    FIT_CENTER("原始居中"),
    FILL_CROP("全屏铺满")
}

enum class VideoQuality(val code: String, val label: String, val targetPixels: Int) {
    AUTO("auto", "自动最高", 0),
    P1080("1080p", "1080P", 1080),
    P720("720p", "720P", 720),
    P540("540p", "540P", 540),
    P480("480p", "480P", 480),
    P360("360p", "360P", 360);

    companion object {
        fun fromCode(code: String?): VideoQuality =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: AUTO
    }
}

data class WatchRecord(
    val series: DramaSeries,
    val episodeIndex: Int,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long
) {
    val progressRatio: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
}
