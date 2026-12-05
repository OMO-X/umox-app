package com.umox.app.stream

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.withContext
import com.umox.app.MainActivity
import com.umox.app.aa.AaHeadlessReceiver
import com.umox.app.config.AppConfig
import com.umox.app.ui.EvDashboardRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class StreamMode {
    IDLE,
    ANDROID_AUTO,
    SCREEN_MIRROR,
    TEST_PATTERN,
    EV_DASHBOARD,
    YOUTUBE_CAST,
    IPTV
}

class ScreenCastService : Service() {

    companion object {
        const val ACTION_START_ANDROID_AUTO = "com.umox.app.stream.START_ANDROID_AUTO"
        const val ACTION_START_DASHBOARD = "com.umox.app.stream.START_DASHBOARD"
        const val ACTION_START_SCREEN = "com.umox.app.stream.START_SCREEN"
        const val ACTION_START_PATTERN = "com.umox.app.stream.START_PATTERN"
        const val ACTION_START_YOUTUBE = "com.umox.app.stream.START_YOUTUBE"
        const val ACTION_START_IPTV = "com.umox.app.stream.START_IPTV"
        const val ACTION_STOP = "com.umox.app.stream.STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_TARGET_IP = "extra_target_ip"
        const val EXTRA_VIDEO_PORT = "extra_video_port"
        const val EXTRA_CTRL_PORT = "extra_ctrl_port"

        private const val NOTIFICATION_CHANNEL_ID = "umox_cast_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isStreamingActive = false
            private set

        @Volatile
        var currentMode = StreamMode.IDLE
            private set

        @Volatile
        var activeAaReceiver: AaHeadlessReceiver? = null
            private set

        @Volatile
        var activeDashboardRenderer: EvDashboardRenderer? = null
            private set

        @Volatile
        var activeMediaInputSurface: Surface? = null
            private set

        @Volatile
        var activeIptvEngine: com.umox.app.media.iptv.IptvPlayerEngine? = null

        @Volatile
        var activeYoutubeHost: com.umox.app.media.youtube.YouTubeBackgroundHost? = null
            private set

        var onExternalJoystickEvent: ((KeyEvent) -> Boolean)? = null

        fun attachYoutubeOverlay(context: Context, layout: SplitLayout = SplitLayout.CINEMA_1_3_MAPS) {
            val secSurface = activeEncoder?.secondaryInputSurface ?: return
            activeIptvEngine?.release()
            activeIptvEngine = null

            OmowayViewportConfig.splitLayout = layout
            OmowayViewportConfig.isSecondaryVideoActive = true

            val host = activeYoutubeHost ?: com.umox.app.media.youtube.YouTubeBackgroundHost(
                context.applicationContext
            ) { status ->
                onLogCallback?.invoke("[YouTube] $status")
            }.also { activeYoutubeHost = it }
            val ytW = if (layout == SplitLayout.CINEMA_1_3_MAPS || layout == SplitLayout.VIDEO_LEFT_2_3) 640 else 960
            host.start(secSurface, width = ytW, height = 360)
            requestImmediateKeyFrame()
            onStateChangedCallback?.invoke()
        }

        fun attachIptvOverlay(
            context: Context,
            layout: SplitLayout = SplitLayout.CINEMA_1_3_MAPS,
            onStateChanged: (String, Boolean) -> Unit
        ): com.umox.app.media.iptv.IptvPlayerEngine? {
            val secSurface = activeEncoder?.secondaryInputSurface ?: return null
            activeYoutubeHost?.stop()
            activeYoutubeHost = null

            OmowayViewportConfig.splitLayout = layout
            OmowayViewportConfig.isSecondaryVideoActive = true

            val engine = activeIptvEngine ?: com.umox.app.media.iptv.IptvPlayerEngine(
                context.applicationContext,
                onStateChanged
            ).also { activeIptvEngine = it }
            engine.attachSurface(secSurface)
            requestImmediateKeyFrame()
            onStateChangedCallback?.invoke()
            return engine
        }

        fun detachMediaOverlay() {
            activeYoutubeHost?.stop()
            activeYoutubeHost = null
            activeIptvEngine?.release()
            activeIptvEngine = null
            activeEncoder?.clearSecondarySource()
            OmowayViewportConfig.isSecondaryVideoActive = false
            OmowayViewportConfig.splitLayout = SplitLayout.FULL_PRIMARY
            requestImmediateKeyFrame()
            onStateChangedCallback?.invoke()
        }

        fun cycleSplitLayout(): SplitLayout {
            val next = when (OmowayViewportConfig.splitLayout) {
                SplitLayout.CINEMA_1_3_MAPS -> SplitLayout.VIDEO_LEFT_2_3
                SplitLayout.VIDEO_LEFT_2_3 -> SplitLayout.PIP_CORNER
                SplitLayout.PIP_CORNER -> SplitLayout.FULL_PRIMARY
                SplitLayout.FULL_PRIMARY -> SplitLayout.CINEMA_1_3_MAPS
            }
            OmowayViewportConfig.splitLayout = next
            val ytW = if (next == SplitLayout.CINEMA_1_3_MAPS || next == SplitLayout.VIDEO_LEFT_2_3) 640 else 960
            activeYoutubeHost?.let { host ->
                activeEncoder?.secondaryInputSurface?.let { s ->
                    host.start(s, width = ytW, height = 360)
                }
            }
            requestImmediateKeyFrame()
            onStateChangedCallback?.invoke()
            return next
        }

        @Volatile
        var localEncodedFps: Int = 0
            private set

        @Volatile
        var localEncodedKbps: Int = 0
            private set

        @Volatile
        var totalEncodedFrames: Long = 0L
            private set

        @Volatile
        var totalKeyFrames: Long = 0L
            private set

        @Volatile
        var isClusterVideoConnected: Boolean = false
            private set

        @Volatile
        var isClusterCtrlConnected: Boolean = false
            private set

        /**
         * Bernilai `true` HANYA ketika motor sudah menerima handshake kontrol Port 9527 (ECDH Msg 49 / Ping Msg 9),
         * menerima `Ch 7, Msg 1 ({"code":0})`, DAN frame video H.264 sudah diterima oleh Port 9528
         * (persis `e0.n` / `bike_projecting` di WayXAuto-0.2.5).
         */
        @Volatile
        var isBikeProjecting: Boolean = false
            private set

        /**
         * Bernilai `true` apabila rute Wi-Fi Direct / TCP motor aktif namun dalam >= 8 detik
         * motor belum merespons handshake proyeksi (karena ditahan aplikasi OMOWAY resmi / layar Navigasi motor belum dibuka)
         * (persis `e0.o` / `head_unit_busy` di WayXAuto-0.2.5).
         */
        @Volatile
        var isHeadUnitBusy: Boolean = false
            private set

        /**
         * Bernilai `true` apabila sebelumnya sempat terjadi konflik (`isHeadUnitBusy`), lalu aliran video
         * sudah berhasil masuk ke motor (`isBikeProjecting = true`), untuk mengingatkan pengguna menutup
         * dan membuka ulang menu Navigasi di motor bila gambar belum berpindah.
         */
        @Volatile
        var needsBikeNavReopenHint: Boolean = false
            private set

        fun dismissBikeNavReopenHint() {
            needsBikeNavReopenHint = false
            onStateChangedCallback?.invoke()
        }

        fun requestImmediateKeyFrame() {
            currentInstance?.mediaEncoder?.requestKeyFrame()
            currentInstance?.assetPlayer?.requestKeyFrame()
        }

        val activeEncoder: MediaEncoder?
            get() = currentInstance?.mediaEncoder

        fun updateStreamQuality(bitrate: Int = AppConfig.currentBitrate, fps: Int = AppConfig.currentFps) {
            currentInstance?.mediaEncoder?.updateBitrate(bitrate, fps)
        }

        @Volatile
        private var currentInstance: ScreenCastService? = null

        var onLogCallback: ((String) -> Unit)? = null
        var onStateChangedCallback: (() -> Unit)? = null

        fun cancelAaLaunch() {
            currentInstance?.let { service ->
                service.aaLaunchJob?.cancel()
                service.aaLaunchJob = null
                service.aaWatchdogJob?.cancel()
                service.aaWatchdogJob = null
                if (currentMode == StreamMode.ANDROID_AUTO && (activeAaReceiver?.isVideoStreaming != true)) {
                    service.serviceScope.launch(Dispatchers.Main) {
                        service.startDashboardProjection(service.activeTargetIp, service.activeVideoPort, service.activeCtrlPort)
                    }
                }
            }
        }

        fun isOmowayJoystick(event: KeyEvent): Boolean {
            val device = event.device ?: android.view.InputDevice.getDevice(event.deviceId)
            val name = device?.name?.trim().orEmpty()
            if (name.isEmpty()) return false

            // 1. HANYA routing jika berasal dari bluetooth omo-XX-XX-XX atau awalan omo-
            if (name.startsWith("omo-", ignoreCase = true) || name.contains("omoway", ignoreCase = true)) {
                return true
            }

            // 2. Nama motor tersimpan
            val savedBleName = AppConfig.targetBleName.trim()
            if (savedBleName.isNotBlank() && name.equals(savedBleName, ignoreCase = true)) {
                return true
            }

            // 3. Descriptor MAC motor tersimpan
            val savedBleMac = AppConfig.targetBleMac.trim().replace(":", "").replace("-", "")
            val devDesc = device?.descriptor.orEmpty()
            if (savedBleMac.isNotBlank() && devDesc.contains(savedBleMac, ignoreCase = true)) {
                return true
            }

            // Bukan dari OMOWAY (Intercom helm, headset, tombol fisik HP) -> JANGAN ROUTING!
            return false
        }

        fun handleJoystickKeyEvent(event: KeyEvent): Boolean {
            // HANYA routing jika tombol berasal dari bluetooth omo-XX-XX-XX
            // Jika dari intercom atau perangkat lainnya, JANGAN di-routing!
            if (!isOmowayJoystick(event)) {
                return false
            }

            val receiver = activeAaReceiver
            if (receiver != null && isStreamingActive && currentMode == StreamMode.ANDROID_AUTO) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_VOLUME_UP -> {
                            receiver.sendRotary(-1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                            receiver.sendRotary(1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                            receiver.sendKey(AaHeadlessReceiver.KEYCODE_DPAD_LEFT)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                            receiver.sendKey(AaHeadlessReceiver.KEYCODE_DPAD_RIGHT)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_HEADSETHOOK -> {
                            if (event.repeatCount > 0) {
                                if (event.repeatCount == 1) receiver.sendKey(AaHeadlessReceiver.KEYCODE_BACK)
                            } else {
                                receiver.sendKey(AaHeadlessReceiver.KEYCODE_DPAD_CENTER)
                            }
                            return true
                        }
                        KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> {
                            receiver.sendKey(AaHeadlessReceiver.KEYCODE_BACK)
                            return true
                        }
                        KeyEvent.KEYCODE_M, KeyEvent.KEYCODE_BUTTON_X -> {
                            receiver.sendKey(AaHeadlessReceiver.KEYCODE_NAVIGATION)
                            return true
                        }
                        KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_BUTTON_Y -> {
                            receiver.sendKey(AaHeadlessReceiver.KEYCODE_MUSIC)
                            return true
                        }
                        KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST -> {
                            receiver.triggerVoiceAssist()
                            return true
                        }
                    }
                }
                return true
            }

            if (isStreamingActive && (currentMode == StreamMode.YOUTUBE_CAST || currentMode == StreamMode.IPTV)) {
                if (onExternalJoystickEvent?.invoke(event) == true) {
                    return true
                }
                if (currentMode == StreamMode.YOUTUBE_CAST && activeYoutubeHost != null) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val mapped = when (event.keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_VOLUME_UP -> KeyEvent.KEYCODE_DPAD_UP
                            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_VOLUME_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
                            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> KeyEvent.KEYCODE_DPAD_LEFT
                            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> KeyEvent.KEYCODE_DPAD_RIGHT
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> KeyEvent.KEYCODE_DPAD_CENTER
                            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> KeyEvent.KEYCODE_ESCAPE
                            else -> null
                        }
                        if (mapped != null) {
                            activeYoutubeHost?.dispatchDpadKey(mapped)
                            return true
                        }
                    }
                    return true
                }
            }

