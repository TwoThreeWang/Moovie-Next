package com.moovie.tv.data

import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 综艺按「期」选集，逐条移植自网页端 web/static/js/lib/issue.js（两边规则要一致，IssueTest 用的是同一批例子）。
 *
 * 资源站的综艺集名很乱（「20261010第1期上」「加更第1期」「第20261010期」「20261010上」……），
 * 这里把每个集名认成「第几期、哪个版本、哪一段」，编成一个整数当集号，各个源按这个集号对齐：
 *   集号 = 期号 × 100 + 版本 × 10 + 段落。先导片是第 0 期。
 *   版本：0 正片，1 加更，2 第二个加更，3 沉浸版，4 日记，5 福利篇，6 会员版。段落：1 整期，2 上，3 中，4 下。
 * 集号末两位是 00 表示「第 n 期，哪段都行」。账号里的播放进度也存这个集号，和网页端互通。
 */
object Issue {
    private const val WHOLE = 1
    private val HALVES = mapOf('上' to 2, '中' to 3, '下' to 4)
    private val HALF_NAMES = mapOf(2 to "上", 3 to "中", 4 to "下")

    private class Variant(val code: Int, val name: String, val pattern: Regex)

    // 顺序要紧：先认「还有加更」，再认「加更」
    private val VARIANTS = listOf(
        Variant(2, "加更 2", Regex("还有加更|特别加更|二次加更|加更\\s*[2二]|加更版\\s*[2二]")),
        Variant(1, "加更", Regex("(?:游戏)?加更版?")),
        Variant(3, "沉浸版", Regex("沉浸版?")),
        Variant(4, "日记", Regex("(?:旅行)?日记")),
        Variant(5, "福利篇", Regex("福利篇?")),
        Variant(6, "会员版", Regex("会员版|会员加长版|加长版|plus版?", RegexOption.IGNORE_CASE)),
    )
    private val VARIANT_NAMES = VARIANTS.associate { it.code to it.name }

    // 不是一期节目的片段：纯享、彩蛋、回顾特辑、花絮、直拍……不进选集。JS 的 \b 只认 ASCII，这里写成显式的前后不是 ASCII 字母数字
    private val EXTRA = Regex(
        "纯享|彩蛋|抢鲜|超前|回顾|特辑|花絮|预告|片花|直播|直拍|竖屏|总宣|宣传|专访|片段|精彩|看点|幕后|独家|联动|" +
            "(?<![A-Za-z0-9_])mv(?![A-Za-z0-9_])|reaction|(?<![A-Za-z0-9_])cut(?![A-Za-z0-9_])",
        RegexOption.IGNORE_CASE,
    )
    private val SEPARATORS = Regex("[\\s·・:：\\-_|/,，、]+")
    private val INVISIBLE = Regex("[\u200B-\u200D\uFEFF]")
    private val BRACKETS = Regex("[()（）【】\\[\\]《》]")
    private val DATE = Regex("^(?:第\\s*)?((?:20)?\\d{2})[-./]?(\\d{2})[-./]?(\\d{2})(?!\\d)")
    private val NUMBERED = Regex("第\\s*([0-9]{1,4}|[一二三四五六七八九十百零两]{1,5})\\s*期")
    private val PILOT = Regex("先导(?:片|篇)?")
    private val HAS_DIGIT = Regex("[0-9一二三四五六七八九十]")
    private val EPISODE_WORD = Regex("第?\\s*[0-9一二三四五六七八九十百零两]+\\s*[集话話回]?")
    private val HALF = Regex("^([上中下])(?:篇|集|部)?$")

    fun encode(issue: Int, variant: Int, half: Int) = issue * 100 + variant * 10 + half
    fun issueOf(code: Int) = code / 100
    fun variantOf(code: Int) = code % 100 / 10
    fun halfOf(code: Int) = code % 10

    /** 选集按钮上的文字（不带期号）：「上」「加更」「日记 下」；正片整期是「正片」。 */
    fun partName(code: Int): String {
        val words = listOfNotNull(VARIANT_NAMES[variantOf(code)], HALF_NAMES[halfOf(code)])
        return if (words.isEmpty()) "正片" else words.joinToString(" ")
    }

