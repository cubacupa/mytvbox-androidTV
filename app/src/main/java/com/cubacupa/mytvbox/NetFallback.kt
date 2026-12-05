package com.cubacupa.mytvbox

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 网络请求的兜底通道。
 *
 * 老电视（Android 8 那一代）的系统证书库停在出厂那年，验不过 Let's Encrypt 2024 年后
 * 换的新链（YR1 → Root YR）；电视里残留的系统代理配置也会让所有请求一起挂。
 * 影视仓那类客户端是全局关掉证书校验、也不吃系统代理的，所以同一台机器它们能连、
 * 我们连不上。
 *
 * 这里不放宽默认行为：先用调用方自己的 client 严格发，抛异常了才用宽松客户端重试一次。
 * 正常设备永远走不到这条分支。
 */
object NetFallback {

    private val relaxed: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .proxy(java.net.Proxy.NO_PROXY)
            .build()
    }

    /**
     * 严格发一次；失败再用宽松客户端重发。
     * 重发也失败就往外抛，交给调用方按原来的逻辑兜底。
     */
    fun execute(strict: OkHttpClient, req: Request, tag: String): Response = try {
        strict.newCall(req).execute()
    } catch (e: Throwable) {
        Trace.i(tag, "严格请求失败 ${e.javaClass.simpleName}: ${e.message}；改用宽松客户端 ${req.url}")
        relaxed.newCall(req).execute()
    }
}
