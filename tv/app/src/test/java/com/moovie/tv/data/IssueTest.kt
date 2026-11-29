package com.moovie.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 和网页端 web/jstest/issue.test.js 同一批例子（资源站里的真实集名，2026-11-23 节选）。 */
class IssueTest {
    private val wujin = listOf("20260905", "20261001先导片上", "20261001先导片下", "20261001先导片·沙滩小黑脚纯享", "20261010第1期上",
        "20261010第1期上·慢速目击证人纯享", "20261010第1期下", "20261010第1期下纯享", "20261012加更第1期", "20261013第1期还有加更",
        "20261015第1期花絮特辑", "20261017第2期上", "20261018第2期下", "20261019第2期加更", "20261023第3期超前彩蛋", "20261024第3期上")
    private val baofeng = listOf("20260905回顾特辑", "20261001先导片", "20261010第1期上", "20261010第1期上·捣蛋鱼医生纯享", "20261011第1期下",
        "20261012加更第1期", "20261013第1期还有加更", "20261015(第1期花絮特辑)", "20261017第2期上", "20261018第2期下", "20261019第2期加更",
        "20261024第3期上")
    private val jisu = listOf("260905回顾特辑", "先导片上", "先导片下", "沙滩小黑脚纯享", "第1期上", "第1期上纯享", "第1期上纯享", "第1期下", "加更第1期",
        "第1期还有加更", "261030直播回放", "第2期上", "第2期下")
    private val feifan = listOf("第20261010期", "第20261010期纯享", "第20261010期捣蛋", "第20261011期", "第20261012期", "第20261013期", "第20261015期",
        "第20261017期", "第20261024期上", "第20261024期下", "第20261025期")
    private val dytt = listOf("20260905回顾特辑", "20261001先导片上", "20261010上", "20261010捣蛋鱼医生纯享", "20261011下", "20261012加更",
        "20261013还有加更", "20261015花絮特辑", "20261017上", "20261018下", "20261024上·笨蛋杀手纯享", "20261024上")

    private fun p(label: String) = Issue.parse(label)?.let { listOf(it.issue, it.variant, it.half, it.date) }
    private fun issues(labels: List<String>, codes: List<Int?>) = labels.zip(codes).filter { it.second != null }
    private fun codes(codes: List<Int?>) = codes.filterNotNull()

    @Test fun parseLabels() {
        assertEquals(listOf(1, 0, 2, "20261010"), p("20261010第1期上"))
        assertEquals(listOf(1, 1, 1, ""), p("加更第1期"))
        assertEquals(listOf(1, 2, 1, ""), p("第1期还有加更"))
        assertEquals(listOf(0, 0, 4, "20261001"), p("20261001先导片下"))
        assertEquals(listOf(5, 0, 1, ""), p("第5期"))
        assertEquals(listOf(12, 0, 4, ""), p("第十二期 下"))
        assertEquals(listOf(3, 0, 1, ""), p("第3集"))
        assertEquals(listOf(3, 0, 2, "20261029"), p("20261029 第3期（上）"))
        assertEquals(listOf(5, 0, 4, "20261112"), p("20261112第5期第5期下"))
        assertEquals(listOf(4, 3, 2, "20261106"), p("20261106沉浸版第4期上"))
        assertEquals(listOf(2, 4, 4, "20260709"), p("20260709(旅行日记第2期（下）)"))
        assertEquals(listOf(2, 1, 1, ""), p("游戏加更第2期"))
        assertEquals(listOf(2, 2, 1, ""), p("特别加更第2期"))
        assertEquals(listOf(1, 5, 2, ""), p("福利篇第1期上"))
        assertEquals(listOf(2, 0, 1, "20261022"), p("20261022-02"))
        assertEquals(Issue.Parsed(8, 0, 1, "", true), Issue.parse("第8期：某某做客"))
    }

    @Test fun dateOnlyLabels() {
        assertEquals(listOf(null, null, null, "20261010"), p("第20261010期"))
        assertEquals(listOf(null, 0, 4, "20261011"), p("20261011下"))
        assertEquals(listOf(null, 1, null, "20261012"), p("2026-10-12 加更"))
        assertEquals(listOf(null, 3, 2, "20261030"), p("20261030沉浸版上"))
        assertEquals(listOf(null, 4, 2, "20260709"), p("​20260709旅行日记上"))
        assertNull(Issue.parse("第20261010期捣蛋"))
        assertNull(Issue.parse("20260702(地球团集结前)"))
    }

    @Test fun clipsAreNotIssues() {
        for (label in listOf("20261010第1期上·慢速目击证人纯享", "20261120(第7期超前彩蛋)", "20260905回顾特辑", "20260919回顾特辑第1期上",
            "20261015第1期花絮特辑", "261030直播回放", "第20261010期纯享", "20261106抢鲜版第3期", "20260623超前抢鲜看", "20260627总宣",
            "20260706竖屏直拍", "20260805(半熟恋人5特别联动)", "20260830(迷妹专访)", "MV纯享", "", "正片")) {
            assertNull(label, Issue.parse(label))
        }
    }

