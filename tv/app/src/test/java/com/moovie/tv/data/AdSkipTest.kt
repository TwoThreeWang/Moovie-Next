package com.moovie.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 用网页端 web/static/js/lib/m3u8.js 对同一份清单算出的结果核对：候选片段的位置和指纹必须一模一样。 */
class AdSkipTest {
    @Test fun fragmentedMainBody() {
        val text = buildString {
            append("#EXTM3U\n")
            for (part in 0 until 6) {
                if (part > 0) append("#EXT-X-DISCONTINUITY\n")
                for (i in 0 until 20) append("#EXTINF:2,\n/main/${part * 20 + i}.ts\n")
                if (part == 2) {
                    append("#EXT-X-DISCONTINUITY\n")
                    for (i in 0 until 9) append("#EXTINF:2,\n/other/$i.ts\n")
                }
            }
            append("#EXT-X-ENDLIST")
        }
        val found = AdSkip.analyze(text, "https://cdn.example.com/index.m3u8")
        assertEquals(1, found.size)
        assertEquals(120.0, found[0].start, 1e-9)
        assertEquals(138.0, found[0].end, 1e-9)
        assertEquals(0, AdSkip.analyze(text.replace("/other/", "/main/"), "https://cdn.example.com/index.m3u8").size)
    }
    private val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:5.005,\nhttps://ads.example.com/ad/pre0.ts\n#EXTINF:5.005,\nhttps://ads.example.com/ad/pre1.ts\n#EXTINF:5.005,\nhttps://ads.example.com/ad/pre2.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:4.000,\nmain/seg0.ts\n#EXTINF:4.000,\nmain/seg1.ts\n#EXTINF:4.000,\nmain/seg2.ts\n#EXTINF:4.000,\nmain/seg3.ts\n#EXTINF:4.000,\nmain/seg4.ts\n#EXTINF:4.000,\nmain/seg5.ts\n#EXTINF:4.000,\nmain/seg6.ts\n#EXTINF:4.000,\nmain/seg7.ts\n#EXTINF:4.000,\nmain/seg8.ts\n#EXTINF:4.000,\nmain/seg9.ts\n#EXTINF:4.000,\nmain/seg10.ts\n#EXTINF:4.000,\nmain/seg11.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:2.000,\n/other/ad/mid0.ts\n#EXTINF:2.000,\n/other/ad/mid1.ts\n#EXTINF:2.000,\n/other/ad/mid2.ts\n#EXTINF:2.000,\n/other/ad/mid3.ts\n#EXTINF:2.000,\n/other/ad/mid4.ts\n#EXTINF:2.000,\n/other/ad/mid5.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:4.000,\nmain/seg12.ts\n#EXTINF:4.000,\nmain/seg13.ts\n#EXTINF:4.000,\nmain/seg14.ts\n#EXTINF:4.000,\nmain/seg15.ts\n#EXTINF:4.000,\nmain/seg16.ts\n#EXTINF:4.000,\nmain/seg17.ts\n#EXTINF:4.000,\nmain/seg18.ts\n#EXTINF:4.000,\nmain/seg19.ts\n#EXTINF:4.000,\nmain/seg20.ts\n#EXTINF:4.000,\nmain/seg21.ts\n#EXTINF:4.000,\nmain/seg22.ts\n#EXTINF:4.000,\nmain/seg23.ts\n#EXTINF:4.000,\nmain/seg24.ts\n#EXTINF:4.000,\nmain/seg25.ts\n#EXTINF:4.000,\nmain/seg26.ts\n#EXTINF:4.000,\nmain/seg27.ts\n#EXTINF:4.000,\nmain/seg28.ts\n#EXTINF:4.000,\nmain/seg29.ts\n#EXT-X-ENDLIST"
    private val url = "https://cdn.example.com/v/abc/index.m3u8"

    @Test fun sameFingerprintsAsWeb() {
        val found = AdSkip.analyze(playlist, url)
        assertEquals(2, found.size)
        assertEquals(0.0, found[0].start, 1e-9)
        assertEquals(15.015, found[0].end, 1e-9)
        assertEquals("2ea9e83667bb79e7ea02d62ad56c3bfd9acb7d77532d7a500bd72fb4a51947e2", found[0].hex)
        assertEquals(63.015, found[1].start, 1e-9)
        assertEquals(75.015, found[1].end, 1e-9)
        assertEquals("02216e4285bcc73febd42a30a8233a46732ac148909453a2669b3fe789729d30", found[1].hex)
    }

    @Test fun ignoresLiveAndTinyPlaylists() {
        assertEquals(0, AdSkip.analyze(playlist.replace("#EXT-X-ENDLIST", ""), url).size)
        assertEquals(0, AdSkip.analyze("#EXTM3U\n#EXTINF:4,\na.ts\n#EXT-X-ENDLIST", url).size)
    }

    @Test fun masterPlaylistPicksHighestBandwidth() {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nlow/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2500000\nhigh/index.m3u8\n"
        assertEquals("https://cdn.example.com/v/high/index.m3u8", AdSkip.pickVariant(master, "https://cdn.example.com/v/index.m3u8"))
    }

    @Test fun fingerprintList() {
        // 格式："MVFP" | 版本 1 | 前缀 16 字节 | 保留 2 | 已确认数 | 已否认数 | 前缀…
        fun prefix(hex: String) = ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val confirmed = listOf("2ea9e83667bb79e7ea02d62ad56c3bfd9acb7d77532d7a500bd72fb4a51947e2", "ff" + "00".repeat(31)).sorted()
        val rejected = listOf("02216e4285bcc73febd42a30a8233a46732ac148909453a2669b3fe789729d30")
        val bytes = java.io.ByteArrayOutputStream()
        bytes.write("MVFP".toByteArray()); bytes.write(byteArrayOf(1, 16, 0, 0))
        bytes.write(byteArrayOf(0, 0, 0, confirmed.size.toByte())); bytes.write(byteArrayOf(0, 0, 0, rejected.size.toByte()))
        confirmed.forEach { bytes.write(prefix(it)) }
        rejected.forEach { bytes.write(prefix(it)) }
        val list = AdSkip.FpList.parse(bytes.toByteArray())!!
        assertEquals("confirmed", list.lookup("2ea9e83667bb79e7ea02d62ad56c3bfd9acb7d77532d7a500bd72fb4a51947e2"))
        assertEquals("rejected", list.lookup("02216e4285bcc73febd42a30a8233a46732ac148909453a2669b3fe789729d30"))
        assertEquals("unknown", list.lookup("00".repeat(32)))
        assertEquals("unknown", list.lookup("not-hex"))
        assertNull(AdSkip.FpList.parse("MVFP".toByteArray()))
    }
}
