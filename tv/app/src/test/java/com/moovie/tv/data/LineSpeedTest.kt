package com.moovie.tv.data

import com.moovie.tv.data.LineSpeed.Info
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 和网页端 web/jstest/linespeed.test.js 的用例对应：两边的规则要一样。 */
class LineSpeedTest {
    @Test fun tiers() {
        assertEquals(LineSpeed.Tier.FAST, LineSpeed.tierOf(2.6))
        assertEquals(LineSpeed.Tier.FAST, LineSpeed.tierOf(2.0))
        assertEquals(LineSpeed.Tier.OK, LineSpeed.tierOf(1.5))
        assertEquals(LineSpeed.Tier.SLOW, LineSpeed.tierOf(1.29))
        assertEquals(LineSpeed.Tier.UNKNOWN, LineSpeed.tierOf(0.0))
    }

    @Test fun ordering() {
        val lines = listOf(
            "dead" to Info(dead = true, ratio = 5.0, order = 0),
            "slow" to Info(ratio = 0.8, order = 1),
            "unknown-far" to Info(ttfb = 600, order = 2),
            "fast" to Info(ratio = 2.4, order = 3),
            "faster" to Info(ratio = 4.0, order = 4),
            "ok" to Info(ratio = 1.6, order = 5),
            "unknown-near" to Info(ttfb = 200, order = 6),
            "missing" to Info(missing = true, ratio = 9.0, order = 7),
            "unknown-unchecked" to Info(order = 8),
        )
        val sorted = lines.sortedWith { a, b -> LineSpeed.ORDER.compare(a.second, b.second) }.map { it.first }
        assertEquals(listOf("faster", "fast", "unknown-near", "unknown-far", "unknown-unchecked", "ok", "slow", "missing", "dead"), sorted)
    }

    @Test fun orderingKeepsOriginalOrderForTies() {
        val lines = listOf("c" to Info(order = 2), "a" to Info(order = 0), "b" to Info(order = 1))
        assertEquals(listOf("a", "b", "c"), lines.sortedWith { a, b -> LineSpeed.ORDER.compare(a.second, b.second) }.map { it.first })
    }

    @Test fun labels() {
        assertEquals(LineSpeed.Label("播不了", LineSpeed.Tone.BAD), LineSpeed.label(dead = true, ratio = 3.0))
        assertEquals("没有这一集", LineSpeed.label(missing = true).text)
        assertEquals(LineSpeed.Label("2.6 倍速", LineSpeed.Tone.FAST), LineSpeed.label(ratio = 2.64))
        assertEquals(LineSpeed.Tone.OK, LineSpeed.label(ratio = 1.5).tone)
        assertEquals(LineSpeed.Tone.SLOW, LineSpeed.label(ratio = 0.7).tone)
        assertEquals("测速中…", LineSpeed.label(probing = true, ok = true).text)
        assertEquals("可以播", LineSpeed.label(ok = true).text)
        assertEquals("检查中…", LineSpeed.label(checking = true).text)
        assertEquals("", LineSpeed.label().text)
    }

    @Test fun records() {
        val now = 1_000_000_000_000L
        assertEquals(LineSpeed.Record(2.0, now), LineSpeed.merge(null, 2.0, now))
        assertEquals(LineSpeed.Record(3.0, now), LineSpeed.merge(LineSpeed.Record(2.0, now - 1000), 4.0, now))
        assertEquals(LineSpeed.Record(4.0, now), LineSpeed.merge(LineSpeed.Record(2.0, now - LineSpeed.RECORD_TTL_MS - 1), 4.0, now))
        assertEquals(LineSpeed.Record(2.0, now), LineSpeed.merge(LineSpeed.Record(2.0, now), 0.0, now))
        assertNull(LineSpeed.merge(null, 0.0, now))
        assertEquals("记录有上限", LineSpeed.Record(LineSpeed.MAX_RATIO, now), LineSpeed.merge(null, 1530.0, now))
        assertEquals(2.0, LineSpeed.fresh(LineSpeed.Record(2.0, now - 1000), now), 0.0)
        assertEquals(0.0, LineSpeed.fresh(LineSpeed.Record(2.0, now - LineSpeed.RECORD_TTL_MS - 1), now), 0.0)
    }

