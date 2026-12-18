package com.moovie.tv

import com.moovie.tv.net.Net
import okhttp3.OkHttpClient
import org.junit.After

/** Net.client 启动前可以是未初始化的 lateinit，连同这个状态一起还原。 */
abstract class NetworkFixture {
    private val field = Net::class.java.getDeclaredField("client").apply { isAccessible = true }
    private val original = field.get(Net)
    protected fun installClient(client: OkHttpClient) = field.set(Net, client)

    @After fun restoreClient() {
        field.set(Net, original)
    }
}
