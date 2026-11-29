package com.moovie.tv.net

import android.content.Context
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 6 的系统证书库里没有 Let's Encrypt 的新根证书（ISRG Root X1 / X2），
 * 而 network_security_config 要到 Android 7 才生效。所以自己合并两份信任库：
 * 先用系统的验，失败了再用 App 内置的根证书验。
 */
object Tls {
    fun systemTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    fun bundledTrustManager(context: Context, rawIds: IntArray): X509TrustManager {
        val certs = CertificateFactory.getInstance("X.509")
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(null, null)
        rawIds.forEachIndexed { i, id ->
            context.resources.openRawResource(id).use { store.setCertificateEntry("bundled-$i", certs.generateCertificate(it)) }
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}

class CompositeTrustManager(
    private val system: X509TrustManager,
    private val bundled: X509TrustManager,
) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        system.checkClientTrusted(chain, authType)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        try {
            system.checkServerTrusted(chain, authType)
        } catch (first: CertificateException) {
            // 时间不对的话，换哪份信任库都过不去，直接把原因交出去
            if (NetError.isDateProblem(first)) throw first
            try {
                bundled.checkServerTrusted(chain, authType)
            } catch (second: CertificateException) {
                throw if (NetError.isDateProblem(second)) second else first
            }
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + bundled.acceptedIssuers
}
