package com.moovie.tv.data

import java.text.Normalizer

/** 在资源站里找片用的作品资料（来自 /api/tv/media/:id）。 */
data class Wanted(
    val title: String,
    val originalTitle: String,
    val aliases: List<String>,
    val year: Int,
    val type: String, // movie、tv、anime、show、short
    val season: Int,
    val doubanId: String,
) {
    val isMovie get() = type == "movie"
}

/**
 * 片名处理和资源站搜索结果的匹配。规则逐条移植自网页端
 * web/static/js/lib/title.js、match.js、episode.js，两边要保持一致（单元测试里有同样的例子）。
 */
object Match {
    private val NON_WORD = Regex("[^\\p{L}\\p{N}\\p{M}]")
    private val TRAILER = Regex("预告|片花|花絮|trailer", RegexOption.IGNORE_CASE)
    private val CAM = Regex("枪版|抢先版|(?<![a-z])(?:hd)?(?:tc|cam)(?![a-z])|(?<![a-z])hd[- ]?ts(?![a-z])", RegexOption.IGNORE_CASE)
    private val TS_VERSION = Regex("(?<![a-z])ts(?![a-z])\\s*(?:版|国语|中字|英语|粤语|清晰|\\d{3,4}p)", RegexOption.IGNORE_CASE)
    private val CAM_NAME = Regex("枪版|抢先版|[（(【\\[]\\s*(?:hd[- ]?ts|ts|tc|hd(?:tc|cam)|cam)\\s*[）)】\\]]", RegexOption.IGNORE_CASE)
    private val CAM_NAME_SUFFIX = Regex("(?:^|[\\s·|_-])(?:hd[- ]?(?:tc|ts|cam)|tc|cam|ts\\s*(?:版|国语|中字|英语|粤语|清晰|\\d{3,4}p))(?:\\s*(?:版|国语|中字|英语|粤语|清晰|\\d{3,4}p))*\\s*$", RegexOption.IGNORE_CASE)
    private val COMMENTARY = Regex("电影解说|影视解说|解说版|解说视频|解说全集|解说短片")
    private val COMMENTARY_SUFFIX = Regex("[（(【\\[]\\s*(?:电影解说|影视解说|解说版|解说视频)\\s*[）)】\\]]|(?:^|[\\s·|_-])(?:电影解说|影视解说|解说版)\\s*$")
    private val DIGITS = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    // JS 的 \b 只认 ASCII 字母数字，Java 的 \b 认所有 Unicode 字母（「雾港S2」里「港」和「S」之间就不算边界），
    // 所以这里写成显式的前后不是 ASCII 字母数字，和网页端结果一致。
    private val SEASON_PATTERNS = listOf(
        Regex("第\\s*([0-9一二三四五六七八九十百零两]+)\\s*[季部]"),
        Regex("(?<![A-Za-z0-9_])season\\s*([0-9]+)(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
        Regex("(?<![A-Za-z0-9_])s([0-9]{1,2})(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
    )
    private val SEASON_TAIL = Regex("[\\s:：\\-—·]+$")

    /** 规范化成只含字母、数字的小写形式，用于比较。 */
    fun normalizeTitle(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase().replace(NON_WORD, "")

    /** "12"、"二"、"十二"、"二十一" 转成整数，认不出返回 0。 */
    fun chineseNumber(text: String): Int {
        if (text.isNotEmpty() && text.all { it in '0'..'9' }) return text.toIntOrNull() ?: 0
        var total = 0
        var current = 0
        for (ch in text) {
            when (ch) {
                '百' -> { total += (if (current == 0) 1 else current) * 100; current = 0 }
                '十' -> { total += (if (current == 0) 1 else current) * 10; current = 0 }
                else -> current = DIGITS[ch] ?: return 0
            }
        }
        return total + current
    }

    data class Split(val base: String, val season: Int)

    /** "雾港 第二季" → (雾港, 2)；没有季数标记时 season 为 1。 */
    fun splitSeason(title: String): Split {
        for (pattern in SEASON_PATTERNS) {
            val match = pattern.find(title) ?: continue
            val season = chineseNumber(match.groupValues[1])
            if (season < 1 || season > 99) continue
            val base = (title.substring(0, match.range.first) + " " + title.substring(match.range.last + 1)).trim().replace(SEASON_TAIL, "")
            if (base.isEmpty()) return Split(title.trim(), 1)
            return Split(base, season)
        }
        return Split(title.trim(), 1)
    }

    /** 预告片、花絮返回 trailer，枪版返回 cam，正常为空。只看片名、备注、分类。 */
    fun incompleteKind(vod: Vod): String {
        val fields = listOf(vod.name, vod.remarks, vod.typeName).filter { it.isNotEmpty() }
        if (fields.any { TRAILER.containsMatchIn(it) }) return "trailer"
        if (CAM_NAME.containsMatchIn(vod.name) || CAM_NAME_SUFFIX.containsMatchIn(vod.name) ||
            listOf(vod.remarks, vod.typeName).any { CAM.containsMatchIn(it) || TS_VERSION.containsMatchIn(it) }) return "cam"
        if (listOf(vod.remarks, vod.typeName).any { COMMENTARY.containsMatchIn(it) } ||
            COMMENTARY_SUFFIX.containsMatchIn(vod.name)) return "commentary"
        return ""
    }

    fun score(wanted: Wanted, vod: Vod): Int = if (incompleteKind(vod).isNotEmpty()) 0 else rawScore(wanted, vod)

    private fun rawScore(wanted: Wanted, vod: Vod): Int {
        if (wanted.doubanId.isNotEmpty() && vod.doubanId == wanted.doubanId) return 100
        val series = wanted.type.isNotEmpty() && wanted.type != "movie"
        if (vod.kind.isNotEmpty() && wanted.type.isNotEmpty() && (vod.kind == "movie") != (wanted.type == "movie")) return 0

        val itemSplit = splitSeason(vod.name)
        val itemFull = normalizeTitle(vod.name)
        val itemBase = normalizeTitle(itemSplit.base)
        var score = 0
        for (name in listOf(wanted.title, wanted.originalTitle) + wanted.aliases) {
            if (name.isEmpty()) continue
            val split = splitSeason(name)
            val full = normalizeTitle(name)
            val base = normalizeTitle(split.base)
            if (full.isEmpty()) continue
            if (itemFull == full) { score = maxOf(score, 90); continue }
            // 片名去掉季数后相同，再看季数对不对得上
            if (series && base.isNotEmpty() && itemBase == base) {
                val season = if (wanted.season > 0) wanted.season else split.season
                if (itemSplit.season == season) score = maxOf(score, 85)
            }
        }
        if (score == 0) return 0
        if (wanted.year > 0 && vod.year > 0) {
            // 同名作品靠年份区分；分集作品的后几季年份可能差一点，放宽到 1 年
            if (Math.abs(wanted.year - vod.year) > 1) return if (series && score >= 85 && wanted.season > 1) score - 25 else 0
            score += 5
        }
        return score
    }

    /** 挑出最匹配的一条，都不匹配返回 null。 */
    fun best(wanted: Wanted, items: List<Vod>): Vod? {
        var best: Vod? = null
        var bestScore = 59
        for (item in items) {
            val s = score(wanted, item)
            if (s > bestScore) { best = item; bestScore = s }
        }
        return best
    }

    /** 搜索关键词：去掉「第二季」这类后缀，资源站按包含关系搜索，各季都能搜到。 */
    fun keyword(wanted: Wanted): String = splitSeason(wanted.title).base.ifEmpty { wanted.title }

    private val EPISODE_PATTERNS = listOf(
        Regex("第\\s*([0-9]{1,4})\\s*[集话話期回]"),
        Regex("第\\s*([一二三四五六七八九十百零两]{1,5})\\s*[集话話期回]"),
        Regex("(?<![A-Za-z0-9_])ep?\\.?\\s*([0-9]{1,4})(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
        Regex("^\\s*([0-9]{1,4})\\s*$"),
        Regex("^\\s*([0-9]{1,4})\\s*(?:集|话|話)?\\s*(?:[^0-9].*)?$"),
    )
    private val DATE_LIKE = listOf(Regex("^\\d{6,8}"), Regex("^\\d{4}[-./]\\d{1,2}[-./]\\d{1,2}"))

    /** 从集名里认出集数，认不出返回 null。综艺用日期当集名，不算集数。 */
    fun parseEpisodeLabel(label: String): Int? {
        val text = Normalizer.normalize(label, Normalizer.Form.NFKC).trim()
        if (text.isEmpty() || DATE_LIKE.any { it.containsMatchIn(text) }) return null
        for (pattern in EPISODE_PATTERNS) {
            val match = pattern.find(text) ?: continue
            val number = chineseNumber(match.groupValues[1])
            if (number in 1..5000) return number
        }
        return null
    }

    /** 给一条线路的各集编号：一半以上认不出来就全部按顺序编号，重复的往后顺延。 */
    fun numberEpisodes(labels: List<String>): List<Int> {
        val parsed = labels.map(::parseEpisodeLabel)
        if (parsed.count { it != null } * 2 < labels.size) return labels.indices.map { it + 1 }
        val used = HashSet<Int>()
        return parsed.mapIndexed { index, number ->
            var value = number ?: (index + 1)
            if (number != null && used.contains(number)) value = index + 1
            while (used.contains(value)) value++
            used += value
            value
        }
    }
}