    /** 完整文字：「第 3 期 下」「第 2 期 加更」「先导片 上」「第 5 期」。 */
    fun label(code: Int): String {
        val issue = issueOf(code)
        val head = if (issue == 0) "先导片" else "第 $issue 期"
        return if (variantOf(code) == 0 && (halfOf(code) == WHOLE || halfOf(code) == 0)) head else "$head ${partName(code)}"
    }

    data class Parsed(val issue: Int?, val variant: Int?, val half: Int?, val date: String, val other: Boolean)

    private fun takeDate(text: String): Pair<String, String> {
        val match = DATE.find(text) ?: return "" to text
        val year = if (match.groupValues[1].length == 2) "20" + match.groupValues[1] else match.groupValues[1]
        val month = match.groupValues[2].toInt()
        val day = match.groupValues[3].toInt()
        if (month !in 1..12 || day !in 1..31) return "" to text
        // 「第20261010期」：日期占了期号的位置，去掉后面的「期」
        val rest = text.substring(match.range.last + 1).replace(Regex("^\\s*期"), "")
        return (year + match.groupValues[2] + match.groupValues[3]) to rest
    }

    /** 认一个综艺集名；片段、认不出来返回 null。issue 为 null 表示只有日期，variant、half 为 null 表示没写，要靠别的源推断。 */
    fun parse(label: String): Parsed? {
        var text = Normalizer.normalize(label, Normalizer.Form.NFKC).replace(INVISIBLE, "").replace(BRACKETS, " ").trim()
        if (text.isEmpty() || EXTRA.containsMatchIn(text)) return null
        val (date, rest) = takeDate(text)
        text = rest.replace(SEPARATORS, " ").trim()

        var issue: Int? = null
        val numbered = NUMBERED.find(text)
        if (numbered != null) {
            issue = Match.chineseNumber(numbered.groupValues[1])
            text = text.replace(numbered.value, " ") // 有的站会重复写：「第5期第5期下」
        } else if (text.contains("先导")) {
            issue = 0
            text = PILOT.replaceFirst(text, " ")
        }

        var variant: Int? = null
        for (candidate in VARIANTS) {
            if (candidate.pattern.containsMatchIn(text)) {
                variant = candidate.code
                text = candidate.pattern.replaceFirst(text, " ")
                break
            }
        }

        // 有的站把综艺也写成「第1集」「01」，一天两期时写「20261022-01」
        if (issue == null && HAS_DIGIT.containsMatchIn(text)) {
            val number = Match.parseEpisodeLabel(text)
            if (number != null) {
                issue = number
                text = EPISODE_WORD.replaceFirst(text, " ")
            }
        }
        if (issue == null && date.isEmpty()) return null

        text = text.replace(SEPARATORS, "")
        var half: Int? = null
        var other = false
        val halfMatch = HALF.find(text)
        if (halfMatch != null) half = HALVES[halfMatch.groupValues[1][0]] else if (text.isNotEmpty()) other = true
        // 只有日期、后面又是认不出来的字：多半是片段
        if (issue == null && other) return null
        if (variant == null && half != null) variant = 0 // 写了上下没写版本，就是正片
        if (issue != null) {
            if (variant == null) variant = 0
            if (half == null) half = WHOLE
        }
        return Parsed(issue, variant, half, date, other)
    }

    private fun vote(table: MutableMap<String, MutableMap<Int, Int>>, key: String, value: Int) {
        val counts = table.getOrPut(key) { LinkedHashMap() }
        counts[value] = (counts[value] ?: 0) + 1
    }

    // 票数最多的；平票时取小的（上比下早，正片比加更早）
    private fun winner(counts: Map<Int, Int>?, accept: (Int) -> Boolean = { true }): Int? {
        var best: Int? = null
        var most = 0
        for ((value, count) in counts ?: return null) {
            if (!accept(value)) continue
            if (count > most || (count == most && best != null && value < best)) { best = value; most = count }
        }
        return best
    }

