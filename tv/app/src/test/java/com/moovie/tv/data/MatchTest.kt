package com.moovie.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 和网页端 web/jstest/lib.test.js 同样的例子：两边的片名、集数、匹配规则要一致。 */
class MatchTest {
    private val source = Source("s", "源", "https://s.example/api.php/provide/vod/")
    private fun item(name: String, year: Int = 0, kind: String = "", doubanId: String = "", remarks: String = "", typeName: String = "") =
        Vod(source, "1", name, year, typeName, "", remarks, "", emptyList(), doubanId, kind)

    private val media = Wanted("雾港 第二季", "Fog Harbor", listOf("雾港2"), 2026, "tv", 2, "36000001")

    @Test fun normalize() {
        assertEquals("雾港第二季", Match.normalizeTitle("雾港 第二季"))
        assertEquals("雾港第二季", Match.normalizeTitle("雾港：第二季"))
        assertEquals("theshawshankredemption", Match.normalizeTitle("  The Shawshank Redemption "))
        assertEquals("abc123", Match.normalizeTitle("ＡＢＣ１２３"))
        assertEquals("", Match.normalizeTitle("!!!"))
    }

    @Test fun seasons() {
        assertEquals(Match.Split("雾港", 1), Match.splitSeason("雾港"))
        assertEquals(Match.Split("雾港", 2), Match.splitSeason("雾港 第二季"))
        assertEquals(Match.Split("雾港", 12), Match.splitSeason("雾港第十二季"))
        assertEquals(Match.Split("Dark", 3), Match.splitSeason("Dark Season 3"))
        assertEquals(Match.Split("风骚律师", 6), Match.splitSeason("风骚律师 S06"))
        assertEquals(Match.Split("第二季", 1), Match.splitSeason("第二季"))
        assertEquals(21, Match.chineseNumber("二十一"))
        assertEquals(0, Match.chineseNumber("甲"))
    }

    @Test fun episodeLabels() {
        val cases = mapOf(
            "第05集" to 5, "第5话" to 5, "05" to 5, "5" to 5, "EP05" to 5, "ep.12" to 12, "E3" to 3, "第二十集" to 20, "第十期" to 10,
            "12集" to 12, "第1集 超前点映" to 1, "HD" to null, "正片" to null, "国语版" to null, "20261108期" to null, "2026-11-08" to null, "" to null,
            "花絮" to null, "１２" to 12,
        )
        for ((label, want) in cases) assertEquals(label, want, Match.parseEpisodeLabel(label))
        assertEquals(listOf(1, 2, 3), Match.numberEpisodes(listOf("第01集", "第02集", "第03集")))
        assertEquals(listOf(1, 2, 3), Match.numberEpisodes(listOf("第01集", "彩蛋", "第03集")))
        assertEquals(listOf(1, 2, 3), Match.numberEpisodes(listOf("第01集", "第01集", "第02集")))
        assertEquals(listOf(1, 2, 3, 4), Match.numberEpisodes(listOf("上", "中", "下", "第9集")))
        assertEquals(listOf(1, 2), Match.numberEpisodes(listOf("20261101期", "20261108期")))
        assertEquals(listOf(5, 6), Match.numberEpisodes(listOf("第05集", "第06集")))
    }

    @Test fun scoring() {
        assertEquals(100, Match.score(media, item("完全不同", doubanId = "36000001")))
        assertTrue(Match.score(media, item("雾港第二季", 2026, "series")) >= 90)
        assertTrue("季数写法不同也能对上", Match.score(media, item("雾港 第2季")) >= 85)
        assertTrue("别名", Match.score(media, item("雾港2")) >= 90)
        assertEquals("第一季不是第二季", 0, Match.score(media, item("雾港")))
        assertEquals(0, Match.score(media, item("雾港 第三季")))
        assertEquals("类型不符", 0, Match.score(media, item("雾港第二季", kind = "movie")))
        assertEquals(0, Match.score(media, item("雾港往事")))
        val movie = Wanted("回声", "", emptyList(), 2024, "movie", 1, "")
        assertTrue(Match.score(movie, item("回声", 2024)) > Match.score(movie, item("回声")))
        assertEquals("同名但年份差很多", 0, Match.score(movie, item("回声", 2010)))
        assertTrue("年份允许差一年", Match.score(movie, item("回声", 2025)) > 0)
        assertEquals("雾港第二季", Match.best(media, listOf(item("雾港"), item("雾港第二季", 2026), item("雾港2")))?.name)
        assertNull(Match.best(media, listOf(item("雾港"))))
        assertEquals("雾港", Match.keyword(media))
    }

    @Test fun trailersAndCams() {
        assertEquals("预告片即使豆瓣 ID 相同也不选", 0, Match.score(media, item("雾港 第二季（预告片）", doubanId = "36000001", remarks = "预告片")))
        assertEquals("cam", Match.incompleteKind(item("雾港 第二季", remarks = "HDTC")))
        assertEquals("", Match.incompleteKind(item("雾港 第二季", remarks = "HDTV")))
        assertEquals("commentary", Match.incompleteKind(item("回声（解说版）")))
        assertEquals("commentary", Match.incompleteKind(item("回声", remarks = "电影解说")))
        assertEquals("", Match.incompleteKind(item("电影解说员")))
        assertEquals("", Match.incompleteKind(item("回声", remarks = "抢先看 第12集")))
        assertEquals("", Match.incompleteKind(item("回声", remarks = "TS")))
        assertEquals("cam", Match.incompleteKind(item("回声", remarks = "TS 国语")))
        assertEquals("cam", Match.incompleteKind(item("回声（TS）")))
        for (suffix in listOf("HDTC", "HD-TS", "CAM", "TC中字", "TS国语", "HDCAM")) {
            val vod = item("某某电影 $suffix", doubanId = "36000001", remarks = "HD")
            assertEquals(suffix, "cam", Match.incompleteKind(vod))
            assertEquals(suffix, 0, Match.score(Wanted("某某电影", "", emptyList(), 2024, "movie", 1, "36000001"), vod))
        }
        for (name in listOf("Totsuki", "CAMEL", "TCL 电视", "某某电影 TS")) {
            assertEquals(name, "", Match.incompleteKind(item(name)))
        }
        assertEquals("series", Cms.kindFromType("国产剧"))
        assertEquals("movie", Cms.kindFromType("剧情片"))
        assertEquals("", Cms.kindFromType("纪录片"))
    }
}
