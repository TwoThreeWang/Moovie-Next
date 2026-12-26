package com.moovie.tv.data

import android.content.Context
import com.moovie.tv.BuildConfig
import com.moovie.tv.net.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * 跳过视频里插的广告，逐条移植自网页端 web/static/js/lib/m3u8.js 和 fplist.js（两边要一致，AdSkipTest 用网页端算出的指纹核对）。
 *
 * 只看 HLS 播放清单的文本：按不连续标记、加密方式、分片目录把清单切成几块，找出结构上像广告的块，
 * 算一个指纹（规范化文本的 SHA-256），和影牛下发的众包指纹列表比对：已确认的自动跳过，没人确认过的问一句。
 * 判断完全在本地；发给服务器的只有用户主动投的票。改指纹算法会让已经众包确认的指纹全部作废。
 */
object AdSkip {
    data class Candidate(val start: Double, val end: Double, val dur: Double, val score: Int, val hex: String) {
        var status: String = "unknown" // confirmed、rejected、unknown
    }

    private class Seg(
        val dur: Double, val uri: String, val path: String, val family: String, val br: String,
        val kURI: String, val kMethod: String, val discont: Boolean,
    )

    private class Block(val segs: MutableList<Seg>, val family: String, val kURI: String, val kMethod: String) {
        var start = 0.0
        var end = 0.0
        var dur = 0.0
        var idx = 0
        var first = false
        var last = false
    }

    private val BASE = "http://x".toHttpUrlOrNull()!!
    private val LEADING_NUMBER = Regex("^\\s*[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")

    private fun resolvePath(uri: String, base: String): String {
        val baseUrl = base.toHttpUrlOrNull() ?: BASE
        return baseUrl.resolve(uri)?.encodedPath ?: uri
    }

    private fun pathFamily(path: String): String {
        val p = BASE.resolve(path)?.encodedPath ?: return "/"
        val i = p.lastIndexOf('/')
        return if (i > 0) p.substring(0, i) else "/"
    }

    fun isMaster(text: String) = text.contains("#EXT-X-STREAM-INF")

