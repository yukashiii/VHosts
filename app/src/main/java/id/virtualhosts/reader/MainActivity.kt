package id.virtualhosts.reader

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var urlInput: EditText
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Virtual Hosts Reader"
            textSize = 25f
            setPadding(0, 0, 0, pad)
        }
        val description = TextView(this).apply {
            text = "Aktifkan pemetaan hosts melalui VPN lokal. Tidak memerlukan root."
            textSize = 14f
            setPadding(0, 0, 0, pad)
        }
        urlInput = EditText(this).apply {
            hint = "URL file hosts (https://...)"
            setSingleLine(true)
            setText(getPreferences(0).getString("url", "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"))
        }
        status = TextView(this).apply {
            text = "Status: tidak aktif"
            textSize = 14f
            setPadding(0, pad, 0, pad)
        }
        val start = Button(this).apply {
            text = "Aktifkan VPN & muat hosts"
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (!url.startsWith("https://")) {
                    Toast.makeText(this@MainActivity, "Gunakan URL HTTPS.", Toast.LENGTH_LONG).show()
                } else {
                    getPreferences(0).edit().putString("url", url).apply()
                    val permission = VpnService.prepare(this@MainActivity)
                    if (permission != null) {
                        startActivityForResult(permission, REQUEST_VPN)
                    } else startVpn(url)
                }
            }
        }
        val stop = Button(this).apply {
            text = "Matikan VPN"
            setOnClickListener { startService(Intent(this@MainActivity, HostsVpnService::class.java).setAction(HostsVpnService.ACTION_STOP)); status.text = "Status: dimatikan" }
        }
        val note = TextView(this).apply {
            text = "Catatan: aplikasi ini memproses DNS IPv4 melalui VPN lokal. Aplikasi yang memakai DNS-over-HTTPS sendiri atau koneksi IPv6 langsung dapat melewati pemetaan hosts."
            textSize = 12f
            setPadding(0, pad, 0, 0)
        }
        listOf(title, description, urlInput, start, stop, status, note).forEach { layout.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        setContentView(layout)
    }

    private fun startVpn(url: String) {
        startService(Intent(this, HostsVpnService::class.java).apply {
            action = HostsVpnService.ACTION_START
            putExtra(HostsVpnService.EXTRA_URL, url)
        })
        status.text = "Status: VPN dimulai — menunggu koneksi"
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN && resultCode == RESULT_OK) {
            startVpn(urlInput.text.toString().trim())
        } else if (requestCode == REQUEST_VPN) {
            Toast.makeText(this, "Izin VPN diperlukan untuk menjalankan aplikasi.", Toast.LENGTH_LONG).show()
        }
    }

    companion object { private const val REQUEST_VPN = 1001 }
}
