package dev.veradesk.host

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import dev.veradesk.core.DiscoveredDevice
import dev.veradesk.core.PairingInvite
import dev.veradesk.core.PairingInviteData
import dev.veradesk.core.PairingStore
import dev.veradesk.core.Role
import dev.veradesk.core.SessionLog
import dev.veradesk.core.VeradeskDiscovery

class HostActivity : AppCompatActivity() {

    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var etCode: EditText
    private lateinit var cbRemember: CheckBox
    private lateinit var cbRelay: CheckBox
    private lateinit var relayGroup: View
    private lateinit var etRelayHost: EditText
    private lateinit var etRelayPort: EditText
    private lateinit var etRoom: EditText
    private lateinit var tvStatus: TextView
    private lateinit var llDevices: LinearLayout
    private lateinit var tvLog: TextView
    private lateinit var btnDiscover: Button

    private lateinit var prefs: HostPrefs
    private var discovery: VeradeskDiscovery? = null
    private var discovering = false
    private val devices = LinkedHashMap<String, DiscoveredDevice>()

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            if (::tvLog.isInitialized) {
                tvLog.append("$line\n")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_host)
        prefs = HostPrefs(this)

        etHost = findViewById(R.id.etHost)
        etPort = findViewById(R.id.etPort)
        etCode = findViewById(R.id.etCode)
        cbRemember = findViewById(R.id.cbRemember)
        cbRelay = findViewById(R.id.cbRelay)
        relayGroup = findViewById(R.id.relayGroup)
        etRelayHost = findViewById(R.id.etRelayHost)
        etRelayPort = findViewById(R.id.etRelayPort)
        etRoom = findViewById(R.id.etRoom)
        tvStatus = findViewById(R.id.tvStatus)
        llDevices = findViewById(R.id.llDevices)
        tvLog = findViewById(R.id.tvLog)
        btnDiscover = findViewById(R.id.btnDiscover)