    /** 主播放清单里码率最高的那一路。 */
    fun pickVariant(text: String, baseUrl: String): String? {
        val lines = text.split('\n')
        var best: String? = null
        var bestBandwidth = -1L
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue
            val bandwidth = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            var j = i + 1
            while (j < lines.size && (lines[j].trim().isEmpty() || lines[j].trim().startsWith("#"))) j++
            if (j < lines.size && bandwidth > bestBandwidth) {
                val resolved = baseUrl.toHttpUrlOrNull()?.resolve(lines[j].trim())?.toString()
                if (resolved != null) { best = resolved; bestBandwidth = bandwidth }
            }
        }
        return best
    }

    private fun parseFloatJs(text: String): Double =
        LEADING_NUMBER.find(text)?.value?.trim()?.toDoubleOrNull() ?: 0.0

    private fun parseSegments(text: String, baseUrl: String): List<Seg> {
        val segs = ArrayList<Seg>()
        var keyURI = ""
        var keyMethod = "NONE"
        var byterange = ""
        var extinf: Double? = null
        var discont = false
        for (raw in text.split('\n')) {
            val l = raw.trim()
            if (l.startsWith("#EXT-X-DISCONTINUITY")) { discont = true; continue }
            if (l.startsWith("#EXT-X-KEY:")) {
                val nm = Regex("METHOD=([^,]+)").find(l)?.groupValues?.get(1) ?: "NONE"
                val nu = Regex("URI=\"([^\"]+)\"").find(l)?.groupValues?.get(1) ?: ""
                if (nm != keyMethod || nu != keyURI) { discont = true; keyMethod = nm; keyURI = nu }
                continue
            }
            if (l.startsWith("#EXT-X-BYTERANGE:")) { byterange = l.substring(17); continue }
            if (l.startsWith("#EXTINF:")) { extinf = parseFloatJs(l.substring(8).split(',')[0]); continue }
            if (l.startsWith("#") || l.isEmpty()) continue
            val d = extinf
            if (d != null) {
                val path = resolvePath(l, baseUrl)
                segs += Seg(d, l, path, pathFamily(path), byterange, keyURI, keyMethod, discont)
                extinf = null; byterange = ""; discont = false
            }
        }
        return segs
    }

    private fun buildBlocks(segs: List<Seg>): List<Block> {
        if (segs.isEmpty()) return emptyList()
        val blocks = ArrayList<Block>()
        var cur = Block(mutableListOf(segs[0]), segs[0].family, segs[0].kURI, segs[0].kMethod)
        for (i in 1 until segs.size) {
            val s = segs[i]
            if (s.discont || s.kURI != cur.kURI || s.kMethod != cur.kMethod || s.family != cur.family) {
                blocks += cur
                cur = Block(mutableListOf(s), s.family, s.kURI, s.kMethod)
            } else cur.segs += s
        }
        blocks += cur
        var t = 0.0
        blocks.forEachIndexed { b, bl ->
            bl.start = t; bl.idx = b
            bl.dur = bl.segs.sumOf { it.dur }
            bl.end = t + bl.dur; t = bl.end
            bl.first = b == 0; bl.last = b == blocks.size - 1
        }
        return blocks
    }

    private fun mainBody(blocks: List<Block>): Block? {
        if (blocks.isEmpty()) return null
        var best = blocks[0]
        var total = 0.0
        for (bl in blocks) { total += bl.dur; if (bl.dur > best.dur) best = bl }
        if (best.dur >= total * 0.3) return best
        for (family in blocks.groupBy { it.family }.values) {
            if (family.size >= 3 && family.sumOf { it.dur } >= total * 0.7)
                return family.maxByOrNull { it.dur }
        }
        return null
    }

    private fun embeddedScore(bl: Block, main: Block, blocks: List<Block>): Int {
        if (bl.dur < 5 || bl.dur > 120 || bl.segs.size < 2 || bl.family == main.family) return 0
        val before = blocks.getOrNull(bl.idx - 1)
        val after = blocks.getOrNull(bl.idx + 1)
        return if (before != null && after != null && before.family == main.family && after.family == main.family &&
            bl.segs[0].discont && after.segs[0].discont) 3 else 0
    }

    private fun scoreBlock(bl: Block, main: Block, blocks: List<Block>): Int {
        if (bl === main || bl.dur < 5 || bl.dur > 120 || bl.segs.size < 2) return 0
        val total = blocks.sumOf { it.dur }
        if (bl.dur > total * 0.5) return 0
        var sc = 0
        if (bl.first || bl.last) sc++
        if (bl.segs[0].discont) sc++
        else if (bl.idx < blocks.size - 1 && blocks[bl.idx + 1].segs.isNotEmpty() && blocks[bl.idx + 1].segs[0].discont) sc++
        if (bl.family != main.family) sc++
        if (bl.kURI != main.kURI || bl.kMethod != main.kMethod) sc++
        val bAvg = bl.dur / bl.segs.size
        val mAvg = main.dur / main.segs.size
        if (Math.abs(bAvg - mAvg) > mAvg * 0.3) sc++
        for (other in blocks) {
            if (other === bl || other === main) continue
            if (other.family == bl.family && other.segs.size == bl.segs.size && Math.abs(other.dur - bl.dur) < 1) { sc++; break }
        }
        return sc
    }

    private fun canonicalText(block: Block, url: String): String = block.segs.joinToString("\n") { s ->
        var line = Math.round(s.dur * 1000).toString() + "|" + resolvePath(s.uri, url)
        if (s.br.isNotEmpty()) line += "|" + s.br
        line
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** 分析一份媒体播放清单（url 是跳转之后的最终地址）。只处理点播清单；找不到可靠的正片主体时返回空，宁可不跳也不误跳。 */
    fun analyze(text: String, url: String): List<Candidate> {
        if (!text.contains("#EXTINF") || !text.contains("#EXT-X-ENDLIST")) return emptyList()
        val segs = parseSegments(text, url)
        if (segs.size < 3) return emptyList()
        val blocks = buildBlocks(segs)
        if (blocks.size < 2) return emptyList()
        val main = mainBody(blocks) ?: return emptyList()
        val fragmented = main.dur < blocks.sumOf { it.dur } * 0.3
        return blocks.mapNotNull { block ->
            val score = if (fragmented) embeddedScore(block, main, blocks) else scoreBlock(block, main, blocks)
            if (score >= 3) Candidate(block.start, block.end, block.dur, score, sha256Hex(canonicalText(block, url))) else null
        }
    }

    // ---------------- 指纹列表 ----------------

    /** 服务器下发的指纹列表（格式见 internal/adskip）：已确认、已否认两组按字节序排好的前缀。 */
    class FpList(private val prefix: Int, private val confirmed: ByteArray, private val confirmedCount: Int, private val rejected: ByteArray, private val rejectedCount: Int) {
        fun lookup(hex: String): String {
            if (!Regex("^[0-9a-f]{64}$").matches(hex)) return "unknown"
            val needle = ByteArray(prefix) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            if (contains(confirmed, confirmedCount, needle)) return "confirmed"
            if (contains(rejected, rejectedCount, needle)) return "rejected"
            return "unknown"
        }

        private fun contains(table: ByteArray, count: Int, needle: ByteArray): Boolean {
            var low = 0
            var high = count - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                var cmp = 0
                var i = 0
                while (i < prefix && cmp == 0) { cmp = (table[mid * prefix + i].toInt() and 0xff) - (needle[i].toInt() and 0xff); i++ }
                if (cmp == 0) return true
                if (cmp < 0) low = mid + 1 else high = mid - 1
            }
            return false
        }

        companion object {
            fun parse(bytes: ByteArray): FpList? {
                if (bytes.size < 16 || String(bytes, 0, 4, Charsets.US_ASCII) != "MVFP" || bytes[4].toInt() != 1) return null
                val prefix = bytes[5].toInt() and 0xff
                fun u32(at: Int) = ((bytes[at].toLong() and 0xff) shl 24) or ((bytes[at + 1].toLong() and 0xff) shl 16) or
                    ((bytes[at + 2].toLong() and 0xff) shl 8) or (bytes[at + 3].toLong() and 0xff)
                val confirmedCount = u32(8)
                val rejectedCount = u32(12)
                if (prefix < 8 || prefix > 32 || bytes.size.toLong() != 16 + (confirmedCount + rejectedCount) * prefix) return null
                val split = 16 + (confirmedCount * prefix).toInt()
                return FpList(prefix, bytes.copyOfRange(16, split), confirmedCount.toInt(), bytes.copyOfRange(split, bytes.size), rejectedCount.toInt())
            }
        }
    }

    @Volatile private var list: FpList? = null
    @Volatile private var listAt = 0L

    /** 取指纹列表：本机缓存 6 小时，过期了带 ETag 去服务器问一次；拿不到就不跳过任何片段。 */
    suspend fun fingerprints(context: Context): FpList? = withContext(Dispatchers.IO) {
        val file = File(context.filesDir, "fplist.bin")
        val etagFile = File(context.filesDir, "fplist.etag")
        if (list == null && file.exists()) { list = FpList.parse(file.readBytes()); listAt = file.lastModified() }
        if (list == null || System.currentTimeMillis() - listAt > 6 * 3600 * 1000L) {
            runCatching {
                val builder = Request.Builder().url(BuildConfig.SITE_URL + "/api/ad-fingerprints/list")
                if (list != null && etagFile.exists()) builder.header("If-None-Match", etagFile.readText())
                Net.client.newCall(builder.build()).execute().use { response ->
                    when (response.code) {
                        200 -> {
                            val bytes = response.body?.bytes() ?: ByteArray(0)
                            FpList.parse(bytes)?.let { parsed ->
                                list = parsed
                                file.writeBytes(bytes)
                                response.header("ETag")?.let { etagFile.writeText(it) }
                            }
                        }
                        304 -> file.setLastModified(System.currentTimeMillis())
                        else -> {}
                    }
                }
                listAt = System.currentTimeMillis()
            }
        }
        list
    }

    /** 下载播放清单并分析，主清单先挑码率最高的一路。返回候选片段（带上在列表里的状态）。 */
    suspend fun prepare(context: Context, url: String): List<Candidate> = withContext(Dispatchers.IO) {
        var (text, final) = fetch(url) ?: return@withContext emptyList()
        if (isMaster(text)) {
            val variant = pickVariant(text, final) ?: return@withContext emptyList()
            val next = fetch(variant) ?: return@withContext emptyList()
            text = next.first; final = next.second
        }
        val found = analyze(text, final)
        if (found.isEmpty()) return@withContext found
        val fp = fingerprints(context)
        found.onEach { it.status = fp?.lookup(it.hex) ?: "unknown" }
    }

    private fun fetch(url: String): Pair<String, String>? = runCatching {
        Net.client.newCall(Request.Builder().url(url).header("User-Agent", Net.PLAYBACK_USER_AGENT).build()).execute().use { response ->
            if (!response.isSuccessful) null else (response.body?.string().orEmpty() to response.request.url.toString())
        }
    }.getOrNull()
}
