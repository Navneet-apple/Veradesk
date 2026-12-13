package dev.veradesk.host

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.veradesk.core.DiscoveredDevice
import dev.veradesk.core.PairingInvite
import dev.veradesk.core.PairingInviteData
import dev.veradesk.core.PairingStore
import dev.veradesk.core.Role
import dev.veradesk.core.SessionLog
import dev.veradesk.core.VeradeskDiscovery

class HostActivity : AppCompatActivity() {

    private lateinit var rootContainer: View
    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var etCode: EditText
    private lateinit var etRemoteId: EditText
    private lateinit var cbRemember: MaterialSwitch
    private lateinit var cbRelay: MaterialSwitch
    private lateinit var relayGroup: View
    private lateinit var etRelayHost: EditText
    private lateinit var etRelayPort: EditText
    private lateinit var etRoom: EditText
    private lateinit var tvStatus: TextView
    private lateinit var llDevices: LinearLayout
    private lateinit var tvLog: TextView
    private lateinit var btnDiscover: MaterialButton
    private lateinit var cardSavedDevice: View
    private lateinit var tvSavedName: TextView
    private lateinit var tvSavedEndpoint: TextView
    private lateinit var cardSessionLog: View
    private lateinit var btnToggleLog: MaterialButton

    private lateinit var prefs: HostPrefs
    private var discovery: VeradeskDiscovery? = null
    private var discovering = false
    private var formattingCode = false
    private val devices = LinkedHashMap<String, DiscoveredDevice>()

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents.isNullOrBlank()) {
            snack("No QR code scanned")
        } else {
            handleInviteText(contents)
        }
    }

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchScanner() else snack("Camera permission is required to scan a QR code")
    }

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            if (::tvLog.isInitialized) tvLog.append("$line\n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_host)
        prefs = HostPrefs(this)

        rootContainer = findViewById(R.id.rootContainer)
        etHost = findViewById(R.id.etHost)
        etPort = findViewById(R.id.etPort)
        etCode = findViewById(R.id.etCode)
        etRemoteId = findViewById(R.id.etRemoteId)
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
        cardSavedDevice = findViewById(R.id.cardSavedDevice)
        tvSavedName = findViewById(R.id.tvSavedName)
        tvSavedEndpoint = findViewById(R.id.tvSavedEndpoint)
        cardSessionLog = findViewById(R.id.cardSessionLog)
        btnToggleLog = findViewById(R.id.btnToggleLog)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        etHost.setText(if (prefs.remember) prefs.host else "")
        etRemoteId.setText(if (prefs.remember) prefs.room else "")
        etPort.setText(prefs.port.toString())
        etCode.setText(if (prefs.remember) prefs.code else "")
        installCodeFormatter()
        cbRemember.isChecked = prefs.remember
        etRelayHost.setText(if (prefs.remember) prefs.relayHost else "")
        etRelayPort.setText(prefs.relayPort.toString())
        etRoom.setText(if (prefs.remember) prefs.room else "")
        cbRelay.isChecked = prefs.remember && prefs.relayHost.isNotBlank()
        relayGroup.visibility = if (cbRelay.isChecked) View.VISIBLE else View.GONE
        cbRelay.setOnCheckedChangeListener { _, checked ->
            relayGroup.visibility = if (checked) View.VISIBLE else View.GONE
        }
        btnDiscover.setOnClickListener { toggleDiscovery() }
        findViewById<MaterialButton>(R.id.btnPasteInvite).setOnClickListener { pasteInvite() }
        findViewById<MaterialButton>(R.id.btnScanQr).setOnClickListener { scanInvite() }
        findViewById<MaterialButton>(R.id.btnConnect).setOnClickListener { connect() }
        findViewById<MaterialButton>(R.id.btnConnectId).setOnClickListener { connectById() }
        findViewById<MaterialButton>(R.id.btnSavedConnect).setOnClickListener { connectSaved() }
        findViewById<MaterialButton>(R.id.btnForget).setOnClickListener {
            PairingStore(this, Role.HOST).clearPeerPin()
            snack("Pinned controlled identity cleared")
        }
        btnToggleLog.setOnClickListener {
            val show = cardSessionLog.visibility != View.VISIBLE
            cardSessionLog.visibility = if (show) View.VISIBLE else View.GONE
            btnToggleLog.text = if (show) "Hide logs" else "Logs"
        }
        findViewById<MaterialButton>(R.id.btnCopyLogs).setOnClickListener {
            val manager = getSystemService(ClipboardManager::class.java)
            manager.setPrimaryClip(ClipData.newPlainText("Veradesk logs", SessionLog.snapshot()))
            snack("Session log copied")
        }
        findViewById<MaterialButton>(R.id.btnClearLogs).setOnClickListener { tvLog.text = "" }

        tvLog.text = SessionLog.snapshot()
        SessionLog.addListener(logListener)
        renderDevices()
        renderSavedDevice()
    }

    override fun onResume() {
        super.onResume()
        renderSavedDevice()
    }

    private fun installCodeFormatter() {
        etCode.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (formattingCode) return
                val raw = s?.toString().orEmpty().filterNot { it.isWhitespace() }
                    .uppercase()
                    .take(16)
                val formatted = raw.chunked(4).joinToString(" ")
                if (formatted == s?.toString()) return
                formattingCode = true
                etCode.setText(formatted)
                etCode.setSelection(formatted.length)
                formattingCode = false
            }
        })
    }

    private fun renderSavedDevice() {
        val relay = prefs.useRelay
        val hasSaved = prefs.remember && prefs.code.isNotBlank() &&
            (prefs.host.isNotBlank() || (relay && prefs.relayHost.isNotBlank() && prefs.room.isNotBlank()))
        cardSavedDevice.visibility = if (hasSaved) View.VISIBLE else View.GONE
        if (!hasSaved) return
        tvSavedName.text = if (relay) "Device ID ${prefs.room}" else prefs.host
        tvSavedEndpoint.text = if (relay) {
            "${prefs.relayHost}:${prefs.relayPort} · ${prefs.code.chunked(4).joinToString(" ")}"
        } else {
            "${prefs.host}:${prefs.port} · ${prefs.code.chunked(4).joinToString(" ")}"
        }
    }

    private fun connectSaved() {
        etHost.setText(prefs.host)
        etPort.setText(prefs.port.toString())
        etCode.setText(prefs.code)
        cbRelay.isChecked = prefs.useRelay
        etRelayHost.setText(prefs.relayHost)
        etRelayPort.setText(prefs.relayPort.toString())
        etRoom.setText(prefs.room)
        etRemoteId.setText(prefs.room)
        connect()
    }

    override fun onDestroy() {
        SessionLog.removeListener(logListener)
        stopDiscovery()
        super.onDestroy()
    }

    private fun scanInvite() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchScanner()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scan the Veradesk invite")
            setBeepEnabled(false)
            setOrientationLocked(false)
            setBarcodeImageEnabled(false)
        }
        runCatching { scanLauncher.launch(options) }
            .onFailure { snack("Scanner unavailable: ${it.message}") }
    }

    private fun pasteInvite() {
        val manager = getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else {
            ""
        }
        handleInviteText(text)
    }

    private fun handleInviteText(text: String) {
        val invite = PairingInvite.decode(text)
        if (invite == null) {
            snack("Clipboard does not contain a Veradesk invite")
            return
        }
        applyInvite(invite)
    }

    private fun applyInvite(invite: PairingInviteData) {
        etHost.setText(invite.host)
        etPort.setText(invite.port.toString())
        etCode.setText(invite.code)
        cbRelay.isChecked = invite.relay
        if (invite.relay) {
            etRelayHost.setText(invite.relayHost)
            etRelayPort.setText(invite.relayPort.toString())
            etRoom.setText(invite.room)
            etRemoteId.setText(invite.room)
        }
        val ready = if (invite.relay) {
            invite.relayHost.isNotEmpty() && invite.room.length >= 4
        } else {
            invite.host.isNotEmpty()
        }
        if (ready) {
            tvStatus.text = "Invite verified. Opening secure session…"
            connect()
        } else {
            tvStatus.text = "Invite loaded. Add the device address, then connect."
            snack("Invite loaded")
        }
    }

    private fun connectById(codeOverride: String? = null) {
        val id = etRemoteId.text.toString()
            .filterNot { it.isWhitespace() }
            .uppercase()
        if (id.length !in 4..16) {
            snack("Enter the device ID shown on the controlled device")
            return
        }
        val relayHost = etRelayHost.text.toString().trim()
            .ifBlank { prefs.relayHost }
            .ifBlank { BuildConfig.RELAY_HOST }
        if (relayHost.isEmpty()) {
            snack("Set a relay server under Advanced to connect by ID")
            return
        }
        val relayPort = etRelayPort.text.toString().trim().toIntOrNull()
            ?: prefs.relayPort
            .takeIf { it in 1..65535 }
            ?: BuildConfig.RELAY_PORT
        val typedCode = etCode.text.toString()
            .filterNot { it.isWhitespace() }
            .uppercase()
        val sameDevice = prefs.room.equals(id, ignoreCase = true)
        val code = codeOverride ?: typedCode.takeIf { sameDevice }.orEmpty()
        if (code.length < 8) {
            promptDevicePassword(id, relayHost, relayPort)
            return
        }
        etCode.setText(code)
        etRoom.setText(id)
        etRemoteId.setText(id)
        if (etHost.text.toString().trim().startsWith("VD1:", ignoreCase = true)) {
            etHost.setText("")
        }
        etRelayHost.setText(relayHost)
        etRelayPort.setText(relayPort.toString())
        cbRelay.isChecked = true
        prefs.room = id
        connect()
    }

    private fun promptDevicePassword(id: String, relayHost: String, relayPort: Int) {
        val input = EditText(this).apply {
            hint = "Device password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.code)
            setPadding(56, 32, 56, 8)
        }
        AlertDialog.Builder(this)
            .setTitle("Password for $id")
            .setMessage("Enter the pairing password shown on the controlled device.")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val code = PairingInvite.normalizeCode(input.text.toString())
                if (code.length < 8) {
                    snack("Password must be at least 8 characters")
                } else {
                    connectById(code)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun connect() {
        val typedInvite = listOf(
            etHost.text.toString().trim(),
            etCode.text.toString().trim()
        ).firstOrNull { it.startsWith("VD1:", ignoreCase = true) }
            ?.let { PairingInvite.decode(it) }
        if (typedInvite != null) {
            tvStatus.text = "Invite detected. Connecting…"
            applyInvite(typedInvite)
            return
        }
        val host = etHost.text.toString().trim()
        val port = etPort.text.toString().trim().toIntOrNull()
        val code = etCode.text.toString().filterNot { it.isWhitespace() }.uppercase()
        val relay = cbRelay.isChecked
        val relayHost = etRelayHost.text.toString().trim()
        val relayPort = etRelayPort.text.toString().trim().toIntOrNull()
        val room = etRoom.text.toString().trim().uppercase()

        if (!relay && host.isEmpty()) {
            snack("Enter the controlled device address")
            return
        }
        if (!relay && (port == null || port !in 1..65535)) {
            snack("Enter a valid port")
            return
        }
        val directPort = port ?: 45871
        if (code.length < 8) {
            snack("Enter the pairing code shown on the controlled device")
            return
        }
        if (relay) {
            if (relayHost.isEmpty()) {
                snack("Enter the relay host")
                return
            }
            if (relayPort == null || relayPort !in 1..65535) {
                snack("Enter a valid relay port")
                return
            }
            if (room.length < 4) {
                snack("Enter the relay room")
                return
            }
        }

        prefs.remember = cbRemember.isChecked
        if (cbRemember.isChecked) {
            prefs.host = host
            prefs.port = directPort
            prefs.code = code
            prefs.relayHost = relayHost
            prefs.relayPort = relayPort ?: 45870
            prefs.room = room
            prefs.useRelay = relay
        } else {
            prefs.clearConnection()
        }
        renderSavedDevice()

        if (discovering) stopDiscovery()
        startActivity(
            Intent(this, SessionActivity::class.java).apply {
                putExtra(SessionActivity.EXTRA_RELAY, relay)
                putExtra(SessionActivity.EXTRA_HOST, host)
                putExtra(SessionActivity.EXTRA_PORT, directPort)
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
        btnDiscover.text = "Stop"
        tvStatus.text = "Searching the local network…"
        finder.start()
    }

    private fun stopDiscovery() {
        discovery?.stop()
        discovery = null
        discovering = false
        if (::btnDiscover.isInitialized) btnDiscover.text = "Search"
    }

    private fun renderDevices() {
        llDevices.removeAllViews()
        if (devices.isEmpty()) {
            val empty = TextView(this).apply {
                text = if (discovering) {
                    "Searching for Veradesk devices on this Wi-Fi…"
                } else {
                    "No devices yet. Start the agent on the controlled device, then tap Search."
                }
                setTextColor(getColor(R.color.vd_text_secondary))
                textSize = 12f
                setPadding(0, dp(8), 0, 0)
            }
            llDevices.addView(empty)
            return
        }
        devices.values.sortedBy { it.displayName }.forEach { device ->
            val row = layoutInflater.inflate(R.layout.item_device, llDevices, false)
            row.findViewById<TextView>(R.id.tvDeviceName).text = device.displayName
            row.findViewById<TextView>(R.id.tvDeviceEndpoint).text = "${device.host}:${device.port}"
            row.setOnClickListener {
                etHost.setText(device.host)
                etPort.setText(device.port.toString())
                tvStatus.text = "Selected ${device.displayName}"
                snack("${device.displayName} selected")
            }
            llDevices.addView(row)
        }
    }

    private fun snack(message: String) {
        Snackbar.make(rootContainer, message, Snackbar.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