        etHost.setText(if (prefs.remember) prefs.host else "")
        etPort.setText(prefs.port.toString())
        etCode.setText(if (prefs.remember) prefs.code else "")
        cbRemember.isChecked = prefs.remember
        etRelayHost.setText(if (prefs.remember) prefs.relayHost else "")
        etRelayPort.setText(prefs.relayPort.toString())
        etRoom.setText(if (prefs.remember) prefs.room else "")
        cbRelay.setOnCheckedChangeListener { _, checked ->
            relayGroup.visibility = if (checked) View.VISIBLE else View.GONE
        }
        btnDiscover.setOnClickListener { toggleDiscovery() }
        findViewById<Button>(R.id.btnPasteInvite).setOnClickListener { pasteInvite() }
        findViewById<Button>(R.id.btnConnect).setOnClickListener { connect() }
        findViewById<Button>(R.id.btnForget).setOnClickListener {
            PairingStore(this, Role.HOST).clearPeerPin()
            toast("Pinned controlled identity cleared")
        }
        tvLog.text = SessionLog.snapshot()
        SessionLog.addListener(logListener)
    }

    override fun onDestroy() {
        SessionLog.removeListener(logListener)
        stopDiscovery()
        super.onDestroy()
    }

    private fun pasteInvite() {
        val manager = getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else {
            ""
        }
        val invite = PairingInvite.decode(text)
        if (invite == null) {
            toast("Clipboard does not contain a Veradesk invite")
            return
        }
        applyInvite(invite)
    }

    private fun applyInvite(invite: PairingInviteData) {
        if (invite.host.isNotEmpty()) etHost.setText(invite.host)
        etPort.setText(invite.port.toString())
        etCode.setText(invite.code)
        cbRelay.isChecked = invite.relay
        if (invite.relay) {
            etRelayHost.setText(invite.relayHost)
            etRelayPort.setText(invite.relayPort.toString())
            etRoom.setText(invite.room)
        }
        val ready = if (invite.relay) {
            invite.relayHost.isNotEmpty() && invite.room.length >= 4
        } else {
            invite.host.isNotEmpty()
        }
        if (ready) {
            tvStatus.text = "Invite loaded. Connecting…"
            connect()
        } else {
            tvStatus.text = "Invite loaded. Enter the device IP address, then tap Connect."
        }
    }

    private fun connect() {
        val host = etHost.text.toString().trim()
        val port = etPort.text.toString().trim().toIntOrNull()
        val code = etCode.text.toString().filterNot { it.isWhitespace() }.uppercase()
        val relay = cbRelay.isChecked
        val relayHost = etRelayHost.text.toString().trim()
        val relayPort = etRelayPort.text.toString().trim().toIntOrNull()
        val room = etRoom.text.toString().trim().uppercase()

        if (!relay && host.isEmpty()) {
            toast("Enter the controlled device address")
            return
        }
        if (port == null || port !in 1..65535) {
            toast("Enter a valid port")
            return
        }
        if (code.length < 8) {
            toast("Enter the pairing code shown on the controlled device")
            return
        }
        if (relay) {
            if (relayHost.isEmpty()) {
                toast("Enter the relay host")
                return
            }
            if (relayPort == null || relayPort !in 1..65535) {
                toast("Enter a valid relay port")
                return
            }
            if (room.length < 4) {
                toast("Enter the relay room")
                return
            }
        }

        prefs.remember = cbRemember.isChecked
        if (cbRemember.isChecked) {
            prefs.host = host
            prefs.port = port
            prefs.code = code
            prefs.relayHost = relayHost
            prefs.relayPort = relayPort ?: 45870
            prefs.room = room
        } else {
            prefs.clearConnection()
        }

        if (discovering) stopDiscovery()
        startActivity(
            Intent(this, SessionActivity::class.java).apply {
                putExtra(SessionActivity.EXTRA_RELAY, relay)
                putExtra(SessionActivity.EXTRA_HOST, host)
                putExtra(SessionActivity.EXTRA_PORT, port)
                putExtra(SessionActivity.EXTRA_CODE, code)
                putExtra(SessionActivity.EXTRA_RELAY_HOST, relayHost)
                putExtra(SessionActivity.EXTRA_RELAY_PORT, relayPort ?: 45870)
                putExtra(SessionActivity.EXTRA_ROOM, room)
            }
        )
    }

    private fun toggleDiscovery() {
        if (discovering) {
            stopDiscovery()
            return
        }
        devices.clear()
        renderDevices()
        val finder = VeradeskDiscovery(
            this,
            onFound = { device ->
                devices[device.serviceName] = device
                renderDevices()
                tvStatus.text = "Found ${devices.size} device(s)"
            },
            onLost = { serviceName ->
                devices.remove(serviceName)
                renderDevices()
            },
            onError = { message ->
                tvStatus.text = message
                SessionLog.log("discovery", message)
            }
        )
        discovery = finder
        discovering = true
        btnDiscover.text = "Stop discovery"
        tvStatus.text = "Searching on the local network…"
        finder.start()
    }

    private fun stopDiscovery() {
        discovery?.stop()
        discovery = null
        discovering = false
        if (::btnDiscover.isInitialized) btnDiscover.text = "Discover on Wi-Fi"
    }

    private fun renderDevices() {
        llDevices.removeAllViews()
        if (devices.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No devices discovered yet. Start the controlled app and enable its service."
                setTextColor(getColor(android.R.color.darker_gray))
                textSize = 12f
            }
            llDevices.addView(empty)
            return
        }
        devices.values.sortedBy { it.displayName }.forEach { device ->
            val button = Button(this).apply {
                isAllCaps = false
                text = "${device.displayName}  •  ${device.host}:${device.port}"
                setOnClickListener {
                    etHost.setText(device.host)
                    etPort.setText(device.port.toString())
                    tvStatus.text = "Selected ${device.displayName}"
                }
            }
            llDevices.addView(
                button,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
