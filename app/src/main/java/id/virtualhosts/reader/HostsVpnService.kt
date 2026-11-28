package id.virtualhosts.reader

import android.net.VpnService
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class HostsVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)
    @Volatile private var hosts: Map<String, String> = emptyMap()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopVpn()
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: DEFAULT_URL
                thread(name = "hosts-fetch") {
                    try {
                        hosts = downloadHosts(url)
                        startTunnel()
                    } catch (_: Exception) {
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun downloadHosts(source: String): Map<String, String> {
        val connection = URL(source).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 20000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "VirtualHostsReader/1.0")
        try {
            if (connection.responseCode !in 200..299) throw IllegalStateException("HTTP ${connection.responseCode}")
            val result = HashMap<String, String>()
            connection.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { raw ->
                    val line = raw.substringBefore('#').trim()
                    if (line.isNotEmpty()) {
                        val parts = line.split(Regex("\\s+")).filter { it.isNotBlank() }
                        if (parts.size >= 2 && isIpv4(parts[0])) {
                            parts.drop(1).forEach { domain ->
                                val d = domain.lowercase().trimEnd('.')
                                if (d.contains('.') && d.length <= 253 && !d.startsWith("localhost")) result[d] = parts[0]
                            }
                        }
                    }
                }
            }
            return result
        } finally { connection.disconnect() }
    }

    private fun startTunnel() {
        stopTunnelOnly()
        val builder = Builder()
            .setSession("Virtual Hosts Reader")
            .setMtu(1500)
            .addAddress("10.10.0.1", 32)
            .addDnsServer("10.10.0.2")
            .addRoute("10.10.0.2", 32)
        tun = builder.establish() ?: throw IllegalStateException("Tidak dapat membuat VPN")
        startVpnNotification()
        running.set(true)
        thread(name = "dns-tunnel") { packetLoop() }
    }

    private fun packetLoop() {
        val fd = tun ?: return
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buffer = ByteArray(32767)
        while (running.get()) {
            try {
                val length = input.read(buffer)
                if (length <= 0) continue
                val packet = buffer.copyOf(length)
                val response = processDnsPacket(packet) ?: continue
                output.write(response)
            } catch (_: Exception) {
                if (running.get()) continue else break
            }
        }
    }

    private fun processDnsPacket(packet: ByteArray): ByteArray? {
        if (packet.size < 28) return null
        val version = (packet[0].toInt() ushr 4) and 0xF
        if (version != 4) return null
        val ihl = (packet[0].toInt() and 0xF) * 4
        if (packet.size < ihl + 8 || packet[9].toInt() != 17) return null
        val udp = ihl
        val dstPort = u16(packet, udp + 2)
        if (dstPort != 53) return null
        val dnsStart = udp + 8
        if (packet.size < dnsStart + 17) return null
        val dns = packet.copyOfRange(dnsStart, packet.size)
        val query = parseQuestion(dns) ?: return null
        val ip = hosts[query.first]
        val dnsResponse = if (ip != null && query.second == 1) buildAResponse(dns, ip)
                          else if (ip != null) buildEmptyResponse(dns)
                          else forwardDns(dns) ?: buildEmptyResponse(dns)
        return buildUdpIpv4Response(packet, ihl, dnsResponse)
    }

    private fun parseQuestion(dns: ByteArray): Pair<String, Int>? {
        if (dns.size < 17 || u16(dns, 4) < 1) return null
        var p = 12
        val labels = ArrayList<String>()
        while (p < dns.size) {
            val n = dns[p++].toInt() and 0xff
            if (n == 0) break
            if ((n and 0xC0) != 0 || n > 63 || p + n > dns.size) return null
            labels.add(String(dns, p, n, Charsets.US_ASCII)); p += n
        }
        if (p + 4 > dns.size || labels.isEmpty()) return null
        return labels.joinToString(".").lowercase() to u16(dns, p)
    }

    private fun buildAResponse(query: ByteArray, ip: String): ByteArray {
        val qEnd = questionEnd(query)
        val out = query.copyOf(qEnd + 16)
        out[2] = 0x81.toByte(); out[3] = 0x80.toByte()
        put16(out, 6, 1); put16(out, 8, 0); put16(out, 10, 0)
        var p = qEnd
        out[p++] = 0xC0.toByte(); out[p++] = 0x0C
        put16(out, p, 1); p += 2
        put16(out, p, 1); p += 2
        out[p++] = 0; out[p++] = 0; out[p++] = 0; out[p++] = 30
        put16(out, p, 4); p += 2
        ip.split(".").forEach { out[p++] = it.toInt().toByte() }
        return out.copyOf(p)
    }

    private fun buildEmptyResponse(query: ByteArray): ByteArray {
        val end = questionEnd(query)
        val out = query.copyOf(end)
        out[2] = 0x81.toByte(); out[3] = 0x80.toByte()
        put16(out, 6, 0); put16(out, 8, 0); put16(out, 10, 0)
        return out
    }

    private fun questionEnd(dns: ByteArray): Int {
        var p = 12
        while (p < dns.size) { val n = dns[p++].toInt() and 0xff; if (n == 0) break; p += n }
        return (p + 4).coerceAtMost(dns.size)
    }

    private fun forwardDns(query: ByteArray): ByteArray? {
        return try {
            val conn = URL("https://cloudflare-dns.com/dns-query").openConnection() as HttpURLConnection
            if (!protectConnection(conn)) return null
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000; conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/dns-message")
            conn.setRequestProperty("Accept", "application/dns-message")
            conn.outputStream.use { it.write(query) }
            if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null
        } catch (_: Exception) { null }
    }

    // Only the synthetic DNS server address is routed into the TUN.
    // The HTTPS upstream request therefore uses the normal network route.
    private fun protectConnection(connection: HttpURLConnection): Boolean = true

    private fun startVpnNotification() {
        val channelId = "virtual_hosts_vpn"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Virtual Hosts VPN", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("Virtual Hosts Reader aktif")
                .setContentText("Pemetaan DNS hosts sedang berjalan")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Virtual Hosts Reader aktif")
                .setContentText("Pemetaan DNS hosts sedang berjalan")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setOngoing(true)
                .build()
        }
        startForeground(7, notification)
    }

    private fun buildUdpIpv4Response(request: ByteArray, ihl: Int, dns: ByteArray): ByteArray {
        val udpLen = 8 + dns.size
        val out = ByteArray(ihl + udpLen)
        System.arraycopy(request, 0, out, 0, ihl)
        // Swap IPv4 source and destination.
        for (i in 0..3) {
            out[12 + i] = request[16 + i]
            out[16 + i] = request[12 + i]
        }
        out[2] = ((out.size shr 8) and 0xff).toByte(); out[3] = (out.size and 0xff).toByte()
        out[8] = 64; out[10] = 0; out[11] = 0
        out[10] = (checksum(out, 0, ihl) shr 8).toByte()
        out[11] = checksum(out, 0, ihl).toByte()
        out[ihl] = request[ihl + 2]; out[ihl + 1] = request[ihl + 3]
        out[ihl + 2] = request[ihl]; out[ihl + 3] = request[ihl + 1]
        out[ihl + 4] = (udpLen shr 8).toByte(); out[ihl + 5] = udpLen.toByte()
        out[ihl + 6] = 0; out[ihl + 7] = 0
        System.arraycopy(dns, 0, out, ihl + 8, dns.size)
        val udpSum = udpChecksum(out, ihl, udpLen)
        out[ihl + 6] = (udpSum shr 8).toByte(); out[ihl + 7] = udpSum.toByte()
        return out
    }

    private fun checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = 0L; var i = off
        while (i + 1 < off + len) { sum += u16(b, i).toLong(); i += 2 }
        if (i < off + len) sum += ((b[i].toInt() and 0xff) shl 8).toLong()
        while ((sum shr 16) != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return sum.inv().toInt() and 0xffff
    }

    private fun udpChecksum(b: ByteArray, off: Int, len: Int): Int {
        val pseudo = ByteArray(12 + len)
        System.arraycopy(b, 12, pseudo, 0, 8)
        pseudo[9] = 17
        pseudo[10] = (len shr 8).toByte(); pseudo[11] = len.toByte()
        System.arraycopy(b, off, pseudo, 12, len)
        return checksum(pseudo, 0, pseudo.size).let { if (it == 0) 0xffff else it }
    }

    private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff)
    private fun put16(b: ByteArray, p: Int, v: Int) { b[p] = (v shr 8).toByte(); b[p + 1] = v.toByte() }
    private fun isIpv4(s: String): Boolean = try { val a = s.split("."); a.size == 4 && a.all { it.toInt() in 0..255 } } catch (_: Exception) { false }

    private fun stopTunnelOnly() {
        running.set(false)
        try { tun?.close() } catch (_: Exception) {}
        tun = null
    }
    private fun stopVpn() {
        stopTunnelOnly()
        stopForeground(true)
        stopSelf()
    }
    override fun onDestroy() { stopTunnelOnly(); stopForeground(true); super.onDestroy() }

    companion object {
        const val ACTION_START = "id.virtualhosts.reader.START"
        const val ACTION_STOP = "id.virtualhosts.reader.STOP"
        const val EXTRA_URL = "hosts_url"
        const val DEFAULT_URL = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
    }
}