    @Test fun alignAcrossSources() {
        val r = Issue.assign(listOf(wujin, baofeng, jisu, feifan, dytt))
        assertEquals(listOf("20261001先导片上" to 2, "20261001先导片下" to 4, "20261010第1期上" to 102, "20261010第1期下" to 104,
            "20261012加更第1期" to 111, "20261013第1期还有加更" to 121, "20261017第2期上" to 202, "20261018第2期下" to 204, "20261019第2期加更" to 211,
            "20261024第3期上" to 302), issues(wujin, r[0]))
        assertEquals(listOf(1, 102, 104, 111, 121, 202, 204, 211, 302), codes(r[1]))
        assertEquals(listOf(2, 4, 102, 104, 111, 121, 202, 204), codes(r[2]))
        assertEquals(listOf("第20261010期" to 102, "第20261011期" to 104, "第20261012期" to 111, "第20261013期" to 121,
            "第20261017期" to 202, "第20261024期上" to 302, "第20261024期下" to 304), issues(feifan, r[3]))
        assertEquals(listOf("20261001先导片上" to 2, "20261010上" to 102, "20261011下" to 104, "20261012加更" to 111,
            "20261013还有加更" to 121, "20261017上" to 202, "20261018下" to 204, "20261024上" to 302), issues(dytt, r[4]))
    }

    @Test fun variantsNumberedSeparately() {
        val a = listOf("20261022第1期", "20261022第2期", "20261022沉浸版第1期", "20261023加更版第1期", "20261023沉浸版第2期",
            "20261029 第3期（上）", "20261030加更版", "20261105上", "20261105下", "20261106抢鲜版第3期", "20261106沉浸版第4期上",
            "20261112第5期上", "20261112第5期第5期下")
        val b = listOf("20261022第1期", "20261022第2期", "20261029第3期上", "20261029第3期下", "20261030加更版第2期",
            "20261105第4期上", "20261105第4期下", "20261112第5期上", "20261112第5期下", "20261120抢鲜版")
        val c = listOf("第20261022期上", "第20261022期下", "第20261023期加更", "第20261023期抢鲜", "第20261029期", "第20261030期加更", "第20261105期上")
        val d = listOf("20261022-01", "20261022-02", "20261022沉浸版", "20261023加更版", "20261029上", "20261030沉浸版上", "20261105下")
        val r = Issue.assign(listOf(a, b, c, d))
        assertEquals(listOf(101, 201, 131, 111, 231, 302, 211, 402, 404, 432, 502, 504), codes(r[0]))
        assertEquals(listOf(101, 201, 302, 304, 211, 402, 404, 502, 504), codes(r[1]))
        assertEquals(listOf(101, 201, 111, 302, 211, 402), codes(r[2]))
        assertEquals(listOf(101, 201, 131, 111, 302, 404), codes(r[3]))
    }

    @Test fun neighborDaysAndDateOnly() {
        val r = Issue.assign(listOf(listOf("20261010第1期上", "20261010第1期下", "20261031第4期上"), listOf("20261010上", "20261011下", "20261101上", "20261011")))
        assertEquals(listOf(102, 104, 402, null), r[1])
        val s = Issue.assign(listOf(listOf("20261101", "20261102", "20261103"), listOf("第20261102期", "第20261104期")))
        assertEquals(listOf(101, 201, 301), s[0])
        assertEquals(listOf(201, 401), s[1])
        assertEquals(listOf(101, null, 201), Issue.assign(listOf(listOf("第1期", "第1期 嘉宾特别版", "第2期")))[0])
    }

    @Test fun labelsAndResolve() {
        assertEquals("第 3 期 上", Issue.label(302))
        assertEquals("第 2 期 加更", Issue.label(211))
        assertEquals("第 1 期 加更 2", Issue.label(121))
        assertEquals("第 2 期 日记 下", Issue.label(244))
        assertEquals("第 5 期", Issue.label(501))
        assertEquals("先导片 下", Issue.label(4))
        assertEquals("正片", Issue.partName(501))
        assertEquals("沉浸版", Issue.partName(131))
        assertTrue(Issue.flat(listOf(101, 201, 301)))
        assertEquals(102, Issue.resolve(100, listOf(102, 104, 111)))
        assertEquals(211, Issue.resolve(200, listOf(111, 211, 221)))
        assertEquals(300, Issue.resolve(300, listOf(102)))
        assertEquals(104, Issue.resolve(104, listOf(102)))
        assertEquals(3, Issue.latest(listOf(2, 102, 711, 302)))
        assertEquals(0, Issue.latest(emptyList()))
    }
}
