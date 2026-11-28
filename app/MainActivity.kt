package id.virtualhosts.reader

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private var receiverRegistered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == HostsVpnService.ACTION_STATUS) {
                status.text = intent.getStringExtra(HostsVpnService.EXTRA_STATUS) ?: "Status tidak diketahui"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.TOP
        }
        val title = TextView(this).apply {
            text = "Virtual Hosts Reader"
            textSize = 25f
            setPadding(0, 0, 0, pad)
        }
        val description = TextView(this).apply {
            text = "Pemetaan domain melalui VPN lokal. Tidak memerlukan root."
            textSize = 14f
            setPadding(0, 0, 0, pad)
        }
        urlInput = EditText(this).apply {
            hint = "URL file hosts HTTPS"
            setSingleLine(false)
            minLines = 2
            maxLines = 3
            textSize = 14f
            setText(getPreferences(0).getString("url", HostsVpnService.DEFAULT_URL))
        }
        val start = Button(this).apply {
            text = "Aktifkan VPN & muat hosts"
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (!url.startsWith("https://", ignoreCase = true)) {
                    Toast.makeText(this@MainActivity, "Gunakan URL HTTPS yang valid.", Toast.LENGTH_LONG).show()
                } else {
                    getPreferences(0).edit().putString("url", url).apply()
                    val permission = VpnService.prepare(this@MainActivity)
                    if (permission != null) startActivityForResult(permission, REQUEST_VPN)
                    else startVpn(url)
                }
            }
        }
        val refresh = Button(this).apply {
            text = "Refresh Hosts"
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (url.startsWith("https://", true)) {
                    val i = Intent(this@MainActivity, HostsVpnService::class.java).apply {
                        action = HostsVpnService.ACTION_REFRESH
                        putExtra(HostsVpnService.EXTRA_URL, url)
                    }
                    startService(i)
                    status.text = "Memperbarui file hosts..."
                } else Toast.makeText(this@MainActivity, "Masukkan URL HTTPS.", Toast.LENGTH_SHORT).show()
            }
        }
        val stop = Button(this).apply {
            text = "Matikan VPN"
            setOnClickListener {
                startService(Intent(this@MainActivity, HostsVpnService::class.java).setAction(HostsVpnService.ACTION_STOP))
                status.text = "VPN dimatikan"
            }
        }
        status = TextView(this).apply {
            text = "Status: belum aktif"
            textSize = 14f
            setPadding(0, pad, 0, pad)
        }
        val note = TextView(this).apply {
            text = "Catatan: versi ini memproses DNS IPv4 UDP dan record A/AAAA. Aplikasi yang memakai DNS-over-HTTPS sendiri, IP hard-coded, atau jalur IPv6 DNS tersendiri dapat melewati pemetaan."
            textSize = 12f
            setPadding(0, pad, 0, 0)
        }
        listOf(title, description, urlInput, start, refresh, stop, status, note).forEach {
            layout.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val scroll = ScrollView(this).apply { addView(layout) }
        setContentView(scroll)

        val filter = IntentFilter(HostsVpnService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun startVpn(url: String) {
        val intent = Intent(this, HostsVpnService::class.java).apply {
            action = HostsVpnService.ACTION_START
            putExtra(HostsVpnService.EXTRA_URL, url)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        status.text = "Menghubungkan VPN dan mengunduh hosts..."
    }

    @Deprecated("Deprecated by Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN && resultCode == RESULT_OK) {
            startVpn(urlInput.text.toString().trim())
        } else if (requestCode == REQUEST_VPN) {
            Toast.makeText(this, "Izin VPN diperlukan.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) unregisterReceiver(statusReceiver)
        super.onDestroy()
    }

    companion object { private const val REQUEST_VPN = 1001 }
}
