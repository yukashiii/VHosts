package com.virtualhosts.app

import java.io.File
import java.net.InetAddress

class HostsMap(
    val v4: Map<String, List<ByteArray>>,
    val v6: Map<String, List<ByteArray>>,
    val count: Int
)

object HostsParser {

    fun parse(file: File): HostsMap {
        if (!file.exists()) return HostsMap(emptyMap(), emptyMap(), 0)

        val v4 = HashMap<String, MutableList<ByteArray>>()
        val v6 = HashMap<String, MutableList<ByteArray>>()
        val names = HashSet<String>()

        file.forEachLine { raw ->
            val line = raw.removePrefix("\uFEFF").substringBefore('#').trim()
            if (line.isEmpty()) return@forEachLine
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 2) return@forEachLine

            val ip = parts[0]
            val a4 = parseV4(ip)
            val a6 = if (a4 == null && ip.contains(':')) parseV6(ip) else null
            if (a4 == null && a6 == null) return@forEachLine

            for (i in 1 until parts.size) {
                val host = parts[i].lowercase().trimEnd('.')
                if (host.isEmpty()) continue
                if (a4 != null) v4.getOrPut(host) { mutableListOf() }.add(a4)
                else if (a6 != null) v6.getOrPut(host) { mutableListOf() }.add(a6)
                names.add(host)
            }
        }
        return HostsMap(v4, v6, names.size)
    }

    private fun parseV4(s: String): ByteArray? {
        val p = s.split('.')
        if (p.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val n = p[i].toIntOrNull() ?: return null
            if (n !in 0..255) return null
            out[i] = n.toByte()
        }
        return out
    }

    private fun parseV6(s: String): ByteArray? = try {
        val b = InetAddress.getByName(s).address
        if (b.size == 16) b else null
    } catch (e: Exception) {
        null
    }
}
