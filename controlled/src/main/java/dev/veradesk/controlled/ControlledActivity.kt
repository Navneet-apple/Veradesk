package dev.veradesk.controlled

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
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
import dev.veradesk.core.PairingInvite
import dev.veradesk.core.PairingStore
import dev.veradesk.core.Role
import dev.veradesk.core.SessionLog
import java.net.Inet4Address
import java.net.NetworkInterface

class ControlledActivity : AppCompatActivity() {

    private lateinit var tvRootStatus: TextView
    private lateinit var tvVariant: TextView
    private lateinit var btnGrantRoot: Button
    private lateinit var btnSetupAll: Button
    private lateinit var tvCode: TextView
    private lateinit var tvScreenConsent: TextView
    private lateinit var tvServiceStatus: TextView
    private lateinit var tvEndpoint: TextView
    private lateinit var tvNotificationAccess: TextView
    private lateinit var tvPermissionStatus: TextView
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
    private var consentInFlight = false
    private var projectionMisses = 0

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread { if (::tvLog.isInitialized) tvLog.append("$line\n") }
    }

    private val poller = object : Runnable {
        override fun run() {
            if (::tvServiceStatus.isInitialized) {
                tvServiceStatus.text = if (ControlService.serviceRunning) {
                    "Agent is running • listening on ${ControlledPrefs.SERVER_PORT}"
                } else {
                    "Agent is stopped"
                }
                if (ControlService.serviceRunning) {
                    serviceSeenRunning = true
                } else if (serviceSeenRunning) {
                    serviceSeenRunning = false
                    if (screenAuthorized) {
                        screenAuthorized = false
                        tvScreenConsent.text = "Screen access ended with the last session. Tap Allow screen sharing again."
                    }
                }
                if (ControlService.projectionReady) {
                    projectionMisses = 0
                    screenAuthorized = true
                    tvScreenConsent.text = "Screen and system audio are ready for this session."
                } else if (screenAuthorized) {
                    projectionMisses++
                    if (projectionMisses >= 2) {
                        projectionMisses = 0
                        screenAuthorized = false
                        tvScreenConsent.text = "Screen access ended. Tap Allow screen sharing to allow it again."
                    } else {
                        tvScreenConsent.text = "Activating screen and system audio…"
                    }
                }
            }
            main.postDelayed(this, 1500)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionStatus()
        updateNotificationAccess()
    }

    private val screenConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        consentInFlight = false
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            ControlService.projection(this, result.resultCode, data)
            screenAuthorized = true
            tvScreenConsent.text = "Screen and system audio are allowed for this session. " +
                "Allow again if the agent stops."
            toast("Screen sharing allowed")
        } else {
            screenAuthorized = false
            tvScreenConsent.text = "Screen access was not allowed. Android always asks for this " +
                "confirmation; tap Allow screen sharing to try again."
            toast("Screen sharing was not allowed")
        }
    }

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
        btnSetupAll = findViewById(R.id.btnSetupAll)
        tvCode = findViewById(R.id.tvCode)
        tvScreenConsent = findViewById(R.id.tvScreenConsent)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvEndpoint = findViewById(R.id.tvEndpoint)
        tvNotificationAccess = findViewById(R.id.tvNotificationAccess)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvRoom = findViewById(R.id.tvRoom)
        tvLog = findViewById(R.id.tvLog)
        cbRelay = findViewById(R.id.cbRelay)
        etRelayHost = findViewById(R.id.etRelayHost)
        etRelayPort = findViewById(R.id.etRelayPort)

        tvCode.text = prettyCode(pairing.pairingCode)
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
        bindCapability(findViewById(R.id.chkScreenAudio), Capability.SCREEN_AUDIO)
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
            tvCode.text = prettyCode(pairing.pairingCode)
            toast("New pairing code generated")
        }
        findViewById<Button>(R.id.btnResetPairings).setOnClickListener {
            pairing.resetPairings()
            tvCode.text = prettyCode(pairing.pairingCode)
            tvRoom.text = pairing.relayRoom
            toast("Remembered hosts and room reset")
        }
        findViewById<Button>(R.id.btnCopyCode).setOnClickListener {
            copyText("Pairing code", pairing.pairingCode)
        }
        findViewById<Button>(R.id.btnCopyInvite).setOnClickListener {
            copyText("Veradesk invite", buildInvite())
        }
        findViewById<Button>(R.id.btnShareInvite).setOnClickListener { shareInvite() }

        btnGrantRoot.setOnClickListener { grantRoot() }
        btnSetupAll.setOnClickListener { setupEverything() }
        findViewById<Button>(R.id.btnScreenConsent).setOnClickListener { requestScreenConsentIfNeeded() }
        findViewById<Button>(R.id.btnStartService).setOnClickListener { startService() }
        findViewById<Button>(R.id.btnStopService).setOnClickListener {
            ControlService.stop(this)
            serviceSeenRunning = false
            screenAuthorized = false
            consentInFlight = false
            tvScreenConsent.text = "Screen access ends with the agent. Allow it again before the next session."
            toast("Stopping the agent")
        }
        findViewById<Button>(R.id.btnNotificationAccess).setOnClickListener { enableNotificationAccess() }

        tvEndpoint.text = "This device: ${localAddress()}:${ControlledPrefs.SERVER_PORT} • " +
            "relay room ${pairing.relayRoom}"
        tvLog.text = SessionLog.snapshot()
        SessionLog.addListener(logListener)
        updateNotificationAccess()
        updatePermissionStatus()
        renderRootAvailability()

        main.postDelayed(poller, 500)
        main.postDelayed({
            requestAllPermissions()
            if (!prefs.autoSetupDone) {
                prefs.autoSetupDone = true
                runAutomaticSetup()
            }
        }, 600)
    }

    override fun onResume() {
        super.onResume()
        updateNotificationAccess()
        updatePermissionStatus()
        tvServiceStatus.text = if (ControlService.serviceRunning) {
            "Agent is running • listening on ${ControlledPrefs.SERVER_PORT}"
        } else {
            "Agent is stopped"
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
            tvRootStatus.text = "No root manager detected"
            tvVariant.text = "Root is optional. Without it you can still allow camera and " +
                "microphone with the normal Android prompts."
        } else {
            tvRootStatus.text = "Root manager found — authorization not checked"
            tvVariant.text = "$binary • tap Grant all permissions to authorize once"
        }
    }

    private fun grantRoot() {
        btnGrantRoot.isEnabled = false
        btnGrantRoot.text = "Requesting root…"
        Thread {
            val status = rootManager.grantAll()
            runOnUiThread {
                btnGrantRoot.isEnabled = true
                btnGrantRoot.text = "Grant all permissions"
                renderRoot(status)
                updateNotificationAccess()
                updatePermissionStatus()
                if (status.granted && ControlService.serviceRunning) ControlService.refreshTypes(this)
                toast(status.detail)
            }
        }.start()
    }

    private fun renderRoot(status: RootManager.RootStatus) {
        tvRootStatus.text = if (status.granted) "Root permissions granted" else "Root not granted"
        tvVariant.text = "${status.variant} • ${status.detail}"
    }

    private fun runAutomaticSetup() {
        toast("Finishing automatic setup…")
        requestAllPermissions()
        Thread {
            val status = if (rootManager.suBinary() != null) {
                rootManager.grantAll()
            } else {
                RootManager.RootStatus(
                    false,
                    "None",
                    "No root manager. Android prompts will be used for camera and microphone."
                )
            }
            if (rootManager.suBinary() != null) {
                rootManager.exec(
                    "cmd notification allow_listener $packageName/.VeradeskNotificationListener",
                    8_000
                )
            }
            runOnUiThread {
                renderRoot(status)
                updateNotificationAccess()
                updatePermissionStatus()
                if (!ControlService.serviceRunning) ControlService.start(this)
                main.postDelayed({ requestScreenConsentIfNeeded() }, 800)
            }
        }.start()
    }

    private fun setupEverything() {
        prefs.autoSetupDone = true
        runAutomaticSetup()
    }

    private fun requestAllPermissions() {
        val wanted = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            wanted += Manifest.permission.POST_NOTIFICATIONS
            wanted += Manifest.permission.READ_MEDIA_IMAGES
            wanted += Manifest.permission.READ_MEDIA_VIDEO
            wanted += Manifest.permission.READ_MEDIA_AUDIO
        } else {
            wanted += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val missing = wanted.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            runCatching { permissionLauncher.launch(missing.toTypedArray()) }
        }
        updatePermissionStatus()
    }

    private fun updatePermissionStatus() {
        if (!::tvPermissionStatus.isInitialized) return
        val camera = granted(Manifest.permission.CAMERA)
        val mic = granted(Manifest.permission.RECORD_AUDIO)
        val notifications = Build.VERSION.SDK_INT < 33 ||
            granted(Manifest.permission.POST_NOTIFICATIONS)
        tvPermissionStatus.text = buildString {
            append("Camera: ").append(if (camera) "allowed" else "not allowed")
            append(" • Microphone: ").append(if (mic) "allowed" else "not allowed")
            append(" • Notifications: ").append(if (notifications) "allowed" else "not allowed")
        }
    }

    private fun granted(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requestScreenConsentIfNeeded() {
        if (screenAuthorized || consentInFlight) return
        consentInFlight = true
        val manager = getSystemService(MediaProjectionManager::class.java)
        runCatching {
            screenConsentLauncher.launch(manager.createScreenCaptureIntent())
        }.onFailure {
            consentInFlight = false
            tvScreenConsent.text = "Unable to open the screen permission prompt: ${it.message}"
        }
    }

    private fun startService() {
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            requestAllPermissions()
        }
        ControlService.start(this)
        tvServiceStatus.text = "Agent starting…"
        main.postDelayed({ requestScreenConsentIfNeeded() }, 700)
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
            granted(Manifest.permission.POST_NOTIFICATIONS)
        tvNotificationAccess.text = buildString {
            append("Notification access: ")
            append(if (enabled) "enabled" else "disabled")
            append(" • notification permission: ")
            append(if (permission) "granted" else "not granted")
        }
    }

    private fun buildInvite(): String {
        val relay = cbRelay.isChecked
        return PairingInvite.encode(
            host = localAddress(),
            port = ControlledPrefs.SERVER_PORT,
            code = pairing.pairingCode,
            relay = relay,
            relayHost = if (relay) etRelayHost.text.toString().trim() else "",
            relayPort = etRelayPort.text.toString().trim().toIntOrNull() ?: 45870,
            room = if (relay) pairing.relayRoom else ""
        )
    }

    private fun copyText(label: String, value: String) {
        val manager = getSystemService(ClipboardManager::class.java)
        manager.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("$label copied")
    }

    private fun shareInvite() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Veradesk connection invite")
            putExtra(Intent.EXTRA_TEXT, buildInvite())
        }
        runCatching {
            startActivity(Intent.createChooser(intent, "Share Veradesk invite"))
        }.onFailure { toast("Sharing is not available") }
    }

    private fun prettyCode(code: String): String = code.chunked(4).joinToString(" ")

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
