package dev.veradesk.controlled

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import android.widget.ViewFlipper
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.veradesk.core.Capability
import dev.veradesk.core.CapabilityStore
import dev.veradesk.core.PairingInvite
import dev.veradesk.core.PairingStore
import dev.veradesk.core.Role
import dev.veradesk.core.SessionLog
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

class ControlledActivity : AppCompatActivity() {

    private lateinit var rootContainer: View
    private lateinit var setupContainer: View
    private lateinit var dashboardContainer: View
    private lateinit var stepFlipper: ViewFlipper
    private lateinit var tvStepLabel: TextView
    private lateinit var setupProgress: View

    private lateinit var tvRootBadge: TextView
    private lateinit var tvRootDetail: TextView
    private lateinit var rowRoot: TextView
    private lateinit var rowPermissions: TextView
    private lateinit var rowAppOps: TextView
    private lateinit var rowBattery: TextView
    private lateinit var rowDaemon: TextView
    private lateinit var tvPermissionSummary: TextView
    private lateinit var btnGrantEverything: MaterialButton
    private lateinit var btnRetryRoot: MaterialButton
    private lateinit var btnOpenRootManager: MaterialButton
    private lateinit var btnContinueWithoutRoot: MaterialButton

    private lateinit var toggleNetwork: com.google.android.material.button.MaterialButtonToggleGroup
    private lateinit var cardLan: View
    private lateinit var groupRelay: View
    private lateinit var tvLanInfo: TextView
    private lateinit var etRelayHost: android.widget.EditText
    private lateinit var etRelayPort: android.widget.EditText
    private lateinit var tvRoom: TextView
    private lateinit var switchAutostart: MaterialSwitch
    private lateinit var btnStartAgentContinue: MaterialButton

    private lateinit var qrImage: ImageView
    private lateinit var tvCode: TextView
    private lateinit var btnCopyInvite: MaterialButton

    private lateinit var homeTab: View
    private lateinit var permissionsTab: View
    private lateinit var logsTab: View
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var tvHeroDot: TextView
    private lateinit var tvHeroTitle: TextView
    private lateinit var tvHeroSubtitle: TextView
    private lateinit var tvActiveStreams: TextView
    private lateinit var tvCaptureMode: TextView
    private lateinit var btnStartStop: MaterialButton
    private lateinit var btnDisconnectHost: MaterialButton
    private lateinit var tvDeviceId: TextView
    private lateinit var tvSetupDeviceId: TextView
    private lateinit var tvQuickCode: TextView
    private lateinit var tvEndpoint: TextView

    private lateinit var switchBootAutostart: MaterialSwitch
    private lateinit var switchAutoScroll: MaterialSwitch
    private lateinit var tvLog: TextView

    private lateinit var prefs: ControlledPrefs
    private lateinit var pairing: PairingStore
    private lateinit var capabilities: CapabilityStore
    private lateinit var rootManager: RootManager
    private lateinit var provisioner: RootProvisioner

    private val main = Handler(Looper.getMainLooper())
    private val capabilityBadges = LinkedHashMap<String, TextView>()
    private var currentStep = 0
    private var provisioning = false
    private var consentInFlight = false

    private enum class ManualStep { IDLE, RUNTIME, NOTIFICATION_ACCESS, OVERLAY, BATTERY, SCREEN }

