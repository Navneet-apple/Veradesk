package dev.veradesk.host

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.Identity
import dev.veradesk.core.PairingStore
import dev.veradesk.core.PeerInfo
import dev.veradesk.core.Role
import dev.veradesk.core.SessionLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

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
    }

    private enum class Feature { NONE, SCREEN, CAMERA, MIC }

    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var screenView: RemoteScreenView
    private lateinit var cameraView: ImageView
    private lateinit var btnScreen: Button
    private lateinit var btnMic: Button
    private lateinit var etText: EditText

    private lateinit var overlayContainer: View
    private lateinit var screenFullView: RemoteScreenView
    private lateinit var cameraFullView: ImageView
    private lateinit var micWaveView: MicWaveView
    private lateinit var overlayTopBar: View
    private lateinit var overlayTitle: TextView
    private lateinit var btnOverlayAudio: Button
    private lateinit var btnOverlayStop: Button
    private lateinit var cameraOverlayControls: View
    private lateinit var miniCard: View
    private lateinit var miniImage: ImageView
    private lateinit var miniWave: MicWaveView
    private lateinit var miniLabel: TextView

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

    private var displayedFeature = Feature.NONE
    private var miniFeature = Feature.NONE

    private var latestScreen: Bitmap? = null
    private var latestCamera: Bitmap? = null

    private var screenRetry: Runnable? = null
    private var cameraRetry: Runnable? = null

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

        tvTitle = findViewById(R.id.tvTitle)
        tvStatus = findViewById(R.id.tvStatus)
        screenView = findViewById(R.id.screenView)
        cameraView = findViewById(R.id.cameraView)
        btnScreen = findViewById(R.id.btnScreen)
        btnMic = findViewById(R.id.btnMic)
        etText = findViewById(R.id.etText)

        overlayContainer = findViewById(R.id.overlayContainer)
        screenFullView = findViewById(R.id.screenFullView)
        cameraFullView = findViewById(R.id.cameraFullView)
        micWaveView = findViewById(R.id.micWaveView)
        overlayTopBar = findViewById(R.id.overlayTopBar)
        overlayTitle = findViewById(R.id.overlayTitle)
        btnOverlayAudio = findViewById(R.id.btnOverlayAudio)
        btnOverlayStop = findViewById(R.id.btnOverlayStop)
        cameraOverlayControls = findViewById(R.id.cameraOverlayControls)
        miniCard = findViewById(R.id.miniCard)
        miniImage = findViewById(R.id.miniImage)
        miniWave = findViewById(R.id.miniWave)
        miniLabel = findViewById(R.id.miniLabel)

        val sessionRoot = findViewById<View>(R.id.sessionRoot)
        val mainContent = findViewById<View>(R.id.mainContent)
        ViewCompat.setOnApplyWindowInsetsListener(sessionRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            mainContent.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            overlayTopBar.setPadding(
                dp(10) + bars.left,
                dp(10) + bars.top,
                dp(10) + bars.right,
                dp(10)
            )
            cameraOverlayControls.setPadding(dp(8), dp(8), dp(8), dp(8) + bars.bottom)
            insets
        }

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

        btnScreen.setOnClickListener {
            if (overlayContainer.visibility == View.VISIBLE && displayedFeature == Feature.SCREEN) {
                minimizeOverlay()
            } else {
                openFeature(Feature.SCREEN)
            }
        }
        btnMic.setOnClickListener {
            if (overlayContainer.visibility == View.VISIBLE && displayedFeature == Feature.MIC) {
                minimizeOverlay()
            } else {
                openFeature(Feature.MIC)
            }
        }
        findViewById<Button>(R.id.btnCamFront).setOnClickListener {
            cameraFacing = "front"
            openFeature(Feature.CAMERA)
        }
        findViewById<Button>(R.id.btnCamBack).setOnClickListener {
            cameraFacing = "back"
            openFeature(Feature.CAMERA)
        }
        findViewById<Button>(R.id.btnCamOff).setOnClickListener { stopCamera() }
        findViewById<Button>(R.id.btnHome).setOnClickListener { client.key(3) }
        findViewById<Button>(R.id.btnBack).setOnClickListener { client.key(4) }
        findViewById<Button>(R.id.btnRecents).setOnClickListener { client.key(187) }
        findViewById<Button>(R.id.btnPower).setOnClickListener { client.key(26) }
        findViewById<Button>(R.id.btnVolDown).setOnClickListener { client.key(25) }
        findViewById<Button>(R.id.btnVolUp).setOnClickListener { client.key(24) }
        findViewById<Button>(R.id.btnWake).setOnClickListener {
            client.wake()
            tvStatus.text = "Wake sent to device"
        }
        findViewById<Button>(R.id.btnScreenOff).setOnClickListener {
            client.setDisplayPower(false)
            tvStatus.text = "Display off requested"
        }
        findViewById<Button>(R.id.btnScreenOn).setOnClickListener {
            client.setDisplayPower(true)
            tvStatus.text = "Display on requested"
        }
        findViewById<Button>(R.id.btnKeyframe).setOnClickListener {
            client.requestKeyframe()
            tvStatus.text = "Requested a fresh keyframe"
        }
        findViewById<Button>(R.id.btnCompat).setOnClickListener {
            client.forceCompatCapture()
            tvStatus.text = "Switched remote to compatibility capture"
        }
        findViewById<Button>(R.id.btnSendText).setOnClickListener {
            val value = etText.text.toString()
            if (value.isNotEmpty()) {
                client.text(value)
                etText.setText("")
            }
        }
        findViewById<Button>(R.id.btnInfo).setOnClickListener { client.getInfo() }
        findViewById<Button>(R.id.btnApps).setOnClickListener { client.getApps() }
        findViewById<Button>(R.id.btnFiles).setOnClickListener { showFilesDialog() }
        findViewById<Button>(R.id.btnNotifications).setOnClickListener { client.getNotifications() }
        findViewById<Button>(R.id.btnClipboard).setOnClickListener { showClipboardDialog() }
        findViewById<Button>(R.id.btnSystem).setOnClickListener { showSystemDialog() }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener { disconnectAndFinish() }

        findViewById<Button>(R.id.btnMinimize).setOnClickListener { minimizeOverlay() }
        btnOverlayStop.setOnClickListener { stopDisplayedFeature() }
        btnOverlayAudio.setOnClickListener { toggleSystemAudio() }
        findViewById<Button>(R.id.btnFullFront).setOnClickListener {
            cameraFacing = "front"
            beginCamera("front")
        }
        findViewById<Button>(R.id.btnFullBack).setOnClickListener {
            cameraFacing = "back"
            beginCamera("back")
        }
        findViewById<Button>(R.id.btnFullCamOff).setOnClickListener { stopCamera() }

        findViewById<Button>(R.id.miniExpand).setOnClickListener {
            if (miniFeature != Feature.NONE) openFeature(miniFeature)
        }
        findViewById<Button>(R.id.miniClose).setOnClickListener {
            if (miniFeature != Feature.NONE) stopFeature(miniFeature)
        }

        onBackPressedDispatcher.addCallback(this) {
            when {
                overlayContainer.visibility == View.VISIBLE -> minimizeOverlay()
                miniCard.visibility == View.VISIBLE -> {
                    miniCard.visibility = View.GONE
                    miniFeature = Feature.NONE
                }
                else -> disconnectAndFinish()
            }
        }

        updateToggles()
        client.connect()
    }

    private val listener = object : HostClient.Listener {
        override fun onState(message: String) {
            runOnUiThread { tvStatus.text = message }
        }

        override fun onConnected(peer: PeerInfo) {
            runOnUiThread {
                tvTitle.text = peer.name
                tvStatus.text = "Secure session • ${peer.fingerprintHex.take(16)}…"
                SessionLog.log("host", "Connected to ${peer.name}")
                client.getInfo()
                beginScreen()
            }
        }

        override fun onScreen(bitmap: Bitmap, deviceWidth: Int, deviceHeight: Int) {
            runOnUiThread {
                latestScreen = bitmap
                screenView.setFrame(bitmap, deviceWidth, deviceHeight)
                screenFullView.setFrame(bitmap, deviceWidth, deviceHeight)
                if (miniFeature == Feature.SCREEN) {
                    miniImage.setImageBitmap(bitmap)
                    miniLabel.text = "Remote screen"
                }
                if (!screenFramesReceived) {
                    screenFramesReceived = true
                    cancelScreenRetry()
                }
                if (!screenActive) {
                    screenActive = true
                    updateToggles()
                }
            }
        }

        override fun onCamera(bitmap: Bitmap, facing: String) {
            runOnUiThread {
                latestCamera = bitmap
                cameraView.setImageBitmap(bitmap)
                cameraView.visibility = View.VISIBLE
                cameraFullView.setImageBitmap(bitmap)
                if (miniFeature == Feature.CAMERA) {
                    miniImage.setImageBitmap(bitmap)
                    miniLabel.text = "Camera ($facing)"
                }
                if (!cameraFramesReceived) {
                    cameraFramesReceived = true
                    cancelCameraRetry()
                }
                if (!cameraActive) cameraActive = true
                tvStatus.text = "Camera: $facing"
            }
        }

        override fun onAudio(frame: AudioFrame) {
            micAudio.write(frame)
            runOnUiThread {
                micWaveView.pushPcm(frame.pcm)
                if (miniFeature == Feature.MIC) miniWave.pushPcm(frame.pcm)
            }
        }

        override fun onSystemAudio(frame: AudioFrame) {
            systemAudio.write(frame)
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
                resetRemoteState()
                tvStatus.text = "Disconnected: $reason"
            }
        }
    }

    private fun openFeature(feature: Feature) {
        if (feature == Feature.NONE) return
        displayedFeature = feature
        miniFeature = Feature.NONE
        miniCard.visibility = View.GONE
        overlayContainer.visibility = View.VISIBLE
        screenFullView.visibility = if (feature == Feature.SCREEN) View.VISIBLE else View.GONE
        cameraFullView.visibility = if (feature == Feature.CAMERA) View.VISIBLE else View.GONE
        micWaveView.visibility = if (feature == Feature.MIC) View.VISIBLE else View.GONE
        cameraOverlayControls.visibility = if (feature == Feature.CAMERA) View.VISIBLE else View.GONE
        btnOverlayAudio.visibility = if (feature == Feature.SCREEN) View.VISIBLE else View.GONE
        overlayTopBar.visibility = View.VISIBLE
        overlayTitle.text = when (feature) {
            Feature.SCREEN -> "Remote screen • system audio"
            Feature.CAMERA -> "Remote camera"
            Feature.MIC -> "Remote microphone"
            Feature.NONE -> ""
        }
        btnOverlayStop.text = when (feature) {
            Feature.SCREEN -> "Stop screen"
            Feature.CAMERA -> "Stop camera"
            Feature.MIC -> "Stop mic"
            Feature.NONE -> "Stop"
        }
        enterImmersive(true)

        when (feature) {
            Feature.SCREEN -> {
                if (!screenActive) {
                    beginScreen()
                } else {
                    client.startScreen()
                    scheduleScreenRetry()
                }
            }
            Feature.CAMERA -> {
                cameraActive = true
                beginCamera(cameraFacing)
            }
            Feature.MIC -> {
                if (!micActive) {
                    micActive = true
                    client.startMic()
                    updateToggles()
                }
            }
            Feature.NONE -> Unit
        }
    }

    private fun minimizeOverlay() {
        if (overlayContainer.visibility != View.VISIBLE) return
        val feature = displayedFeature
        overlayContainer.visibility = View.GONE
        displayedFeature = Feature.NONE
        enterImmersive(false)
        if (feature != Feature.NONE) {
            miniFeature = feature
            updateMiniContent()
            miniCard.visibility = View.VISIBLE
        }
    }

    private fun updateMiniContent() {
        when (miniFeature) {
            Feature.SCREEN -> {
                miniImage.visibility = View.VISIBLE
                miniWave.visibility = View.GONE
                miniImage.setImageBitmap(latestScreen)
                miniLabel.text = if (latestScreen == null) "Connecting to screen…" else "Remote screen"
            }
            Feature.CAMERA -> {
                miniImage.visibility = View.VISIBLE
                miniWave.visibility = View.GONE
                miniImage.setImageBitmap(latestCamera)
                miniLabel.text = if (latestCamera == null) "Connecting to camera…" else "Remote camera"
            }
            Feature.MIC -> {
                miniImage.visibility = View.GONE
                miniWave.visibility = View.VISIBLE
                miniLabel.text = "Microphone live"
            }
            Feature.NONE -> Unit
        }
    }

    private fun stopDisplayedFeature() {
        val feature = if (displayedFeature != Feature.NONE) displayedFeature else miniFeature
        stopFeature(feature)
    }

    private fun stopFeature(feature: Feature) {
        when (feature) {
            Feature.SCREEN -> stopScreen()
            Feature.CAMERA -> stopCamera()
            Feature.MIC -> stopMic()
            Feature.NONE -> Unit
        }
    }

    private fun beginScreen() {
        screenDesired = true
        screenFramesReceived = false
        screenActive = true
        systemAudioEnabled = true
        btnOverlayAudio.text = "Mute audio"
        updateToggles()
        client.startScreen()
        scheduleScreenRetry()
    }

    private fun beginCamera(facing: String) {
        cameraFacing = facing
        cameraDesired = true
        cameraFramesReceived = false
        cameraActive = true
        client.startCamera(facing)
        scheduleCameraRetry()
    }

    private fun stopScreen() {
        screenDesired = false
        screenActive = false
        screenFramesReceived = false
        cancelScreenRetry()
        systemAudioEnabled = false
        systemAudio.stop()
        client.stopScreen()
        if (displayedFeature == Feature.SCREEN) {
            overlayContainer.visibility = View.GONE
            displayedFeature = Feature.NONE
            enterImmersive(false)
        }
        if (miniFeature == Feature.SCREEN) {
            miniCard.visibility = View.GONE
            miniFeature = Feature.NONE
        }
        updateToggles()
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
        if (displayedFeature == Feature.CAMERA) {
            overlayContainer.visibility = View.GONE
            displayedFeature = Feature.NONE
            enterImmersive(false)
        }
        if (miniFeature == Feature.CAMERA) {
            miniCard.visibility = View.GONE
            miniFeature = Feature.NONE
        }
        tvStatus.text = "Camera stopped"
    }

    private fun stopMic() {
        micActive = false
        client.stopMic()
        micAudio.stop()
        micWaveView.reset()
        miniWave.reset()
        if (displayedFeature == Feature.MIC) {
            overlayContainer.visibility = View.GONE
            displayedFeature = Feature.NONE
            enterImmersive(false)
        }
        if (miniFeature == Feature.MIC) {
            miniCard.visibility = View.GONE
            miniFeature = Feature.NONE
        }
        updateToggles()
        tvStatus.text = "Microphone stopped"
    }

    private fun toggleSystemAudio() {
        systemAudioEnabled = !systemAudioEnabled
        client.setSystemAudio(systemAudioEnabled)
        btnOverlayAudio.text = if (systemAudioEnabled) "Mute audio" else "Unmute audio"
        if (!systemAudioEnabled) systemAudio.stop()
    }

    private fun scheduleScreenRetry() {
        cancelScreenRetry()
        val runnable = object : Runnable {
            private var attempts = 0
            override fun run() {
                if (!screenDesired || screenFramesReceived || !client.isConnected) return
                if (attempts++ >= 15) return
                client.startScreen()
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

    private fun updateToggles() {
        btnScreen.text = if (screenActive) "Screen ●" else "Screen"
        btnMic.text = if (micActive) "Mic ●" else "Mic"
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
            overlayTopBar.visibility = View.GONE
            cameraOverlayControls.visibility = View.GONE
            miniCard.visibility = View.GONE
        } else if (overlayContainer.visibility == View.VISIBLE) {
            overlayTopBar.visibility = View.VISIBLE
            cameraOverlayControls.visibility =
                if (displayedFeature == Feature.CAMERA) View.VISIBLE else View.GONE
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
                    client.startScreen()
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
                if (mode.isNotEmpty()) tvStatus.text = "Capture: $mode"
            }
            "display_power" -> {
                tvStatus.text = if (data.optBoolean("on")) "Display on" else "Display off"
            }
            "display_resize" -> {
                val width = data.optInt("width")
                val height = data.optInt("height")
                if (width > 0 && height > 0) tvStatus.text = "Remote display ${width}×$height"
            }
            "pong" -> Unit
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
        micAudio.stop()
        systemAudio.stop()
        micWaveView.reset()
        miniWave.reset()
        overlayContainer.visibility = View.GONE
        displayedFeature = Feature.NONE
        miniCard.visibility = View.GONE
        miniFeature = Feature.NONE
        cameraView.visibility = View.GONE
        cameraView.setImageBitmap(null)
        cameraFullView.setImageBitmap(null)
        screenView.clear()
        screenFullView.clear()
        enterImmersive(false)
        updateToggles()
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
            val pad = (16 * resources.displayMetrics.density).toInt()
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
            val pad = (16 * resources.displayMetrics.density).toInt()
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
            toast(data.optString("message", "Clipboard is unavailable on this device"))
            return
        }
        hostClipboardText = text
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
        cancelScreenRetry()
        cancelCameraRetry()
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