    @Test fun hosts() {
        assertEquals("c.example.com:18443", LineSpeed.hostOf("https://c.example.com:18443/a.ts"))
        assertEquals("c.example.com", LineSpeed.hostOf("https://c.example.com:443/a.ts"))
        assertEquals("c.example.com", LineSpeed.hostOf("http://c.example.com/a.ts"))
        assertEquals("", LineSpeed.hostOf("not a url"))
    }

    @Test fun mediaPlaylist() {
        val text = "#EXTM3U\n#EXTINF:4,\na.ts\n#EXTINF:6.5,\nhttps://cdn.example.com/b.ts\n#EXT-X-ENDLIST\n"
        assertEquals(listOf(
            LineSpeed.Segment("https://play.example.com/v/a.ts", 4.0, 0.0),
            LineSpeed.Segment("https://cdn.example.com/b.ts", 6.5, 4.0),
        ), LineSpeed.parseMedia(text, "https://play.example.com/v/index.m3u8"))
        assertTrue(LineSpeed.parseMedia("#EXTM3U\n#EXTINF:4,\n#EXT-X-BYTERANGE:100@0\nall.ts\n", "https://x.test/a.m3u8").isEmpty())
    }

    @Test fun middleSegmentsAvoidAds() {
        val segments = (0 until 10).map { LineSpeed.Segment("s$it", 10.0, it * 10.0) }
        assertEquals(listOf("s3", "s4", "s5"), LineSpeed.middle(segments, 3).map { it.url })
        assertEquals(listOf("s4"), LineSpeed.middle(segments, 1).map { it.url })
        assertEquals(listOf("s6", "s7", "s8"), LineSpeed.middle(segments, 3, listOf(30.0 to 60.0)).map { it.url })
        assertEquals(listOf("s0", "s1"), LineSpeed.middle(segments.take(2), 3).map { it.url })
        assertTrue(LineSpeed.middle(emptyList(), 3).isEmpty())
    }

    @Test fun probeRatio() {
        val parts = listOf(
            LineSpeed.Part(1_000_000, 1_000_000, 6.0, true),
            LineSpeed.Part(500_000, 1_000_000, 6.0, false),
            LineSpeed.Part(300_000, 0, 6.0, false),
        )
        assertEquals(3.0, LineSpeed.probeRatio(parts, 3000), 1e-9)
        assertEquals(0.0, LineSpeed.probeRatio(parts, 0), 0.0)
        assertEquals(0.0, LineSpeed.probeRatio(emptyList(), 1000), 0.0)
    }

    @Test fun busyMeterCountsOverlapOnce() {
        val meter = LineSpeed.BusyMeter()
        meter.add(0, 2000, 1_000_000, 6.0)
        meter.add(500, 2500, 1_000_000, 6.0)
        meter.add(1000, 3000, 1_000_000, 6.0)
        assertEquals(3000L, meter.busyMs())
        assertEquals(6.0, meter.value(), 1e-9)
        assertTrue(meter.known)
        meter.add(33_000, 34_000, 1_000_000, 6.0) // 缓冲攒满后停了 30 秒再下：空档不算
        assertEquals(4000L, meter.busyMs())
        assertEquals(6.0, meter.value(), 1e-9)
        assertFalse(meter.isSlow(1f))
        assertTrue(meter.isSlow(5f))
    }

    @Test fun busyMeterKeepsRecentSamples() {
        val meter = LineSpeed.BusyMeter(window = 2)
        meter.add(0, 10_000, 1_000_000, 1.0)
        meter.add(20_000, 21_000, 1_000_000, 6.0)
        meter.add(22_000, 23_000, 1_000_000, 6.0)
        assertEquals(6.0, meter.value(), 1e-9)
        assertFalse("样本不到 3 个不下结论", meter.known)
        meter.add(30_000, 30_005, 1_000_000, 6.0) // 5 毫秒：缓存里拿的，不算
        assertEquals(6.0, meter.value(), 1e-9)
    }
}
