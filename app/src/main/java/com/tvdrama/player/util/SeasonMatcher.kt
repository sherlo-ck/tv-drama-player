package com.tvdrama.player.util

import com.tvdrama.player.data.model.DramaSeason
import com.tvdrama.player.data.model.DramaSeries
import java.text.Normalizer

/**
 * 短剧多季标题解析与同系列归组工具。
 * 支持常见中英文与数字季号写法：
 * - 后缀：废土黑作坊第四季 / 持械入宋：第十一季 / 高冷初雪的贴身高手第3季 / 反向拿捏 2
 * - 前缀/中缀：第二季：XXX / XXX（第2部）/ XXX·第3期·终章
 * - 首季无季号：第一季叫《XXX》，第二季叫《XXX第二季》
 */
object SeasonMatcher {

    data class ParsedTitle(
        val baseTitle: String,
        val normalizedBase: String,
        val seasonIndex: Int?,
        val hasExplicitSeason: Boolean
    )

    private val EXPLICIT_SEASON_REGEX = Regex(
        """[（(\[【\s·:：\-—之]*第\s*([0-9]{1,2}|[一二两三四五六七八九十百]{1,4})\s*[季部期辑][）)\]】\s·:：\-—]*"""
    )
    private val TRAILING_NUMBER_REGEX = Regex("""[\s·:：\-—]+([1-9][0-9]?)$""")
    private val EDGE_PUNCT_REGEX = Regex("""^[\s·:：\-—_、，,。（()）【】\[\]]+|[\s·:：\-—_、，,。（()）【】\[\]]+$""")
    private val NORMALIZE_STRIP_REGEX = Regex("""[\s·:：\-—_、，,。！？!?"'‘’“”（）()【】\[\]《》<>]""")

    fun parseSeasonTitle(rawTitle: String): ParsedTitle {
        val cleaned = Normalizer.normalize(rawTitle.trim(), Normalizer.Form.NFKC)
        if (cleaned.isEmpty()) {
            return ParsedTitle("", "", null, false)
        }

        val explicitMatches = EXPLICIT_SEASON_REGEX.findAll(cleaned).toList()
        if (explicitMatches.isNotEmpty()) {
            val picked = explicitMatches.last()
            val num = parseSeasonNumber(picked.groupValues[1])
            if (num != null && num in 1..99) {
                val stripped = (cleaned.substring(0, picked.range.first) + " " + cleaned.substring(picked.range.last + 1))
                    .replace(Regex("\\s+"), " ")
                    .replace(EDGE_PUNCT_REGEX, "")
                    .trim()
                val base = if (stripped.isNotEmpty()) stripped else cleaned
                return ParsedTitle(
                    baseTitle = base,
                    normalizedBase = normalizeBase(base),
                    seasonIndex = num,
                    hasExplicitSeason = true
                )
            }
        }

        val trailing = TRAILING_NUMBER_REGEX.find(cleaned)
        if (trailing != null) {
            val num = trailing.groupValues[1].toIntOrNull()
            val prefix = cleaned.substring(0, trailing.range.first).replace(EDGE_PUNCT_REGEX, "").trim()
            if (num != null && num in 1..30 && prefix.length >= 2) {
                return ParsedTitle(
                    baseTitle = prefix,
                    normalizedBase = normalizeBase(prefix),
                    seasonIndex = num,
                    hasExplicitSeason = true
                )
            }
        }

        val base = cleaned.replace(EDGE_PUNCT_REGEX, "").trim()
        return ParsedTitle(
            baseTitle = base,
            normalizedBase = normalizeBase(base),
            seasonIndex = null,
            hasExplicitSeason = false
        )
    }

    fun parseSeasonNumber(token: String): Int? {
        val s = token.trim()
        s.toIntOrNull()?.let { return it }
        if (s.isEmpty()) return null

        val digitMap = mapOf(
            '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3,
            '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
        )
        if (s.length == 1 && s[0] == '十') return 10
        if (s.all { digitMap.containsKey(it) }) {
            var acc = 0
            for (ch in s) acc = acc * 10 + (digitMap[ch] ?: return null)
            return acc
        }
        val tenIdx = s.indexOf('十')
        if (tenIdx >= 0) {
            val left = s.substring(0, tenIdx)
            val right = s.substring(tenIdx + 1)
            val tens = when {
                left.isEmpty() -> 1
                left.length == 1 && digitMap.containsKey(left[0]) -> digitMap[left[0]]!!
                else -> return null
            }
            val ones = when {
                right.isEmpty() -> 0
                right.length == 1 && digitMap.containsKey(right[0]) -> digitMap[right[0]]!!
                else -> return null
            }
            return tens * 10 + ones
        }
        return null
    }

    fun normalizeBase(base: String): String =
        Normalizer.normalize(base, Normalizer.Form.NFKC)
            .lowercase()
            .replace(NORMALIZE_STRIP_REGEX, "")

    /**
     * 从候选剧集中筛选出与 current 属于同一系列的多季列表，按季号升序排列。
     * 若没有构成多季（< 2 季），返回空列表。
     */
    fun matchSameSeries(current: DramaSeries, candidates: List<DramaSeries>): List<DramaSeason> {
        val currentParsed = parseSeasonTitle(current.title)
        if (currentParsed.normalizedBase.length < 2) return emptyList()

        val byId = LinkedHashMap<String, DramaSeries>()
        byId[current.id] = current
        for (cand in candidates) {
            if (cand.id.isNotBlank()) byId.putIfAbsent(cand.id, cand)
        }

        val matched = mutableListOf<Pair<DramaSeries, ParsedTitle>>()
        for (item in byId.values) {
            val parsed = parseSeasonTitle(item.title)
            if (parsed.normalizedBase == currentParsed.normalizedBase) {
                matched += item to parsed
            }
        }
        if (matched.size < 2) return emptyList()

        // 至少要有一个条目带有明确季号，避免把完全同名但非分季的剧误判为多季
        if (matched.none { it.second.hasExplicitSeason }) return emptyList()

        val usedIndices = HashSet<Int>()
        for ((_, parsed) in matched) {
            parsed.seasonIndex?.let { usedIndices += it }
        }

        val seasons = mutableListOf<DramaSeason>()
        for ((item, parsed) in matched) {
            val idx = parsed.seasonIndex ?: if (!usedIndices.contains(1)) {
                usedIndices += 1
                1
            } else {
                continue
            }
            seasons += DramaSeason(
                series = item,
                seasonIndex = idx,
                label = "第${idx}季"
            )
        }

        val deduped = seasons
            .sortedWith(compareBy<DramaSeason> { it.seasonIndex }.thenBy { it.series.id })
            .distinctBy { it.seasonIndex }

        if (deduped.size < 2 || deduped.none { it.series.id == current.id }) {
            return emptyList()
        }
        return deduped
    }

    /**
     * 在多季列表中查找当前剧集的下一季；如果当前已是最后一季或无多季，返回 null。
     */
    fun findNextSeason(seasons: List<DramaSeason>, currentSeriesId: String): DramaSeason? {
        if (seasons.size < 2) return null
        val sorted = seasons.sortedBy { it.seasonIndex }
        val idx = sorted.indexOfFirst { it.series.id == currentSeriesId }
        if (idx < 0 || idx + 1 >= sorted.size) return null
        return sorted[idx + 1]
    }
}
