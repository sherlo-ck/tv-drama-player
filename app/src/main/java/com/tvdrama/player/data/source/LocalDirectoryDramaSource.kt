package com.tvdrama.player.data.source

import android.net.Uri
import com.tvdrama.player.data.model.DramaCategory
import com.tvdrama.player.data.model.DramaDetail
import com.tvdrama.player.data.model.DramaEpisode
import com.tvdrama.player.data.model.DramaSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地目录 / U 盘短剧源适配器。
 * 目录约定：
 *   <rootDir>/<剧名>/01.mp4, 02.mp4, ..., cover.jpg(可选)
 * 适合在 TCL 电视插 U 盘或挂载局域网共享目录离线观看短剧合集。
 */
class LocalDirectoryDramaSource(
    override val id: String,
    override val displayName: String,
    private val rootPath: String
) : DramaSource {

    private val videoExtensions = setOf("mp4", "mkv", "mov", "m4v", "ts", "webm", "m3u8")
    private val coverNames = listOf("cover.jpg", "cover.png", "cover.webp", "poster.jpg", "poster.png")

    private fun listVideoFiles(dir: File): List<File> {
        return dir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in videoExtensions }
            ?.sortedWith(compareBy({ extractLeadingNumber(it.nameWithoutExtension) }, { it.name }))
            .orEmpty()
    }

    private fun extractLeadingNumber(name: String): Int {
        val digits = Regex("\\d+").find(name)?.value
        return digits?.toIntOrNull() ?: Int.MAX_VALUE
    }

    private fun findCoverUri(dir: File): String {
        for (name in coverNames) {
            val f = File(dir, name)
            if (f.exists() && f.isFile) return Uri.fromFile(f).toString()
        }
        return ""
    }

    override suspend fun getCategories(): List<DramaCategory> = listOf(
        DramaCategory("local_$id", displayName)
    )

    override suspend fun getSeriesByCategory(categoryId: String, page: Int): List<DramaSeries> = withContext(Dispatchers.IO) {
        if (page > 1) return@withContext emptyList()
        if (categoryId != "all" && categoryId != "local_$id") return@withContext emptyList()
        val root = File(rootPath)
        if (!root.exists() || !root.isDirectory) return@withContext emptyList()

        val result = mutableListOf<DramaSeries>()
        // 子目录各自识别为一部短剧
        root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { sub ->
            val videos = listVideoFiles(sub)
            if (videos.isNotEmpty()) {
                result += DramaSeries(
                    id = "${id}__${sub.name}",
                    sourceId = id,
                    title = sub.name,
                    coverUrl = findCoverUri(sub),
                    categoryId = "local_$id",
                    categoryName = displayName,
                    totalEpisodes = videos.size,
                    description = "本地目录：${sub.absolutePath}（共 ${videos.size} 集）",
                    score = "本地",
                    tags = listOf("本地", "U盘/存储"),
                    isPortrait = true
                )
            }
        }
        // 根目录直接放置的视频也聚合为一部合集
        val rootVideos = listVideoFiles(root)
        if (rootVideos.isNotEmpty()) {
            result += DramaSeries(
                id = "${id}____root__",
                sourceId = id,
                title = root.name.ifBlank { displayName },
                coverUrl = findCoverUri(root),
                categoryId = "local_$id",
                categoryName = displayName,
                totalEpisodes = rootVideos.size,
                description = "本地目录：${root.absolutePath}（共 ${rootVideos.size} 集）",
                score = "本地",
                tags = listOf("本地合集"),
                isPortrait = true
            )
        }
        result
    }

    override suspend fun search(keyword: String): List<DramaSeries> {
        val all = getSeriesByCategory("all", 1)
        val q = keyword.trim()
        if (q.isEmpty()) return all
        return all.filter { it.title.contains(q, ignoreCase = true) }
    }

    override suspend fun getDetail(seriesId: String): DramaDetail? = withContext(Dispatchers.IO) {
        val rawName = seriesId.removePrefix("${id}__")
        val targetDir = if (rawName == "__root__") File(rootPath) else File(rootPath, rawName)
        if (!targetDir.exists() || !targetDir.isDirectory) return@withContext null
        val videos = listVideoFiles(targetDir)
        if (videos.isEmpty()) return@withContext null

        val series = DramaSeries(
            id = seriesId,
            sourceId = id,
            title = if (rawName == "__root__") displayName else targetDir.name,
            coverUrl = findCoverUri(targetDir),
            categoryId = "local_$id",
            categoryName = displayName,
            totalEpisodes = videos.size,
            description = "本地目录：${targetDir.absolutePath}",
            score = "本地",
            tags = listOf("本地"),
            isPortrait = true
        )
        val episodes = videos.mapIndexed { idx, file ->
            DramaEpisode(
                index = idx + 1,
                title = file.nameWithoutExtension.ifBlank { "第${idx + 1}集" },
                playUrl = Uri.fromFile(file).toString()
            )
        }
        DramaDetail(series = series, episodes = episodes)
    }
}
