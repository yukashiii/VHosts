package id.virtualhosts.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class HostEntry(var ipv4: ByteArray? = null, var ipv6: ByteArray? = null)

class HostsVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)
    @Volatile private var hosts: Map<String, HostEntry> = emptyMap()
    @Volatile private var activeUrl: String = DEFAULT_URL

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopVpn()
            ACTION_START -> {
                activeUrl = intent.getStringExtra(EXTRA_URL) ?: DEFAULT_URL
                startVpnNotification()
                publish("Mengunduh hosts dari GitHub...")
                thread(name = "hosts-fetch") {
                    try {
                        val loaded = downloadHosts(activeUrl)
                        if (loaded.isEmpty()) throw IllegalStateException("Tidak ada entri hosts yang valid")
                        hosts = loaded
                        if (!running.get()) startTunnel()
                        publish("VPN aktif • ${loaded.size} domain dimuat • DNS A/AAAA siap")
                    } catch (e: Exception) {
                        publish("Gagal memuat hosts: ${e.message ?: "periksa URL dan koneksi"}")
                        if (!running.get()) stopForegroundCompat()
                    }
                }
            }
            ACTION_REFRESH -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: activeUrl
                activeUrl = url
                publish("Memperbarui hosts dari URL...")
                thread(name = "hosts-refresh") {
                    try {
                        val loaded = downloadHosts(url)
                        if (loaded.isEmpty()) throw IllegalStateException("File tidak berisi entri hosts valid")
                        hosts = loaded
                        publish("Hosts diperbarui • ${loaded.size} domain dimuat")
                    } catch (e: Exception) {
                        publish("Refresh gagal: ${e.message ?: "periksa URL"}")
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun downloadHosts(source: String): Map<String, HostEntry> {
        require(source.startsWith("https://", true)) { "URL harus HTTPS" }
        val connection = URL(source).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 20000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "VirtualHostsReader/1.1")
        try {
            if (connection.responseCode !in 200..299) throw IllegalStateException("HTTP ${connection.responseCode}")
            val result = HashMap<String, HostEntry>()
            connection.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { raw ->
                    val line = raw.substringBefore('#').trim()
                    if (line.isNotEmpty()) {
                        val parts = line.split(Regex("\\s+")).filter { it.isNotBlank() }
                        if (parts.size >= 2) {
                            val address = parseAddress(parts[0])
                            if (address != null) {
                                parts.drop(1).forEach { token ->
                                    val domain = token.lowercase().trimEnd('.')
                                    if (validDomain(domain)) {
                                        val entry = result.getOrPut(domain) { HostEntry() }
                                        if (address.size == 4) entry.ipv4 = address else if (address.size == 16) entry.ipv6 = address
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return result
        } finally { connection.disconnect() }
    }

    private fun parseAddress(value: String): ByteArray? {
        return try {
            if (value.contains(':')) {
                val parsed = InetAddress.getByName(value)
                parsed.address.takeIf { it.size == 16 }
            } else {
                val pieces = value.split('.')
                if (pieces.size != 4 || pieces.any { piece -> piece.isEmpty() || piece.toIntOrNull()?.let { it in 0..255 } != true }) null
                else ByteArray(4) { pieces[it].toInt().toByte() }
            }
        } catch (_: Exception) { null }
    }

    private fun validDomain(domain: String): Boolean {
        if (domain.isBlank() || domain.length > 253 || domain == "localhost" || domain.startsWith("#")) return false
        if (domain.contains(':') || domain.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) return false
        return domain.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 && label.firstOrNull()?.isLetterOrDigit() == true &&
                label.lastOrNull()?.isLetterOrDigit() == true && label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    private fun startTunnel() {
        stopTunnelOnly()
        val builder = Builder()
            .setSession("Virtual Hosts Reader")
            .setMtu(1500)
            .addAddress("10.10.0.1", 32)
            .addDnsServer("10.10.0.2")
            .addRoute("10.10.0.2", 32)
        tun = builder.establish() ?: throw IllegalStateException("Android menolak pembuatan VPN")
        running.set(true)
        thread(name = "dns-tunnel") { packetLoop() }
    }

    private fun packetLoop() {
        val descriptor = tun ?: return
        val input = FileInputStream(descriptor.fileDescriptor)
        val output = FileOutputStream(descriptor.fileDescriptor)
        val buffer = ByteArray(32767)
        while (running.get()) {
            try {
                val length = input.read(buffer)
                if (length <= 0) continue
                val response = processDnsPacket(buffer.copyOf(length)) ?: continue
                output.write(response)
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
        try { input.close() } catch (_: Exception) {}
        try { output.close() } catch (_: Exception) {}
    }

    private fun processDnsPacket(packet: ByteArray): ByteArray? {
        if (packet.size < 28) return null
        val version = (packet[0].toInt() ushr 4) and 0xF
        if (version != 4) return null
        val ihl = (packet[0].toInt() and 0xF) * 4
        if (packet.size < ihl + 8 || (packet[9].toInt() and 0xff) != 17) return null
        val udp = ihl
        if (u16(packet, udp + 2) != 53) return null
        val dnsStart = udp + 8
        if (packet.size < dnsStart + 17) return null
        val dns = packet.copyOfRange(dnsStart, packet.size)
        val question = parseQuestion(dns) ?: return null
        val mapped = hosts[question.first]
        val dnsResponse = if (mapped != null) {
            when (question.second) {
                1 -> mapped.ipv4?.let { buildAddressResponse(dns, it, 1) } ?: buildEmptyResponse(dns)
                28 -> mapped.ipv6?.let { buildAddressResponse(dns, it, 28) } ?: buildEmptyResponse(dns)
                else -> buildEmptyResponse(dns)
            }
        } else {
            forwardDns(dns) ?: buildServFailResponse(dns)
        }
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

    private fun buildAddressResponse(query: ByteArray, address: ByteArray, type: Int): ByteArray {
        val end = questionEnd(query)
        val out = ByteArray(end + 12 + address.size)
        System.arraycopy(query, 0, out, 0, end)
        out[2] = 0x81.toByte(); out[3] = 0x80.toByte()
        put16(out, 4, 1); put16(out, 6, 1); put16(out, 8, 0); put16(out, 10, 0)
        var p = end
        out[p++] = 0xC0.toByte(); out[p++] = 0x0C.toByte()
        put16(out, p, type); p += 2
        put16(out, p, 1); p += 2
        out[p++] = 0; out[p++] = 0; out[p++] = 0; out[p++] = 60
        put16(out, p, address.size); p += 2
        System.arraycopy(address, 0, out, p, address.size); p += address.size
        return out.copyOf(p)
    }

    private fun buildEmptyResponse(query: ByteArray): ByteArray {
        val end = questionEnd(query)
        val out = query.copyOf(end)
        out[2] = 0x81.toByte(); out[3] = 0x80.toByte()
        put16(out, 4, 1); put16(out, 6, 0); put16(out, 8, 0); put16(out, 10, 0)
        return out
    }

    private fun buildServFailResponse(query: ByteArray): ByteArray {
        val out = buildEmptyResponse(query)
        out[3] = 0x82.toByte()
        return out
    }

    private fun questionEnd(dns: ByteArray): Int {
        var p = 12
        while (p < dns.size) {
            val n = dns[p++].toInt() and 0xff
            if (n == 0) break
            if ((n and 0xC0) != 0 || p + n > dns.size) return dns.size
            p += n
        }
        return (p + 4).coerceAtMost(dns.size)
    }

    // Upstream DNS is sent through a socket explicitly protected from this VPN to avoid DNS recursion.
    private fun forwardDns(query: ByteArray): ByteArray? {
        val upstreams = listOf("1.1.1.1", "8.8.8.8")
        for (server in upstreams) {
            try {
                val socket = DatagramSocket()
                try {
                    if (!protect(socket)) continue
                    socket.soTimeout = 3500
                    val address = InetAddress.getByName(server)
                    val request = DatagramPacket(query, query.size, address, 53)
                    socket.send(request)
                    val buffer = ByteArray(4096)
                    val response = DatagramPacket(buffer, buffer.size)
                    socket.receive(response)
                    return response.data.copyOf(response.length)
                } finally { socket.close() }
            } catch (_: Exception) { }
        }
        return null
    }

    private fun buildUdpIpv4Response(request: ByteArray, ihl: Int, dns: ByteArray): ByteArray {
        val udpLength = 8 + dns.size
        val out = ByteArray(ihl + udpLength)
        System.arraycopy(request, 0, out, 0, ihl)
        for (i in 0..3) {
            out[12 + i] = request[16 + i]
            out[16 + i] = request[12 + i]
        }
        out[2] = ((out.size shr 8) and 0xff).toByte(); out[3] = (out.size and 0xff).toByte()
        out[8] = 64; out[10] = 0; out[11] = 0
        val ipSum = checksum(out, 0, ihl)
        out[10] = (ipSum shr 8).toByte(); out[11] = ipSum.toByte()
        out[ihl] = request[ihl + 2]; out[ihl + 1] = request[ihl + 3]
        out[ihl + 2] = request[ihl]; out[ihl + 3] = request[ihl + 1]
        out[ihl + 4] = (udpLength shr 8).toByte(); out[ihl + 5] = udpLength.toByte()
        out[ihl + 6] = 0; out[ihl + 7] = 0
        System.arraycopy(dns, 0, out, ihl + 8, dns.size)
        val udpSum = udpChecksum(out, ihl, udpLength)
        out[ihl + 6] = (udpSum shr 8).toByte(); out[ihl + 7] = udpSum.toByte()
        return out
    }

    private fun checksum(bytes: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L; var i = offset
        while (i + 1 < offset + length) { sum += u16(bytes, i).toLong(); i += 2 }
        if (i < offset + length) sum += ((bytes[i].toInt() and 0xff) shl 8).toLong()
        while ((sum shr 16) != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return sum.inv().toInt() and 0xffff
    }

    private fun udpChecksum(bytes: ByteArray, offset: Int, length: Int): Int {
        val pseudo = ByteArray(12 + length)
        System.arraycopy(bytes, 12, pseudo, 0, 8)
        pseudo[9] = 17
        pseudo[10] = (length shr 8).toByte(); pseudo[11] = length.toByte()
        System.arraycopy(bytes, offset, pseudo, 12, length)
        return checksum(pseudo, 0, pseudo.size).let { if (it == 0) 0xffff else it }
    }

    private fun startVpnNotification() {
        val channelId = "virtual_hosts_vpn"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Virtual Hosts VPN", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("Virtual Hosts Reader aktif")
                .setContentText("Memuat pemetaan DNS hosts")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setOngoing(true).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setContentTitle("Virtual Hosts Reader aktif")
                .setContentText("Memuat pemetaan DNS hosts")
                .setSmallIcon(android.R.drawable.stat_sys_warning).setOngoing(true).build()
        }
        startForeground(7, notification)
    }

    private fun publish(message: String) {
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, message))
    }

    private fun stopTunnelOnly() {
        running.set(false)
        try { tun?.close() } catch (_: Exception) { }
        tun = null
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            stopForeground(true)
        }
    }

    private fun stopVpn() {
        stopTunnelOnly()
        stopForegroundCompat()
        publish("VPN dimatikan")
        stopSelf()
    }

    override fun onDestroy() {
        stopTunnelOnly()
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun u16(bytes: ByteArray, p: Int) = ((bytes[p].toInt() and 0xff) shl 8) or (bytes[p + 1].toInt() and 0xff)
    private fun put16(bytes: ByteArray, p: Int, value: Int) { bytes[p] = (value shr 8).toByte(); bytes[p + 1] = value.toByte() }

    companion object {
        const val ACTION_START = "id.virtualhosts.reader.START"
        const val ACTION_STOP = "id.virtualhosts.reader.STOP"
        const val ACTION_REFRESH = "id.virtualhosts.reader.REFRESH"
        const val ACTION_STATUS = "id.virtualhosts.reader.STATUS"
        const val EXTRA_URL = "hosts_url"
        const val EXTRA_STATUS = "status_text"
        const val DEFAULT_URL = "https://raw.githubusercontent.com/yukashiii/VHosts/refs/heads/main/hosts"
    }
}
