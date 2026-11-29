package com.moovie.tv.pair

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 解开手机交来的订阅配置。格式和步骤见 web/static/js/lib/tvseal.js，两边改动要同步：
 *   ECDH(P-256) → HKDF-SHA256(salt = 配对码, info = "moovie-tv-pair-v1") → AES-256-GCM，
 *   密文为 "v1.<手机公钥 SPKI>.<IV>.<密文和校验码>"，三段标准 base64。
 * 只用 JCA 的标准算法名：Android 6 上由 Conscrypt 提供，单元测试里由 JDK 提供。
 */
object Seal {
    private val INFO = "moovie-tv-pair-v1".toByteArray(Charsets.UTF_8)

    /** 每次配对新生成一对密钥，只放在内存里；配对结束就丢掉。 */
    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** 公钥的 SPKI 编码（base64），交给服务器转给手机。 */
    fun publicKey(pair: KeyPair): String = B64.encode(pair.public.encoded)

    /** 解开密文，返回明文 JSON。格式不对、配对码不对、密文被改过都会抛异常。 */
    fun open(privateKey: PrivateKey, code: String, sealed: String): String {
        val parts = sealed.split('.')
        require(parts.size == 4 && parts[0] == "v1") { "配置格式不对" }
        val phone = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(B64.decode(parts[1])))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(phone, true)
            generateSecret()
        }
        val key = hkdf(shared, code.toByteArray(Charsets.UTF_8), INFO, 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, B64.decode(parts[2])))
        return String(cipher.doFinal(B64.decode(parts[3])), Charsets.UTF_8)
    }

    /** RFC 5869。length 不超过 32 时只需要一轮。 */
    internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val n = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, out, offset, n)
            offset += n
            counter++
        }
        return out
    }
}

/** 标准 base64（带 = 补位）。Android 6 没有 java.util.Base64；android.util.Base64 在单元测试里用不了。 */
internal object B64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val INDEX = IntArray(128) { -1 }.also { table -> ALPHABET.forEachIndexed { i, c -> table[c.code] = i } }

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xff
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xff else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xff else 0
            out.append(ALPHABET[b0 ushr 2])
            out.append(ALPHABET[((b0 and 3) shl 4) or (b1 ushr 4)])
            out.append(if (i + 1 < bytes.size) ALPHABET[((b1 and 15) shl 2) or (b2 ushr 6)] else '=')
            out.append(if (i + 2 < bytes.size) ALPHABET[b2 and 63] else '=')
            i += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray {
        val clean = text.trim().trimEnd('=')
        val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val value = if (c.code < 128) INDEX[c.code] else -1
            require(value >= 0) { "不是 base64" }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }
}
