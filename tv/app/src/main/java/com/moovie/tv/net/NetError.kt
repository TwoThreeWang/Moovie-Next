package com.moovie.tv.net

import com.moovie.tv.BuildConfig
import kotlinx.coroutines.TimeoutCancellationException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException

class HttpStatusException(val code: Int, val responseBody: String? = null) : Exception("HTTP $code")

/** 把网络异常翻译成用户看得懂的一句话，对应设计稿里的几种出错页。 */
object NetError {
    enum class Kind { CLOCK, EXPIRED, UNTRUSTED, TLS, DNS, TIMEOUT, REFUSED, HTTP, OTHER }

    data class Info(val kind: Kind, val text: String)

    private fun chain(t: Throwable) = generateSequence(t) { it.cause }.take(12)

    fun isDateProblem(t: Throwable) =
        chain(t).any { it is CertificateNotYetValidException || it is CertificateExpiredException }

    /** 盒子时间早于 APK 的构建时间，时间一定不对。 */
    fun clockIsWrong() = System.currentTimeMillis() < BuildConfig.BUILD_TIME - 24 * 3600 * 1000L

    fun describe(t: Throwable): Info {
        val all = chain(t).toList()
        val tlsFailed = all.any { it is SSLException || it is CertPathValidatorException }
        return when {
            all.any { it is CertificateNotYetValidException } || (tlsFailed && clockIsWrong()) ->
                Info(Kind.CLOCK, "证书还没生效：盒子的时间可能不对")
            all.any { it is CertificateExpiredException } -> Info(Kind.EXPIRED, "对方的证书已过期，或者盒子时间太靠后")
            all.any { it.message?.contains("Trust anchor", ignoreCase = true) == true } ->
                Info(Kind.UNTRUSTED, "证书链不受信任（缺根证书）")
            tlsFailed -> Info(Kind.TLS, "TLS 握手失败：${t.message ?: t.javaClass.simpleName}")
            all.any { it is UnknownHostException } -> Info(Kind.DNS, "域名解析失败")
            all.any { it is SocketTimeoutException || it is TimeoutCancellationException } -> Info(Kind.TIMEOUT, "连接超时")
            all.any { it is ConnectException } -> Info(Kind.REFUSED, "连不上")
            t is HttpStatusException -> Info(Kind.HTTP, "服务器返回 ${t.code}")
            else -> Info(Kind.OTHER, t.message ?: t.javaClass.simpleName)
        }
    }
}
