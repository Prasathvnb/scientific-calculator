package com.sci.calc.net

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Looks up website addresses over encrypted DNS (DNS-over-HTTPS) instead of the
 * mobile network's DNS. Most ISP site blocks work by falsifying DNS answers, so
 * this alone opens many blocked sites. The DoH servers are contacted by IP address,
 * so the lookup itself can't be blocked through DNS.
 */
object SecureDns {
    private class Entry(val addrs: List<InetAddress>, val expires: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    private val SERVERS = listOf(
        "https://1.1.1.1/dns-query?type=A&name=",      // Cloudflare
        "https://8.8.8.8/resolve?type=A&name=",        // Google
        "https://1.0.0.1/dns-query?type=A&name=",      // Cloudflare (backup)
    )
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun resolve(host: String): List<InetAddress> {
        val h = host.lowercase().trimEnd('.')
        if (IPV4.matches(h) || h.contains(':')) return listOf(InetAddress.getByName(h)) // already an IP
        if (h == "localhost") return listOf(InetAddress.getLoopbackAddress())
        cache[h]?.let { if (it.expires > System.currentTimeMillis()) return it.addrs }

        for (server in SERVERS) {
            val result = runCatching { query(server, h) }.getOrNull() ?: continue
            if (result.first.isNotEmpty()) {
                cache[h] = Entry(result.first, System.currentTimeMillis() + result.second * 1000L)
                return result.first
            }
        }
        // Encrypted lookup failed (e.g. no internet yet): fall back to the normal lookup.
        return InetAddress.getAllByName(h).toList()
    }

    /** Returns addresses and TTL in seconds. */
    private fun query(server: String, host: String): Pair<List<InetAddress>, Int> {
        val c = URL(server + URLEncoder.encode(host, "UTF-8")).openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        c.setRequestProperty("Accept", "application/dns-json")
        try {
            val json = JSONObject(c.inputStream.bufferedReader().readText())
            val answers = json.optJSONArray("Answer") ?: return emptyList<InetAddress>() to 60
            val out = ArrayList<InetAddress>()
            var ttl = 300
            for (i in 0 until answers.length()) {
                val a = answers.getJSONObject(i)
                if (a.optInt("type") == 1) {                    // A record
                    out.add(InetAddress.getByName(a.getString("data")))
                    ttl = minOf(ttl, maxOf(30, a.optInt("TTL", 300)))
                }
            }
            return out to ttl
        } finally {
            c.disconnect()
        }
    }
}
