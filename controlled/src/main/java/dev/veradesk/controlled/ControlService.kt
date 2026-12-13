package dev.veradesk.controlled

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.CameraFrame
import dev.veradesk.core.Capability
import dev.veradesk.core.CapabilityStore
import dev.veradesk.core.Cmd
import dev.veradesk.core.Ev
import dev.veradesk.core.Frames
import dev.veradesk.core.Identity
import dev.veradesk.core.Kind
import dev.veradesk.core.PairingStore
import dev.veradesk.core.Relay
import dev.veradesk.core.Role
import dev.veradesk.core.ScreenFrame
import dev.veradesk.core.SecureChannel
import dev.veradesk.core.SessionLog
import dev.veradesk.core.VideoFrame
import dev.veradesk.core.VeradeskAdvertiser
import dev.veradesk.core.WireType
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service that owns the controlled-device session, enforces
 * capability switches and dispatches allowlisted commands. Root commands are
 * constructed locally; the opt-in terminal is a separately consented process.
 */
class ControlService : Service() {

    companion object {
        const val ACTION_START = "dev.veradesk.controlled.action.START"
        const val ACTION_STOP = "dev.veradesk.controlled.action.STOP"
        const val ACTION_DISCONNECT = "dev.veradesk.controlled.action.DISCONNECT"
        const val ACTION_RELOAD = "dev.veradesk.controlled.action.RELOAD"
        const val ACTION_REFRESH_TYPES = "dev.veradesk.controlled.action.REFRESH_TYPES"
        const val ACTION_SET_PROJECTION = "dev.veradesk.controlled.action.SET_PROJECTION"
        const val ACTION_STOP_SCREEN = "dev.veradesk.controlled.action.STOP_SCREEN"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "veradesk_session"
        private const val DAEMON_WATCHDOG_INTERVAL_MS = 30_000L

        @Volatile
        var serviceRunning: Boolean = false
            private set

        @Volatile
        var projectionReady: Boolean = false

        @Volatile
        var daemonHealthy: Boolean = false

        @Volatile
        var captureMode: String = "none"

        @Volatile
        var connectedHost: String? = null

        @Volatile
        var screenStreaming: Boolean = false

        @Volatile
        var audioStreaming: Boolean = false

        @Volatile
        var cameraStreaming: Boolean = false

        @Volatile
        var micStreaming: Boolean = false

        /**
         * Screen streaming is available whenever the privileged root daemon is
         * connected, even with no MediaProjection consent token. MediaProjection
         * is only a fallback when the daemon is unavailable.
         */
        fun canStreamScreen(): Boolean = daemonHealthy || projectionReady

        fun hasScreenPermission(): Boolean = canStreamScreen()

        fun start(context: Context) {
            val intent = Intent(context, ControlService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ControlService::class.java).setAction(ACTION_STOP)
            context.startForegroundService(intent)
        }

        fun projection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ControlService::class.java)
                .setAction(ACTION_SET_PROJECTION)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_PROJECTION_DATA, data)
            context.startForegroundService(intent)
        }

        fun reload(context: Context) {
            context.startService(Intent(context, ControlService::class.java).setAction(ACTION_RELOAD))
        }

        fun disconnect(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, ControlService::class.java).setAction(ACTION_DISCONNECT)
                )
            }
        }

        fun refreshTypes(context: Context) {
            runCatching {
                context.startService(Intent(context, ControlService::class.java).setAction(ACTION_REFRESH_TYPES))
            }
        }
    }

    private lateinit var prefs: ControlledPrefs
    private lateinit var pairing: PairingStore
    private lateinit var capabilities: CapabilityStore
    private lateinit var identity: Identity
    private lateinit var rootManager: RootManager
    private lateinit var inputInjector: InputInjector
    private lateinit var clipboardBridge: ClipboardBridge
    private lateinit var fileBridge: FileBridge
    private lateinit var deviceInfo: DeviceInfoProvider
    private lateinit var advertiser: VeradeskAdvertiser

    private val running = AtomicBoolean(false)
    private val sessionActive = AtomicBoolean(false)
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "veradesk-commands")
    }

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    @Volatile
    private var relayThread: Thread? = null
    @Volatile
    private var relayGeneration = 0
    @Volatile
    private var relaySocket: Socket? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Keeps the physical panel awake for the duration of a host session. Without
     * this the controlled device can fall asleep (or reach doze) a few seconds
     * after connecting, which stops composition and makes the host stream
     * freeze or drop. Released when the session ends or the host explicitly
     * turns the remote display off.
     */
    private var screenWakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var session: Session? = null

    @Volatile
    private var screenStreamer: ScreenStreamer? = null
    @Volatile
    private var cameraStreamer: CameraStreamer? = null
    @Volatile
    private var micStreamer: MicStreamer? = null

    @Volatile
    private var systemAudioStreamer: SystemAudioStreamer? = null

    @Volatile
    private var pendingProjection: MediaProjection? = null

    @Volatile
    private var terminalSession: TerminalSession? = null

    @Volatile
    private var rootDaemon: RootDaemonClient? = null
    private val daemonStarting = AtomicInteger(0)
    @Volatile
    private var daemonRetryAfter = 0L
    private var daemonWatchdog: Thread? = null

    private var activeTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    @Volatile
    private var notificationText = "Waiting for host"

    private val failures = ArrayDeque<Long>()
    private val intentionalClose = AtomicBoolean(false)
    private var lockedUntil = 0L

    override fun onCreate() {
        super.onCreate()
        prefs = ControlledPrefs(this)
        pairing = PairingStore(this, Role.CONTROLLED)
        capabilities = CapabilityStore(this)
        identity = Identity.loadOrCreate(this)
        rootManager = RootManager(this)
        inputInjector = InputInjector(rootManager)
        clipboardBridge = ClipboardBridge(this, rootManager)
        fileBridge = FileBridge(rootManager)
        deviceInfo = DeviceInfoProvider(this, rootManager)
        advertiser = VeradeskAdvertiser(this)

        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        createNotificationChannel()
        startForegroundCompat(types)

        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Veradesk:session").apply {
            setReferenceCounted(false)
            acquire()
        }

        running.set(true)
        serviceRunning = true
        startServer()
        if (prefs.relayEnabled) startRelayLoop()
        if (RootManager.authorized) startDaemonWatchdog()
        SessionLog.log("service", "Service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SET_PROJECTION -> {
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA)
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                if (data != null && code != 0) {
                    ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    val manager = getSystemService(MediaProjectionManager::class.java)
                    val projection = runCatching { manager.getMediaProjection(code, data) }.getOrNull()
                    if (projection != null) {
                        screenStreamer?.stop()
                        screenStreamer = null
                        stopSystemAudio()
                        val oldProjection = pendingProjection
                        pendingProjection = projection
                        projectionReady = true
                        if (oldProjection != null && oldProjection !== projection) {
                            runCatching { oldProjection.stop() }
                        }
                        SessionLog.log("screen", "Screen capture authorized for this service session")
                        notifyStatus("Screen capture authorized. Host can start streaming.")
                        notifyProjection(true)
                    } else {
                        projectionReady = false
                        SessionLog.log("screen", "MediaProjection consent token was rejected")
                        notifyStatus("Screen authorization could not be activated. Re-open the controlled app and try again.")
                        notifyProjection(false)
                    }
                }
            }
            ACTION_STOP -> {
                SessionLog.log("service", "Master stop requested")
                stopSelf()
            }
            ACTION_STOP_SCREEN -> stopScreenCapture("Screen sharing stopped from notification")
            ACTION_DISCONNECT -> {
                intentionalClose.set(true)
                session?.close()
                SessionLog.log("service", "Host session disconnected by local user")
            }
            ACTION_RELOAD -> {
                if (prefs.relayEnabled) restartRelayLoop() else stopRelayLoop()
                SessionLog.log("service", "Configuration reloaded")
            }
            ACTION_REFRESH_TYPES -> {
                if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                }
            }
            ACTION_START -> {
                // Root may have been granted after the service was created.
                if (RootManager.authorized) startDaemonWatchdog()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running.set(false)
        serviceRunning = false
        projectionReady = false
        terminalSession?.close()
        terminalSession = null
        session?.close()
        session = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        stopRelayLoop()
        stopDaemonWatchdog()
        advertiser.stop()
        stopMedia()
        screenStreamer?.stop()
        screenStreamer = null
        pendingProjection = null
        rootDaemon?.stop()
        rootDaemon = null
        daemonHealthy = false
        captureMode = "none"
        inputInjector.close()
        worker.shutdownNow()
        runCatching { wakeLock?.release() }
        wakeLock = null
        releaseScreenWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        SessionLog.log("service", "Service stopped")
        super.onDestroy()
    }

    private fun startServer() {
        serverThread = Thread({
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(ControlledPrefs.SERVER_PORT))
                serverSocket = server
                SessionLog.log("server", "Listening on port ${ControlledPrefs.SERVER_PORT}")
                advertiser.start(ControlledPrefs.SERVER_PORT, identity.deviceId, prefs.deviceName)
                while (running.get()) {
                    val socket = try {
                        server.accept()
                    } catch (error: Exception) {
                        if (running.get()) SessionLog.log("server", "Accept failed: ${error.message}")
                        break
                    }
                    socket.tcpNoDelay = true
                    acceptSocket(socket, "LAN")
                }
            } catch (error: Exception) {
                SessionLog.log("server", "Server failed: ${error.message}")
                notificationText = "Server failed: ${error.message}"
                updateNotification()
            }
        }, "veradesk-server").also { it.start() }
    }

    private fun startRelayLoop() {
        if (relayThread != null) return
        val generation = ++relayGeneration
        val thread = Thread({
            while (running.get() && generation == relayGeneration) {
                if (!prefs.relayEnabled || prefs.relayHost.isBlank()) {
                    sleepQuietly(1500)
                    continue
                }
                if (sessionActive.get()) {
                    sleepQuietly(1000)
                    continue
                }
                var connectingSocket: Socket? = null
                try {
                    SessionLog.log("relay", "Joining relay ${prefs.relayHost}:${prefs.relayPort}")
                    val socket = Relay.connect(
                        prefs.relayHost,
                        prefs.relayPort,
                        pairing.deviceId,
                        Role.CONTROLLED,
                        pairing.pairingCode,
                        30_000,
                        onSocket = {
                            connectingSocket = it
                            relaySocket = it
                        }
                    )
                    if (generation != relayGeneration) {
                        runCatching { socket.close() }
                        break
                    }
                    socket.tcpNoDelay = true
                    if (relaySocket === connectingSocket) relaySocket = null
                    acceptSocket(socket, "relay")
                    sleepQuietly(1000)
                } catch (error: Exception) {
                    if (relaySocket === connectingSocket) relaySocket = null
                    if (generation == relayGeneration) {
                        SessionLog.log("relay", "Relay error: ${error.message}")
                    }
                    sleepQuietly(5000)
                }
            }
            if (relayThread === Thread.currentThread()) relayThread = null
        }, "veradesk-relay")
        relayThread = thread
        thread.start()
    }

    private fun restartRelayLoop() {
        stopRelayLoop()
        startRelayLoop()
    }

    private fun stopRelayLoop() {
        relayGeneration++
        runCatching { relaySocket?.close() }
        relaySocket = null
        relayThread = null
    }

    private fun acceptSocket(socket: Socket, transport: String) {
        if (!running.get() || !rateLimitAllows()) {
            runCatching { socket.close() }
            return
        }
        if (!sessionActive.compareAndSet(false, true)) {
            runCatching { socket.close() }
            return
        }
        Thread({ runSession(socket, transport) }, "veradesk-session").start()
    }

    private fun runSession(socket: Socket, transport: String) {
        var secure: SecureChannel? = null
        intentionalClose.set(false)
        try {
            SessionLog.log("session", "Incoming connection ($transport)")
            notificationText = "Authenticating host…"
            updateNotification()
            val channel = SecureChannel(
                socket = socket,
                role = Role.CONTROLLED,
                identity = identity,
                deviceName = prefs.deviceName,
                pairingCode = pairing.pairingCode,
                pinStore = pairing
            )
            secure = channel
            channel.handshake()
            synchronized(failures) { failures.clear() }

            val current = Session(channel, socket, transport)
            session = current
            connectedHost = secure.peer.name
            acquireScreenWakeLock()
            SessionLog.log("session", "Host ${secure.peer.name} connected via $transport")
            notificationText = "Connected: ${secure.peer.name} ($transport)"
            updateNotification()
            current.event(
                Ev.STATUS,
                JSONObject()
                    .put("message", "Connected to ${secure.peer.name}")
                    .put("transport", transport)
                    .put("capabilities", capabilitiesObject())
            )

            while (running.get() && !socket.isClosed) {
                val frame = channel.receive()
                if (frame.type == WireType.JSON) {
                    handleMessage(current, frame.payload)
                }
            }
        } catch (error: Exception) {
            if (running.get() && !intentionalClose.get()) {
                SessionLog.log("session", "Session ended: ${error.message}")
                recordFailure()
            }
        } finally {
            runCatching { secure?.close() }
            runCatching { socket.close() }
            terminalSession?.close()
            terminalSession = null
            stopMedia()
            session = null
            connectedHost = null
            releaseScreenWakeLock()
            sessionActive.set(false)
            intentionalClose.set(false)
            if (running.get()) {
                notificationText = "Waiting for host"
                updateNotification()
            }
        }
    }

    private fun handleMessage(current: Session, payload: ByteArray) {
        val message = runCatching { Frames.parse(payload) }.getOrNull() ?: return
        if (message.optString("kind") != Kind.CMD) return
        val name = message.optString("name")
        val data = message.optJSONObject("data") ?: JSONObject()
        SessionLog.log("cmd", name)

        when (name) {
            Cmd.PING -> current.event(
                Ev.PONG,
                JSONObject().put("time", data.optLong("time", System.currentTimeMillis()))
            )

            Cmd.DISCONNECT -> {
                intentionalClose.set(true)
                current.close()
            }

            Cmd.INPUT_TAP -> {
                if (!requireCapability(current, Capability.INPUT)) return
                val ok = inputInjector.tap(data.optInt("x"), data.optInt("y"))
                status(current, if (ok) "Tap sent" else "Input injection failed")
            }

            Cmd.INPUT_SWIPE -> {
                if (!requireCapability(current, Capability.INPUT)) return
                val ok = inputInjector.swipe(
                    data.optInt("x1"),
                    data.optInt("y1"),
                    data.optInt("x2"),
                    data.optInt("y2"),
                    data.optInt("duration", 300)
                )
                status(current, if (ok) "Swipe sent" else "Input injection failed")
            }

            Cmd.INPUT_TEXT -> {
                if (!requireCapability(current, Capability.INPUT)) return
                val ok = inputInjector.text(data.optString("text").take(4096))
                status(current, if (ok) "Text sent" else "Text injection failed")
            }

            Cmd.INPUT_KEY -> {
                if (!requireCapability(current, Capability.INPUT)) return
                val code = data.optInt("code")
                val daemon = rootDaemon
                if (daemon != null && daemon.connected && daemon.sendKey(code)) {
                    status(current, "Key sent (daemon)")
                } else {
                    val ok = inputInjector.key(code)
                    status(current, if (ok) "Key sent" else "Key injection failed")
                }
            }

            Cmd.INPUT_MOTION -> {
                if (!requireCapability(current, Capability.INPUT)) return
                val daemon = rootDaemon
                if (daemon != null && daemon.connected && daemon.sendMotion(data)) return
                fallbackMotion(data)
            }

            Cmd.WAKE_DEVICE -> {
                val daemon = rootDaemon
                if (daemon != null && daemon.connected) {
                    daemon.wake()
                    acquireScreenWakeLock()
                } else {
                    inputInjector.key(224)
                }
                status(current, "Wake sent")
            }

            Cmd.SET_DISPLAY_POWER -> {
                val on = data.optBoolean("on", true)
                val daemon = rootDaemon
                if (daemon != null && daemon.connected) {
                    daemon.setDisplayPower(on)
                    if (on) acquireScreenWakeLock() else releaseScreenWakeLock()
                    status(current, if (on) "Physical display on" else "Physical display off (stream active)")
                } else {
                    current.error("Display power control requires the root capture daemon")
                }
            }

            Cmd.REQUEST_KEYFRAME -> rootDaemon?.requestKeyFrame()

            Cmd.SCREEN_COMPAT -> {
                if (!requireCapability(current, Capability.SCREEN)) return
                val daemon = rootDaemon
                if (daemon != null && daemon.connected) {
                    daemon.forceScreencap()
                    status(current, "Switched to compatibility screen capture")
                } else {
                    current.error("Compatibility capture needs the root daemon")
                }
            }

            Cmd.SCREEN_START -> {
                if (!requireCapability(current, Capability.SCREEN)) return
                startScreen(current, data)
            }

            Cmd.SCREEN_CONFIG -> {
                if (!requireCapability(current, Capability.SCREEN)) return
                applyScreenConfig(current, data)
            }

            Cmd.SCREEN_STOP -> {
                screenStreamer?.setStreaming(false)
                rootDaemon?.stopCapture()
                screenStreaming = false
                audioStreaming = false
                stopSystemAudio()
                if (captureMode == "root") captureMode = "root-idle"
                status(current, "Screen streaming stopped")
            }

            Cmd.SCREEN_AUDIO_START -> {
                if (!requireCapability(current, Capability.SCREEN)) return
                if (!requireCapability(current, Capability.SCREEN_AUDIO)) return
                val daemon = rootDaemon
                if (daemon != null && daemon.connected && daemon.startSystemAudio()) {
                    audioStreaming = true
                    status(current, "System audio streaming (root)")
                    return
                }
                val projection = pendingProjection
                if (projection == null) {
                    current.error("Allow screen sharing on the controlled device before enabling system audio")
                    return
                }
                if (startSystemAudio(projection)) {
                    status(current, "System audio streaming")
                } else {
                    status(current, "System audio is not available")
                }
            }

            Cmd.SCREEN_AUDIO_STOP -> {
                audioStreaming = false
                stopSystemAudio()
                status(current, "System audio muted")
            }

            Cmd.CAMERA_START -> {
                if (!requireCapability(current, Capability.CAMERA)) return
                startCamera(current, data.optString("facing", "front"))
            }

            Cmd.CAMERA_STOP -> {
                cameraStreamer?.stop()
                cameraStreamer = null
                cameraStreaming = false
                status(current, "Camera stopped")
            }

            Cmd.MIC_START -> {
                if (!requireCapability(current, Capability.MIC)) return
                startMic(current)
            }

            Cmd.MIC_STOP -> {
                micStreamer?.stop()
                micStreamer = null
                micStreaming = false
                status(current, "Microphone stopped")
            }

            Cmd.INFO_GET -> {
                if (!requireCapability(current, Capability.DEVICE)) return
                worker.execute {
                    runCatching {
                        val info = deviceInfo.collect()
                        info.put("capabilities", capabilitiesObject())
                        current.event(Ev.INFO, info)
                    }.onFailure { current.error("Device info failed: ${it.message}") }
                }
            }

            Cmd.APPS_GET -> {
                if (!requireCapability(current, Capability.DEVICE)) return
                worker.execute {
                    runCatching { current.event(Ev.APPS, JSONObject().put("apps", deviceInfo.installedApps())) }
                        .onFailure { current.error("App inventory failed: ${it.message}") }
                }
            }

            Cmd.FILES_LIST -> {
                if (!requireCapability(current, Capability.FILES)) return
                worker.execute {
                    runCatching { current.event(Ev.FILE_LIST, fileBridge.list(data.optString("path").take(4096))) }
                        .onFailure { current.error("File listing failed: ${it.message}") }
                }
            }

            Cmd.FILE_GET -> {
                if (!requireCapability(current, Capability.FILES)) return
                worker.execute {
                    runCatching { current.event(Ev.FILE_DATA, fileBridge.read(data.optString("path").take(4096))) }
                        .onFailure { current.error("File transfer failed: ${it.message}") }
                }
            }

            Cmd.NOTIFICATIONS_GET -> {
                if (!requireCapability(current, Capability.NOTIFICATIONS)) return
                val enabled = VeradeskNotificationListener.isEnabled(this)
                current.event(
                    Ev.NOTIFICATIONS,
                    JSONObject()
                        .put("enabled", enabled)
                        .put("entries", if (enabled) VeradeskNotificationListener.snapshot() else JSONArray())
                )
                status(current, if (enabled) "Notifications sent" else "Notification access is disabled on the controlled device")
            }

            Cmd.CLIPBOARD_GET -> {
                if (!requireCapability(current, Capability.CLIPBOARD)) return
                worker.execute {
                    runCatching { current.event(Ev.CLIPBOARD, clipboardBridge.read()) }
                        .onFailure { current.error("Clipboard read failed: ${it.message}") }
                }
            }

            Cmd.CLIPBOARD_SET -> {
                if (!requireCapability(current, Capability.CLIPBOARD)) return
                val text = data.optString("text").take(1_000_000)
                worker.execute {
                    val result = clipboardBridge.write(text)
                    current.event(Ev.CLIPBOARD, result)
                }
            }

            Cmd.TERMINAL_OPEN -> {
                if (!requireCapability(current, Capability.TERMINAL)) return
                if (!prefs.terminalEnabled) {
                    current.error("Remote terminal is disabled on the controlled device")
                    return
                }
                terminalSession?.close()
                val useRoot = prefs.terminalUseRoot && RootManager.authorized
                val terminal = TerminalSession(
                    useRoot = useRoot,
                    onData = { bytes ->
                        current.event(
                            Ev.TERMINAL,
                            JSONObject()
                                .put("type", "data")
                                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                        )
                    },
                    onExit = { code ->
                        terminalSession = null
                        current.event(
                            Ev.TERMINAL,
                            JSONObject().put("type", "exit").put("code", code)
                        )
                    },
                    onError = { message -> current.error(message) }
                )
                if (terminal.start()) {
                    terminalSession = terminal
                    current.event(
                        Ev.TERMINAL,
                        JSONObject()
                            .put("type", "started")
                            .put("shell", if (useRoot) "root" else "app")
                    )
                    status(
                        current,
                        "Terminal opened (${if (useRoot) "root" else "app user"} shell)"
                    )
                } else {
                    current.event(
                        Ev.TERMINAL,
                        JSONObject().put("type", "error").put("message", "Unable to start terminal")
                    )
                }
            }

            Cmd.TERMINAL_INPUT -> {
                if (!requireCapability(current, Capability.TERMINAL)) return
                val text = data.optString("text")
                if (text.isEmpty()) return
                terminalSession?.write(text.toByteArray(Charsets.UTF_8))
            }

            Cmd.TERMINAL_RESIZE -> {
                if (!requireCapability(current, Capability.TERMINAL)) return
                terminalSession?.resize(data.optInt("cols", 120), data.optInt("rows", 40))
            }

            Cmd.TERMINAL_CLOSE -> {
                terminalSession?.close()
                terminalSession = null
                status(current, "Terminal closed")
            }

            Cmd.SYSTEM -> {
                if (!requireCapability(current, Capability.SYSTEM)) return
                val action = data.optString("action")
                worker.execute {
                    val message = SystemActions.execute(rootManager, action)
                    status(current, message)
                }
            }

            else -> current.error("Unknown command: $name")
        }
    }

    private fun startScreen(current: Session, data: JSONObject) {
        val quality = data.optInt("quality", 55)
        val maxFps = data.optInt("maxFps", 24)
        val bitrate = data.optInt("bitrate", 4_000)
        val scale = data.optInt("scale", 100)

        // Prefer the privileged daemon: zero consent, lock-screen ready.
        if (RootManager.authorized) {
            val daemon = ensureRootDaemon()
            if (daemon != null && daemon.connected && daemon.startCapture(quality, maxFps, bitrate, scale)) {
                val alreadyStreaming = screenStreaming && daemonHealthy
                if (!alreadyStreaming) {
                    screenStreamer?.stop()
                    screenStreamer = null
                    stopSystemAudio()
                }
                captureMode = "root"
                daemonHealthy = true
                screenStreaming = true
                acquireScreenWakeLock()
                current.event(
                    Ev.CAPTURE_MODE,
                    JSONObject().put("mode", "root").put("lockScreenReady", true)
                )
                if (!alreadyStreaming) {
                    audioStreaming = capabilities.isEnabled(Capability.SCREEN_AUDIO) &&
                        daemon.startSystemAudio()
                    notificationText = "SCREEN SHARING ACTIVE · ${secureHostLabel()} · root capture"
                    updateNotification()
                    status(current, "Root capture streaming · lock-screen ready")
                }
                return
            }
        }

        if (!canStreamScreen()) {
            notifyProjection(false)
            current.error(
                "Screen sharing is not available yet. The root capture daemon is not " +
                    "connected and no screen capture consent has been granted."
            )
            return
        }

        val projection = pendingProjection
        if (projection == null) {
            notifyProjection(false)
            current.error(
                "Screen sharing is not allowed yet. Open Veradesk Controlled on the " +
                    "remote device and allow screen sharing."
            )
            return
        }
        if (screenStreamer == null) {
            screenStreamer = ScreenStreamer(
                context = this,
                onFrame = { frame -> sendScreen(frame) },
                onError = { message ->
                    SessionLog.log("screen", message)
                    session?.error(message)
                },
                onStopped = {
                    pendingProjection = null
                    projectionReady = false
                    screenStreamer = null
                    stopSystemAudio()
                    notifyProjection(false)
                    notificationText = "Screen authorization ended"
                    updateNotification()
                }
            )
        }
        val started = screenStreamer?.start(projection, quality, maxFps, scale) == true
        if (started) {
            ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            screenStreaming = true
            acquireScreenWakeLock()
            val audio = if (capabilities.isEnabled(Capability.SCREEN_AUDIO)) startSystemAudio(projection) else false
            audioStreaming = audio
            notificationText = "SCREEN SHARING ACTIVE · ${secureHostLabel()}"
            updateNotification()
            status(
                current,
                if (audio) "Screen and system audio streaming" else "Screen streaming started"
            )
        } else {
            current.error("Unable to start screen streaming")
        }
    }

    private fun applyScreenConfig(current: Session, data: JSONObject) {
        val quality = data.optInt("quality", 55)
        val maxFps = data.optInt("maxFps", 24)
        val bitrate = data.optInt("bitrate", 4_000)
        val scale = data.optInt("scale", 100)
        val daemon = rootDaemon
        if (daemon != null && daemon.connected && screenStreaming && captureMode.startsWith("root")) {
            if (!daemon.startCapture(quality, maxFps, bitrate, scale)) {
                current.error("Unable to apply the new capture settings")
                return
            }
            status(
                current,
                "Stream updated · ${maxFps}fps · ${bitrate / 1000.0} Mbps · scale $scale%"
            )
            return
        }
        val streamer = screenStreamer
        if (streamer != null && streamer.streaming) {
            streamer.configure(quality, maxFps, scale)
            status(current, "Stream updated · ${maxFps}fps · quality $quality · scale $scale%")
            return
        }
        current.error("Start screen sharing before changing stream settings")
    }

    private fun startCamera(current: Session, facing: String) {
        if (!ensurePermission(Manifest.permission.CAMERA)) {
            current.error(
                "Camera permission is not granted on the controlled device. " +
                    "Use Grant all permissions in Veradesk Controlled."
            )
            return
        }
        ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        if (cameraStreamer == null) {
            cameraStreamer = CameraStreamer(
                context = this,
                onFrame = { frame -> sendCamera(frame) },
                onError = { message ->
                    SessionLog.log("camera", message)
                    session?.error(message)
                }
            )
        }
        if (cameraStreamer?.start(facing) == true) {
            cameraStreaming = true
            status(current, "Camera streaming started ($facing)")
        } else {
            cameraStreaming = false
            current.error("Unable to start the $facing camera")
        }
    }

    private fun startMic(current: Session) {
        if (!ensurePermission(Manifest.permission.RECORD_AUDIO)) {
            current.error(
                "Microphone permission is not granted on the controlled device. " +
                    "Use Grant all permissions in Veradesk Controlled."
            )
            return
        }
        ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        if (micStreamer == null) {
            micStreamer = MicStreamer(
                context = this,
                onFrame = { frame -> sendAudio(frame) },
                onError = { message ->
                    SessionLog.log("mic", message)
                    session?.error(message)
                }
            )
        }
        if (micStreamer?.start() == true) {
            micStreaming = true
            status(current, "Microphone streaming started")
        } else {
            micStreaming = false
            current.error("Unable to start the microphone")
        }
    }

    private fun startSystemAudio(projection: MediaProjection): Boolean {
        if (!ensurePermission(Manifest.permission.RECORD_AUDIO)) return false
        val streamer = systemAudioStreamer ?: SystemAudioStreamer(
            context = this,
            onFrame = { frame -> sendSystemAudio(frame) },
            onError = { message ->
                SessionLog.log("audio", message)
                session?.error(message)
            }
        ).also { systemAudioStreamer = it }
        if (streamer.start(projection)) {
            audioStreaming = true
            return true
        }
        if (!streamer.streaming) {
            systemAudioStreamer = null
        }
        audioStreaming = false
        return false
    }

    private fun stopSystemAudio() {
        systemAudioStreamer?.stop()
        systemAudioStreamer = null
        rootDaemon?.stopSystemAudio()
        audioStreaming = false
    }

    /**
     * Keeps the privileged daemon alive for the whole service lifetime, not
     * only while a host is connected. This is what makes capture survive a
     * screen lock, a daemon crash or an app process reclaim after reboot.
     */
    private fun startDaemonWatchdog() {
        if (daemonWatchdog != null) return
        daemonWatchdog = Thread({
            while (running.get()) {
                if (RootManager.authorized && rootDaemon?.connected != true) {
                    runCatching { ensureRootDaemon() }
                }
                SystemClock.sleep(DAEMON_WATCHDOG_INTERVAL_MS)
            }
        }, "veradesk-daemon-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopDaemonWatchdog() {
        daemonWatchdog?.interrupt()
        daemonWatchdog = null
    }

    /**
     * Starts (or reuses) the privileged daemon. Boot-time startup can be slow
     * while Android brings up the display stack, so concurrent callers wait
     * long enough for that first connection to finish.
     */
    private fun ensureRootDaemon(): RootDaemonClient? {
        val existing = rootDaemon
        if (existing != null && existing.connected) {
            daemonHealthy = true
            return existing
        }
        if (!RootManager.authorized) return null
        if (SystemClock.elapsedRealtime() < daemonRetryAfter) return existing?.takeIf { it.connected }
        if (daemonStarting.getAndIncrement() != 0) {
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val current = rootDaemon
                if (current != null && current.connected) return current
                if (daemonStarting.get() <= 0) break
                SystemClock.sleep(100)
            }
            return rootDaemon?.takeIf { it.connected }
        }
        try {
            // A previous supervisor may have exited (daemon crash, lock cycle,
            // SELinux relaunch). Reuse it only while it is still running.
            if (existing != null && !existing.isActive) {
                runCatching { existing.stop() }
                rootDaemon = null
            }
            val reusable = rootDaemon
            val client = reusable ?: RootDaemonClient(
                context = this,
                rootManager = rootManager,
                onFrame = { frame -> sendScreen(frame) },
                onVideo = { frame -> sendVideo(frame) },
                onEvent = { event -> handleDaemonEvent(event) },
                onSystemAudio = { frame -> sendSystemAudio(frame) },
                onFailure = { message ->
                    daemonHealthy = false
                    screenStreaming = false
                    audioStreaming = false
                    SessionLog.log("daemon", message)
                }
            ).also { rootDaemon = it }
            client.start()
            val connected = client.awaitConnected(15_000)
            daemonHealthy = connected
            if (!connected) {
                client.stop()
                rootDaemon = null
                // Let the next host request retry soon; the first request may
                // race boot-time system service initialization.
                daemonRetryAfter = SystemClock.elapsedRealtime() + 5_000
                return null
            }
            captureMode = "root-idle"
            return client
        } finally {
            daemonStarting.set(0)
        }
    }

    private fun handleDaemonEvent(event: JSONObject) {
        when (event.optString("event")) {
            "resize" -> session?.event(Ev.DISPLAY_RESIZE, event)
            "capture_mode" -> {
                daemonHealthy = true
                captureMode = event.optString("mode", "root")
                session?.event(Ev.CAPTURE_MODE, event)
            }
            "display_power" -> session?.event(Ev.DISPLAY_POWER, event)
            "audio" -> Unit
            else -> Unit
        }
    }

    /** Non-root fallback for hosts that send normalized motion packets. */
    private fun fallbackMotion(data: JSONObject) {
        val action = data.optInt("action", -1)
        val pointers = data.optJSONArray("pointers")
        val pointer = pointers?.optJSONObject(0) ?: return
        val (width, height) = currentDisplaySize()
        val x = (pointer.optDouble("x", 0.0) * width).toInt().coerceIn(0, width - 1)
        val y = (pointer.optDouble("y", 0.0) * height).toInt().coerceIn(0, height - 1)
        when (action) {
            MotionEvent.ACTION_UP -> inputInjector.tap(x, y)
            MotionEvent.ACTION_DOWN -> Unit
            else -> Unit
        }
    }

    private fun currentDisplaySize(): Pair<Int, Int> {
        return runCatching {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
            Pair(metrics.widthPixels, metrics.heightPixels)
        }.getOrDefault(Pair(1080, 2400))
    }

    /**
     * Attempts a best-effort grant through root so a host command is not blocked
     * by a runtime permission that was never accepted in the UI.
     */
    private fun ensurePermission(permission: String): Boolean {
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return true
        rootManager.exec("pm grant $packageName $permission", 8_000)
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun notifyProjection(ready: Boolean) {
        session?.event(Ev.PROJECTION, JSONObject().put("ready", ready))
    }

    private fun sendScreen(frame: ScreenFrame) {
        val current = session ?: return
        current.send(WireType.SCREEN, Frames.screen(frame))
    }

    private fun sendVideo(frame: VideoFrame) {
        val current = session ?: return
        current.send(WireType.VIDEO, Frames.video(frame))
    }

    private fun sendCamera(frame: CameraFrame) {
        val current = session ?: return
        current.send(WireType.CAMERA, Frames.camera(frame))
    }

    private fun sendAudio(frame: AudioFrame) {
        val current = session ?: return
        current.send(WireType.AUDIO, Frames.audio(frame))
    }

    private fun sendSystemAudio(frame: AudioFrame) {
        val current = session ?: return
        current.send(WireType.SYSTEM_AUDIO, Frames.audio(frame))
    }

    private fun stopMedia() {
        cameraStreamer?.stop()
        cameraStreamer = null
        micStreamer?.stop()
        micStreamer = null
        stopSystemAudio()
        screenStreamer?.setStreaming(false)
        rootDaemon?.stopCapture()
        screenStreaming = false
        audioStreaming = false
        cameraStreaming = false
        micStreaming = false
        if (captureMode == "root") captureMode = "root-idle"
    }

    private fun stopScreenCapture(message: String) {
        intentionalClose.set(true)
        session?.close()
        stopMedia()
        notificationText = "$message · host disconnected"
        updateNotification()
        SessionLog.log("screen", "$message; host disconnected")
    }

    @Suppress("DEPRECATION")
    private fun acquireScreenWakeLock() {
        val power = getSystemService(PowerManager::class.java) ?: return
        val lock = screenWakeLock ?: power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "Veradesk:screen"
        ).apply {
            setReferenceCounted(false)
            screenWakeLock = this
        }
        runCatching { if (!lock.isHeld) lock.acquire() }
    }

    private fun releaseScreenWakeLock() {
        val lock = screenWakeLock ?: return
        runCatching { if (lock.isHeld) lock.release() }
        screenWakeLock = null
    }

    private fun secureHostLabel(): String = connectedHost?.let { "host: $it" } ?: "remote host"

    private fun requireCapability(current: Session, capability: String): Boolean {
        if (capabilities.isEnabled(capability)) return true
        current.error("Capability is disabled on the controlled device: $capability")
        return false
    }

    private fun status(current: Session, message: String) {
        SessionLog.log("session", message)
        current.event(Ev.STATUS, JSONObject().put("message", message))
    }

    private fun capabilitiesObject(): JSONObject {
        val json = JSONObject()
        capabilities.all().forEach { (name, enabled) -> json.put(name, enabled) }
        return json
    }

    private fun rateLimitAllows(): Boolean = synchronized(failures) {
        val now = SystemClock.elapsedRealtime()
        while (failures.isNotEmpty() && now - failures.first() > 5 * 60_000L) {
            failures.removeFirst()
        }
        if (now < lockedUntil) return false
        if (failures.size >= 8) {
            lockedUntil = now + 60_000L
            failures.clear()
            SessionLog.log("session", "Too many failed pairings; locked for 60 seconds")
            return false
        }
        true
    }

    private fun recordFailure() {
        synchronized(failures) {
            failures.addLast(SystemClock.elapsedRealtime())
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Remote access sessions",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shown while Veradesk remote access is active"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ControlledActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ControlService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ControlService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopScreenIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, ControlService::class.java).setAction(ACTION_STOP_SCREEN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Veradesk remote access active")
            .setContentText(notificationText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop screen share", stopScreenIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect host", disconnectIntent)
            .addAction(android.R.drawable.ic_menu_manage, "Stop service", stopIntent)
            .build()
    }

    private fun startForegroundCompat(types: Int) {
        activeTypes = types
        runCatching { startForeground(NOTIFICATION_ID, buildNotification(), types) }
            .onFailure { error ->
                SessionLog.log("service", "Full foreground type set rejected: ${error.message}")
                activeTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                startForeground(NOTIFICATION_ID, buildNotification(), activeTypes)
            }
    }

    private fun ensureForeground(type: Int) {
        if (activeTypes and type == 0) {
            val previous = activeTypes
            val next = previous or type
            runCatching { startForeground(NOTIFICATION_ID, buildNotification(), next) }
                .onSuccess { activeTypes = next }
                .onFailure { error ->
                    activeTypes = previous
                    SessionLog.log("service", "Unable to add foreground type $type: ${error.message}")
                    runCatching { startForeground(NOTIFICATION_ID, buildNotification(), previous) }
                }
        }
    }

    private fun updateNotification() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun notifyStatus(message: String) {
        notificationText = message
        updateNotification()
        session?.event(Ev.STATUS, JSONObject().put("message", message))
    }

    private fun sleepQuietly(millis: Long) {
        runCatching { Thread.sleep(millis) }
    }

    private inner class Session(
        private val secure: SecureChannel,
        private val socket: Socket,
        val transport: String
    ) {
        fun send(type: Byte, payload: ByteArray) {
            runCatching { secure.send(type, payload) }
        }

        fun event(name: String, data: JSONObject = JSONObject()) {
            runCatching { secure.sendJson(Frames.event(name, data)) }
        }

        fun error(message: String) {
            SessionLog.log("session", message)
            runCatching { secure.sendJson(Frames.error(message)) }
        }

        fun close() {
            runCatching { secure.close() }
            runCatching { socket.close() }
        }
    }
}
