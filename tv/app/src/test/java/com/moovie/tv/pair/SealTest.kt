package com.moovie.tv.pair

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec

/**
 * 跨语言校验：下面的密文由 web/static/js/lib/tvseal.js 的 sealForTV 生成（Node 的 WebCrypto），
 * 电视端按同样的步骤要能解开。两边改了格式，这里会失败。
 */
class SealTest {
    private val pkcs8 = "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg0vDeOq5NlC9tkkpgQkWp1rXvsu5jrrdF8TvHNjpAR1ahRANCAAR+Rqi78fDmldxVeO/ByFjWz3OxKk2v33SVmrZmP+mRsnBnBmzVOnW+KdXk5jUxU2P/4AZayms5enX0NlT+mYq+"
    private val sealed = "v1.MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEOWlYTHLjqYjaHfrwByAR4ScQUx1cx0IcX6JxVneF3lS6mTKw9QVsvl34rgB9UxwwfQeijx8jvmAljrzcSx1wzA==.YEgVi1pOUUjBg4oy.y/Ty27sBtqLkUonnNkYhWN0K9JbP7jL0i1qWacYJ+/6DNENFQB4TpTu7ocXOmHMYP3uRvsbVdJloXm+LUnk+FSvA84QYpKJv2/lVJmBDCR0VakDuGEaeYnYXIRFjkxkoVauoeTtYQS2m0hv/9IvKkL0l/18D90tNmNGI8RhTDbwGDpuWRHIj0w37mmmgYvoEtL2GpuV8vVjtC8zCSoWs"
    private val plain = "{\"v\":1,\"subscription\":\"https://example.com/订阅.json\",\"sources\":[{\"key\":\"a\",\"name\":\"源甲\",\"api\":\"https://a.example/api.php/provide/vod/\"}]}"

    private fun privateKey() = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(B64.decode(pkcs8)))

    @Test fun opensWebSealed() {
        assertEquals(plain, Seal.open(privateKey(), "012345", sealed))
    }

    @Test fun wrongCodeFails() {
        assertTrue(runCatching { Seal.open(privateKey(), "999999", sealed) }.isFailure)
    }

    @Test fun tamperedFails() {
        val parts = sealed.split('.').toMutableList()
        val bytes = B64.decode(parts[3]).also { it[0] = (it[0].toInt() xor 1).toByte() }
        parts[3] = B64.encode(bytes)
        assertTrue(runCatching { Seal.open(privateKey(), "012345", parts.joinToString(".")) }.isFailure)
    }

    @Test fun publicKeyIsSpki() {
        val pair = Seal.newKeyPair()
        val spki = Seal.publicKey(pair)
        assertTrue(spki.startsWith("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE")) // P-256 公钥的固定前缀
    }

    @Test fun base64RoundTrip() {
        for (n in 0..40) {
            val bytes = ByteArray(n) { (it * 37 + n).toByte() }
            assertArrayEquals(bytes, B64.decode(B64.encode(bytes)))
        }
        assertEquals("aGVsbG8=", B64.encode("hello".toByteArray()))
    }

    @Test fun hkdfRfc5869Case1() {
        // RFC 5869 附录 A.1
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = Seal.hkdf(ikm, salt, info, 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.joinToString("") { "%02x".format(it) })
    }
}
