package com.virtualhosts.app

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

class HostsVpnService : VpnService() {

    companion object {
        @Volatile
        var running = false
        const val ACTION_STOP = "com.virtualhosts.app.STOP"
        const val ACTION_RELOAD = "com.virtualhosts.app.RELOAD"
        const val FAKE_DNS = "10.0.0.1"
        const val UPSTREAM = "8.8.8.8"
    }

    private var tun: ParcelFileDescriptor? = null
    private var thread: Thread? = null
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    private var hosts: HostsMap = HostsMap(emptyMap(), emptyMap(), 0)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                hosts = loadHosts()
                return START_STICKY
            }
        }
        startVpn()
        return START_STICKY
    }

    private fun loadHosts() = HostsParser.parse(File(filesDir, "hosts.txt"))

    private fun startVpn() {
        if (running) return
        hosts = loadHosts()
        val fd = Builder()
            .setSession("Virtual Hosts")
            .addAddress("10.0.0.2", 32)
            .addDnsServer(FAKE_DNS)
            .addRoute(FAKE_DNS, 32)
            .setBlocking(true)
            .establish()
        if (fd == null) {
            stopSelf()
            return
        }
        tun = fd
        running = true
        thread = Thread { runLoop(fd) }.also { it.start() }
    }

    private fun stopVpn() {
        running = false
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        thread?.interrupt()
        thread = null
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpn()
        pool.shutdownNow()
        super.onDestroy()
    }

    // ---------- Packet loop ----------

    private fun runLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buf = ByteArray(32767)
        try {
            while (running) {
                val n = input.read(buf)
                if (n <= 0) continue
                handlePacket(buf.copyOf(n), output)
            }
        } catch (_: Exception) {
        } finally {
            running = false
        }
    }

    private fun u16(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun handlePacket(pkt: ByteArray, output: FileOutputStream) {
        if (pkt.size < 28) return
        if ((pkt[0].toInt() shr 4) != 4) return          // hanya IPv4
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (pkt.size < ihl + 8) return
        if (pkt[9].toInt() != 17) return                  // hanya UDP
        if (u16(pkt, ihl + 2) != 53) return               // hanya port DNS

        val dns = pkt.copyOfRange(ihl + 8, pkt.size)
        pool.execute {
            val resp = answer(dns) ?: return@execute
            val out = buildPacket(pkt, ihl, resp)
            try {
                synchronized(output) { output.write(out) }
            } catch (_: Exception) {
            }
        }
    }

    // ---------- DNS ----------

    private fun answer(q: ByteArray): ByteArray? {
        val h = hosts
        try {
            if (q.size > 12 && u16(q, 4) == 1) {
                var pos = 12
                val sb = StringBuilder()
                while (true) {
                    val len = q[pos].toInt() and 0xFF
                    if (len == 0) { pos++; break }
                    if (len and 0xC0 != 0) return forward(q)
                    sb.append(String(q, pos + 1, len, Charsets.US_ASCII)).append('.')
                    pos += len + 1
                }
                val name = sb.toString().trimEnd('.').lowercase()
                val qtype = u16(q, pos)
                val qclass = u16(q, pos + 2)
                val qEnd = pos + 4

                val v4 = h.v4[name]
                val v6 = h.v6[name]
                if (qclass == 1) {
                    when (qtype) {
                        1 -> {
                            if (v4 != null) return reply(q, qEnd, 1, v4)
                            if (v6 != null) return reply(q, qEnd, 1, emptyList())
                        }
                        28 -> {
                            if (v6 != null) return reply(q, qEnd, 28, v6)
                            if (v4 != null) return reply(q, qEnd, 28, emptyList())
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return forward(q)
    }

    private fun reply(q: ByteArray, qEnd: Int, type: Int, addrs: List<ByteArray>): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(q, 0, 2)                                   // ID
        o.write(0x81); o.write(0x80)                       // QR, RD, RA
        o.write(0); o.write(1)                             // QDCOUNT
        o.write(addrs.size shr 8); o.write(addrs.size and 0xFF) // ANCOUNT
        o.write(0); o.write(0); o.write(0); o.write(0)     // NS, AR
        o.write(q, 12, qEnd - 12)                          // question
        for (a in addrs) {
            o.write(0xC0); o.write(0x0C)                   // pointer ke nama
            o.write(type shr 8); o.write(type and 0xFF)
            o.write(0); o.write(1)                         // class IN
            o.write(0); o.write(0); o.write(0); o.write(60) // TTL 60 dtk
            o.write(0); o.write(a.size)
            o.write(a, 0, a.size)
        }
        return o.toByteArray()
    }

    private fun forward(q: ByteArray): ByteArray? = try {
        DatagramSocket().use { s ->
            protect(s)
            s.soTimeout = 4000
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(UPSTREAM), 53))
            val buf = ByteArray(4096)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            buf.copyOf(p.length)
        }
    } catch (_: Exception) {
        null
    }

    // ---------- Bangun paket balasan IPv4/UDP ----------

    private fun buildPacket(req: ByteArray, ihl: Int, dns: ByteArray): ByteArray {
        val total = 20 + 8 + dns.size
        val out = ByteArray(total)
        out[0] = 0x45
        out[2] = (total shr 8).toByte(); out[3] = total.toByte()
        out[6] = 0x40                                      // DF
        out[8] = 64                                        // TTL
        out[9] = 17                                        // UDP
        System.arraycopy(req, 16, out, 12, 4)              // src = dst lama
        System.arraycopy(req, 12, out, 16, 4)              // dst = src lama

        var sum = 0
        for (i in 0 until 20 step 2) sum += u16(out, i)
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        val c = sum.inv() and 0xFFFF
        out[10] = (c shr 8).toByte(); out[11] = c.toByte()

        out[20] = req[ihl + 2]; out[21] = req[ihl + 3]     // src port = 53
        out[22] = req[ihl]; out[23] = req[ihl + 1]         // dst port = port klien
        val ulen = 8 + dns.size
        out[24] = (ulen shr 8).toByte(); out[25] = ulen.toByte()
        System.arraycopy(dns, 0, out, 28, dns.size)
        return out
    }
}