            val dashboard = activeDashboardRenderer ?: EvDashboardRenderer.globalInstance
            if (dashboard != null) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_VOLUME_UP -> {
                            dashboard.onJoystickUp()
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                            dashboard.onJoystickDown()
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                            dashboard.onJoystickLeft()
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                            dashboard.onJoystickRight()
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_HEADSETHOOK -> {
                            dashboard.onJoystickEnter()
                            return true
                        }
                    }
                }
                return true
            }

            return when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_HEADSETHOOK,
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> true
                else -> false
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mediaProjection: MediaProjection? = null
    private var aaReceiver: AaHeadlessReceiver? = null
    private var mediaEncoder: MediaEncoder? = null
    private var assetPlayer: H264AssetPlayer? = null
    private var evDashboardRenderer: EvDashboardRenderer? = null
    private var socketStreamer: SocketStreamer? = null
    private var controlChannelClient: ControlChannelClient? = null
    private var clusterMaintainJob: Job? = null
    private var mediaSession: MediaSession? = null
    private var mediaButtonReceiver: BroadcastReceiver? = null
    private var aaWatchdogJob: Job? = null
    private var aaLaunchJob: Job? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var activeTargetIp: String = AppConfig.defaultClusterIp
    private var activeVideoPort: Int = AppConfig.defaultVideoPort
    private var activeCtrlPort: Int = AppConfig.defaultControlPort

    private var encFrameCountWindow = 0
    private var encByteCountWindow = 0L
    private var encLastWindowMs = System.currentTimeMillis()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        currentInstance = this
        AppConfig.loadFromPreferences(applicationContext)
        createNotificationChannel()
        initMediaSession()
    }

    private fun initMediaSession() {
        try {
            val session = MediaSession(applicationContext, "UMOX-HandlebarService").apply {
                setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
                val state = PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_STOP
                    )
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                    .build()
                setPlaybackState(state)
                setCallback(object : MediaSession.Callback() {
                    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                        val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                        }
                        if (keyEvent != null && isOmowayJoystick(keyEvent)) {
                            return handleJoystickKeyEvent(keyEvent)
                        }
                        return false
                    }
                })
                isActive = true
            }
            mediaSession = session

            val filter = IntentFilter(Intent.ACTION_MEDIA_BUTTON).apply {
                priority = IntentFilter.SYSTEM_HIGH_PRIORITY
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (Intent.ACTION_MEDIA_BUTTON == intent?.action) {
                        val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                        }
                        if (keyEvent != null && isOmowayJoystick(keyEvent)) {
                            handleJoystickKeyEvent(keyEvent)
                            try { abortBroadcast() } catch (_: Exception) {}
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            mediaButtonReceiver = receiver
        } catch (e: Exception) {
            Log.w("ScreenCastService", "Gagal inisialisasi MediaSession: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY

        val targetIp = intent.getStringExtra(EXTRA_TARGET_IP) ?: AppConfig.defaultClusterIp
        val videoPort = intent.getIntExtra(EXTRA_VIDEO_PORT, AppConfig.defaultVideoPort)
        val ctrlPort = intent.getIntExtra(EXTRA_CTRL_PORT, AppConfig.defaultControlPort)

        when (action) {
            ACTION_START_ANDROID_AUTO -> {
                val notif = buildNotification("Android Auto Aktif (960×360)")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    ) {
                        fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                    startForeground(NOTIFICATION_ID, notif, fgType)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                acquireWakeLock()
                startAndroidAutoProjection(targetIp, videoPort, ctrlPort)
            }
            ACTION_START_SCREEN -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

                if (resultData != null) {
                    val notif = buildNotification("Screen Mirroring Aktif (960×360)")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    } else {
                        startForeground(NOTIFICATION_ID, notif)
                    }
                    acquireWakeLock()
                    startScreenProjection(resultCode, resultData, targetIp, videoPort, ctrlPort)
                }
            }
            ACTION_START_DASHBOARD -> {
                val notif = buildNotification("Grand Tourer Dashboard Aktif (960×360)")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                acquireWakeLock()
                startDashboardProjection(targetIp, videoPort, ctrlPort)
            }
            ACTION_START_PATTERN -> {
                val notif = buildNotification("Test Video Baseline Aktif (960×360)")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                acquireWakeLock()
                startPatternProjection(targetIp, videoPort, ctrlPort)
            }
            ACTION_START_YOUTUBE -> {
                val notif = buildNotification("YouTube Cast Leanback Aktif (960×360)")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                acquireWakeLock()
                startMediaBridgeProjection(StreamMode.YOUTUBE_CAST, "YouTube Leanback Cast", targetIp, videoPort, ctrlPort)
            }
            ACTION_START_IPTV -> {
                val notif = buildNotification("DhanyTV IPTV Stream Aktif (960×360)")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                acquireWakeLock()
                startMediaBridgeProjection(StreamMode.IPTV, "DhanyTV IPTV", targetIp, videoPort, ctrlPort)
            }
            ACTION_STOP -> {
                log("⏹ Menghentikan sesi streaming...")
                Thread {
                    try {
                        controlChannelClient?.sendHideSignal()
                        Thread.sleep(80)
                    } catch (_: Exception) {}
                    serviceScope.launch(Dispatchers.Main) {
                        stopProjection()
                        stopSelf()
                    }
                }.start()
            }
        }

        return START_NOT_STICKY
    }


    fun startDashboardProjection(targetIp: String, videoPort: Int, ctrlPort: Int) {
        activeTargetIp = targetIp
        activeVideoPort = videoPort
        activeCtrlPort = ctrlPort
        stopPipelineOnly()
        log("⚡ Memulai Hyper-Cockpit 2026 EV Dashboard (960×360 Native @ 60 FPS)...")
        isStreamingActive = true
        currentMode = StreamMode.EV_DASHBOARD
        resetStats()
        onStateChangedCallback?.invoke()

        ensureClusterSocketsAndLoop(targetIp, videoPort, ctrlPort)

        val encoder = MediaEncoder(
            width = 960,
            height = 360,
            dpi = 160,
            bitrate = AppConfig.currentBitrate,
            fps = AppConfig.currentFps,
            onFrameEncoded = { frame ->
                onNewEncodedFrame(frame)
            },
            onLog = { log(it) }
        )
        val bridgeSurface = encoder.startNativeSurfaceBridge()
        mediaEncoder = encoder

        if (bridgeSurface != null) {
            val renderer = EvDashboardRenderer(applicationContext) { action, param ->
                onDashboardAction(action, param, targetIp, videoPort, ctrlPort)
            }
            renderer.start(bridgeSurface, 15)
            evDashboardRenderer = renderer
            activeDashboardRenderer = renderer
            log("★ Grand Tourer Cockpit aktif pada layar OMOWAY (15 FPS Hemat Daya, Kontrol via Joystick Stang)!")
        } else {
            log("✖ Gagal mengalokasikan Native Surface Bridge untuk Dashboard.")
        }
    }

    private fun startMediaBridgeProjection(
        mode: StreamMode,
        label: String,
        targetIp: String,
        videoPort: Int,
        ctrlPort: Int
    ) {
        activeTargetIp = targetIp
        activeVideoPort = videoPort
        activeCtrlPort = ctrlPort
        stopPipelineOnly()
        log("📺 Memulai $label Bridge (960×360 @ ${AppConfig.currentFps} FPS) ke $targetIp...")
        isStreamingActive = true
        currentMode = mode
        resetStats()
        onStateChangedCallback?.invoke()

        ensureClusterSocketsAndLoop(targetIp, videoPort, ctrlPort)

        val encoder = MediaEncoder(
            width = 960,
            height = 360,
            dpi = 160,
            bitrate = AppConfig.currentBitrate,
            fps = AppConfig.currentFps,
            onFrameEncoded = { frame ->
                onNewEncodedFrame(frame)
            },
            onLog = { log(it) }
        )
        val bridgeSurface = encoder.startNativeSurfaceBridge()
        mediaEncoder = encoder
        activeMediaInputSurface = bridgeSurface
        if (mode == StreamMode.YOUTUBE_CAST && bridgeSurface != null) {
            val host = com.umox.app.media.youtube.YouTubeBackgroundHost(applicationContext) { status ->
                log("[YouTube] $status")
            }
            activeYoutubeHost = host
            host.start(bridgeSurface)
        }
        onStateChangedCallback?.invoke()
    }

    private fun onDashboardAction(
        action: EvDashboardRenderer.DashboardMenuAction,
        param: Int,
        targetIp: String,
        videoPort: Int,
        ctrlPort: Int
    ) {
        when (action) {
            EvDashboardRenderer.DashboardMenuAction.TOGGLE_ANDROID_AUTO -> {
                if (param == 1) {
                    log("🚀 Perintah Dashboard: Menjalankan Android Auto 60 FPS...")
                    launchAndroidAutoWithLiveLoading(targetIp, videoPort, ctrlPort)
                } else {
                    log("⏹ Perintah Dashboard: Membatalkan/Menghentikan Android Auto -> Kembali ke EV Dashboard...")
                    aaLaunchJob?.cancel()
                    aaLaunchJob = null
                    serviceScope.launch(Dispatchers.Main) {
                        startDashboardProjection(targetIp, videoPort, ctrlPort)
                    }
                }
            }
            EvDashboardRenderer.DashboardMenuAction.CYCLE_ANTI_REDUP -> {
                log("⚡ Perintah Dashboard: Boost Anti-Redup level $param diterapkan.")
                AppConfig.saveViewportAndBoostSettings(applicationContext)
            }
            EvDashboardRenderer.DashboardMenuAction.TOGGLE_APP_MODE -> {
                log("🔀 Perintah Dashboard: Mode aplikasi diubah ke ${AppConfig.appMode.name}.")
                onStateChangedCallback?.invoke()
            }
            EvDashboardRenderer.DashboardMenuAction.CYCLE_STREAM_QUALITY -> {
                log("📶 Perintah Dashboard: Kualitas stream diubah ke ${AppConfig.getQualityTitle(param)}.")
                AppConfig.setStreamQualityLevel(applicationContext, param)
                mediaEncoder?.requestKeyFrame()
            }
            EvDashboardRenderer.DashboardMenuAction.CYCLE_SAFE_MARGIN -> {
                log("🌓 Perintah Dashboard: Margin aman HUD diubah ke ${param}px.")
                AppConfig.saveViewportAndBoostSettings(applicationContext)
            }
            EvDashboardRenderer.DashboardMenuAction.RECONNECT_CLUSTER -> {
                log("🔄 Perintah Dashboard: Mereset soket koneksi motor...")
                socketStreamer?.disconnect()
                controlChannelClient?.disconnect()
                mediaEncoder?.requestKeyFrame()
            }
            EvDashboardRenderer.DashboardMenuAction.TOGGLE_ECO_MODE -> {
                val nextEco = param == 1
                AppConfig.setEcoAntiOverheatMode(applicationContext, nextEco)
                log("❄ Mode Eco Anti-Overheat: ${if (nextEco) "AKTIF" else "NONAKTIF"}")
                onStateChangedCallback?.invoke()
            }
            EvDashboardRenderer.DashboardMenuAction.OPEN_YOUTUBE_CAST -> {
                log("📺 Membuka YouTube Cast Leanback dari Dashboard...")
                try {
                    val i = Intent(applicationContext, com.umox.app.media.youtube.YouTubeLeanbackActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                } catch (e: Exception) {
                    log("✖ Gagal membuka YouTube Cast: ${e.message}")
                }
            }
            EvDashboardRenderer.DashboardMenuAction.OPEN_IPTV -> {
                log("📡 Membuka DhanyTV IPTV dari Dashboard...")
                try {
                    val i = Intent(applicationContext, com.umox.app.media.iptv.IptvBrowserActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                } catch (e: Exception) {
                    log("✖ Gagal membuka DhanyTV IPTV: ${e.message}")
                }
            }
        }
    }

    private fun launchAndroidAutoWithLiveLoading(targetIp: String, videoPort: Int, ctrlPort: Int) {
        aaLaunchJob?.cancel()
        val renderer = activeDashboardRenderer ?: evDashboardRenderer
        renderer?.isAaLoading = true
        renderer?.aaLoadingMessage = "Memeriksa Head Unit Server..."

        val targetAaHost = if (AppConfig.appMode == AppConfig.AppMode.CLIENT) {
            AppConfig.serverHostIp.ifBlank { "127.0.0.1" }
        } else {
            "127.0.0.1"
        }

        aaLaunchJob = serviceScope.launch(Dispatchers.IO) {
            var serverReady = false
            val maxAttempts = 10 // Probing hingga 5 detik
            for (attempt in 1..maxAttempts) {
                if (!isActive) break

                val isListening = if (targetAaHost == "127.0.0.1") {
                    isDhuServerListening()
                } else {
                    isRemotePortOpen(targetAaHost, 5277, 500)
                }

                if (isListening) {
                    serverReady = true
                    break
                }

                withContext(Dispatchers.Main) {
                    renderer?.aaLoadingMessage = "Menunggu Server Head Unit ($attempt/$maxAttempts)..."
                }
                delay(500)
            }

            if (!isActive) return@launch

            if (!serverReady) {
                log("⚠ Android Auto gagal: Server Head Unit ($targetAaHost:5277) belum aktif!")
                withContext(Dispatchers.Main) {
                    val errMsg = if (targetAaHost == "127.0.0.1") {
                        "Server Head Unit belum aktif! Nyalakan di Setelan AA"
                    } else {
                        "Server Remote ($targetAaHost:5277) tidak merespon!"
                    }
                    renderer?.setAaLoadingFailed(errMsg)
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                renderer?.aaLoadingMessage = "Server aktif! Menghubungkan video..."
                startAndroidAutoProjection(targetIp, videoPort, ctrlPort)
            }
        }
    }

    private fun isDhuServerListening(): Boolean {
        return try {
            java.net.ServerSocket().use { ss ->
                ss.reuseAddress = false
                ss.bind(
                    java.net.InetSocketAddress(
                        java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
                        AaHeadlessReceiver.AA_PORT_LOCAL
                    ),
                    1
                )
            }
            false
        } catch (e: java.net.BindException) {
            val msg = e.message.orEmpty()
            msg.contains("EADDRINUSE", ignoreCase = true) || msg.contains("in use", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun isRemotePortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun startAndroidAutoProjection(targetIp: String, videoPort: Int, ctrlPort: Int) {
        activeTargetIp = targetIp
        activeVideoPort = videoPort
        activeCtrlPort = ctrlPort
        stopPipelineOnly()
        log("🚀 Memulai Android Auto Hardware Bridge (960×360 @ 60 FPS, 4 Mbps, GOP 6)...")
        isStreamingActive = true
        currentMode = StreamMode.ANDROID_AUTO
        resetStats()
        onStateChangedCallback?.invoke()

        ensureClusterSocketsAndLoop(targetIp, videoPort, ctrlPort)

        // 1. Nyalakan OpenGL ES 2.0 Cropper + Hardware H.264 Encoder (${AppConfig.currentFps} FPS, ${AppConfig.currentBitrate / 1000} kbps, IDR tiap 6 frame) immediately!
        val encoder = MediaEncoder(
            width = 960,
            height = 360,
            dpi = 160,
            bitrate = AppConfig.currentBitrate,
            fps = AppConfig.currentFps,
            onFrameEncoded = { frame ->
                onNewEncodedFrame(frame)
            },
            onLog = { log(it) }
        )
        val bridgeSurface = encoder.startSurfaceBridge()
        mediaEncoder = encoder

        // 2. Nyalakan penerima proyeksi Android Auto (127.0.0.1 atau Server Remote) langsung ke OpenGL Surface
        val targetAaHost = if (AppConfig.appMode == AppConfig.AppMode.CLIENT) {
            AppConfig.serverHostIp.ifBlank { "127.0.0.1" }
        } else {
            "127.0.0.1"
        }

        val receiver = AaHeadlessReceiver(
            context = applicationContext,
            outputSurface = bridgeSurface,
            targetHost = targetAaHost,
            onH264Frame = { _, _, _ -> },
            onStatusChanged = { status ->
                log("[AA] $status")
            }
        ).apply {
            start()
        }
        aaReceiver = receiver
        activeAaReceiver = receiver
        log("★ Pipeline Android Auto 60 FPS siap! Menunggu handshake $targetAaHost:5277 & motor $targetIp...")

        // Watchdog 12 detik: jika video streaming AA tidak aktif dalam 12 detik, fallback otomatis ke EV Dashboard!
        aaWatchdogJob = serviceScope.launch {
            val startTime = SystemClock.elapsedRealtime()
            val timeoutMs = 12000L
            var streamingOk = false

            while (SystemClock.elapsedRealtime() - startTime < timeoutMs) {
                if (receiver.isVideoStreaming) {
                    streamingOk = true
                    log("✔ Android Auto video streaming aktif ke cluster!")
                    break
                }
                delay(500)
            }

            if (!streamingOk && currentMode == StreamMode.ANDROID_AUTO) {
                log("⚠ Android Auto timeout (12s tidak ada respon video dari $targetAaHost:5277) -> Kembali ke EV Dashboard...")
                withContext(Dispatchers.Main) {
                    startDashboardProjection(targetIp, videoPort, ctrlPort)
                    activeDashboardRenderer?.setAaLoadingFailed("Android Auto gagal dimuat (Cek Server Head Unit)")
                }
            }
        }
    }

    private fun startScreenProjection(
        resultCode: Int,
        data: Intent,
        targetIp: String,
        videoPort: Int,
        ctrlPort: Int
    ) {
        stopPipelineOnly()

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpManager.getMediaProjection(resultCode, data)
        if (mp == null) {
            log("✖ Gagal mendapatkan izin MediaProjection.")
            stopSelf()
            return
        }
        mediaProjection = mp

        log("📱 Memulai Screen Mirroring Zero-Delay (960×360 @ 60 FPS, 4 Mbps, GOP 6)...")
        isStreamingActive = true
        currentMode = StreamMode.SCREEN_MIRROR
        resetStats()
        onStateChangedCallback?.invoke()

        ensureClusterSocketsAndLoop(targetIp, videoPort, ctrlPort)

        val encoder = MediaEncoder(
            width = 960,
            height = 360,
            dpi = 160,
            bitrate = AppConfig.currentBitrate,
            fps = AppConfig.currentFps,
            onFrameEncoded = { frame ->
                onNewEncodedFrame(frame)
            },
            onLog = { log(it) }
        )
        mediaEncoder = encoder
        encoder.start(mp)
        encoder.requestKeyFrame()
        log("★ Screen Mirroring 60 FPS aktif (OpenGL ES 2.0 + BoundedQueue 100ms)!")
    }

    private fun startPatternProjection(targetIp: String, videoPort: Int, ctrlPort: Int) {
        stopPipelineOnly()
        log("🎬 Memulai Test Video Baseline (960×360 @ 30 FPS) ke $targetIp...")
        isStreamingActive = true
        currentMode = StreamMode.TEST_PATTERN
        resetStats()
        onStateChangedCallback?.invoke()

        ensureClusterSocketsAndLoop(targetIp, videoPort, ctrlPort)

        val player = H264AssetPlayer(
            context = applicationContext,
            assetFilename = "test_baseline.h264",
            fps = 30,
            onFrameReady = { frame ->
                onNewEncodedFrame(frame)
            },
            onLog = { log(it) }
        )
        assetPlayer = player
        player.start()
    }

    private fun onNewEncodedFrame(frame: EncodedVideoFrame) {
        totalEncodedFrames++
        if (frame.isKeyFrame) {
            totalKeyFrames++
        }
        encFrameCountWindow++
        encByteCountWindow += frame.annexBSlice.size + frame.sps.size + frame.pps.size

        val now = System.currentTimeMillis()
        val elapsed = now - encLastWindowMs
        if (elapsed >= 1000L) {
            localEncodedFps = ((encFrameCountWindow * 1000L) / elapsed).toInt()
            localEncodedKbps = ((encByteCountWindow * 8L) / elapsed).toInt()
            encFrameCountWindow = 0
            encByteCountWindow = 0L
            encLastWindowMs = now
        }

        socketStreamer?.enqueueVideoFrame(frame)
    }

    private fun ensureClusterSocketsAndLoop(targetIp: String, videoPort: Int, ctrlPort: Int) {
        val ipChanged = activeTargetIp != targetIp || activeVideoPort != videoPort || activeCtrlPort != ctrlPort
        activeTargetIp = targetIp
        activeVideoPort = videoPort
        activeCtrlPort = ctrlPort

        if (socketStreamer == null || ipChanged) {
            socketStreamer?.disconnect()
            socketStreamer = SocketStreamer(applicationContext, targetIp, videoPort) { log(it) }.apply {
                onConnectionLost = {
                    isClusterVideoConnected = false
                    isBikeProjecting = false
                    onStateChangedCallback?.invoke()
                }
                onRequestKeyFrame = {
                    mediaEncoder?.requestKeyFrame()
                    assetPlayer?.requestKeyFrame()
                }
            }
        }

        if (controlChannelClient == null || ipChanged) {
            controlChannelClient?.disconnect()
            controlChannelClient = ControlChannelClient(applicationContext, targetIp, ctrlPort) { log(it) }.apply {
                onShowRequested = {
                    log("★ Cluster siap menampilkan video (Handshake Kontrol & SHOW diterima).")
                    socketStreamer?.enableSink()
                    mediaEncoder?.requestKeyFrame()
                    assetPlayer?.requestKeyFrame()
                    onStateChangedCallback?.invoke()
                }
                onHideRequested = {
                    log("Cluster meminta HIDE.")
                }
                onKeyFrameRequested = {
                    mediaEncoder?.requestKeyFrame()
                    assetPlayer?.requestKeyFrame()
                }
                onClusterModeChanged = { _ ->
                    // Catatan Penting: Firmware Omoway selalu mengirim Msg 37 {"mode":"night"} meskipun siang hari (08:44 pagi).
                    // Persis WayXAuto (q.java line 227), kita cukup membalas Msg 39 ke motor tanpa memaksa Google Maps menjadi gelap,
                    // agar peta tetap terang & jelas di siang hari (pengguna dapat mengubah Siang/Malam lewat tombol 🌓 di UMOX).
                }
                onConnectionLost = {
                    isClusterCtrlConnected = false
                    isBikeProjecting = false
                    onStateChangedCallback?.invoke()
                }
            }
        }

        if (clusterMaintainJob?.isActive != true) {
            clusterMaintainJob = serviceScope.launch(Dispatchers.IO) {
                var motorRouteSinceMs = 0L
                var lastSentFramesSnapshot = SocketStreamer.totalFramesSentGlobal
                var lastSentProgressMs = android.os.SystemClock.elapsedRealtime()
                var hadBusyConflict = false

                while (isActive && isStreamingActive) {
                    val ctrl = controlChannelClient
                    val sock = socketStreamer

                    // Hanya coba sambungkan ke soket motor jika antarmuka Wi-Fi Direct (192.168.2.x) sudah terhubung!
                    val hasMotorSubnet = WifiDirectNetworkBinder.findLocalSubnetAddress("192.168.2.") != null
                    if (hasMotorSubnet) {
                        if (ctrl != null && !ctrl.isConnected) {
                            val ok = ctrl.connect()
                            isClusterCtrlConnected = ok
                        } else {
                            isClusterCtrlConnected = ctrl?.isConnected == true
                        }

                        if (sock != null && !sock.isConnected) {
                            val ok = sock.connect()
                            isClusterVideoConnected = ok
                            if (ok) {
                                lastSentFramesSnapshot = SocketStreamer.totalFramesSentGlobal
                                lastSentProgressMs = android.os.SystemClock.elapsedRealtime()
                                if (ctrl?.isProjectionControlReady == true) {
                                    sock.enableSink()
                                    ctrl.sendShowSignal()
                                }
                                mediaEncoder?.requestKeyFrame()
                                assetPlayer?.requestKeyFrame()
                            }
                        } else {
                            isClusterVideoConnected = sock?.isConnected == true
                        }
                    } else {
                        isClusterCtrlConnected = false
                        isClusterVideoConnected = false
                    }

                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    val currentSent = SocketStreamer.totalFramesSentGlobal
                    if (currentSent > lastSentFramesSnapshot) {
                        lastSentFramesSnapshot = currentSent
                        lastSentProgressMs = nowMs
                    }

                    // Verifikasi `bike_projecting` (`e0.n` di WayXAuto-0.2.5):
                    // Hanya bernilai true apabila Port 9527 sudah menyelesaikan handshake proyeksi DAN Port 9528 menerima frame!
                    val projectingNow = isClusterCtrlConnected &&
                        isClusterVideoConnected &&
                        (ctrl?.isProjectionControlReady == true || currentSent > 0L)
                    isBikeProjecting = projectingNow

                    // Deteksi rute Wi-Fi Direct / TCP motor untuk `head_unit_busy` (`e0.o` di WayXAuto-0.2.5)
                    val hasMotorRoute = isClusterCtrlConnected ||
                        isClusterVideoConnected ||
                        hasMotorSubnet

                    if (!hasMotorRoute) {
                        motorRouteSinceMs = 0L
                        isHeadUnitBusy = false
                    } else if (projectingNow) {
                        motorRouteSinceMs = 0L
                        if (isHeadUnitBusy || hadBusyConflict) {
                            isHeadUnitBusy = false
                            needsBikeNavReopenHint = true
                        }
                    } else {
                        if (motorRouteSinceMs == 0L) {
                            motorRouteSinceMs = nowMs
                        } else if (nowMs - motorRouteSinceMs >= 8_000L && !isHeadUnitBusy) {
                            isHeadUnitBusy = true
                            hadBusyConflict = true
                            log("⚠ Motor terdeteksi masih menahan sesi aplikasi OMOWAY (>8 detik tanpa respons proyeksi). Paksa berhenti aplikasi OMOWAY lalu buka ulang Navigasi di motor.")
                        }
                    }

                    // Deteksi 8-detik frame stall (`head_unit_stalled` pada `o.java` line 152 di WayXAuto-0.2.5)
                    if (isClusterVideoConnected && isClusterCtrlConnected && (nowMs - lastSentProgressMs >= 8_000L)) {
                        log("⚠ Aliran video ke motor tertahan >8 detik (head_unit_stalled) · merestart soket 9527 & 9528...")
                        lastSentProgressMs = nowMs
                        sock?.disconnect()
                        ctrl?.disconnect(sendHide = false)
                        isClusterVideoConnected = false
                        isClusterCtrlConnected = false
                        isBikeProjecting = false
                    }

                    onStateChangedCallback?.invoke()
                    delay(if (projectingNow) 2000L else 1000L)
                }
            }
        } else {
            // Memicu requestKeyFrame apabila soket sudah terhubung saat ganti mode
            if (controlChannelClient?.isProjectionControlReady == true) {
                controlChannelClient?.sendShowSignal()
            }
            mediaEncoder?.requestKeyFrame()
            assetPlayer?.requestKeyFrame()
        }
    }

    private fun stopPipelineOnly() {
        aaLaunchJob?.cancel()
        aaLaunchJob = null
        aaWatchdogJob?.cancel()
        aaWatchdogJob = null
        aaReceiver?.stop()
        aaReceiver = null
        activeAaReceiver = null
        activeMediaInputSurface = null
        activeYoutubeHost?.stop()
        activeYoutubeHost = null
        activeIptvEngine?.release()
        activeIptvEngine = null
        OmowayViewportConfig.isSecondaryVideoActive = false
        OmowayViewportConfig.splitLayout = SplitLayout.FULL_PRIMARY

        mediaEncoder?.stop()
        mediaEncoder = null

        assetPlayer?.stop()
        assetPlayer = null
        evDashboardRenderer?.stop()
        evDashboardRenderer = null
        activeDashboardRenderer = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null
    }

    private fun resetStats() {
        localEncodedFps = 0
        localEncodedKbps = 0
        totalEncodedFrames = 0L
        totalKeyFrames = 0L
        encFrameCountWindow = 0
        encByteCountWindow = 0L
        encLastWindowMs = System.currentTimeMillis()
    }

    private fun stopProjection() {
        isStreamingActive = false
        currentMode = StreamMode.IDLE
        isClusterVideoConnected = false
        isClusterCtrlConnected = false
        isBikeProjecting = false
        isHeadUnitBusy = false
        needsBikeNavReopenHint = false
        clusterMaintainJob?.cancel()
        clusterMaintainJob = null

        stopPipelineOnly()
        resetStats()
        releaseWakeLock()
        onStateChangedCallback?.invoke()

        val sock = socketStreamer
        val ctrl = controlChannelClient
        socketStreamer = null
        controlChannelClient = null

        Thread {
            try {
                ctrl?.sendHideSignal()
                Thread.sleep(60)
            } catch (_: Exception) {}
            try {
                sock?.disconnect()
            } catch (_: Exception) {}
            try {
                ctrl?.disconnect()
            } catch (_: Exception) {}
            log("✔ Sesi streaming ditutup dengan bersih.")
        }.start()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UMOX::StreamWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockMode, "UMOX::StreamWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        wakeLock = null

        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {}
        wifiLock = null
    }

    private fun log(message: String) {
        onLogCallback?.invoke(message)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "UMOX Stream Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Layanan proyeksi Android Auto & Layar 60 FPS ke Speedometer Omoway"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("UMOX Auto Bridge 60Hz")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (currentInstance === this) {
            currentInstance = null
        }
        try {
            mediaButtonReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {}
        mediaButtonReceiver = null

        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Exception) {}
        mediaSession = null

        stopProjection()
        releaseWakeLock()
        serviceScope.cancel()
    }
}
