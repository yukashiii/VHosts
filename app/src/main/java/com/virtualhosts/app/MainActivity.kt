package com.virtualhosts.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private val reqPick = 1
    private val reqVpn = 2
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var fileInfo: TextView
    private lateinit var status: TextView
    private lateinit var toggle: Button

    private val hostsFile get() = File(filesDir, "hosts.txt")
    private val prefs get() = getSharedPreferences("vh", MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 2, pad, pad)
        }

        val title = TextView(this).apply {
            text = "Virtual Hosts"
            textSize = 28f
            gravity = Gravity.CENTER
        }
        fileInfo = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, pad)
        }
        val pick = Button(this).apply {
            text = "Pilih File Hosts"
            setOnClickListener { pickFile() }
        }
        toggle = Button(this).apply {
            setOnClickListener { toggleVpn() }
        }
        status = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, 0)
        }

        root.addView(title)
        root.addView(fileInfo)
        root.addView(pick)
        root.addView(toggle)
        root.addView(status)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        if (hostsFile.exists()) {
            val count = HostsParser.parse(hostsFile).count
            val name = prefs.getString("name", "hosts")
            fileInfo.text = "File: $name\n$count entri host"
            toggle.isEnabled = true
        } else {
            fileInfo.text = "Belum ada file hosts dipilih"
            toggle.isEnabled = false
        }
        val on = HostsVpnService.running
        toggle.text = if (on) "Hentikan" else "Mulai"
        status.text = if (on) "Status: AKTIF" else "Status: MATI"
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, reqPick)
    }

    private fun toggleVpn() {
        if (HostsVpnService.running) {
            startService(Intent(this, HostsVpnService::class.java).setAction(HostsVpnService.ACTION_STOP))
            handler.postDelayed({ refresh() }, 500)
            return
        }
        val prep = VpnService.prepare(this)
        if (prep != null) {
            Toast.makeText(this, "Meminta izin VPN...", Toast.LENGTH_SHORT).show()
            startActivityForResult(prep, reqVpn)
        } else {
            startVpn()
        }
    }

    private fun startVpn() {
        startService(Intent(this, HostsVpnService::class.java))
        handler.postDelayed({ refresh() }, 800)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqVpn) {
            if (resultCode == RESULT_OK) startVpn()
            else Toast.makeText(this, "Izin VPN ditolak", Toast.LENGTH_LONG).show()
            return
        }
        if (resultCode != RESULT_OK) return
        if (requestCode == reqPick) data?.data?.let { importFile(it) }
    }

    private fun importFile(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)!!.use { ins ->
                hostsFile.outputStream().use { ins.copyTo(it) }
            }
            prefs.edit().putString("name", queryName(uri)).apply()
            if (HostsVpnService.running) {
                startService(Intent(this, HostsVpnService::class.java).setAction(HostsVpnService.ACTION_RELOAD))
            }
            Toast.makeText(this, "File dimuat", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal membaca file", Toast.LENGTH_LONG).show()
        }
        refresh()
    }

    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return it.getString(idx)
            }
        }
        return "hosts"
    }
}
