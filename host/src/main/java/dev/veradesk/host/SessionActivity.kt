package dev.veradesk.host

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.os.Bundle
import android.text.InputType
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
    }

    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var screenView: RemoteScreenView
    private lateinit var cameraView: ImageView
    private lateinit var btnScreen: Button
    private lateinit var btnMic: Button
    private lateinit var etText: EditText

    private lateinit var client: HostClient
    private val audio = AudioPlayer()

    private var screenActive = false
    private var micActive = false
    private var filesDialog: AlertDialog? = null
    private var filesOutput: TextView? = null
    private var filesPath: EditText? = null
    private var clipboardDialog: AlertDialog? = null
    private var hostClipboardText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_session)

        tvTitle = findViewById(R.id.tvTitle)
        tvStatus = findViewById(R.id.tvStatus)
        screenView = findViewById(R.id.screenView)
        cameraView = findViewById(R.id.cameraView)
        btnScreen = findViewById(R.id.btnScreen)
        btnMic = findViewById(R.id.btnMic)
        etText = findViewById(R.id.etText)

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

        screenView.listener = object : RemoteScreenView.Listener {
            override fun onTap(x: Int, y: Int) = client.tap(x, y)
            override fun onSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) =
                client.swipe(x1, y1, x2, y2, durationMs)
        }

        btnScreen.setOnClickListener {
            if (screenActive) {
                client.stopScreen()
                screenActive = false
            } else {
                client.startScreen()
                screenActive = true
            }
            updateToggles()
        }
        btnMic.setOnClickListener {
            if (micActive) {
                client.stopMic()
                micActive = false
            } else {
                client.startMic()
                micActive = true
            }
            updateToggles()
        }
        findViewById<Button>(R.id.btnCamFront).setOnClickListener {
            client.startCamera("front")
            tvStatus.text = "Requesting front camera…"
        }
        findViewById<Button>(R.id.btnCamBack).setOnClickListener {
            client.startCamera("back")
            tvStatus.text = "Requesting rear camera…"
        }
        findViewById<Button>(R.id.btnCamOff).setOnClickListener {
            client.stopCamera()
            cameraView.visibility = View.GONE
            tvStatus.text = "Camera stopped"
        }
        findViewById<Button>(R.id.btnHome).setOnClickListener { client.key(3) }
        findViewById<Button>(R.id.btnBack).setOnClickListener { client.key(4) }
        findViewById<Button>(R.id.btnRecents).setOnClickListener { client.key(187) }
        findViewById<Button>(R.id.btnPower).setOnClickListener { client.key(26) }
        findViewById<Button>(R.id.btnVolDown).setOnClickListener { client.key(25) }
        findViewById<Button>(R.id.btnVolUp).setOnClickListener { client.key(24) }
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
        onBackPressedDispatcher.addCallback(this) { disconnectAndFinish() }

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
                client.startScreen()
                screenActive = true
                updateToggles()
            }
        }

        override fun onScreen(bitmap: Bitmap, deviceWidth: Int, deviceHeight: Int) {
            runOnUiThread {
                if (!screenActive) {
                    screenActive = true
                    updateToggles()
                }
                screenView.setFrame(bitmap, deviceWidth, deviceHeight)
            }
        }

        override fun onCamera(bitmap: Bitmap, facing: String) {
            runOnUiThread {
                cameraView.setImageBitmap(bitmap)
                cameraView.visibility = View.VISIBLE
                tvStatus.text = "Camera: $facing"
            }
        }

        override fun onAudio(frame: AudioFrame) {
            audio.write(frame)
        }

        override fun onEvent(name: String, data: JSONObject) {
            runOnUiThread { handleEvent(name, data) }
        }

        override fun onError(message: String) {
            runOnUiThread {
                if (message.contains("Screen", ignoreCase = true) ||
                    message.contains("consent", ignoreCase = true)
                ) {
                    screenActive = false
                    updateToggles()
                }
                tvStatus.text = message
                toast(message)
            }
        }

        override fun onClosed(reason: String) {
            runOnUiThread {
                screenActive = false
                micActive = false
                audio.stop()
                cameraView.visibility = View.GONE
                screenView.clear()
                updateToggles()
                tvStatus.text = "Disconnected: $reason"
            }
        }
    }

    private fun handleEvent(name: String, data: JSONObject) {
        when (name) {
            "status" -> {
                val message = data.optString("message")
                if (message.isNotEmpty()) tvStatus.text = message
            }
            "info" -> showInfo(data)
            "apps" -> showApps(data)
            "file_list" -> renderFileList(data)
            "file_data" -> saveFile(data)
            "notifications" -> showNotifications(data)
            "clipboard" -> showClipboardResult(data)
            "pong" -> Unit
        }
    }

    private fun updateToggles() {
        btnScreen.text = if (screenActive) "Screen off" else "Screen"
        btnMic.text = if (micActive) "Mic off" else "Mic"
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
        audio.stop()
        finish()
    }

    override fun onDestroy() {
        if (::client.isInitialized) client.close()
        audio.stop()
        super.onDestroy()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
