package com.sci.calc.net

import android.content.Context
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.sci.calc.data.Prefs
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executor

/**
 * "Unblock sites" modes:
 *  - off:   normal connection
 *  - dns:   Secure DNS through the in-app [LocalProxy] (free, no account)
 *  - proxy: the user's own HTTP / SOCKS5 proxy (e.g. from a VPN provider)
 * Applies to the browser (WebView) and to the app's own downloads.
 */
object Unblock {
    @Volatile private var mode = "off"
    @Volatile private var custom: String? = null

    val active get() = mode != "off"
    val label get() = when (mode) { "dns" -> "Secure DNS"; "proxy" -> "Custom proxy"; else -> "Off" }

    fun apply(ctx: Context) {
        val prefs = Prefs(ctx)
        mode = prefs.unblockMode
        custom = prefs.customProxy?.takeIf { it.isNotBlank() }
        if (mode == "proxy" && custom == null) mode = "off"

        val rule: String? = when (mode) {
            "dns" -> "127.0.0.1:" + LocalProxy.start()
            "proxy" -> custom
            else -> null
        }
        if (mode != "dns") LocalProxy.stop()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        val direct = Executor { it.run() }
        if (rule == null) {
            ProxyController.getInstance().clearProxyOverride(direct) {}
        } else {
            val cfg = ProxyConfig.Builder().addProxyRule(rule).build()
            ProxyController.getInstance().setProxyOverride(cfg, direct) {}
        }
    }

    /** Proxy for the app's own connections (downloads). */
    fun javaProxy(): Proxy = when (mode) {
        "dns" -> Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", LocalProxy.port))
        "proxy" -> parse(custom) ?: Proxy.NO_PROXY
        else -> Proxy.NO_PROXY
    }

    private fun parse(s: String?): Proxy? {
        s ?: return null
        val scheme = s.substringBefore("://", "http").lowercase()
        val hostPort = s.substringAfter("://").substringAfterLast('@').trimEnd('/')
        val host = hostPort.substringBeforeLast(':')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        val type = if (scheme.startsWith("socks")) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Proxy(type, InetSocketAddress.createUnresolved(host, port))
    }
}
