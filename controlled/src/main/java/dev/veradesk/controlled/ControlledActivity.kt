package dev.veradesk.controlled

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import dev.veradesk.core.Capability
import dev.veradesk.core.CapabilityStore
import dev.veradesk.core.Identity
import dev.veradesk.core.PairingStore
import dev.veradesk.core.Role
import dev.veradesk.core.SessionLog
import java.net.Inet4Address
import java.net.NetworkInterface

class ControlledActivity : AppCompatActivity() {

    private lateinit var tvRootStatus: TextView
    private lateinit var tvVariant: TextView
    private lateinit var btnGrantRoot: Button
    private lateinit var tvCode: TextView
    private lateinit var tvScreenConsent: TextView
    private lateinit var tvServiceStatus: TextView
    private lateinit var tvEndpoint: TextView
    private lateinit var tvNotificationAccess: TextView
    private lateinit var tvRoom: TextView
    private lateinit var tvLog: TextView
    private lateinit var cbRelay: CheckBox
    private lateinit var etRelayHost: EditText
    private lateinit var etRelayPort: EditText

    private lateinit var prefs: ControlledPrefs
    private lateinit var pairing: PairingStore
    private lateinit var capabilities: CapabilityStore
    private lateinit var rootManager: RootManager

    private val main = Handler(Looper.getMainLooper())
    private var screenAuthorized = false
    private var serviceSeenRunning = false

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread { if (::tvLog.isInitialized) tvLog.append("$line\n") }
    }

    private val poller = object : Runnable {
        override fun run() {
            if (::tvServiceStatus.isInitialized) {
                tvServiceStatus.text = if (ControlService.serviceRunning) {
                    "Service running • listening on ${ControlledPrefs.SERVER_PORT}"
                } else {
                    "Service stopped"
                }
                if (ControlService.serviceRunning) {
                    serviceSeenRunning = true
                } else if (serviceSeenRunning && screenAuthorized) {
                    serviceSeenRunning = false
                    screenAuthorized = false
                    tvScreenConsent.text = "Screen consent expires when the service stops. " +
                        "Tap Authorize screen sharing before the next session."
                }
            }
            main.postDelayed(this, 1500)
        }
    }

    private val screenConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            ControlService.projection(this, result.resultCode, data)
            screenAuthorized = true
            tvScreenConsent.text = "Screen capture authorized for this service session. " +
                "Re-authorize after the service is stopped."
            toast("Screen sharing authorized")
        } else {
            screenAuthorized = false
            tvScreenConsent.text = "Screen consent was denied. Android does not allow root to bypass this prompt."
            toast("Screen sharing consent denied")
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controlled)

        prefs = ControlledPrefs(this)
        pairing = PairingStore(this, Role.CONTROLLED)
        capabilities = CapabilityStore(this)
        rootManager = RootManager(this)

        tvRootStatus = findViewById(R.id.tvRootStatus)
        tvVariant = findViewById(R.id.tvVariant)
        btnGrantRoot = findViewById(R.id.btnGrantRoot)
        tvCode = findViewById(R.id.tvCode)
        tvScreenConsent = findViewById(R.id.tvScreenConsent)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvEndpoint = findViewById(R.id.tvEndpoint)
        tvNotificationAccess = findViewById(R.id.tvNotificationAccess)
        tvRoom = findViewById(R.id.tvRoom)
        tvLog = findViewById(R.id.tvLog)
        cbRelay = findViewById(R.id.cbRelay)
        etRelayHost = findViewById(R.id.etRelayHost)
        etRelayPort = findViewById(R.id.etRelayPort)

        tvCode.text = pairing.pairingCode
        tvRoom.text = pairing.relayRoom
        etRelayHost.setText(prefs.relayHost)
        etRelayPort.setText(prefs.relayPort.toString())
        cbRelay.isChecked = prefs.relayEnabled
        cbRelay.setOnCheckedChangeListener { _, checked ->
            prefs.relayEnabled = checked
            saveRelaySettings()
            if (ControlService.serviceRunning) ControlService.reload(this)
        }
        findViewById<Button>(R.id.btnApplyRelay).setOnClickListener {
            saveRelaySettings()
            if (ControlService.serviceRunning) ControlService.reload(this)
            toast("Relay settings applied")
        }

        bindCapability(findViewById(R.id.chkScreen), Capability.SCREEN)
        bindCapability(findViewById(R.id.chkInput), Capability.INPUT)
        bindCapability(findViewById(R.id.chkCamera), Capability.CAMERA)
        bindCapability(findViewById(R.id.chkMic), Capability.MIC)
        bindCapability(findViewById(R.id.chkDevice), Capability.DEVICE)
        bindCapability(findViewById(R.id.chkFiles), Capability.FILES)
        bindCapability(findViewById(R.id.chkSystem), Capability.SYSTEM)
        bindCapability(findViewById(R.id.chkNotifications), Capability.NOTIFICATIONS)
        bindCapability(findViewById(R.id.chkClipboard), Capability.CLIPBOARD)

        findViewById<Button>(R.id.btnNewCode).setOnClickListener {
            pairing.regenerateCode()
            tvCode.text = pairing.pairingCode
            toast("New pairing code generated")
        }
        findViewById<Button>(R.id.btnResetPairings).setOnClickListener {
            pairing.resetPairings()
            tvCode.text = pairing.pairingCode
            tvRoom.text = pairing.relayRoom
            toast("Pinned hosts and room reset")
        }
        btnGrantRoot.setOnClickListener { grantRoot() }
        findViewById<Button>(R.id.btnScreenConsent).setOnClickListener { requestScreenConsent() }
        findViewById<Button>(R.id.btnStartService).setOnClickListener { startService() }
        findViewById<Button>(R.id.btnStopService).setOnClickListener {
            ControlService.stop(this)
            serviceSeenRunning = false
            screenAuthorized = false
            tvScreenConsent.text = "Screen consent expires when the service stops. " +
                "Tap Authorize screen sharing before the next session."
            toast("Stopping Veradesk service")
        }
        findViewById<Button>(R.id.btnNotificationAccess).setOnClickListener { enableNotificationAccess() }

        tvEndpoint.text = "LAN endpoint: ${localAddress()}:${ControlledPrefs.SERVER_PORT} • " +
            "relay room ${pairing.relayRoom}"
        tvLog.text = SessionLog.snapshot()
        SessionLog.addListener(logListener)
        updateNotificationAccess()
        renderRootAvailability()

        main.postDelayed(poller, 500)
    }

    override fun onResume() {
        super.onResume()
        updateNotificationAccess()
        tvServiceStatus.text = if (ControlService.serviceRunning) {
            "Service running • listening on ${ControlledPrefs.SERVER_PORT}"
        } else {
            "Service stopped"
        }
    }

    override fun onPause() {
        saveRelaySettings()
        super.onPause()
    }

    override fun onDestroy() {
        SessionLog.removeListener(logListener)
        main.removeCallbacks(poller)
        super.onDestroy()
    }

    private fun bindCapability(view: Switch, capability: String) {
        view.isChecked = capabilities.isEnabled(capability)
        view.setOnCheckedChangeListener { _, checked ->
            capabilities.setEnabled(capability, checked)
            SessionLog.log("access", "$capability ${if (checked) "enabled" else "disabled"}")
        }
    }

    private fun renderRootAvailability() {
        val binary = rootManager.suBinary()
        if (binary == null) {
            tvRootStatus.text = "No root detected"
            tvVariant.text = "Install Magisk, KernelSU / KernelSU Next or APatch to enable automatic permission grants."
        } else {
            tvRootStatus.text = "Root manager found — authorization not checked"
            tvVariant.text = "$binary • tap Grant root permissions to authorize"
        }
    }

    private fun grantRoot() {
        btnGrantRoot.isEnabled = false
        btnGrantRoot.text = "Requesting root…"
        Thread {
            val status = rootManager.grantAll()
            runOnUiThread {
                btnGrantRoot.isEnabled = true
                btnGrantRoot.text = "Grant root permissions"
                renderRoot(status)
                updateNotificationAccess()
                if (status.granted && ControlService.serviceRunning) ControlService.refreshTypes(this)
                toast(status.detail)
            }
        }.start()
    }

    private fun renderRoot(status: RootManager.RootStatus) {
        tvRootStatus.text = if (status.granted) "Root granted" else "Root not granted"
        tvVariant.text = "${status.variant} • ${status.detail}"
    }

    private fun requestScreenConsent() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        screenConsentLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun startService() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (screenAuthorized) {
            tvScreenConsent.text = "Screen capture authorized for this service session."
        }
        ControlService.start(this)
        tvServiceStatus.text = "Service starting…"
    }

    private fun saveRelaySettings() {
        prefs.relayEnabled = cbRelay.isChecked
        prefs.relayHost = etRelayHost.text.toString().trim()
        prefs.relayPort = etRelayPort.text.toString().trim().toIntOrNull() ?: 45870
    }

    private fun enableNotificationAccess() {
        if (ControlService.serviceRunning) ControlService.reload(this)
        Thread {
            val component = "$packageName/.VeradeskNotificationListener"
            rootManager.exec("cmd notification allow_listener $component", 8000)
            val enabled = VeradeskNotificationListener.isEnabled(this)
            runOnUiThread {
                updateNotificationAccess()
                if (!enabled) {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }.onFailure { toast("Open Settings → Notification access manually") }
                } else {
                    toast("Notification access granted")
                }
            }
        }.start()
    }

    private fun updateNotificationAccess() {
        val enabled = VeradeskNotificationListener.isEnabled(this)
        val permission = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        tvNotificationAccess.text = buildString {
            append("Notification access: ")
            append(if (enabled) "enabled" else "disabled")
            append(" • notification permission: ")
            append(if (permission) "granted" else "not granted")
        }
    }

    private fun localAddress(): String {
        return runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
                .flatMap { java.util.Collections.list(it.inetAddresses) }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull() ?: "this-device"
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
