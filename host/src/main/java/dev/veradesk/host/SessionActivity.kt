package dev.veradesk.host

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.util.Rational
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.Ev
import dev.veradesk.core.Identity
import dev.veradesk.core.PairingStore
import dev.veradesk.core.PeerInfo
import dev.veradesk.core.Role
import dev.veradesk.core.SessionLog
import dev.veradesk.core.WireType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

class SessionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RELAY = "relay"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_CODE = "code"
        const val EXTRA_RELAY_HOST = "relay_host"
        const val EXTRA_RELAY_PORT = "relay_port"
        const val EXTRA_ROOM = "room"
        private const val RETRY_INTERVAL_MS = 2_500L
        private const val EDGE_DIM_DELAY_MS = 2_500L
        private const val EDGE_DRAG_SLOP_DP = 6f
    }

    private enum class Feature { NONE, SCREEN, CAMERA, MIC }

    private data class ScreenUpdate(
        val bitmap: Bitmap,
        val deviceWidth: Int,
        val deviceHeight: Int
    )

    private lateinit var sessionRoot: View
    private lateinit var mainContent: View
    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var screenView: RemoteScreenView
    private lateinit var cameraView: ImageView
    private lateinit var btnScreen: MaterialButton
    private lateinit var btnFullscreen: MaterialButton
    private lateinit var btnSystemAudio: MaterialButton
    private lateinit var btnMic: MaterialButton
    private lateinit var btnDisconnect: MaterialButton
    private lateinit var etText: EditText
    private lateinit var advancedControls: View
    private lateinit var btnMoreControls: MaterialButton

    private lateinit var overlayContainer: View
    private lateinit var screenFullView: RemoteScreenView
    private lateinit var cameraFullView: ImageView
    private lateinit var micWaveView: MicWaveView
    private lateinit var cameraOverlayControls: View
    private lateinit var hudPanel: MaterialCardView
    private lateinit var hudDismissLayer: View
    private lateinit var hudEdgeTab: MaterialCardView
    private lateinit var textInputBar: View
    private lateinit var etHudText: EditText
    private lateinit var tvHudTitle: TextView
    private lateinit var tvHudAudioPill: TextView
    private lateinit var tvHudTelemetry: TextView
    private lateinit var hudStatusDot: TextView
    private lateinit var btnHudMute: MaterialButton
    private lateinit var btnHudDisplay: MaterialButton
    private lateinit var btnHudStats: MaterialButton
    private lateinit var btnHudTerminal: MaterialButton
    private lateinit var btnHudMore: MaterialButton
    private lateinit var hudMorePanel: View
    private lateinit var tvStatsOverlay: TextView
    private lateinit var terminalPanel: View
    private lateinit var tvTerminalOutput: TextView
    private lateinit var terminalScroll: ScrollView
    private lateinit var etTerminalInput: EditText

    private lateinit var client: HostClient
    private val micAudio = AudioPlayer(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_SPEECH)
    private val systemAudio = AudioPlayer(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC)

    private val mainHandler = Handler(Looper.getMainLooper())

    private var screenActive = false
    private var cameraActive = false
    private var micActive = false
    private var screenDesired = false
    private var cameraDesired = false
    private var screenFramesReceived = false
    private var cameraFramesReceived = false
    private var systemAudioEnabled = true
    private var cameraFacing = "front"
    @Volatile
    private var sessionEnded = false
    private var clipboardPullPending = false

    private var displayedFeature = Feature.NONE
    private var hudMinimized = false

    private var latestScreen: Bitmap? = null
    private var latestCamera: Bitmap? = null

    private var screenRetry: Runnable? = null
    private var cameraRetry: Runnable? = null
    private var edgeDim: Runnable? = null

    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0
    private var edgeOnRight = false
    private var edgeFraction = 0.32f
    private var edgeDownRawY = 0f
    private var edgeDownTop = 0
    private var edgeDragging = false

    private var framesInWindow = 0
    private var windowStartedAt = 0L
    private var currentFps = 0
    private var bytesInWindow = 0L
    private var currentKbps = 0
    private var rttMs = -1L
    private var statsVisible = false
    private var captureMode = "unknown"
    private var lastRemoteWidth = 0
    private var lastRemoteHeight = 0

    private var screenQuality = 60
    private var screenMaxFps = 24
    private var screenBitrateKbps = 4_000
    private var screenScalePercent = 100

    private var terminalVisible = false
    private val terminalBuffer = StringBuilder()
    private var pingRunnable: Runnable? = null

    private val screenUpdateLock = Any()
    private var pendingScreenUpdate: ScreenUpdate? = null
    private var screenUpdatePosted = false

    private var filesDialog: AlertDialog? = null
    private var filesOutput: TextView? = null
    private var filesPath: EditText? = null
    private var clipboardDialog: AlertDialog? = null
    private var hostClipboardText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_session)

        sessionRoot = findViewById(R.id.sessionRoot)
        mainContent = findViewById(R.id.mainContent)
        tvTitle = findViewById(R.id.tvTitle)
        tvStatus = findViewById(R.id.tvStatus)
        screenView = findViewById(R.id.screenView)
        cameraView = findViewById(R.id.cameraView)
        btnScreen = findViewById(R.id.btnScreen)
        btnFullscreen = findViewById(R.id.btnFullscreen)
        btnSystemAudio = findViewById(R.id.btnSystemAudio)
        btnMic = findViewById(R.id.btnMic)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        etText = findViewById(R.id.etText)
        advancedControls = findViewById(R.id.advancedControls)
        btnMoreControls = findViewById(R.id.btnMoreControls)

        overlayContainer = findViewById(R.id.overlayContainer)
        screenFullView = findViewById(R.id.screenFullView)
        cameraFullView = findViewById(R.id.cameraFullView)
        micWaveView = findViewById(R.id.micWaveView)
        cameraOverlayControls = findViewById(R.id.cameraOverlayControls)
        hudPanel = findViewById(R.id.hudPanel)
        hudDismissLayer = findViewById(R.id.hudDismissLayer)
        hudEdgeTab = findViewById(R.id.hudEdgeTab)
        textInputBar = findViewById(R.id.textInputBar)
        etHudText = findViewById(R.id.etHudText)
        tvHudTitle = findViewById(R.id.tvHudTitle)
        tvHudAudioPill = findViewById(R.id.tvHudAudioPill)
        tvHudTelemetry = findViewById(R.id.tvHudTelemetry)
        hudStatusDot = findViewById(R.id.hudStatusDot)
        btnHudMute = findViewById(R.id.btnHudMute)
        btnHudDisplay = findViewById(R.id.btnHudDisplay)
        btnHudStats = findViewById(R.id.btnHudStats)
        btnHudTerminal = findViewById(R.id.btnHudTerminal)
        btnHudMore = findViewById(R.id.btnHudMore)
        hudMorePanel = findViewById(R.id.hudMorePanel)
        tvStatsOverlay = findViewById(R.id.tvStatsOverlay)
        terminalPanel = findViewById(R.id.terminalPanel)
        tvTerminalOutput = findViewById(R.id.tvTerminalOutput)
        terminalScroll = findViewById(R.id.terminalScroll)
        etTerminalInput = findViewById(R.id.etTerminalInput)

        applyInsets()
        bindSessionControls()
        setControlsEnabled(false)

        val code = intent.getStringExtra(EXTRA_CODE)?.filterNot { it.isWhitespace() }?.uppercase().orEmpty()
        if (code.isEmpty()) {
            toast("Missing pairing code")
            finish()
            return
        }

        val identity = Identity.loadOrCreate(this)
        val pairingStore = PairingStore(this, Role.HOST)
        val params = HostClient.Params(
            relay = intent.getBooleanExtra(EXTRA_RELAY, false),
            host = intent.getStringExtra(EXTRA_HOST).orEmpty(),
            port = intent.getIntExtra(EXTRA_PORT, 45871),
            relayHost = intent.getStringExtra(EXTRA_RELAY_HOST).orEmpty(),
            relayPort = intent.getIntExtra(EXTRA_RELAY_PORT, 45870),
            room = intent.getStringExtra(EXTRA_ROOM).orEmpty(),
            code = code
        )

        client = HostClient(this, params, identity, pairingStore, listener)

        val touchListener = object : RemoteScreenView.Listener {
            override fun onTap(x: Int, y: Int) = client.tap(x, y)
            override fun onSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) =
                client.swipe(x1, y1, x2, y2, durationMs)
        }
        screenView.listener = touchListener
        screenFullView.listener = touchListener

        onBackPressedDispatcher.addCallback(this) {
            when {
                overlayContainer.visibility != View.VISIBLE -> disconnectAndFinish()
                hudPanel.visibility == View.VISIBLE -> minimizeHud()
                else -> exitFullscreen()
            }
        }

        updateToggleLabels()
        updateAudioUi()
        updateHud()
        client.connect()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(sessionRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            insetTop = max(bars.top, cutout.top)
            insetBottom = max(max(bars.bottom, cutout.bottom), ime.bottom)
            insetLeft = max(bars.left, cutout.left)
            insetRight = max(bars.right, cutout.right)

            mainContent.setPadding(0, insetTop, 0, insetBottom)
            (hudPanel.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = dp(10) + insetTop
            }
            (textInputBar.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = dp(10) + insetBottom
            }
            (cameraOverlayControls.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = dp(10) + insetBottom
            }
            snapEdgeTab(animated = false)
            insets
        }
    }

    private fun bindSessionControls() {
        findViewById<MaterialButton>(R.id.btnSessionBack).setOnClickListener {
            if (overlayContainer.visibility == View.VISIBLE) exitFullscreen() else disconnectAndFinish()
        }
        btnDisconnect.setOnClickListener {
            if (sessionEnded) recreate() else disconnectAndFinish()
        }

        btnScreen.setOnClickListener { openFeature(Feature.SCREEN) }
        btnFullscreen.setOnClickListener { openFeature(Feature.SCREEN) }
        btnSystemAudio.setOnClickListener { toggleSystemAudio() }
        btnMic.setOnClickListener {
            if (micActive) stopMic() else beginMic()
        }
        findViewById<MaterialButton>(R.id.btnCamFront).setOnClickListener {
            cameraFacing = "front"
            openFeature(Feature.CAMERA)
        }
        findViewById<MaterialButton>(R.id.btnCamBack).setOnClickListener {
            cameraFacing = "back"
            openFeature(Feature.CAMERA)
        }
        findViewById<MaterialButton>(R.id.btnCamOff).setOnClickListener { stopCamera() }

        findViewById<MaterialButton>(R.id.btnHome).setOnClickListener { client.key(3) }
        findViewById<MaterialButton>(R.id.btnBack).setOnClickListener { client.key(4) }
        findViewById<MaterialButton>(R.id.btnRecents).setOnClickListener { client.key(187) }
        findViewById<MaterialButton>(R.id.btnPower).setOnClickListener { client.key(26) }
        findViewById<MaterialButton>(R.id.btnVolDown).setOnClickListener { client.key(25) }
        findViewById<MaterialButton>(R.id.btnVolUp).setOnClickListener { client.key(24) }
        findViewById<MaterialButton>(R.id.btnWake).setOnClickListener {
            client.wake()
            tvStatus.text = "Wake sent to device"
        }
        findViewById<MaterialButton>(R.id.btnScreenOff).setOnClickListener {
            client.setDisplayPower(false)
            tvStatus.text = "Display off requested"
        }
        findViewById<MaterialButton>(R.id.btnScreenOn).setOnClickListener {
            client.setDisplayPower(true)
            tvStatus.text = "Display on requested"
        }
        findViewById<MaterialButton>(R.id.btnKeyframe).setOnClickListener {
            requestKeyframe()
        }
        findViewById<MaterialButton>(R.id.btnCompat).setOnClickListener {
            client.forceCompatCapture()
            tvStatus.text = "Switched remote to compatibility capture"
        }
        findViewById<MaterialButton>(R.id.btnSendText).setOnClickListener { sendDashboardText() }
        findViewById<MaterialButton>(R.id.btnInfo).setOnClickListener { client.getInfo() }
        findViewById<MaterialButton>(R.id.btnApps).setOnClickListener { client.getApps() }
        findViewById<MaterialButton>(R.id.btnFiles).setOnClickListener { showFilesDialog() }
        findViewById<MaterialButton>(R.id.btnNotifications).setOnClickListener { client.getNotifications() }
        findViewById<MaterialButton>(R.id.btnClipboard).setOnClickListener { showClipboardDialog() }
        findViewById<MaterialButton>(R.id.btnSystem).setOnClickListener { showSystemDialog() }
        btnMoreControls.setOnClickListener {
            val show = advancedControls.visibility != View.VISIBLE
            advancedControls.visibility = if (show) View.VISIBLE else View.GONE
            btnMoreControls.text = if (show) "Hide" else "Show"
        }

        findViewById<MaterialButton>(R.id.btnHudMinimize).setOnClickListener { minimizeHud() }
        findViewById<MaterialButton>(R.id.btnHudExitFullscreen).setOnClickListener { exitFullscreen() }
        findViewById<MaterialButton>(R.id.btnHudStopStream).setOnClickListener { stopDisplayedFeature() }
        btnHudMute.setOnClickListener { toggleSystemAudio() }
        findViewById<MaterialButton>(R.id.btnHudMic).setOnClickListener {
            if (micActive) stopMic() else beginMic()
        }
        findViewById<MaterialButton>(R.id.btnHudVolDown).setOnClickListener { client.key(25) }
        findViewById<MaterialButton>(R.id.btnHudVolUp).setOnClickListener { client.key(24) }
        findViewById<MaterialButton>(R.id.btnHudBack).setOnClickListener { client.key(4) }
        findViewById<MaterialButton>(R.id.btnHudHome).setOnClickListener { client.key(3) }
        findViewById<MaterialButton>(R.id.btnHudRecents).setOnClickListener { client.key(187) }
        findViewById<MaterialButton>(R.id.btnHudPower).setOnClickListener { client.key(26) }
        findViewById<MaterialButton>(R.id.btnHudWake).setOnClickListener {
            client.wake()
            toast("Wake sent")
        }
        findViewById<MaterialButton>(R.id.btnHudTypeText).setOnClickListener { showTextBar() }
        findViewById<MaterialButton>(R.id.btnHudClipPush).setOnClickListener { pushClipboard() }
        findViewById<MaterialButton>(R.id.btnHudClipPull).setOnClickListener { pullClipboard() }
        findViewById<MaterialButton>(R.id.btnHudScreenshot).setOnClickListener { saveScreenshot() }
        findViewById<MaterialButton>(R.id.btnHudKeyframe).setOnClickListener { requestKeyframe() }
        findViewById<MaterialButton>(R.id.btnHudSendText).setOnClickListener { sendHudText() }
        findViewById<MaterialButton>(R.id.btnHudCloseText).setOnClickListener { hideTextBar() }
        btnHudDisplay.setOnClickListener { showDisplaySettings() }
        btnHudStats.setOnClickListener { toggleStats() }
        btnHudTerminal.setOnClickListener { openTerminal() }
        btnHudMore.setOnClickListener {
            val show = hudMorePanel.visibility != View.VISIBLE
            hudMorePanel.visibility = if (show) View.VISIBLE else View.GONE
            btnHudMore.text = if (show) "Less" else "More"
        }
        findViewById<MaterialButton>(R.id.btnTerminalClose).setOnClickListener { closeTerminal() }
        findViewById<MaterialButton>(R.id.btnTerminalSend).setOnClickListener { sendTerminalInput() }
        findViewById<MaterialButton>(R.id.btnTerminalEnter).setOnClickListener {
            client.terminalInput("\n")
        }
        findViewById<MaterialButton>(R.id.btnTerminalEsc).setOnClickListener {
            client.terminalInput("\u001b")
        }
        findViewById<MaterialButton>(R.id.btnTerminalTab).setOnClickListener {
            client.terminalInput("\t")
        }
        findViewById<MaterialButton>(R.id.btnTerminalCtrlC).setOnClickListener {
            client.terminalInput("\u0003")
            appendTerminal("^C\n")
        }
        findViewById<MaterialButton>(R.id.btnTerminalCtrlD).setOnClickListener {
            client.terminalInput("\u0004")
        }
        findViewById<MaterialButton>(R.id.btnTerminalUp).setOnClickListener {
            client.terminalInput("\u001b[A")
        }
        findViewById<MaterialButton>(R.id.btnTerminalDown).setOnClickListener {
            client.terminalInput("\u001b[B")
        }
        findViewById<MaterialButton>(R.id.btnTerminalLeft).setOnClickListener {
            client.terminalInput("\u001b[D")
        }
        findViewById<MaterialButton>(R.id.btnTerminalRight).setOnClickListener {
            client.terminalInput("\u001b[C")
        }

        findViewById<MaterialButton>(R.id.btnFullFront).setOnClickListener {
            cameraFacing = "front"
            beginCamera("front")
        }
        findViewById<MaterialButton>(R.id.btnFullBack).setOnClickListener {
            cameraFacing = "back"
            beginCamera("back")
        }
        findViewById<MaterialButton>(R.id.btnFullCamOff).setOnClickListener { stopCamera() }

        hudDismissLayer.setOnClickListener { minimizeHud() }
        hudEdgeTab.setOnClickListener { expandHud() }
        hudEdgeTab.setOnTouchListener(edgeTouchListener)
    }

    private val listener = object : HostClient.Listener {
        override fun onState(message: String) {
            runOnUiThread { tvStatus.text = message }
        }

        override fun onConnected(peer: PeerInfo) {
            runOnUiThread {
                sessionEnded = false
                setControlsEnabled(true)
                btnDisconnect.text = "Disconnect"
                tvTitle.text = peer.name
                tvStatus.text = "Secure session • ${peer.fingerprintHex.take(16)}…"
                SessionLog.log("host", "Connected to ${peer.name}")
                startPingLoop()
                client.getInfo()
                beginScreen()
            }
        }

        override fun onScreen(bitmap: Bitmap, deviceWidth: Int, deviceHeight: Int) {
            lastRemoteWidth = deviceWidth
            lastRemoteHeight = deviceHeight
            queueScreenFrame(bitmap, deviceWidth, deviceHeight)
        }

        override fun onTraffic(type: Byte, bytes: Int) {
            if (type == WireType.SCREEN || type == WireType.VIDEO) {
                bytesInWindow += bytes
            }
        }

        override fun onCamera(bitmap: Bitmap, facing: String) {
            runOnUiThread {
                latestCamera = bitmap
                cameraView.setImageBitmap(bitmap)
                cameraView.visibility = View.VISIBLE
                cameraFullView.setImageBitmap(bitmap)
                if (!cameraFramesReceived) {
                    cameraFramesReceived = true
                    cancelCameraRetry()
                }
                if (!cameraActive) {
                    cameraActive = true
                    updateToggleLabels()
                }
                tvStatus.text = "Camera: $facing"
            }
        }

        override fun onAudio(frame: AudioFrame) {
            micAudio.write(frame)
            runOnUiThread { micWaveView.pushPcm(frame.pcm) }
        }

        override fun onSystemAudio(frame: AudioFrame) {
            if (systemAudioEnabled) systemAudio.write(frame)
        }

        override fun onEvent(name: String, data: JSONObject) {
            runOnUiThread { handleEvent(name, data) }
        }

        override fun onError(message: String) {
            runOnUiThread {
                tvStatus.text = message
                toast(message)
            }
        }

        override fun onClosed(reason: String) {
            runOnUiThread {
                sessionEnded = true
                stopPingLoop()
                closeTerminal()
                resetRemoteState()
                setControlsEnabled(false)
                btnDisconnect.text = "Reconnect"
                tvStatus.text = "Disconnected: $reason"
                SessionLog.log("host", "Disconnected: $reason")
            }
        }
    }

    private fun queueScreenFrame(bitmap: Bitmap, deviceWidth: Int, deviceHeight: Int) {
        if (sessionEnded) return
        synchronized(screenUpdateLock) {
            pendingScreenUpdate = ScreenUpdate(bitmap, deviceWidth, deviceHeight)
            if (screenUpdatePosted) return
            screenUpdatePosted = true
        }
        mainHandler.post { deliverScreenFrame() }
    }

    private fun deliverScreenFrame() {
        val update: ScreenUpdate?
        synchronized(screenUpdateLock) {
            update = pendingScreenUpdate
            pendingScreenUpdate = null
            screenUpdatePosted = false
        }
        val frame = update ?: return
        if (sessionEnded) return
        latestScreen = frame.bitmap
        screenView.setFrame(frame.bitmap, frame.deviceWidth, frame.deviceHeight)
        screenFullView.setFrame(frame.bitmap, frame.deviceWidth, frame.deviceHeight)
        trackFrameRate()
        if (!screenFramesReceived) {
            screenFramesReceived = true
            cancelScreenRetry()
        }
        if (!screenActive) {
            screenActive = true
            updateToggleLabels()
        }
    }

    private fun openFeature(feature: Feature) {
        if (feature == Feature.NONE) return
        if (sessionEnded) {
            toast("Session is disconnected. Tap Reconnect.")
            return
        }
        displayedFeature = feature
        hudMinimized = false
        expandHud()
        overlayContainer.visibility = View.VISIBLE
        screenFullView.visibility = if (feature == Feature.SCREEN) View.VISIBLE else View.GONE
        cameraFullView.visibility = if (feature == Feature.CAMERA) View.VISIBLE else View.GONE
        micWaveView.visibility = if (feature == Feature.MIC) View.VISIBLE else View.GONE
        cameraOverlayControls.visibility =
            if (feature == Feature.CAMERA && hudPanel.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        enterImmersive(true)
        updateHud()
        updateToggleLabels()

        when (feature) {
            Feature.SCREEN -> {
                if (!screenActive) {
                    beginScreen()
                } else {
                    client.startScreen(screenQuality, screenMaxFps, screenBitrateKbps, screenScalePercent)
                    scheduleScreenRetry()
                }
            }
            Feature.CAMERA -> {
                if (!cameraActive) beginCamera(cameraFacing) else {
                    cameraActive = true
                    updateToggleLabels()
                }
            }
            Feature.MIC -> {
                if (!micActive) beginMic()
            }
            Feature.NONE -> Unit
        }
    }

    private fun expandHud() {
        if (displayedFeature == Feature.NONE) return
        hudMinimized = false
        hudPanel.visibility = View.VISIBLE
        hudDismissLayer.visibility = View.VISIBLE
        hudEdgeTab.visibility = View.GONE
        cameraOverlayControls.visibility = View.GONE
        if (textInputBar.visibility == View.VISIBLE) hideTextBar()
        textInputBar.visibility = View.GONE
        cancelEdgeDim()
        collapseHudMore()
        updateHud()
    }

    private fun minimizeHud() {
        if (overlayContainer.visibility != View.VISIBLE) return
        hudMinimized = true
        hudPanel.visibility = View.GONE
        hudDismissLayer.visibility = View.GONE
        cameraOverlayControls.visibility =
            if (displayedFeature == Feature.CAMERA) View.VISIBLE else View.GONE
        if (textInputBar.visibility == View.VISIBLE) hideTextBar()
        textInputBar.visibility = View.GONE
        hudEdgeTab.visibility = View.VISIBLE
        collapseHudMore()
        snapEdgeTab(animated = true)
        wakeEdgeTab()
        scheduleEdgeDim()
    }

    private fun exitFullscreen() {
        overlayContainer.visibility = View.GONE
        hudPanel.visibility = View.GONE
        hudDismissLayer.visibility = View.GONE
        hudEdgeTab.visibility = View.GONE
        cameraOverlayControls.visibility = View.GONE
        if (textInputBar.visibility == View.VISIBLE) hideTextBar()
        textInputBar.visibility = View.GONE
        displayedFeature = Feature.NONE
        hudMinimized = false
        collapseHudMore()
        cancelEdgeDim()
        enterImmersive(false)
        updateToggleLabels()
    }

    private fun collapseHudMore() {
        if (::hudMorePanel.isInitialized) hudMorePanel.visibility = View.GONE
        if (::btnHudMore.isInitialized) btnHudMore.text = "More"
    }

    private fun updateHud() {
        tvHudTitle.text = when (displayedFeature) {
            Feature.SCREEN -> "Remote Screen"
            Feature.CAMERA -> "Remote Camera"
            Feature.MIC -> "Remote Microphone"
            Feature.NONE -> "Remote"
        }
        tvHudTelemetry.text = if (currentFps > 0) "$currentFps fps" else "-- fps"
        hudStatusDot.setTextColor(getColor(if (sessionEnded) R.color.vd_danger else R.color.vd_success))
        updateAudioUi()
    }

    private fun updateAudioUi() {
        if (!::tvHudAudioPill.isInitialized) return
        tvHudAudioPill.text = if (systemAudioEnabled) "Audio" else "Muted"
        tvHudAudioPill.setTextColor(
            getColor(if (systemAudioEnabled) R.color.vd_success else R.color.vd_warning)
        )
        btnHudMute.text = if (systemAudioEnabled) "Mute" else "Unmute"
        btnSystemAudio.text = if (systemAudioEnabled) "Audio ●" else "Audio"
        btnSystemAudio.setTextColor(
            getColor(if (systemAudioEnabled) R.color.vd_primary else R.color.vd_text_secondary)
        )
    }

    private fun beginScreen() {
        screenDesired = true
        screenFramesReceived = false
        screenActive = true
        systemAudioEnabled = true
        updateAudioUi()
        updateToggleLabels()
        client.startScreen(screenQuality, screenMaxFps, screenBitrateKbps, screenScalePercent)
        scheduleScreenRetry()
    }

    private fun beginMic() {
        if (micActive) return
        micActive = true
        client.startMic()
        updateToggleLabels()
    }

    private fun beginCamera(facing: String) {
        cameraFacing = facing
        cameraDesired = true
        cameraFramesReceived = false
        cameraActive = true
        client.startCamera(facing)
        scheduleCameraRetry()
        updateToggleLabels()
    }

    private fun stopScreen() {
        screenDesired = false
        screenActive = false
        screenFramesReceived = false
        cancelScreenRetry()
        systemAudioEnabled = false
        systemAudio.stop()
        client.stopScreen()
        if (displayedFeature == Feature.SCREEN) exitFullscreen()
        updateAudioUi()
        updateToggleLabels()
        tvStatus.text = "Screen stopped"
    }

    private fun stopCamera() {
        cameraDesired = false
        cameraActive = false
        cameraFramesReceived = false
        cancelCameraRetry()
        client.stopCamera()
        cameraView.visibility = View.GONE
        cameraView.setImageBitmap(null)
        cameraFullView.setImageBitmap(null)
        if (displayedFeature == Feature.CAMERA) exitFullscreen()
        updateToggleLabels()
        tvStatus.text = "Camera stopped"
    }

    private fun stopMic() {
        micActive = false
        client.stopMic()
        micAudio.stop()
        micWaveView.reset()
        if (displayedFeature == Feature.MIC) exitFullscreen()
        updateToggleLabels()
        tvStatus.text = "Microphone stopped"
    }

    private fun stopDisplayedFeature() {
        when (displayedFeature) {
            Feature.SCREEN -> stopScreen()
            Feature.CAMERA -> stopCamera()
            Feature.MIC -> stopMic()
            Feature.NONE -> Unit
        }
    }

    private fun toggleSystemAudio() {
        systemAudioEnabled = !systemAudioEnabled
        client.setSystemAudio(systemAudioEnabled)
        if (!systemAudioEnabled) systemAudio.stop()
        updateAudioUi()
        toast(if (systemAudioEnabled) "System audio unmuted" else "System audio muted")
    }

    private fun scheduleScreenRetry() {
        cancelScreenRetry()
        val runnable = object : Runnable {
            private var attempts = 0
            override fun run() {
                if (!screenDesired || screenFramesReceived || !client.isConnected) return
                if (attempts++ >= 15) return
                client.startScreen(screenQuality, screenMaxFps, screenBitrateKbps, screenScalePercent)
                mainHandler.postDelayed(this, RETRY_INTERVAL_MS)
            }
        }
        screenRetry = runnable
        mainHandler.postDelayed(runnable, RETRY_INTERVAL_MS)
    }

    private fun scheduleCameraRetry() {
        cancelCameraRetry()
        val runnable = object : Runnable {
            private var attempts = 0
            override fun run() {
                if (!cameraDesired || cameraFramesReceived || !client.isConnected) return
                if (attempts++ >= 10) return
                client.startCamera(cameraFacing)
                mainHandler.postDelayed(this, RETRY_INTERVAL_MS)
            }
        }
        cameraRetry = runnable
        mainHandler.postDelayed(runnable, RETRY_INTERVAL_MS)
    }

    private fun cancelScreenRetry() {
        screenRetry?.let { mainHandler.removeCallbacks(it) }
        screenRetry = null
    }

    private fun cancelCameraRetry() {
        cameraRetry?.let { mainHandler.removeCallbacks(it) }
        cameraRetry = null
    }

    private fun updateToggleLabels() {
        btnScreen.text = if (screenActive) "Screen ●" else "Screen"
        btnMic.text = if (micActive) "Mic ●" else "Mic"
        btnFullscreen.text = if (screenActive) "Fullscreen" else "Start Screen"
    }

    private fun setControlsEnabled(enabled: Boolean) {
        val ids = intArrayOf(
            R.id.btnScreen, R.id.btnFullscreen, R.id.btnSystemAudio, R.id.btnMic,
            R.id.btnCamFront, R.id.btnCamBack, R.id.btnCamOff,
            R.id.btnHome, R.id.btnBack, R.id.btnRecents, R.id.btnPower, R.id.btnWake,
            R.id.btnKeyframe, R.id.btnCompat, R.id.btnScreenOff, R.id.btnScreenOn,
            R.id.btnVolDown, R.id.btnVolUp, R.id.btnSendText,
            R.id.btnInfo, R.id.btnApps, R.id.btnFiles, R.id.btnNotifications,
            R.id.btnClipboard, R.id.btnSystem,
            R.id.btnHudMute, R.id.btnHudMic, R.id.btnHudVolDown, R.id.btnHudVolUp,
            R.id.btnHudBack, R.id.btnHudHome, R.id.btnHudRecents, R.id.btnHudPower,
            R.id.btnHudWake, R.id.btnHudTypeText, R.id.btnHudClipPush,
            R.id.btnHudClipPull, R.id.btnHudScreenshot, R.id.btnHudKeyframe,
            R.id.btnHudStopStream
        )
        ids.forEach { id -> findViewById<View>(id).isEnabled = enabled }
        etText.isEnabled = enabled
    }

    private fun trackFrameRate() {
        val now = System.currentTimeMillis()
        if (windowStartedAt == 0L) windowStartedAt = now
        framesInWindow++
        val elapsed = now - windowStartedAt
        if (elapsed >= 1_000L) {
            currentFps = (framesInWindow * 1000L / elapsed).toInt()
            currentKbps = (bytesInWindow * 8L / elapsed).toInt()
            framesInWindow = 0
            bytesInWindow = 0L
            windowStartedAt = now
            tvHudTelemetry.text = if (currentKbps > 0) {
                "$currentFps fps · ${currentKbps / 1000.0} Mbps"
            } else {
                "$currentFps fps"
            }
            updateStatsOverlay()
        }
    }

    private val edgeTouchListener = View.OnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                edgeDownRawY = event.rawY
                edgeDownTop = (view.layoutParams as FrameLayout.LayoutParams).topMargin
                edgeDragging = false
                cancelEdgeDim()
                wakeEdgeTab()
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val delta = event.rawY - edgeDownRawY
                if (abs(delta) > dp(EDGE_DRAG_SLOP_DP.toInt())) edgeDragging = true
                val params = view.layoutParams as FrameLayout.LayoutParams
                params.topMargin = clampEdgeTop((edgeDownTop + delta).toInt())
                view.layoutParams = params
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                edgeOnRight = event.rawX > sessionRoot.width / 2f
                val params = view.layoutParams as FrameLayout.LayoutParams
                params.gravity = android.view.Gravity.TOP or
                    (if (edgeOnRight) android.view.Gravity.END else android.view.Gravity.START)
                view.layoutParams = params
                saveEdgeFraction()
                if (!edgeDragging) view.performClick() else snapEdgeTab(animated = true)
                scheduleEdgeDim()
                true
            }
            else -> false
        }
    }

    private fun clampEdgeTop(value: Int): Int {
        val tabHeight = dp(48)
        val min = insetTop
        val max = max(min, sessionRoot.height - insetBottom - tabHeight)
        return value.coerceIn(min, max)
    }

    private fun snapEdgeTab(animated: Boolean) {
        if (!::hudEdgeTab.isInitialized || sessionRoot.height == 0) return
        val params = hudEdgeTab.layoutParams as FrameLayout.LayoutParams
        val start = params.topMargin
        params.gravity = android.view.Gravity.TOP or
            (if (edgeOnRight) android.view.Gravity.END else android.view.Gravity.START)
        params.marginStart = if (edgeOnRight) 0 else insetLeft
        params.marginEnd = if (edgeOnRight) insetRight else 0
        val available = max(0, sessionRoot.height - insetTop - insetBottom - dp(48))
        val target = insetTop + (available * edgeFraction).toInt()
        params.topMargin = clampEdgeTop(target)
        hudEdgeTab.layoutParams = params
        if (animated) {
            hudEdgeTab.translationY = (start - params.topMargin).toFloat()
            hudEdgeTab.animate().translationY(0f).setDuration(180L).start()
        } else {
            hudEdgeTab.translationY = 0f
        }
    }

    private fun saveEdgeFraction() {
        val params = hudEdgeTab.layoutParams as FrameLayout.LayoutParams
        val available = max(1, sessionRoot.height - insetTop - insetBottom - dp(48))
        edgeFraction = ((params.topMargin - insetTop).toFloat() / available).coerceIn(0f, 1f)
    }

    private fun wakeEdgeTab() {
        hudEdgeTab.alpha = 0.9f
    }

    private fun scheduleEdgeDim() {
        cancelEdgeDim()
        if (hudEdgeTab.visibility != View.VISIBLE) return
        val runnable = Runnable { hudEdgeTab.animate().alpha(0.4f).setDuration(220L).start() }
        edgeDim = runnable
        mainHandler.postDelayed(runnable, EDGE_DIM_DELAY_MS)
    }

    private fun cancelEdgeDim() {
        edgeDim?.let { mainHandler.removeCallbacks(it) }
        edgeDim = null
    }

    private fun showTextBar() {
        if (displayedFeature == Feature.NONE) return
        textInputBar.visibility = View.VISIBLE
        etHudText.requestFocus()
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(etHudText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideTextBar() {
        textInputBar.visibility = View.GONE
        etHudText.text?.clear()
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(etHudText.windowToken, 0)
    }

    private fun sendHudText() {
        val value = etHudText.text.toString()
        if (value.isNotEmpty()) {
            client.text(value)
            etHudText.setText("")
        }
    }

    private fun sendDashboardText() {
        val value = etText.text.toString()
        if (value.isNotEmpty()) {
            client.text(value)
            etText.setText("")
        }
    }

    private fun pushClipboard() {
        val manager = getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else {
            ""
        }
        if (text.isEmpty()) {
            toast("Local clipboard is empty")
            return
        }
        client.setClipboard(text)
        toast("Clipboard pushed to remote")
    }

    private fun pullClipboard() {
        clipboardPullPending = true
        client.getClipboard()
        toast("Requested remote clipboard")
    }

    private fun requestKeyframe() {
        client.requestKeyframe()
        tvStatus.text = "Requested a fresh keyframe"
        toast("Keyframe requested")
    }

    private fun showDisplaySettings() {
        if (!client.isConnected) {
            toast("Connect to a device first")
            return
        }
        val pad = dp(16)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val qualityLabel = TextView(this).apply {
            text = "Image quality · $screenQuality"
            setTextColor(getColor(R.color.vd_text_primary))
        }
        val qualityBar = SeekBar(this).apply {
            max = 75
            progress = screenQuality - 20
        }
        val fpsLabel = TextView(this).apply {
            text = "Frame rate · $screenMaxFps fps"
            setTextColor(getColor(R.color.vd_text_primary))
        }
        val fpsBar = SeekBar(this).apply {
            max = 29
            progress = screenMaxFps - 1
        }
        val bitrateLabel = TextView(this).apply {
            text = "Bitrate · ${screenBitrateKbps / 1000.0} Mbps"
            setTextColor(getColor(R.color.vd_text_primary))
        }
        val bitrateBar = SeekBar(this).apply {
            max = 117
            progress = (screenBitrateKbps - 300) / 100
        }
        val scaleLabel = TextView(this).apply {
            text = "Capture scale · $screenScalePercent%"
            setTextColor(getColor(R.color.vd_text_primary))
        }
        val scaleBar = SeekBar(this).apply {
            max = 75
            progress = screenScalePercent - 25
        }

        qualityBar.setOnSeekBarChangeListener(simpleSeekListener {
            screenQuality = it + 20
            qualityLabel.text = "Image quality · $screenQuality"
        })
        fpsBar.setOnSeekBarChangeListener(simpleSeekListener {
            screenMaxFps = it + 1
            fpsLabel.text = "Frame rate · $screenMaxFps fps"
        })
        bitrateBar.setOnSeekBarChangeListener(simpleSeekListener {
            screenBitrateKbps = 300 + it * 100
            bitrateLabel.text = "Bitrate · ${screenBitrateKbps / 1000.0} Mbps"
        })
        scaleBar.setOnSeekBarChangeListener(simpleSeekListener {
            screenScalePercent = it + 25
            scaleLabel.text = "Capture scale · $screenScalePercent%"
        })

        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun preset(label: String, quality: Int, fps: Int, bitrate: Int, scale: Int) {
            val button = Button(this).apply {
                text = label
                setOnClickListener {
                    screenQuality = quality
                    screenMaxFps = fps
                    screenBitrateKbps = bitrate
                    screenScalePercent = scale
                    qualityBar.progress = quality - 20
                    fpsBar.progress = fps - 1
                    bitrateBar.progress = ((bitrate - 300) / 100).coerceIn(0, 117)
                    scaleBar.progress = scale - 25
                    qualityLabel.text = "Image quality · $quality"
                    fpsLabel.text = "Frame rate · $fps fps"
                    bitrateLabel.text = "Bitrate · ${bitrate / 1000.0} Mbps"
                    scaleLabel.text = "Capture scale · $scale%"
                }
            }
            presets.addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        preset("Smooth", 35, 30, 1_500, 75)
        preset("Balanced", 60, 24, 4_000, 100)
        preset("Quality", 85, 20, 8_000, 100)

        val note = TextView(this).apply {
            text = "Bitrate and frame rate apply to the H.264 root capture path. " +
                "JPEG fallback uses quality and scale."
            setTextColor(getColor(R.color.vd_text_secondary))
            textSize = 11f
            setPadding(0, dp(8), 0, 0)
        }

        layout.addView(presets)
        layout.addView(qualityLabel)
        layout.addView(qualityBar)
        layout.addView(fpsLabel)
        layout.addView(fpsBar)
        layout.addView(bitrateLabel)
        layout.addView(bitrateBar)
        layout.addView(scaleLabel)
        layout.addView(scaleBar)
        layout.addView(note)

        AlertDialog.Builder(this)
            .setTitle("Stream settings")
            .setView(layout)
            .setPositiveButton("Apply") { _, _ -> applyScreenConfig() }
            .setNeutralButton("Keyframe") { _, _ -> requestKeyframe() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun simpleSeekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    }

    private fun applyScreenConfig() {
        if (screenActive && client.isConnected) {
            client.configureScreen(
                screenQuality,
                screenMaxFps,
                screenBitrateKbps,
                screenScalePercent
            )
            tvStatus.text =
                "Applying ${screenMaxFps} fps · ${screenBitrateKbps / 1000.0} Mbps · scale $screenScalePercent%"
            toast("Stream settings sent")
        } else {
            toast("Settings saved; they apply when screen sharing starts")
        }
        updateStatsOverlay()
    }

    private fun toggleStats() {
        statsVisible = !statsVisible
        tvStatsOverlay.visibility = if (statsVisible) View.VISIBLE else View.GONE
        btnHudStats.text = if (statsVisible) "Stats ●" else "Stats"
        updateStatsOverlay()
    }

    private fun updateStatsOverlay() {
        if (!::tvStatsOverlay.isInitialized || !statsVisible) return
        val resolution = if (lastRemoteWidth > 0 && lastRemoteHeight > 0) {
            "${lastRemoteWidth}×${lastRemoteHeight}"
        } else {
            "--"
        }
        tvStatsOverlay.text = buildString {
            append("FPS   ").append(if (currentFps > 0) currentFps else "--").append('\n')
            append("DATA  ").append(if (currentKbps > 0) "${currentKbps / 1000.0} Mbps" else "--").append('\n')
            append("RTT   ").append(if (rttMs >= 0) "$rttMs ms" else "--").append('\n')
            append("CAP   ").append(captureMode).append('\n')
            append("MODE  ").append("${screenMaxFps}fps · ${screenBitrateKbps / 1000.0} Mbps · ${screenScalePercent}%")
            append('\n')
            append("SIZE  ").append(resolution)
        }
    }

    private fun startPingLoop() {
        stopPingLoop()
        val runnable = object : Runnable {
            override fun run() {
                if (!client.isConnected) return
                client.ping()
                mainHandler.postDelayed(this, 3_000L)
            }
        }
        pingRunnable = runnable
        mainHandler.postDelayed(runnable, 1_500L)
    }

    private fun stopPingLoop() {
        pingRunnable?.let { mainHandler.removeCallbacks(it) }
        pingRunnable = null
    }

    private fun openTerminal() {
        if (!client.isConnected) {
            toast("Connect to a device first")
            return
        }
        if (terminalVisible) return
        terminalVisible = true
        terminalBuffer.setLength(0)
        terminalBuffer.append("Opening remote terminal…\n")
        tvTerminalOutput.text = terminalBuffer.toString()
        terminalPanel.visibility = View.VISIBLE
        findViewById<TextView>(R.id.tvTerminalMode).text = "Connecting…"
        hudPanel.visibility = View.GONE
        hudDismissLayer.visibility = View.GONE
        etTerminalInput.requestFocus()
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(etTerminalInput, InputMethodManager.SHOW_IMPLICIT)
        client.terminalOpen(120, 40)
    }

    private fun closeTerminal() {
        if (!terminalVisible) return
        terminalVisible = false
        terminalPanel.visibility = View.GONE
        etTerminalInput.text?.clear()
        client.terminalClose()
        if (overlayContainer.visibility == View.VISIBLE) expandHud()
    }

    private fun sendTerminalInput() {
        val value = etTerminalInput.text.toString()
        if (value.isEmpty()) return
        client.terminalInput("$value\n")
        appendTerminal("veradesk:${'$'} $value\n")
        etTerminalInput.setText("")
    }

    private fun handleTerminalEvent(data: JSONObject) {
        when (data.optString("type")) {
            "started" -> {
                val shell = data.optString("shell", "app")
                findViewById<TextView>(R.id.tvTerminalMode).text =
                    if (shell == "root") "Root shell" else "App shell"
                appendTerminal("Connected to $shell shell.\n")
            }
            "data" -> {
                val encoded = data.optString("data")
                if (encoded.isNotEmpty()) {
                    runCatching { Base64.getDecoder().decode(encoded) }
                        .getOrNull()
                        ?.let { appendTerminal(String(it, Charsets.UTF_8)) }
                }
            }
            "exit" -> appendTerminal("\n[terminal exited: ${data.optInt("code", -1)}]\n")
            "error" -> appendTerminal("\n[terminal error] ${data.optString("message")}\n")
        }
    }

    private fun appendTerminal(text: String) {
        if (!terminalVisible) return
        terminalBuffer.append(text)
        if (terminalBuffer.length > 120_000) {
            terminalBuffer.delete(0, terminalBuffer.length - 120_000)
        }
        tvTerminalOutput.text = terminalBuffer.toString()
        terminalScroll.post { terminalScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun saveScreenshot() {
        val bitmap = latestScreen ?: latestCamera
        if (bitmap == null) {
            toast("No remote frame available yet")
            return
        }
        val name = "Veradesk-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Veradesk")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        runCatching {
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create media entry")
            contentResolver.openOutputStream(uri)?.use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            } ?: error("Could not open media output")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            toast("Screenshot saved to Pictures/Veradesk")
        }.onFailure { toast("Screenshot failed: ${it.message}") }
    }

    private fun enterImmersive(enter: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (enter) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onUserLeaveHint() {
        if (overlayContainer.visibility == View.VISIBLE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (displayedFeature == Feature.SCREEN || displayedFeature == Feature.CAMERA)
        ) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            runCatching { enterPictureInPictureMode(params) }
        }
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            hudPanel.visibility = View.GONE
            hudDismissLayer.visibility = View.GONE
            hudEdgeTab.visibility = View.GONE
            cameraOverlayControls.visibility = View.GONE
            textInputBar.visibility = View.GONE
        } else if (overlayContainer.visibility == View.VISIBLE) {
            if (hudMinimized) {
                hudEdgeTab.visibility = View.VISIBLE
                scheduleEdgeDim()
            } else {
                hudPanel.visibility = View.VISIBLE
                hudDismissLayer.visibility = View.VISIBLE
            }
        }
    }

    private fun handleEvent(name: String, data: JSONObject) {
        when (name) {
            "status" -> {
                val message = data.optString("message")
                if (message.isNotEmpty()) tvStatus.text = message
            }
            "projection" -> {
                if (data.optBoolean("ready") && screenDesired && !screenFramesReceived) {
                    client.startScreen(screenQuality, screenMaxFps, screenBitrateKbps, screenScalePercent)
                }
            }
            "info" -> showInfo(data)
            "apps" -> showApps(data)
            "file_list" -> renderFileList(data)
            "file_data" -> saveFile(data)
            "notifications" -> showNotifications(data)
            "clipboard" -> showClipboardResult(data)
            "capture_mode" -> {
                val mode = data.optString("mode")
                if (mode.isNotEmpty()) {
                    captureMode = mode
                    tvStatus.text = "Capture: $mode"
                    updateStatsOverlay()
                }
            }
            "display_power" -> {
                tvStatus.text = if (data.optBoolean("on")) "Display on" else "Display off"
            }
            "display_resize" -> {
                val width = data.optInt("width")
                val height = data.optInt("height")
                if (width > 0 && height > 0) {
                    lastRemoteWidth = width
                    lastRemoteHeight = height
                    tvStatus.text = "Remote display ${width}×$height"
                    updateStatsOverlay()
                }
            }
            "pong" -> {
                val rtt = data.optLong("rtt", -1L)
                if (rtt >= 0) rttMs = rtt
                updateStatsOverlay()
            }
            Ev.TERMINAL -> handleTerminalEvent(data)
        }
    }

    private fun resetRemoteState() {
        screenDesired = false
        cameraDesired = false
        screenActive = false
        cameraActive = false
        micActive = false
        screenFramesReceived = false
        cameraFramesReceived = false
        cancelScreenRetry()
        cancelCameraRetry()
        cancelEdgeDim()
        micAudio.stop()
        systemAudio.stop()
        systemAudioEnabled = false
        if (textInputBar.visibility == View.VISIBLE) hideTextBar()
        micWaveView.reset()
        overlayContainer.visibility = View.GONE
        hudPanel.visibility = View.GONE
        hudDismissLayer.visibility = View.GONE
        hudEdgeTab.visibility = View.GONE
        textInputBar.visibility = View.GONE
        terminalPanel.visibility = View.GONE
        terminalVisible = false
        cameraOverlayControls.visibility = View.GONE
        displayedFeature = Feature.NONE
        hudMinimized = false
        cameraView.visibility = View.GONE
        cameraView.setImageBitmap(null)
        cameraFullView.setImageBitmap(null)
        latestScreen = null
        latestCamera = null
        currentFps = 0
        synchronized(screenUpdateLock) {
            pendingScreenUpdate = null
            screenUpdatePosted = false
        }
        tvHudTelemetry.text = "-- fps"
        screenView.clear()
        screenFullView.clear()
        enterImmersive(false)
        updateAudioUi()
        updateToggleLabels()
    }

    private fun showInfo(data: JSONObject) {
        AlertDialog.Builder(this)
            .setTitle("Device information")
            .setMessage(data.toString(2))
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showApps(data: JSONObject) {
        val apps = data.optJSONArray("apps") ?: JSONArray()
        val names = (0 until apps.length()).map { apps.optString(it) }.sorted()
        val message = if (names.isEmpty()) "No applications reported." else names.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("Installed applications (${names.size})")
            .setMessage(message)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showFilesDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }
        val path = EditText(this).apply {
            hint = "Remote path"
            setText("/sdcard")
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
        }
        filesPath = path
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val listButton = Button(this).apply { text = "List" }
        val downloadButton = Button(this).apply { text = "Download" }
        row.addView(listButton)
        row.addView(downloadButton)
        val output = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, 16, 0, 0)
        }
        filesOutput = output
        layout.addView(path)
        layout.addView(row)
        layout.addView(output)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Remote files")
            .setView(layout)
            .setNegativeButton("Close", null)
            .create()
        dialog.setOnDismissListener {
            filesDialog = null
            filesOutput = null
            filesPath = null
        }
        filesDialog = dialog

        listButton.setOnClickListener {
            val target = path.text.toString().trim()
            if (target.isNotEmpty()) {
                output.text = "Loading $target…"
                client.listFiles(target)
            }
        }
        downloadButton.setOnClickListener {
            val target = path.text.toString().trim()
            if (target.isNotEmpty()) {
                output.text = "Downloading $target…"
                client.getFile(target)
            }
        }
        dialog.show()
    }

    private fun renderFileList(data: JSONObject) {
        val output = filesOutput ?: return
        val path = data.optString("path")
        val entries = data.optJSONArray("entries") ?: JSONArray()
        val builder = StringBuilder("$path\n\n")
        if (entries.length() == 0) {
            builder.append("(empty)")
        } else {
            val format = SimpleDateFormat("MM-dd HH:mm", Locale.US)
            for (index in 0 until entries.length()) {
                val entry = entries.optJSONObject(index) ?: continue
                val name = entry.optString("name")
                val size = entry.optLong("size")
                val type = entry.optString("type")
                val time = entry.optLong("time") * 1000L
                val suffix = if (type.contains("directory")) "/" else ""
                val stamp = if (time > 0) format.format(Date(time)) else ""
                builder.append("$name$suffix\n  $size bytes • $type • $stamp\n")
            }
        }
        output.text = builder.toString()
    }

    private fun saveFile(data: JSONObject) {
        val name = data.optString("name", "download.bin")
        val encoded = data.optString("base64")
        if (encoded.isEmpty()) {
            toast("Empty file")
            return
        }
        runCatching {
            val bytes = Base64.getDecoder().decode(encoded)
            val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(96).ifEmpty { "download.bin" }
            val directory = getExternalFilesDir("downloads") ?: File(filesDir, "downloads")
            if (!directory.exists()) directory.mkdirs()
            val target = File(directory, safeName)
            target.writeBytes(bytes)
            toast("Saved ${target.absolutePath} (${bytes.size} bytes)")
            filesOutput?.text = "Saved to\n${target.absolutePath}\n${bytes.size} bytes"
        }.onFailure { toast("Download failed: ${it.message}") }
    }

    private fun showNotifications(data: JSONObject) {
        val entries = data.optJSONArray("entries") ?: JSONArray()
        if (entries.length() == 0) {
            toast("No notifications captured. Notification access may be disabled.")
            return
        }
        val format = SimpleDateFormat("HH:mm:ss", Locale.US)
        val builder = StringBuilder()
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            builder.append(entry.optString("package")).append("  ")
                .append(format.format(Date(entry.optLong("time")))).append('\n')
            builder.append(entry.optString("title")).append('\n')
            builder.append(entry.optString("text")).append("\n\n")
        }
        AlertDialog.Builder(this)
            .setTitle("Recent notifications")
            .setMessage(builder.toString().trim())
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showClipboardDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }
        val input = EditText(this).apply {
            hint = "Text to place on the remote clipboard"
            maxLines = 3
        }
        layout.addView(input)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Clipboard")
            .setView(layout)
            .setPositiveButton("Set remote") { _, _ ->
                val value = input.text.toString()
                if (value.isNotEmpty()) {
                    client.setClipboard(value)
                    toast("Clipboard sent")
                }
            }
            .setNeutralButton("Read remote") { _, _ -> client.getClipboard() }
            .setNegativeButton("Close", null)
            .create()
        clipboardDialog = dialog
        dialog.show()
    }

    private fun showClipboardResult(data: JSONObject) {
        val text = data.optString("text")
        if (text.isEmpty()) {
            clipboardPullPending = false
            toast(data.optString("message", "Clipboard is unavailable on this device"))
            return
        }
        hostClipboardText = text
        if (clipboardPullPending) {
            clipboardPullPending = false
            val manager = getSystemService(ClipboardManager::class.java)
            manager.setPrimaryClip(ClipData.newPlainText("Veradesk", hostClipboardText))
            toast("Remote clipboard copied locally")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Remote clipboard")
            .setMessage(text.take(4000))
            .setPositiveButton("Copy locally") { _, _ ->
                val manager = getSystemService(ClipboardManager::class.java)
                manager.setPrimaryClip(ClipData.newPlainText("Veradesk", hostClipboardText))
                toast("Copied to host clipboard")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSystemDialog() {
        val actions = arrayOf(
            "Reboot",
            "Power off",
            "Wi-Fi on",
            "Wi-Fi off",
            "Bluetooth on",
            "Bluetooth off",
            "Volume up",
            "Volume down"
        )
        AlertDialog.Builder(this)
            .setTitle("System controls")
            .setItems(actions) { _, index ->
                when (index) {
                    0, 1 -> confirmDangerous(actions[index]) {
                        client.system(if (index == 0) "reboot" else "shutdown")
                    }
                    else -> {
                        val action = when (index) {
                            2 -> "wifi_on"
                            3 -> "wifi_off"
                            4 -> "bt_on"
                            5 -> "bt_off"
                            6 -> "volume_up"
                            else -> "volume_down"
                        }
                        client.system(action)
                        tvStatus.text = "System: $action"
                    }
                }
            }
            .show()
    }

    private fun confirmDangerous(label: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(label)
            .setMessage("This will affect the controlled device immediately.")
            .setPositiveButton("Continue") { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun disconnectAndFinish() {
        client.disconnect()
        micAudio.stop()
        systemAudio.stop()
        finish()
    }

    override fun onDestroy() {
        stopPingLoop()
        cancelScreenRetry()
        cancelCameraRetry()
        cancelEdgeDim()
        if (::client.isInitialized) client.close()
        micAudio.stop()
        systemAudio.stop()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