    private var manualStep = ManualStep.IDLE
    private var manualAwaiting = false

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            if (::tvLog.isInitialized) {
                tvLog.append("$line\n")
                if (::switchAutoScroll.isInitialized && switchAutoScroll.isChecked) {
                    (tvLog.parent as? View)?.let { parent ->
                        (parent.parent as? android.widget.ScrollView)?.fullScroll(View.FOCUS_DOWN)
                    }
                }
            }
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            refreshLiveState()
            main.postDelayed(this, 1200)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionSummary()
        if (manualStep == ManualStep.RUNTIME) {
            advanceManualSetup()
        } else {
            Snackbar.make(rootContainer, "Permission prompts finished", Snackbar.LENGTH_SHORT).show()
        }
    }

    private val screenConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        consentInFlight = false
        val data = result.data
        val granted = result.resultCode == RESULT_OK && data != null
        if (granted && data != null) {
            ControlService.projection(this, result.resultCode, data)
            Snackbar.make(rootContainer, "Screen sharing allowed", Snackbar.LENGTH_SHORT).show()
        } else {
            Snackbar.make(
                rootContainer,
                "Screen access was not allowed. You can retry from the dashboard.",
                Snackbar.LENGTH_LONG
            ).show()
        }
        if (manualStep == ManualStep.SCREEN) {
            if (granted) {
                advanceManualSetup()
            } else {
                finishManualSetup("Manual setup finished without screen access")
            }
        }
    }

    private val manualSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        advanceManualSetup()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_controlled)

        prefs = ControlledPrefs(this)
        pairing = PairingStore(this, Role.CONTROLLED)
        capabilities = CapabilityStore(this)
        rootManager = RootManager(this)
        provisioner = RootProvisioner(this, rootManager)

        bindViews()
        applyInsets()
        bindStepOne()
        bindStepTwo()
        bindStepThree()
        bindDashboard()
        bindCapabilities()

        tvLog.text = SessionLog.snapshot()
        SessionLog.addListener(logListener)

        if (prefs.setupCompleted) {
            showDashboard()
        } else {
            showWizard(0)
        }
        renderRootBadge()
        updatePermissionSummary()

        main.postDelayed(poller, 600)
    }

    override fun onResume() {
        super.onResume()
        refreshLiveState()
        updatePermissionSummary()
    }

    override fun onDestroy() {
        SessionLog.removeListener(logListener)
        main.removeCallbacks(poller)
        super.onDestroy()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        setupContainer = findViewById(R.id.setupContainer)
        dashboardContainer = findViewById(R.id.dashboardContainer)
        stepFlipper = findViewById(R.id.stepFlipper)
        tvStepLabel = findViewById(R.id.tvStepLabel)
        setupProgress = findViewById(R.id.setupProgress)

        tvRootBadge = findViewById(R.id.tvRootBadge)
        tvRootDetail = findViewById(R.id.tvRootDetail)
        rowRoot = findViewById(R.id.rowRoot)
        rowPermissions = findViewById(R.id.rowPermissions)
        rowAppOps = findViewById(R.id.rowAppOps)
        rowBattery = findViewById(R.id.rowBattery)
        rowDaemon = findViewById(R.id.rowDaemon)
        tvPermissionSummary = findViewById(R.id.tvPermissionSummary)
        btnGrantEverything = findViewById(R.id.btnGrantEverything)
        btnRetryRoot = findViewById(R.id.btnRetryRoot)
        btnOpenRootManager = findViewById(R.id.btnOpenRootManager)
        btnContinueWithoutRoot = findViewById(R.id.btnContinueWithoutRoot)

        toggleNetwork = findViewById(R.id.toggleNetwork)
        cardLan = findViewById(R.id.cardLan)
        groupRelay = findViewById(R.id.groupRelay)
        tvLanInfo = findViewById(R.id.tvLanInfo)
        etRelayHost = findViewById(R.id.etRelayHost)
        etRelayPort = findViewById(R.id.etRelayPort)
        tvRoom = findViewById(R.id.tvRoom)
        switchAutostart = findViewById(R.id.switchAutostart)
        btnStartAgentContinue = findViewById(R.id.btnStartAgentContinue)

        qrImage = findViewById(R.id.qrImage)
        tvCode = findViewById(R.id.tvCode)
        btnCopyInvite = findViewById(R.id.btnCopyInvite)

        homeTab = findViewById(R.id.homeTab)
        permissionsTab = findViewById(R.id.permissionsTab)
        logsTab = findViewById(R.id.logsTab)
        bottomNav = findViewById(R.id.bottomNav)

        tvHeroDot = findViewById(R.id.tvHeroDot)
        tvHeroTitle = findViewById(R.id.tvHeroTitle)
        tvHeroSubtitle = findViewById(R.id.tvHeroSubtitle)
        tvActiveStreams = findViewById(R.id.tvActiveStreams)
        tvCaptureMode = findViewById(R.id.tvCaptureMode)
        btnStartStop = findViewById(R.id.btnStartStop)
        btnDisconnectHost = findViewById(R.id.btnDisconnectHost)
        tvDeviceId = findViewById(R.id.tvDeviceId)
        tvSetupDeviceId = findViewById(R.id.tvSetupDeviceId)
        tvQuickCode = findViewById(R.id.tvQuickCode)
        tvEndpoint = findViewById(R.id.tvEndpoint)

        switchBootAutostart = findViewById(R.id.switchBootAutostart)
        switchAutoScroll = findViewById(R.id.switchAutoScroll)
        tvLog = findViewById(R.id.tvLog)
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun bindStepOne() {
        btnGrantEverything.setOnClickListener { runProvisioning() }
        btnRetryRoot.setOnClickListener { runProbe() }
        btnOpenRootManager.setOnClickListener {
            if (!rootManager.openManager()) {
                Snackbar.make(rootContainer, "Root manager app could not be opened", Snackbar.LENGTH_SHORT).show()
            }
        }
        btnContinueWithoutRoot.setOnClickListener {
            prefs.useRoot = false
            requestStandardPermissions()
        }
    }

    private fun bindStepTwo() {
        etRelayHost.setText(prefs.relayHost)
        etRelayPort.setText(prefs.relayPort.toString())
        tvRoom.text = pairing.deviceId
        switchAutostart.isChecked = prefs.autoStartOnBoot

        toggleNetwork.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val relay = checkedId == R.id.btnRelay
            cardLan.visibility = if (relay) View.GONE else View.VISIBLE
            groupRelay.visibility = if (relay) View.VISIBLE else View.GONE
            prefs.relayEnabled = relay
        }
        toggleNetwork.check(if (prefs.relayEnabled) R.id.btnRelay else R.id.btnLan)
        cardLan.visibility = if (prefs.relayEnabled) View.GONE else View.VISIBLE
        groupRelay.visibility = if (prefs.relayEnabled) View.VISIBLE else View.GONE
        tvLanInfo.text = "LAN · ${localAddress()}:${ControlledPrefs.SERVER_PORT}"

        findViewById<MaterialButton>(R.id.btnRegenRoom).setOnClickListener {
            pairing.deviceId = PairingStore.newDeviceId()
            tvRoom.text = pairing.deviceId
            tvDeviceId.text = prettyDeviceId(pairing.deviceId)
            ControlService.reload(this)
        }
        switchAutostart.setOnCheckedChangeListener { _, checked -> prefs.autoStartOnBoot = checked }
        btnStartAgentContinue.setOnClickListener { startAgentAndContinue() }
    }

    private fun bindStepThree() {
        findViewById<MaterialButton>(R.id.btnRegenCode).setOnClickListener {
            pairing.regenerateCode()
            renderPairingCard()
        }
        btnCopyInvite.setOnClickListener {
            copyText("Connection invite", buildInvite())
        }
        findViewById<MaterialButton>(R.id.btnShareInvite).setOnClickListener { shareInvite() }
        findViewById<MaterialButton>(R.id.btnGoDashboard).setOnClickListener {
            prefs.setupCompleted = true
            showDashboard()
        }
    }

    private fun bindDashboard() {
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.tab_home -> selectTab(0)
                R.id.tab_permissions -> selectTab(1)
                R.id.tab_logs -> selectTab(2)
            }
            true
        }
        bottomNav.selectedItemId = R.id.tab_home
        selectTab(0)

        btnStartStop.setOnClickListener {
            if (ControlService.serviceRunning) {
                ControlService.stop(this)
                Snackbar.make(rootContainer, "Stopping the agent", Snackbar.LENGTH_SHORT).show()
            } else {
                if (!RootManager.authorized) requestStandardPermissions()
                ControlService.start(this)
                Snackbar.make(rootContainer, "Starting the agent", Snackbar.LENGTH_SHORT).show()
                // If root capture is unavailable, fall back to one-tap screen
                // consent instead of leaving the host with a black viewer.
                main.postDelayed({
                    if (!RootManager.authorized) requestScreenConsent()
                }, 1_800)
            }
            main.postDelayed({ refreshLiveState() }, 700)
        }
        btnDisconnectHost.setOnClickListener {
            ControlService.disconnect(this)
            Snackbar.make(rootContainer, "Host disconnected", Snackbar.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btnQuickCopy).setOnClickListener {
            copyText("Connection invite", buildInvite())
        }
        findViewById<MaterialButton>(R.id.btnCopyCode).setOnClickListener {
            copyText("Pairing code", prettyCode(pairing.pairingCode))
        }
        findViewById<MaterialButton>(R.id.btnCopyId).setOnClickListener {
            copyText("Device ID", prettyDeviceId(pairing.deviceId))
        }
        val showQr = View.OnClickListener { showQrDialog() }
        findViewById<MaterialButton>(R.id.btnShowQr).setOnClickListener(showQr)

        findViewById<MaterialButton>(R.id.btnReverify).setOnClickListener {
            if (prefs.useRoot) {
                runProvisioning(fromDashboard = true)
            } else {
                requestStandardPermissions()
                requestScreenConsent()
            }
        }
        findViewById<MaterialButton>(R.id.btnManualSetup).setOnClickListener {
            startManualSetup()
        }
        switchBootAutostart.setOnCheckedChangeListener { _, checked ->
            prefs.autoStartOnBoot = checked
            Thread {
                val ok = if (checked) provisioner.installBootScript() else provisioner.removeBootScript()
                runOnUiThread {
                    Snackbar.make(
                        rootContainer,
                        if (ok) "Boot autostart ${if (checked) "installed" else "removed"}" else "Boot autostart change failed",
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }.start()
        }
        findViewById<MaterialButton>(R.id.btnRelaySettings).setOnClickListener {
            showWizard(1)
        }
        findViewById<MaterialButton>(R.id.btnForgetHelpers).setOnClickListener {
            pairing.resetPairings()
            tvCode.text = prettyCode(pairing.pairingCode)
            tvRoom.text = pairing.deviceId
            Snackbar.make(rootContainer, "Remembered helpers cleared", Snackbar.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btnReopenWizard).setOnClickListener {
            prefs.setupCompleted = false
            showWizard(0)
        }

        findViewById<MaterialButton>(R.id.btnCopyLogs).setOnClickListener {
            copyText("Logs", SessionLog.snapshot())
        }
        findViewById<MaterialButton>(R.id.btnClearLogs).setOnClickListener {
            tvLog.text = ""
        }
        switchAutoScroll.isChecked = true
    }

    private fun bindCapabilities() {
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
        bindCapability(findViewById(R.id.chkTerminal), Capability.TERMINAL)

        val rootShell = findViewById<MaterialSwitch>(R.id.switchTerminalRoot)
        rootShell.isChecked = prefs.terminalUseRoot
        rootShell.isEnabled = prefs.terminalEnabled
        rootShell.setOnCheckedChangeListener { _, checked ->
            prefs.terminalUseRoot = checked
            if (checked && !RootManager.authorized) {
                toast("Root access is unavailable; the terminal runs as the app user")
            }
            updateCapabilityBadges()
        }

        capabilityBadges[Capability.SCREEN] = findViewById(R.id.tvBadgeScreen)
        capabilityBadges[Capability.SCREEN_AUDIO] = findViewById(R.id.tvBadgeScreenAudio)
        capabilityBadges[Capability.INPUT] = findViewById(R.id.tvBadgeInput)
        capabilityBadges[Capability.CAMERA] = findViewById(R.id.tvBadgeCamera)
        capabilityBadges[Capability.MIC] = findViewById(R.id.tvBadgeMic)
        capabilityBadges[Capability.DEVICE] = findViewById(R.id.tvBadgeDevice)
        capabilityBadges[Capability.FILES] = findViewById(R.id.tvBadgeFiles)
        capabilityBadges[Capability.SYSTEM] = findViewById(R.id.tvBadgeSystem)
        capabilityBadges[Capability.NOTIFICATIONS] = findViewById(R.id.tvBadgeNotifications)
        capabilityBadges[Capability.CLIPBOARD] = findViewById(R.id.tvBadgeClipboard)
        capabilityBadges[Capability.TERMINAL] = findViewById(R.id.tvBadgeTerminal)
        updateCapabilityBadges()
    }

    private fun updateCapabilityBadges() {
        capabilityBadges.forEach { (capability, badge) ->
            val (label, color) = capabilityReadiness(capability)
            badge.text = label
            badge.setTextColor(getColor(color))
        }
    }

    private fun capabilityReadiness(capability: String): Pair<String, Int> {
        val root = RootManager.authorized
        val camera = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val fileManager = root ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager())
        return when (capability) {
            Capability.SCREEN ->
                if (ControlService.canStreamScreen()) "Ready" to R.color.vd_success
                else if (root) "Root" to R.color.vd_primary
                else "Needs Permission" to R.color.vd_warning
            Capability.SCREEN_AUDIO ->
                if (root) "Root" to R.color.vd_primary
                else if (ControlService.canStreamScreen()) "Ready" to R.color.vd_success
                else "Needs Permission" to R.color.vd_warning
            Capability.INPUT ->
                if (root) "Root" to R.color.vd_primary
                else "Needs Permission" to R.color.vd_warning
            Capability.CAMERA ->
                if (camera) "Ready" to R.color.vd_success
                else "Needs Permission" to R.color.vd_warning
            Capability.MIC ->
                if (mic) "Ready" to R.color.vd_success
                else "Needs Permission" to R.color.vd_warning
            Capability.SYSTEM ->
                if (root) "Root" to R.color.vd_primary
                else "Needs Permission" to R.color.vd_warning
            Capability.FILES ->
                if (fileManager) "Ready" to R.color.vd_success
                else "Needs Permission" to R.color.vd_warning
            Capability.NOTIFICATIONS ->
                if (VeradeskNotificationListener.isEnabled(this)) "Ready" to R.color.vd_success
                else "Needs Permission" to R.color.vd_warning
            Capability.TERMINAL ->
                when {
                    !capabilities.isEnabled(Capability.TERMINAL) ->
                        "Off" to R.color.vd_text_secondary
                    prefs.terminalUseRoot && root ->
                        "Root shell" to R.color.vd_primary
                    prefs.terminalUseRoot ->
                        "Root unavailable" to R.color.vd_warning
                    else ->
                        "App shell" to R.color.vd_success
                }
            Capability.DEVICE, Capability.CLIPBOARD ->
                "Ready" to R.color.vd_success
            else -> "Ready" to R.color.vd_success
        }
    }

    private fun bindCapability(view: MaterialSwitch, capability: String) {
        view.isChecked = capabilities.isEnabled(capability)
        view.setOnCheckedChangeListener { _, checked ->
            capabilities.setEnabled(capability, checked)
            if (capability == Capability.TERMINAL) {
                prefs.terminalEnabled = checked
                findViewById<MaterialSwitch>(R.id.switchTerminalRoot).isEnabled = checked
                if (!checked) {
                    prefs.terminalUseRoot = false
                    findViewById<MaterialSwitch>(R.id.switchTerminalRoot).isChecked = false
                }
            }
            SessionLog.log("access", "$capability ${if (checked) "enabled" else "disabled"}")
            updateCapabilityBadges()
        }
    }

    private fun showWizard(index: Int) {
        setupContainer.visibility = View.VISIBLE
        dashboardContainer.visibility = View.GONE
        currentStep = index.coerceIn(0, 2)
        stepFlipper.displayedChild = currentStep
        tvStepLabel.text = "Step ${currentStep + 1} of 3"
        (setupProgress as? com.google.android.material.progressindicator.LinearProgressIndicator)
            ?.setProgressCompat(currentStep + 1, true)
        when (currentStep) {
            0 -> renderRootBadge()
            1 -> {
                tvLanInfo.text = "LAN · ${localAddress()}:${ControlledPrefs.SERVER_PORT}"
                groupRelay.visibility = if (prefs.relayEnabled) View.VISIBLE else View.GONE
                cardLan.visibility = if (prefs.relayEnabled) View.GONE else View.VISIBLE
            }
            2 -> renderPairingCard()
        }
    }

    private fun showDashboard() {
        setupContainer.visibility = View.GONE
        dashboardContainer.visibility = View.VISIBLE
        tvCode.text = prettyCode(pairing.pairingCode)
        tvSetupDeviceId.text = prettyDeviceId(pairing.deviceId)
        tvDeviceId.text = prettyDeviceId(pairing.deviceId)
        tvQuickCode.text = prettyCode(pairing.pairingCode)
        tvEndpoint.text = "${localAddress()}:${ControlledPrefs.SERVER_PORT} · ID ${pairing.deviceId}"
        refreshLiveState()
        Thread {
            val installed = runCatching { provisioner.isBootScriptInstalled() }.getOrDefault(false)
            runOnUiThread {
                switchBootAutostart.isChecked = installed
                prefs.autoStartOnBoot = installed
            }
        }.start()
    }

    private fun selectTab(index: Int) {
        homeTab.visibility = if (index == 0) View.VISIBLE else View.GONE
        permissionsTab.visibility = if (index == 1) View.VISIBLE else View.GONE
        logsTab.visibility = if (index == 2) View.VISIBLE else View.GONE
    }

    private fun refreshLiveState() {
        if (!::tvHeroTitle.isInitialized) return
        val running = ControlService.serviceRunning
        val host = ControlService.connectedHost
        val capture = ControlService.captureMode
        val daemon = ControlService.daemonHealthy

        when {
            host != null -> {
                tvHeroDot.setTextColor(getColor(R.color.vd_primary))
                tvHeroTitle.text = "Connected · $host"
                tvHeroSubtitle.text = "Encrypted session active. The host can use the enabled capabilities."
                val streams = buildList {
                    if (ControlService.screenStreaming) add("Screen")
                    if (ControlService.audioStreaming) add("Audio")
                    if (ControlService.cameraStreaming) add("Camera")
                    if (ControlService.micStreaming) add("Mic")
                }
                tvActiveStreams.visibility = View.VISIBLE
                tvActiveStreams.text = if (streams.isEmpty()) {
                    "No active streams"
                } else {
                    "Active streams: ${streams.joinToString(" · ")}"
                }
            }
            running -> {
                tvHeroDot.setTextColor(getColor(R.color.vd_success))
                tvHeroTitle.text = "Agent Running · Waiting for host"
                tvHeroSubtitle.text = "Listening on port ${ControlledPrefs.SERVER_PORT}. Share your invite to connect."
                tvActiveStreams.visibility = View.GONE
            }
            else -> {
                tvHeroDot.setTextColor(getColor(R.color.vd_warning))
                tvHeroTitle.text = "Agent Stopped"
                tvHeroSubtitle.text = "Start the agent to let a trusted host connect."
                tvActiveStreams.visibility = View.GONE
            }
        }
        btnStartStop.text = if (running) "Stop Agent" else "Start Agent"
        btnDisconnectHost.visibility = if (host != null) View.VISIBLE else View.GONE
        tvCaptureMode.text = when {
            capture == "root" || capture == "root-virtual-display" ->
                "Capture: Root virtual display · lock-screen ready"
            capture == "root-screencap" ->
                "Capture: Root compatibility (screencap)"
            daemon -> "Capture: Root daemon ready"
            running && prefs.useRoot -> "Capture: starting privileged daemon…"
            running -> "Capture: MediaProjection fallback"
            else -> "Capture: idle"
        }
        tvDeviceId.text = prettyDeviceId(pairing.deviceId)
        tvQuickCode.text = prettyCode(pairing.pairingCode)
        tvEndpoint.text = "${localAddress()}:${ControlledPrefs.SERVER_PORT} · ID ${pairing.deviceId}"

        if (!provisioning) {
            when {
                daemon -> setRow(rowDaemon, "Root capture & input daemon", RowState.OK, "")
                running && prefs.useRoot -> setRow(rowDaemon, "Root capture & input daemon", RowState.RUNNING, "")
                else -> setRow(rowDaemon, "Root capture & input daemon", RowState.PENDING, "")
            }
        }
        updatePermissionSummary()
    }

    private fun renderRootBadge() {
        val manager = rootManager.detectManager()
        if (manager != null) {
            tvRootBadge.text = "${manager.label} Detected"
            if (RootManager.authorized) {
                tvRootDetail.text = "Root is granted. You can provision everything silently."
                btnRetryRoot.visibility = View.GONE
                btnOpenRootManager.visibility = View.GONE
            } else {
                tvRootDetail.text = "Superuser not yet enabled for Veradesk Controlled. Open ${manager.label}, grant root, then tap Retry."
                btnRetryRoot.visibility = View.VISIBLE
                btnOpenRootManager.visibility = View.VISIBLE
            }
        } else {
            tvRootBadge.text = "No Root Detected"
            tvRootDetail.text = "No Magisk, KernelSU, KernelSU Next or APatch package was found. Use Continue without root."
            btnRetryRoot.visibility = View.GONE
            btnOpenRootManager.visibility = View.GONE
        }
    }

    private fun runProbe() {
        btnRetryRoot.isEnabled = false
        Thread {
            val status = rootManager.probe()
            runOnUiThread {
                btnRetryRoot.isEnabled = true
                renderRootBadge()
                setRow(rowRoot, "Root superuser access", if (status.granted) RowState.OK else RowState.ERROR, status.detail)
                if (status.granted) {
                    btnGrantEverything.performClick()
                } else {
                    Snackbar.make(rootContainer, status.detail, Snackbar.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun runProvisioning(fromDashboard: Boolean = false) {
        if (provisioning) return
        provisioning = true
        btnGrantEverything.isEnabled = false
        btnGrantEverything.text = "Granting everything…"
        prefs.useRoot = true
        // The wizard's one-tap grant is the "set it and forget it" path, so it
        // also installs boot persistence unless the user later opts out from
        // the dashboard.
        if (!fromDashboard) prefs.autoStartOnBoot = true
        setRow(rowRoot, "Root superuser access", RowState.RUNNING, "")
        setRow(rowPermissions, "Runtime permissions", RowState.PENDING, "")
        setRow(rowAppOps, "System AppOps & notification listener", RowState.PENDING, "")
        setRow(rowBattery, "Battery / Doze exemption", RowState.PENDING, "")
        setRow(rowDaemon, "Root capture & input daemon", RowState.PENDING, "")

        Thread {
            val result = provisioner.grantEverything(
                withBootScript = prefs.autoStartOnBoot
            ) { update -> runOnUiThread { renderUpdate(update) } }

            runOnUiThread { renderRootBadge() }

            if (!result.granted) {
                runOnUiThread {
                    provisioning = false
                    btnGrantEverything.isEnabled = true
                    btnGrantEverything.text = "Grant Everything Permanently"
                    Snackbar.make(rootContainer, result.detail, Snackbar.LENGTH_LONG).show()
                }
                return@Thread
            }

            // Always send ACTION_START so an already-running service starts
            // its daemon watchdog now that root has been granted.
            ControlService.start(this)
            val daemonReady = waitForDaemon(12_000)
            runOnUiThread {
                if (daemonReady) {
                    setRow(rowDaemon, "Root capture & input daemon", RowState.OK, "Healthy")
                    Snackbar.make(
                        rootContainer,
                        "Persistent root access ready; capture survives lock and reboot",
                        Snackbar.LENGTH_LONG
                    ).show()
                } else {
                    setRow(
                        rowDaemon,
                        "Root capture & input daemon",
                        RowState.ERROR,
                        "Unavailable — falling back to screen consent"
                    )
                    requestScreenConsent()
                }
                provisioning = false
                btnGrantEverything.isEnabled = true
                btnGrantEverything.text = "Grant Everything Permanently"
                updatePermissionSummary()
                if (!fromDashboard) {
                    main.postDelayed({ showStep2AfterGrant() }, 500)
                } else {
                    Snackbar.make(rootContainer, "Access re-verified", Snackbar.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun showStep2AfterGrant() {
        prefs.setupCompleted = false
        showWizard(1)
    }

    private fun waitForDaemon(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ControlService.daemonHealthy) return true
            Thread.sleep(150)
        }
        return ControlService.daemonHealthy
    }

    private fun renderUpdate(update: RootProvisioner.Update) {
        val (row, label) = when (update.step) {
            RootProvisioner.Step.ROOT -> rowRoot to "Root superuser access"
            RootProvisioner.Step.PERMISSIONS -> rowPermissions to "Runtime permissions"
            RootProvisioner.Step.APPOPS, RootProvisioner.Step.NOTIFICATIONS ->
                rowAppOps to "System AppOps & notification listener"
            RootProvisioner.Step.BATTERY -> rowBattery to "Battery / Doze exemption"
            RootProvisioner.Step.BOOT -> rowBattery to "Boot autostart"
            RootProvisioner.Step.DAEMON -> rowDaemon to "Root capture & input daemon"
        }
        val state = when (update.state) {
            RootProvisioner.State.RUNNING -> RowState.RUNNING
            RootProvisioner.State.OK -> RowState.OK
            RootProvisioner.State.ERROR -> RowState.ERROR
            RootProvisioner.State.PENDING -> RowState.PENDING
        }
        setRow(row, label, state, update.message)
    }

    private enum class RowState { PENDING, RUNNING, OK, ERROR }

    private fun setRow(view: TextView, label: String, state: RowState, message: String) {
        val prefix = when (state) {
            RowState.PENDING -> "○"
            RowState.RUNNING -> "◌"
            RowState.OK -> "✓"
            RowState.ERROR -> "✕"
        }
        val color = when (state) {
            RowState.PENDING -> getColor(R.color.vd_text_secondary)
            RowState.RUNNING -> getColor(R.color.vd_primary)
            RowState.OK -> getColor(R.color.vd_success)
            RowState.ERROR -> getColor(R.color.vd_danger)
        }
        view.setTextColor(color)
        view.text = if (message.isBlank()) "$prefix  $label" else "$prefix  $label\n      $message"
    }

    private fun startAgentAndContinue() {
        prefs.relayEnabled = toggleNetwork.checkedButtonId == R.id.btnRelay
        prefs.relayHost = etRelayHost.text.toString().trim()
        prefs.relayPort = etRelayPort.text.toString().trim().toIntOrNull() ?: ControlledPrefs.DEFAULT_RELAY_PORT
        prefs.autoStartOnBoot = switchAutostart.isChecked
        pairing.deviceId = tvRoom.text.toString().trim().ifBlank { pairing.deviceId }

        if (prefs.autoStartOnBoot && prefs.useRoot && RootManager.authorized) {
            Thread { provisioner.installBootScript() }.start()
        }
        ControlService.start(this)
        if (!RootManager.authorized) requestScreenConsent()
        showWizard(2)
    }

    private fun renderPairingCard() {
        val invite = buildInvite()
        tvCode.text = prettyCode(pairing.pairingCode)
        tvSetupDeviceId.text = prettyDeviceId(pairing.deviceId)
        tvDeviceId.text = prettyDeviceId(pairing.deviceId)
        tvQuickCode.text = prettyCode(pairing.pairingCode)
        qrImage.setImageBitmap(generateQr(invite))
        tvEndpoint.text = "${localAddress()}:${ControlledPrefs.SERVER_PORT} · ID ${pairing.deviceId}"
    }

    private fun generateQr(content: String): Bitmap {
        val size = 512
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                pixels[y * size + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun showQrDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_qr, null)
        val image = view.findViewById<ImageView>(R.id.dialogQrImage)
        val code = view.findViewById<TextView>(R.id.dialogCode)
        image.setImageBitmap(generateQr(buildInvite()))
        code.text = prettyCode(pairing.pairingCode)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Quick pair")
            .setView(view)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun missingRuntimePermissions(): List<String> {
        val wanted = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= 33) {
            wanted += Manifest.permission.POST_NOTIFICATIONS
            wanted += Manifest.permission.READ_MEDIA_IMAGES
            wanted += Manifest.permission.READ_MEDIA_VIDEO
            wanted += Manifest.permission.READ_MEDIA_AUDIO
        } else {
            wanted += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return wanted.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStandardPermissions() {
        val missing = missingRuntimePermissions()
        if (missing.isNotEmpty()) {
            runCatching { permissionLauncher.launch(missing.toTypedArray()) }
        } else {
            Snackbar.make(rootContainer, "Standard permissions already granted", Snackbar.LENGTH_SHORT).show()
        }
        updatePermissionSummary()
    }

    private fun requestScreenConsent(): Boolean {
        if (consentInFlight) return false
        consentInFlight = true
        val manager = getSystemService(MediaProjectionManager::class.java)
        val launched = runCatching {
            screenConsentLauncher.launch(manager.createScreenCaptureIntent())
        }.isSuccess
        if (!launched) {
            consentInFlight = false
            Snackbar.make(rootContainer, "Unable to open screen prompt", Snackbar.LENGTH_LONG).show()
        }
        return launched
    }

    /**
     * Guides a non-root user through the same permissions one at a time. Each
     * system prompt or settings page resumes the next step when the user
     * returns, so the whole flow needs a single tap to start.
     */
    private fun startManualSetup() {
        if (provisioning) {
            Snackbar.make(rootContainer, "Wait for the one-click grant to finish", Snackbar.LENGTH_SHORT).show()
            return
        }
        if (manualStep != ManualStep.IDLE || manualAwaiting) {
            Snackbar.make(rootContainer, "Manual setup is already running", Snackbar.LENGTH_SHORT).show()
            return
        }
        manualStep = ManualStep.RUNTIME
        manualAwaiting = false
        Snackbar.make(
            rootContainer,
            "Manual setup: grant each prompt, then return here",
            Snackbar.LENGTH_LONG
        ).show()
        runManualStep()
    }

    private fun runManualStep() {
        when (manualStep) {
            ManualStep.IDLE -> Unit
            ManualStep.RUNTIME -> {
                val missing = missingRuntimePermissions()
                if (missing.isEmpty()) {
                    manualStep = ManualStep.NOTIFICATION_ACCESS
                    runManualStep()
                } else {
                    manualAwaiting = true
                    runCatching { permissionLauncher.launch(missing.toTypedArray()) }
                        .onFailure { failManualSetup("Could not open permission prompts") }
                }
            }
            ManualStep.NOTIFICATION_ACCESS -> {
                if (VeradeskNotificationListener.isEnabled(this)) {
                    manualStep = ManualStep.OVERLAY
                    runManualStep()
                } else {
                    manualAwaiting = true
                    openManualSettings(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                        "notification access"
                    )
                }
            }
            ManualStep.OVERLAY -> {
                if (Settings.canDrawOverlays(this)) {
                    manualStep = ManualStep.BATTERY
                    runManualStep()
                } else {
                    manualAwaiting = true
                    openManualSettings(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        ),
                        "overlay access"
                    )
                }
            }
            ManualStep.BATTERY -> {
                val power = getSystemService(PowerManager::class.java)
                if (power != null && power.isIgnoringBatteryOptimizations(packageName)) {
                    manualStep = ManualStep.SCREEN
                    runManualStep()
                } else {
                    manualAwaiting = true
                    openManualSettings(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        ),
                        "battery optimization",
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    )
                }
            }
            ManualStep.SCREEN -> {
                manualAwaiting = true
                if (!requestScreenConsent()) {
                    finishManualSetup("Manual setup finished without screen access")
                }
            }
        }
    }

    private fun openManualSettings(primary: Intent, label: String, fallback: Intent? = null) {
        val launched = runCatching { manualSettingsLauncher.launch(primary) }.isSuccess ||
            (fallback != null && runCatching { manualSettingsLauncher.launch(fallback) }.isSuccess)
        if (!launched) {
            manualAwaiting = false
            Snackbar.make(
                rootContainer,
                "Could not open $label settings; skipping",
                Snackbar.LENGTH_SHORT
            ).show()
            advanceManualSetup()
        }
    }

    private fun advanceManualSetup() {
        if (manualStep == ManualStep.IDLE) return
        manualAwaiting = false
        manualStep = when (manualStep) {
            ManualStep.RUNTIME -> ManualStep.NOTIFICATION_ACCESS
            ManualStep.NOTIFICATION_ACCESS -> ManualStep.OVERLAY
            ManualStep.OVERLAY -> ManualStep.BATTERY
            ManualStep.BATTERY -> ManualStep.SCREEN
            ManualStep.SCREEN -> ManualStep.IDLE
            ManualStep.IDLE -> ManualStep.IDLE
        }
        if (manualStep == ManualStep.IDLE) finishManualSetup() else runManualStep()
    }

    private fun failManualSetup(message: String) {
        manualAwaiting = false
        finishManualSetup(message)
    }

    private fun finishManualSetup(message: String = "Manual setup finished") {
        manualStep = ManualStep.IDLE
        manualAwaiting = false
        updatePermissionSummary()
        Snackbar.make(rootContainer, message, Snackbar.LENGTH_LONG).show()
    }

    private fun updatePermissionSummary() {
        if (!::tvPermissionSummary.isInitialized) return
        tvPermissionSummary.text = provisioner.currentPermissionReport()
        val camera = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!provisioning) {
            val state = if (camera && mic) RowState.OK else RowState.PENDING
            setRow(rowPermissions, "Runtime permissions", state, "")
            setRow(rowRoot, "Root superuser access", if (RootManager.authorized) RowState.OK else RowState.PENDING, "")
        }
        updateCapabilityBadges()
    }

    private fun buildInvite(): String {
        val relay = prefs.relayEnabled
        return PairingInvite.encode(
            host = localAddress(),
            port = ControlledPrefs.SERVER_PORT,
            code = pairing.pairingCode,
            relay = relay,
            relayHost = if (relay) prefs.relayHost else "",
            relayPort = prefs.relayPort,
            room = if (relay) pairing.deviceId else ""
        )
    }

    private fun copyText(label: String, value: String) {
        val manager = getSystemService(ClipboardManager::class.java)
        manager.setPrimaryClip(ClipData.newPlainText(label, value))
        Snackbar.make(rootContainer, "$label copied", Snackbar.LENGTH_SHORT).show()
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

    private fun prettyDeviceId(id: String): String = id.chunked(3).joinToString(" ")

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