    private fun neighborDates(date: String): List<String> {
        val format = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val day = format.parse(date)?.time ?: return emptyList()
        return listOf(-1, 1).map { format.format(java.util.Date(day + it * 86_400_000L)) }
    }

    // 只有日期的集名：在别的源同一天的集里找版本、段落都对得上的；段落对不上时只借期号。
    // 各站标的日期常差一天，同一天找不到时，版本和段落都写明了的再看前后一天。
    private fun inferFromDate(item: Parsed, byDate: Map<String, Map<Int, Int>>): Int? {
        val counts = byDate[item.date]
        val fits = { code: Int -> (item.variant == null || variantOf(code) == item.variant) && (item.half == null || halfOf(code) == item.half) }
        winner(counts, fits)?.let { return it }
        if (counts == null && item.variant != null && item.half != null) {
            for (date in neighborDates(item.date)) winner(byDate[date], fits)?.let { return it }
        }
        val variant = item.variant ?: return null
        // 一天播了两期整期（别的源写「第1期」「第2期」），这个源却写成「上」「下」：上是当天第一期，下是最后一期
        if (item.half != null && item.half != WHOLE) {
            val sameDay = counts?.keys.orEmpty().filter { variantOf(it) == variant && halfOf(it) == WHOLE }.map(::issueOf).distinct().sorted()
            if (sameDay.size >= 2) {
                val issue = when (item.half) { HALVES['上'] -> sameDay.first(); HALVES['下'] -> sameDay.last(); else -> sameDay[1] }
                return encode(issue, variant, WHOLE)
            }
        }
        val sameVariant = winner(counts) { variantOf(it) == variant } ?: return null
        return encode(issueOf(sameVariant), variant, item.half ?: WHOLE)
    }

    /**
     * 给所有源的所有线路分配集号。lines 是各条线路的集名，返回同样形状的集号（认不出来为 null）。
     * 只有日期的集名靠其他源对齐；所有源都没有期号时按日期先后编期号；同一条线路里重复的集号只保留第一个。
     */
    fun assign(lines: List<List<String>>): List<List<Int?>> {
        val parsed = lines.map { line -> line.map(::parse) }
        val byDate = LinkedHashMap<String, MutableMap<Int, Int>>()
        for (list in parsed) for (item in list) {
            if (item != null && item.date.isNotEmpty() && item.issue != null && !item.other) vote(byDate, item.date, encode(item.issue, item.variant!!, item.half!!))
        }
        var dateRank: Map<String, Int>? = null
        if (parsed.none { list -> list.any { it?.issue != null } }) {
            val dates = parsed.flatten().mapNotNull { it?.date?.takeIf { d -> d.isNotEmpty() } }.distinct().sorted()
            dateRank = dates.withIndex().associate { it.value to it.index + 1 }
        }
        return parsed.map { list ->
            val used = HashSet<Int>()
            list.map { item ->
                var code: Int? = when {
                    item == null -> null
                    item.issue != null -> encode(item.issue, item.variant!!, item.half!!)
                    dateRank != null -> dateRank[item.date]?.let { encode(it, item.variant ?: 0, item.half ?: WHOLE) }
                    else -> inferFromDate(item, byDate)
                }
                if (code != null && !used.add(code)) code = null
                code
            }
        }
    }

    /** 每一期是不是都只有正片整期：是的话选集像剧集一样排一排数字。 */
    fun flat(codes: Collection<Int>) = codes.all { it % 100 == WHOLE }

    /** 「第 n 期，哪段都行」（末两位 00）换成实际有的段落：先找正片，没有再用这一期的第一段。 */
    fun resolve(code: Int, available: Collection<Int>): Int {
        if (code % 100 != 0) return code
        val parts = available.filter { issueOf(it) == issueOf(code) }.sorted()
        return parts.firstOrNull { variantOf(it) == 0 } ?: parts.firstOrNull() ?: code
    }

    /** 最新一期正片的期号，没有返回 0。 */
    fun latest(codes: Collection<Int>): Int = codes.filter { variantOf(it) == 0 }.maxOfOrNull(::issueOf) ?: 0
}
