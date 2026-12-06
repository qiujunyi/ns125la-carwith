package com.ns125la.carwith.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.ns125la.carwith.R
import com.ns125la.carwith.config.AppPrefs
import com.ns125la.carwith.display.VirtualDisplayManager
import com.ns125la.carwith.encoder.BannerBitmapRenderer
import com.ns125la.carwith.encoder.GlSurfaceScaler
import com.ns125la.carwith.encoder.H264SurfaceEncoder
import com.ns125la.carwith.encoder.StandbyBitmapRenderer
import com.ns125la.carwith.network.DashboardBleManager
import com.ns125la.carwith.network.P2pConnectionManager
import com.ns125la.carwith.protocol.CarbitServer
import com.ns125la.carwith.ui.MainActivity
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CastingForegroundService : Service() {

    enum class CastState {
        IDLE,
        CONNECTING,
        READY,
        STREAMING,
        ERROR
    }

    inner class LocalBinder : Binder() {
        fun getService(): CastingForegroundService = this@CastingForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var p2pManager: P2pConnectionManager
    private lateinit var bleManager: DashboardBleManager
    private lateinit var displayManager: VirtualDisplayManager
    private lateinit var appPrefs: AppPrefs
    private var surfaceScaler: GlSurfaceScaler? = null
    private var previewSurface: Surface? = null
    private var phonePortraitPreview = true
    val previewCropFraction: Float get() = surfaceScaler?.previewCropFraction ?: 1f
    fun setPhonePortraitPreview(portrait: Boolean) {
        phonePortraitPreview = portrait
        surfaceScaler?.portraitPreview = portrait
    }
    private var encoder: H264SurfaceEncoder? = null
    private var server: CarbitServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var virtualDisplayKeepAliveJob: Job? = null

    private val logLock = Any()
    private val logBuffer = ArrayDeque<String>(MAX_LOG_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var persistentLogger: PersistentLogger? = null

    private val logListeners = mutableSetOf<(String) -> Unit>()
    var stateListener: ((CastState) -> Unit)? = null
    var errorListener: ((String) -> Unit)? = null
    var bindConflictListener: ((port: Int, message: String) -> Unit)? = null
    var displaySizeListener: ((width: Int, height: Int, isPortrait: Boolean) -> Unit)? = null

    @Volatile
    private var preConnecting = false

    @Volatile
    private var isShuttingDown = false

    /** User tapped cast and has not tapped stop. Pre-connect alone does not set this. */
    @Volatile
    private var userRequestedCast = false
    val isUserCasting: Boolean get() = userRequestedCast

    @Volatile
    private var autoReconnecting = false

    private var reconnectJob: Job? = null
    private var linkWatchJob: Job? = null
    private var controlLostJob: Job? = null
    private var boundHost: String? = null
    private var linkMissStreak = 0
    private val peerSeen = AtomicBoolean(false)
    @Volatile
    private var dashboardHuName: String = ""
    @Volatile
    private var dashboardChannel: String = ""

    val isAutoReconnecting: Boolean
        get() = autoReconnecting

    /**
     * True when BLE auto-connect is actively streaming the static standby cover to the dashboard
     * while the phone stays in portrait mode waiting for the user to tap "Start Cast".
     */
    @Volatile
    var isStandbyCasting: Boolean = false
        private set

    var castState: CastState = CastState.IDLE
        private set

    // Base landscape size negotiated with dashboard (defaults to 800x480)
    private var baseLandscapeWidth: Int = 1024
    private var baseLandscapeHeight: Int = 512
    private var currentFps: Int = 30
    private var currentBitRate: Int = 3_000_000

    var isPortraitMode: Boolean = true
        private set

    var currentWidth: Int = PORTRAIT_WIDTH
        private set

    var currentHeight: Int = PORTRAIT_HEIGHT
        private set

    val isVirtualDisplayActive: Boolean
        get() = displayManager.displayId > 0

    override fun onCreate() {
        super.onCreate()
        persistentLogger = PersistentLogger(this).also { logger ->
            val recent = logger.readRecentLines(MAX_LOG_LINES)
            synchronized(logLock) {
                logBuffer.clear()
                recent.forEach { logBuffer.addLast(it) }
            }
        }
        appPrefs = AppPrefs(this)
        p2pManager = P2pConnectionManager(this, ::emitLog)
        bleManager = DashboardBleManager(this, ::emitLog)
        displayManager = VirtualDisplayManager(this).apply { onLog = ::emitLog }
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.notify_idle)))
        DashboardNotificationListener.NotificationBridge.register { payload ->
            // Only overlay & forward real notifications while actively streaming to the dashboard
            if (castState != CastState.STREAMING) return@register
            val isCall = payload.appName.contains("来电") || payload.appName.contains("通话")
            val hhmm = payload.dateTime.takeLast(8).take(5)
            showBannerOnStream(
                appName = payload.appName,
                title = payload.title,
                content = payload.content,
                timeText = hhmm,
                isCall = isCall,
                iconPngBytes = payload.iconPngBytes,
                durationMs = if (isCall) 8_000L else 5_500L
            )
            server?.sendPhoneNotification(
                appName = payload.appName,
                title = payload.title,
                content = payload.content,
                dateTime = payload.dateTime,
                iconPngBytes = payload.iconPngBytes
            )
        }
        emitLog("--- 服务启动 (日志目录: ${getLogDirectoryPath()}) ---")
        emitLog("系统: ${VirtualDisplayManager.describeDevice()}")
        ensureLinkWatch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isShuttingDown = false
        startForeground(NOTIFICATION_ID, buildNotification(notificationTextFor(castState)))
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun addLogListener(listener: (String) -> Unit) {
        synchronized(logLock) {
            logListeners.add(listener)
        }
    }

    fun removeLogListener(listener: (String) -> Unit) {
        synchronized(logLock) {
            logListeners.remove(listener)
        }
    }

    fun getLogSnapshot(): String {
        synchronized(logLock) {
            return logBuffer.joinToString("\n")
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            logBuffer.clear()
        }
        persistentLogger?.clearTodayLog()
    }

    fun getLogDirectoryPath(): String {
        return persistentLogger?.logDirectoryPath ?: ""
    }

    fun probeDashboardCapabilities(): Boolean {
        val ok = server?.probeDashboardCapabilities() ?: false
        if (!ok) {
            emitLog("探测仪表能力失败：当前未与车机建立 10922 连接")
        }
        return ok
    }

    fun sendTestNotification(): Boolean {
        val now = Date()
        val dateTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
        val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(now)
        val iconPng = runCatching {
            val drawable = runCatching { packageManager.getApplicationIcon("com.tencent.mm") }
                .getOrElse { applicationInfo.loadIcon(packageManager) }
            val bmp = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            drawable.setBounds(0, 0, 48, 48)
            drawable.draw(canvas)
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, baos)
            baos.toByteArray()
        }.getOrNull()

        val shownOnStream = showBannerOnStream(
            appName = "微信",
            title = "测试联系人",
            content = "这是一条叠加在仪表投屏画面顶部的测试消息",
            timeText = hhmm,
            isCall = false,
            iconPngBytes = iconPng,
            durationMs = 5_500L
        )
        val sentPxc = server?.sendPhoneNotification(
            appName = "微信",
            title = "测试联系人",
            content = "这是一条叠加在仪表投屏画面顶部的测试消息",
            dateTime = dateTime,
            iconPngBytes = iconPng,
            force = true
        ) ?: false
        emitLog("触发测试横幅: 投屏叠加=$shownOnStream, PXC=$sentPxc")
        return shownOnStream || sentPxc
    }

    private fun showBannerOnStream(
        appName: String,
        title: String,
        content: String,
        timeText: String,
        isCall: Boolean,
        iconPngBytes: ByteArray?,
        durationMs: Long
    ): Boolean {
        val scaler = surfaceScaler ?: return false
        return runCatching {
            val bmp = BannerBitmapRenderer.render(
                appName = appName,
                title = title,
                content = content,
                timeText = timeText,
                isCall = isCall,
                iconPngBytes = iconPngBytes
            )
            scaler.showNotificationBanner(bmp, durationMs)
            emitLog("已在投屏画面叠加悬浮横幅 [$appName] $title: ${content.take(36)}")
            true
        }.getOrDefault(false)
    }

    fun appendExternalLog(msg: String) {
        emitLog(msg)
    }

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        surfaceScaler?.setPreviewSurface(surface)
    }

    fun startBleAutoPreConnect() {
        if (userRequestedCast || preConnecting || !appPrefs.autoPreConnect || !appPrefs.hasVehicleConfig) {
            bleManager.stopScanning()
            return
        }
        if (castState == CastState.READY || castState == CastState.STREAMING) {
            return
        }
        bleManager.startScanning(targetSsidHint = appPrefs.ssid) { detected ->
            serviceScope.launch {
                if (!appPrefs.autoPreConnect) return@launch
                if (castState == CastState.IDLE || castState == CastState.ERROR) {
                    emitLog("BLE 感应到仪表 [${detected.name}]，触发后台静默预连...")
                    preConnectDashboard(
                        dashboardIp = appPrefs.dashboardIp,
                        ssid = appPrefs.ssid
                    )
                }
            }
        }
    }

    fun stopBleAutoPreConnect() {
        bleManager.stopScanning()
    }

    /**
     * Silently pre-connects Wi-Fi Direct P2P + 10930/10922 handshake without switching
     * the user's current portrait route-planning orientation or showing a system Wi-Fi dialog.
     */
    fun preConnectDashboard(
        dashboardIp: String = appPrefs.dashboardIp,
        ssid: String = appPrefs.ssid
    ) {
        if (preConnecting || castState == CastState.CONNECTING ||
            castState == CastState.READY || castState == CastState.STREAMING
        ) {
            return
        }
        preConnecting = true

        val existingAddr = p2pManager.findLocalP2pAddress()
        if (existingAddr != null) {
            preConnecting = false
            emitLog("预连：检测到已有 p2p 网卡 IP (${existingAddr.hostAddress})，直接建立协议通道")
            val p2pNet = p2pManager.findWifiOrP2pNetwork()
            val targetIp = resolveTargetDashboardIp(dashboardIp, existingAddr, null)
            startServerAndEncoder(existingAddr, targetIp, p2pNet, isPreConnect = true)
            return
        }

        // SCF150 uses a regular Wi-Fi AP, not a Wi-Fi Direct group.
        if (ssid.isNotBlank() && !ssid.startsWith("DIRECT-", ignoreCase = true) &&
            appPrefs.passphrase.isNotBlank()) {
            acquireWakeLock()
            p2pManager.connectToDirectAp(
                ssid = ssid,
                passphrase = appPrefs.passphrase,
                onConnected = { network, localAddr, gwIp ->
                    serviceScope.launch {
                        if (!preConnecting) return@launch
                        preConnecting = false
                        val active = userRequestedCast
                        emitLog("SCF150: 已提前连接车机热点，建立投屏协议")
                        startServerAndEncoder(localAddr, resolveTargetDashboardIp(dashboardIp, localAddr, gwIp),
                            network, isPreConnect = !active)
                    }
                },
                onFailed = { reason ->
                    serviceScope.launch {
                        if (!preConnecting) return@launch
                        preConnecting = false
                        if (userRequestedCast) failCastingWithNotice("车机热点连接失败，可手动重试")
                        else { releaseWakeLock(); emitLog("SCF150 热点预连未成功: $reason") }
                    }
                }
            )
            return
        }
        if (!appPrefs.preferWifiP2p || !p2pManager.hasP2pPermission()) {
            preConnecting = false
            emitLog("预连：未启用原生 P2P 或缺少附近 Wi-Fi 权限，等待手动点击投屏")
            return
        }

        p2pManager.connectViaWifiP2p(
            ssidHint = ssid,
            timeoutMs = 10_000L,
            onConnected = { network, localAddr, gwIp ->
                preConnecting = false
                val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                serviceScope.launch {
                    if (castState == CastState.IDLE || castState == CastState.ERROR) {
                        bleManager.stopScanning()
                        startServerAndEncoder(localAddr, targetIp, network, isPreConnect = true)
                    }
                }
            },
            onFailed = { reason ->
                preConnecting = false
                emitLog("后台静默预连未完成（不影响手动投屏）: $reason")
            }
        )
    }

    private fun resolveTargetDashboardIp(
        configuredIp: String,
        localAddr: InetAddress,
        detectedGwIp: String?
    ): String {
        val resolved = P2pConnectionManager.resolveDashboardIp(configuredIp, localAddr, detectedGwIp)
        if (configuredIp.isNotBlank() && resolved != configuredIp.trim()) {
            emitLog("自动适配车机网关 IP: $resolved（原配置 ${configuredIp.trim()} 与本机 ${localAddr.hostAddress} 不在同网段）")
        }
        return resolved
    }

    fun startCasting(
        dashboardIp: String = "192.168.13.1",
        ssid: String = "",
        passphrase: String = ""
    ) {
        cancelAutoReconnect()
        userRequestedCast = true
        bleManager.stopScanning()
        if (preConnecting && ssid.isNotBlank() && !ssid.startsWith("DIRECT-", ignoreCase = true)) {
            setOrientation(false)
            acquireWakeLock()
            updateState(CastState.CONNECTING)
            emitLog("SCF150: 接续正在进行的热点预连，避免重新连接")
            return
        }
        preConnecting = false

        // Fast path: already pre-connected (either READY or streaming the standby cover)
        // -> clear standby bitmap, switch to landscape Amap & push IDR immediately!
        if (server != null && peerSeen.get() &&
            (castState == CastState.READY || (castState == CastState.STREAMING && isStandbyCasting))
        ) {
            val wasStandby = isStandbyCasting
            isStandbyCasting = false
            surfaceScaler?.setEncoderStandbyBitmap(null)
            emitLog(
                if (wasStandby) {
                    "已从待机画面切换至高德导航！立刻切横屏并推送视频流"
                } else {
                    "命中预连通道！立刻切换横屏并推送视频流"
                }
            )
            acquireWakeLock()
            if (isPortraitMode) {
                setOrientation(false)
            } else if (encoder == null) {
                val (w, h) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, false)
                reconfigureEncoderAndDisplay(w, h, currentFps, currentBitRate, keepDisplay = true)
            }
            requestImmediateKeyFrame()
            updateState(castState)
            return
        }

        isStandbyCasting = false
        surfaceScaler?.setEncoderStandbyBitmap(null)

        if (isPortraitMode) {
            setOrientation(false)
        }
        acquireWakeLock()
        updateState(CastState.CONNECTING)

        val existingAddr = p2pManager.findLocalP2pAddress()
        if (existingAddr != null) {
            val p2pNet = p2pManager.findWifiOrP2pNetwork()
            val targetIp = resolveTargetDashboardIp(dashboardIp, existingAddr, null)
            startServerAndEncoder(existingAddr, targetIp, p2pNet, isPreConnect = false)
            return
        }

        val fallbackToDirectAp: () -> Unit = {
            if (ssid.isNotBlank() && passphrase.isNotBlank()) {
                p2pManager.connectToDirectAp(
                    ssid = ssid,
                    passphrase = passphrase,
                    onConnected = { network, localAddr, gwIp ->
                        val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                        serviceScope.launch {
                            if (castState == CastState.CONNECTING || castState == CastState.READY) {
                                startServerAndEncoder(localAddr, targetIp, network, isPreConnect = false)
                            }
                        }
                    },
                    onFailed = { err ->
                        emitLog(err)
                        serviceScope.launch {
                            if (castState != CastState.IDLE) {
                                failCastingWithNotice("未连接到车机热点，可手动重试")
                            }
                        }
                    }
                )
            } else {
                emitLog("未检测到 p2p 网卡 IP 且未填写热点 SSID，回退监听 0.0.0.0")
                startServerAndEncoder(
                    InetAddress.getByName("0.0.0.0"),
                    dashboardIp,
                    p2pManager.findWifiOrP2pNetwork(),
                    isPreConnect = false
                )
            }
        }

        val isSoftApOnlySsid = ssid.isNotBlank() &&
            passphrase.isNotBlank() &&
            !ssid.startsWith("DIRECT-", ignoreCase = true)

        if (!isSoftApOnlySsid && appPrefs.preferWifiP2p && p2pManager.hasP2pPermission()) {
            p2pManager.connectViaWifiP2p(
                ssidHint = ssid,
                timeoutMs = 6_000L,
                onConnected = { network, localAddr, gwIp ->
                    val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                    serviceScope.launch {
                        if (castState == CastState.CONNECTING || castState == CastState.READY) {
                            startServerAndEncoder(localAddr, targetIp, network, isPreConnect = false)
                        }
                    }
                },
                onFailed = { p2pErr ->
                    emitLog("原生 P2P 未连通 ($p2pErr)，自动切换至车机热点直连...")
                    serviceScope.launch {
                        if (castState == CastState.CONNECTING) {
                            fallbackToDirectAp()
                        }
                    }
                }
            )
            return
        }

        fallbackToDirectAp()
    }

    private fun failCastingWithNotice(message: String) {
        server?.stop()
        server = null
        p2pManager.disconnectDirectAp()
        releaseWakeLock()
        updateState(CastState.ERROR)
        errorListener?.invoke(message)
    }

    private fun startServerAndEncoder(
        localAddr: InetAddress,
        dashboardIp: String,
        p2pNet: android.net.Network?,
        isPreConnect: Boolean = false
    ) {
        val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
        if (displayManager.displayId <= 0) {
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
        }

        server?.stop()
        val peerConnectedLogged = AtomicBoolean(false)
        var builtServer: CarbitServer? = null
        val newServer = CarbitServer(
            scope = serviceScope,
            onNegotiatedSize = { width, height, fps, bitRate ->
                serviceScope.launch {
                    if (server !== builtServer) return@launch
                    val unchanged = baseLandscapeWidth == maxOf(width, height) &&
                        baseLandscapeHeight == minOf(width, height) && currentFps == fps && currentBitRate == bitRate
                    if (unchanged && encoder != null && displayManager.displayId > 0) return@launch
                    baseLandscapeWidth = maxOf(width, height)
                    baseLandscapeHeight = minOf(width, height)
                    currentFps = fps
                    currentBitRate = bitRate
                    val (w, h) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
                    reconfigureEncoderAndDisplay(w, h, fps, bitRate, keepDisplay = true)
                }
            },
            onDashboardInfo = { huName, channel ->
                dashboardHuName = huName
                dashboardChannel = channel
            },
            onPeerConnected = peer@{
                if (server !== builtServer) return@peer
                peerSeen.set(true)
                if (peerConnectedLogged.compareAndSet(false, true)) {
                    serviceScope.launch {
                        emitLog(if (isPreConnect) "预连成功！仪表通道就绪，点开始投屏即可秒出画面" else "已发现并连接车辆设备")
                    }
                }
            },
            onStreamingChanged = stream@{ streaming ->
                if (server !== builtServer) return@stream
                serviceScope.launch {
                    if (streaming) {
                        acquireWakeLock()
                        if (!userRequestedCast && isPortraitMode) {
                            enableStandbyStream()
                        } else {
                            isStandbyCasting = false
                            surfaceScaler?.setEncoderStandbyBitmap(null)
                            if (isPortraitMode) {
                                emitLog("仪表已主动请求拉流，自动切换横屏并启动视频编码")
                                setOrientation(false)
                            } else if (encoder == null) {
                                val (w, h) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, false)
                                reconfigureEncoderAndDisplay(w, h, currentFps, currentBitRate, keepDisplay = true)
                            }
                            requestImmediateKeyFrame()
                        }
                        updateState(CastState.STREAMING)
                    } else if (server != null) {
                        isStandbyCasting = false
                        surfaceScaler?.setEncoderStandbyBitmap(null)
                        updateState(CastState.READY)
                    }
                }
            },
            onRequestKeyFrame = {
                requestImmediateKeyFrame()
            },
            onBindConflict = { port, msg ->
                serviceScope.launch {
                    if (server != null && server !== builtServer) return@launch
                    if (userRequestedCast && msg.contains("地址尚未就绪")) {
                        onCastLinkLost()
                        return@launch
                    }
                    userRequestedCast = false
                    cancelAutoReconnect()
                    server = null
                    boundHost = null
                    p2pManager.disconnectDirectAp()
                    releaseWakeLock()
                    updateState(CastState.ERROR)
                    bindConflictListener?.invoke(port, msg)
                    errorListener?.invoke(msg)
                }
            },
            onControlPlaneChanged = { up ->
                serviceScope.launch {
                    if (server === builtServer) handleControlPlaneChanged(up)
                }
            },
            onLog = ::emitLog
        )
        builtServer = newServer
        server = newServer
        peerSeen.set(false)
        val started = newServer.start(localAddr, dashboardIp, p2pNet)
        if (!started) {
            if (server === newServer) server = null
            return
        }
        boundHost = localAddr.hostAddress
        linkMissStreak = 0
        updateState(CastState.READY)
    }

    /**
     * Toggles the virtual display between landscape (e.g. 800x480 for dashboard)
     * and portrait (e.g. 480x800 for easy phone touch operation of Amap) without killing Amap.
     */
    fun toggleOrientation(): Boolean {
        setOrientation(!isPortraitMode)
        return isPortraitMode
    }

    fun setOrientation(portrait: Boolean) {
        if (portrait && userRequestedCast) return
        if (isPortraitMode == portrait && displayManager.displayId > 0) return
        isPortraitMode = portrait
        val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
        currentWidth = targetW
        currentHeight = targetH

        val label = if (isPortraitMode) "竖屏" else "横屏"
        if (!isPortraitMode) {
            isStandbyCasting = false
            surfaceScaler?.setEncoderStandbyBitmap(null)
        } else if (!isStandbyCasting) {
            // Pause pushing portrait frames to dashboard to prevent decoder glitch;
            // CarbitServer replies INT_ZERO to keep the connection alive on the last landscape frame.
            server?.clearFrameQueue()
        }
        if (displayManager.displayId > 0) {
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = true)
            val suffix = if (isPortraitMode) "（仪表暂停推流防花屏）" else "（已恢复仪表推流）"
            emitLog("已切换虚拟屏方向 -> $label (${targetW}x${targetH})$suffix")
        } else {
            emitLog("已预设虚拟屏方向 -> $label (${targetW}x${targetH})")
            displaySizeListener?.invoke(currentWidth, currentHeight, isPortraitMode)
        }
    }

    fun resetVirtualDisplay() {
        val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
        reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
        emitLog("已强制重建虚拟屏 (${targetW}x${targetH})")
    }

    private fun resolveDashboardBottomInsetPx(encHeight: Int): Int {
        val isNwg150 = dashboardHuName.contains("NWG150", ignoreCase = true) ||
            dashboardChannel == "49905" ||
            appPrefs.ssid.contains("NWG150", ignoreCase = true)
        if (!isNwg150) return 0
        // NWG150 overlays a bottom-center speedometer pill (~16% of 600px = 96px) over the cast view.
        return ((encHeight * NWG150_BOTTOM_INSET_RATIO).toInt() and 1.inv())
            .coerceIn(48, encHeight / 3)
    }

    private fun computeTargetSize(baseW: Int, baseH: Int, portrait: Boolean): Pair<Int, Int> {
        if (portrait) {
            // Native phone-grade HD portrait (960x1840 @ 400dpi -> 384x736dp)
            return PORTRAIT_WIDTH to PORTRAIT_HEIGHT
        }
        // Render landscape at 2x dashboard safe area (e.g. 1600x960 for NS125LA, 2048x1008 for NWG150)
        // so DPI stays identical across portrait/landscape and Amap lays out above bottom overlays.
        val encW = maxOf(baseW, baseH)
        val encH = minOf(baseW, baseH)
        val safeH = (encH - resolveDashboardBottomInsetPx(encH)).coerceAtLeast(240)
        return (encW * LANDSCAPE_RENDER_SCALE) to (safeH * LANDSCAPE_RENDER_SCALE)
    }

    private fun reconfigureEncoderAndDisplay(
        width: Int,
        height: Int,
        fps: Int,
        bitRate: Int,
        keepDisplay: Boolean
    ) {
        currentWidth = width
        currentHeight = height
        // Use a tablet-sized logical configuration on the landscape virtual display.
        // This helps Android 16 avoid portrait compatibility letterboxing.
        val effectiveDpi = if (width > height) minOf(UNIFIED_DPI, (height * 160 / 620).coerceAtLeast(120)) else UNIFIED_DPI

        val scaler = surfaceScaler ?: GlSurfaceScaler(width, height).also {
            surfaceScaler = it
            it.portraitPreview = phonePortraitPreview
            it.onPreviewCropChanged = { serviceScope.launch {
                displaySizeListener?.invoke(currentWidth, currentHeight, isPortraitMode)
            } }
            it.setPreviewSurface(previewSurface)
            it.encoderBackpressureCheck = {
                val s = server
                s != null && s.isStreaming && s.pendingFrameCount() >= ENCODER_BACKPRESSURE_THRESHOLD
            }
        }
        scaler.updateInputSize(width, height)
        scaler.setTargetEncoderFps(fps)
        val scalerInputSurface = scaler.inputSurface ?: return

        val oldEncoder = encoder
        val needEncoder = !isPortraitMode || isStandbyCasting
        if (needEncoder) {
            val encW = maxOf(baseLandscapeWidth, baseLandscapeHeight)
            val encH = minOf(baseLandscapeWidth, baseLandscapeHeight)
            val bottomInset = if (isStandbyCasting) 0 else resolveDashboardBottomInsetPx(encH)
            scaler.setEncoderBottomInsetPx(bottomInset)
            if (bottomInset > 0) {
                emitLog("已启用 NWG150 底部避让: bottomInset=${bottomInset}px (有效投屏区 ${encW}x${encH - bottomInset})")
            }
            val enc = H264SurfaceEncoder(encW, encH, fps, bitRate) { nal, ts, isKeyFrame ->
                if (!isPortraitMode || isStandbyCasting) {
                    server?.enqueueH264Frame(nal, ts, isKeyFrame)
                }
            }
            enc.start()
            val encSurface = enc.inputSurface
            if (encSurface != null) {
                if (isStandbyCasting) {
                    scaler.setEncoderStandbyBitmap(
                        StandbyBitmapRenderer.render(
                            width = encW,
                            height = encH,
                            footer = "${getString(R.string.app_name)} · 手机端可安心竖屏选点"
                        )
                    )
                } else {
                    scaler.setEncoderStandbyBitmap(null)
                }
                scaler.setEncoderSurface(encSurface)
                encoder = enc
                server?.prepareForKeyFrame()
            } else {
                enc.stop()
                scaler.setEncoderSurface(null)
                encoder = null
            }
        } else {
            scaler.setEncoderStandbyBitmap(null)
            scaler.setEncoderSurface(null)
            encoder = null
        }

        val dispId = if (keepDisplay && displayManager.displayId > 0) {
            displayManager.resizeOrCreateDisplay(width, height, effectiveDpi, scalerInputSurface)
        } else {
            displayManager.createDisplay(width, height, effectiveDpi, scalerInputSurface)
        }
        // Stop old encoder only after GlSurfaceScaler has detached its EGLSurface
        oldEncoder?.stop()

        if (dispId > 0) {
            startVirtualDisplayKeepAlive()
        }
        emitLog("VirtualDisplay 就绪 (id=$dispId, ${width}x${height}@${fps}fps, dpi=$effectiveDpi)")
        displaySizeListener?.invoke(currentWidth, currentHeight, isPortraitMode)
    }

    fun injectMotionEvent(event: android.view.MotionEvent, viewWidth: Float, viewHeight: Float): Boolean {
        val fraction = previewCropFraction
        if (fraction >= 0.99f) return displayManager.injectMotionEvent(event, viewWidth, viewHeight, currentWidth, currentHeight)
        val mapped = android.view.MotionEvent.obtain(event)
        val matrix = android.graphics.Matrix().apply {
            setScale(fraction, 1f)
            postTranslate(viewWidth * (1f - fraction) / 2f, 0f)
        }
        mapped.transform(matrix)
        return try { displayManager.injectMotionEvent(mapped, viewWidth, viewHeight, currentWidth, currentHeight) }
        finally { mapped.recycle() }
    }

    fun injectTap(x: Float, y: Float) {
        Thread { displayManager.injectTap(x, y) }.start()
    }

    fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        Thread { displayManager.injectSwipe(x1, y1, x2, y2) }.start()
    }

    fun injectBackKey() {
        Thread { displayManager.injectBackKey() }.start()
    }

    fun launchAmapOnVirtualDisplay(): Boolean {
        if (displayManager.displayId <= 0) {
            val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
        }
        val ok = displayManager.launchAppOnVirtualDisplay("com.autonavi.minimap")
        emitLog(if (ok) "已在虚拟屏启动高德地图" else "启动高德失败（请确认已安装高德并授权 Shizuku）")
        return ok
    }

    fun runScreenOffDiagnostic(onComplete: (VirtualDisplayManager.ScreenOffDiagResult) -> Unit) {
        if (!displayManager.isShizukuReady()) {
            onComplete(
                VirtualDisplayManager.ScreenOffDiagResult(
                    passed = false,
                    summary = "Shizuku 未就绪，请先授权 Shizuku 后再执行诊断。",
                    fullReport = "ERROR: Shizuku not ready"
                )
            )
            return
        }
        val needInit = displayManager.displayId <= 0
        if (needInit) {
            val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
            displayManager.launchAppOnVirtualDisplay("com.autonavi.minimap")
        }
        acquireWakeLock()
        emitLog("开始执行息屏投屏诊断（将自动息屏 4 秒后唤醒）...")
        serviceScope.launch(Dispatchers.IO) {
            if (needInit) {
                delay(1500)
            }
            val result = displayManager.runScreenOffDiagnostic()
            serviceScope.launch(Dispatchers.Main) {
                onComplete(result)
            }
        }
    }

    fun isShizukuReady(): Boolean = displayManager.isShizukuReady()

    /**
     * Stops dashboard connection and video streaming while keeping the local VirtualDisplay
     * and Amap preview alive so the user can manually cancel/retry without losing routes.
     */
    fun stopCasting(releaseDisplay: Boolean = false, blocking: Boolean = false) {
        userRequestedCast = false
        isStandbyCasting = false
        cancelAutoReconnect()
        boundHost = null
        linkMissStreak = 0
        preConnecting = false
        bleManager.stopScanning()
        server?.stop()
        server = null
        surfaceScaler?.setEncoderStandbyBitmap(null)
        surfaceScaler?.setEncoderSurface(null)
        encoder?.stop()
        encoder = null
        p2pManager.disconnectDirectAp()
        releaseWakeLock()
        if (releaseDisplay) {
            stopVirtualDisplayKeepAlive()
            displayManager.release(blocking = blocking)
            surfaceScaler?.release()
            surfaceScaler = null
        }
        updateState(CastState.IDLE)
        emitLog(if (releaseDisplay) "投屏服务与虚拟屏已停止" else "已手动停止投屏连接")
    }

    private fun startVirtualDisplayKeepAlive() {
        if (virtualDisplayKeepAliveJob?.isActive == true) return
        virtualDisplayKeepAliveJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive && displayManager.displayId > 0) {
                displayManager.keepVirtualDisplayAwake()
                delay(VIRTUAL_DISPLAY_KEEPALIVE_MS)
            }
        }
    }

    private fun stopVirtualDisplayKeepAlive() {
        virtualDisplayKeepAliveJob?.cancel()
        virtualDisplayKeepAliveJob = null
    }

    private fun acquireWakeLock() {
        runCatching {
            val existing = wakeLock
            if (existing == null || !existing.isHeld) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NS125LA:CastWakeLock").apply {
                        setReferenceCounted(false)
                        acquire(WAKE_LOCK_TIMEOUT_MS)
                    }
                    emitLog("已开启后台 CPU 防休眠锁 (WakeLock)")
                }
            }
        }
        runCatching {
            val existingWifi = wifiLock
            if (existingWifi == null || !existingWifi.isHeld) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(mode, "NS125LA:CastWifiLock").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    emitLog("已开启低延迟 Wi-Fi 防休眠锁 (WifiLock)")
                }
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
            wakeLock = null
        }
        runCatching {
            wifiLock?.let { wfl ->
                if (wfl.isHeld) wfl.release()
            }
            wifiLock = null
        }
    }

    private fun enableStandbyStream() {
        isStandbyCasting = true
        val encW = maxOf(baseLandscapeWidth, baseLandscapeHeight)
        val encH = minOf(baseLandscapeWidth, baseLandscapeHeight)
        val scaler = surfaceScaler ?: GlSurfaceScaler(currentWidth, currentHeight).also {
            surfaceScaler = it
            it.portraitPreview = phonePortraitPreview
            it.onPreviewCropChanged = { serviceScope.launch {
                displaySizeListener?.invoke(currentWidth, currentHeight, isPortraitMode)
            } }
            it.setPreviewSurface(previewSurface)
            it.encoderBackpressureCheck = {
                val s = server
                s != null && s.isStreaming && s.pendingFrameCount() >= ENCODER_BACKPRESSURE_THRESHOLD
            }
        }
        scaler.setTargetEncoderFps(currentFps)
        scaler.setEncoderStandbyBitmap(
            StandbyBitmapRenderer.render(
                width = encW,
                height = encH,
                footer = "${getString(R.string.app_name)} · 手机端可安心竖屏选点"
            )
        )

        if (encoder == null) {
            val enc = H264SurfaceEncoder(encW, encH, currentFps, currentBitRate) { nal, ts, isKeyFrame ->
                if (!isPortraitMode || isStandbyCasting) {
                    server?.enqueueH264Frame(nal, ts, isKeyFrame)
                }
            }
            enc.start()
            val encSurface = enc.inputSurface
            if (encSurface != null) {
                scaler.setEncoderSurface(encSurface)
                encoder = enc
                server?.prepareForKeyFrame()
            } else {
                enc.stop()
                scaler.setEncoderSurface(null)
                encoder = null
            }
        } else {
            server?.prepareForKeyFrame()
        }
        requestImmediateKeyFrame()
        emitLog("BLE 预连已向仪表推送固定待机画面 (${encW}x${encH})，手机保持竖屏选点，点击「开始投屏」即可秒切高德")
    }

    private fun notificationTextFor(state: CastState): String = when {
        autoReconnecting && (state == CastState.CONNECTING || state == CastState.READY) ->
            "投屏已断开 · 挂断电话后自动恢复"
        isStandbyCasting && state == CastState.STREAMING ->
            "已自动连接仪表（待机画面）· 点开始投屏切高德"
        state == CastState.IDLE -> getString(R.string.notify_idle)
        state == CastState.CONNECTING -> "正在搜索并连接车机…"
        state == CastState.READY -> "协议服务运行中 · 等待仪表拉流"
        state == CastState.STREAMING -> getString(R.string.notify_streaming)
        state == CastState.ERROR -> "未找到车辆设备 · 请启动车辆后重试"
        else -> getString(R.string.notify_idle)
    }

    private fun ensureLinkWatch() {
        if (linkWatchJob?.isActive == true) return
        linkWatchJob = serviceScope.launch {
            while (isActive) {
                delay(CastLinkRecovery.WATCH_INTERVAL_MS)
                if (!userRequestedCast || autoReconnecting) {
                    linkMissStreak = 0
                    continue
                }
                if (castState != CastState.READY && castState != CastState.STREAMING) {
                    linkMissStreak = 0
                    continue
                }
                val host = boundHost
                if (!CastLinkRecovery.isBindAddressWatchable(host)) {
                    linkMissStreak = 0
                    continue
                }
                val up = p2pManager.isLocalAddressUp(host)
                linkMissStreak = CastLinkRecovery.nextMissStreak(linkMissStreak, up)
                if (CastLinkRecovery.shouldReconnect(linkMissStreak)) {
                    linkMissStreak = 0
                    emitLog("本机投屏地址 $host 已消失，准备自动重连")
                    onCastLinkLost()
                }
            }
        }
    }

    private fun handleControlPlaneChanged(up: Boolean) {
        if (up) {
            peerSeen.set(true)
            controlLostJob?.cancel()
            controlLostJob = null
            return
        }
        peerSeen.set(false)
        if (!userRequestedCast || autoReconnecting) return
        if (castState != CastState.READY && castState != CastState.STREAMING) return
        controlLostJob?.cancel()
        controlLostJob = serviceScope.launch {
            delay(CastLinkRecovery.CONTROL_LOST_GRACE_MS)
            if (!userRequestedCast || autoReconnecting) return@launch
            if (castState != CastState.READY && castState != CastState.STREAMING) return@launch
            emitLog("SCF150: 控制通道未在宽限期内恢复，启动自动重连")
            onCastLinkLost()
        }
    }

    private fun onCastLinkLost() {
        if (!userRequestedCast || autoReconnecting || isShuttingDown) return
        autoReconnecting = true
        linkMissStreak = 0
        controlLostJob?.cancel()
        emitLog("投屏链路已断开，开始自动重连")
        detachServer()
        updateState(CastState.CONNECTING)

        val dashboardIp = appPrefs.dashboardIp
        val ssid = appPrefs.ssid
        val passphrase = appPrefs.passphrase
        reconnectJob = serviceScope.launch {
            val deadline = SystemClock.elapsedRealtime() + CastLinkRecovery.MAX_WINDOW_MS
            var attempt = 0
            var restored = false
            try {
                while (isActive && userRequestedCast && SystemClock.elapsedRealtime() < deadline) {
                    attempt++
                    emitLog("自动重连第 $attempt 次")
                    if (attemptReconnect(dashboardIp, ssid, passphrase)) {
                        restored = true
                        break
                    }
                    if (!userRequestedCast || !isActive) break
                    delay(CastLinkRecovery.retryDelayMs(attempt))
                }
            } finally {
                reconnectJob = null
                if (restored) {
                    autoReconnecting = false
                    updateState(castState)
                    emitLog("自动重连成功，已恢复投屏通道")
                } else if (userRequestedCast && isActive) {
                    autoReconnecting = false
                    userRequestedCast = false
                    detachServer()
                    p2pManager.dropP2pGroup()
                    releaseWakeLock()
                    updateState(CastState.ERROR)
                    emitLog("自动重连超时，请再点一次投屏")
                    errorListener?.invoke("自动重连未成功，请再点一次投屏")
                }
            }
        }
    }

    private suspend fun attemptReconnect(dashboardIp: String, ssid: String, passphrase: String): Boolean {
        peerSeen.set(false)
        if (isPortraitMode) {
            setOrientation(false)
        }
        acquireWakeLock()
        updateState(CastState.CONNECTING)

        val existing = p2pManager.findLocalP2pAddress()
        val linked = when {
            existing != null -> {
                val targetIp = resolveTargetDashboardIp(dashboardIp, existing, null)
                startServerAndEncoder(existing, targetIp, p2pManager.findWifiOrP2pNetwork(), isPreConnect = false)
                server != null
            }
            ssid.isNotBlank() && passphrase.isNotBlank() &&
                !ssid.startsWith("DIRECT-", ignoreCase = true) -> {
                connectApAndServe(dashboardIp, ssid, passphrase)
            }
            appPrefs.preferWifiP2p && p2pManager.hasP2pPermission() -> {
                connectP2pAndServe(dashboardIp, ssid) ||
                    (userRequestedCast && ssid.isNotBlank() && passphrase.isNotBlank() &&
                        connectApAndServe(dashboardIp, ssid, passphrase))
            }
            ssid.isNotBlank() && passphrase.isNotBlank() -> {
                connectApAndServe(dashboardIp, ssid, passphrase)
            }
            else -> false
        }
        if (!linked || !userRequestedCast) {
            detachServer()
            p2pManager.disconnectDirectAp()
            p2pManager.dropP2pGroup()
            return false
        }
        if (awaitDashboardPeer(boundHost)) {
            return true
        }
        detachServer()
        p2pManager.disconnectDirectAp()
        p2pManager.dropP2pGroup()
        return false
    }

    private suspend fun connectP2pAndServe(dashboardIp: String, ssid: String): Boolean {
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { p2pManager.cancelWifiP2pAttempt() }
            p2pManager.connectViaWifiP2p(
                ssidHint = ssid,
                timeoutMs = CastLinkRecovery.P2P_ATTEMPT_TIMEOUT_MS,
                onConnected = { network, localAddr, gwIp ->
                    if (!userRequestedCast || !cont.isActive) {
                        if (cont.isActive) cont.resume(false)
                        return@connectViaWifiP2p
                    }
                    val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                    startServerAndEncoder(localAddr, targetIp, network, isPreConnect = false)
                    if (cont.isActive) cont.resume(server != null)
                },
                onFailed = { reason ->
                    emitLog("自动重连暂未连上 ($reason)")
                    if (cont.isActive) cont.resume(false)
                }
            )
        }
    }

    private suspend fun connectApAndServe(dashboardIp: String, ssid: String, passphrase: String): Boolean {
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { p2pManager.disconnectDirectAp() }
            p2pManager.connectToDirectAp(
                ssid = ssid,
                passphrase = passphrase,
                onConnected = { network, localAddr, gwIp ->
                    if (!userRequestedCast || !cont.isActive) {
                        if (cont.isActive) cont.resume(false)
                        return@connectToDirectAp
                    }
                    val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                    startServerAndEncoder(localAddr, targetIp, network, isPreConnect = false)
                    if (cont.isActive) cont.resume(server != null)
                },
                onFailed = { reason ->
                    emitLog("自动重连暂未连上 ($reason)")
                    if (cont.isActive) cont.resume(false)
                }
            )
        }
    }

    private suspend fun awaitDashboardPeer(host: String?): Boolean {
        val deadline = SystemClock.elapsedRealtime() + CastLinkRecovery.PEER_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!userRequestedCast) return false
            if (peerSeen.get()) return true
            if (CastLinkRecovery.isBindAddressWatchable(host) && !p2pManager.isLocalAddressUp(host)) {
                return false
            }
            delay(400)
        }
        return peerSeen.get()
    }

    private fun detachServer() {
        val dying = server
        server = null
        boundHost = null
        dying?.stop()
    }

    private fun cancelAutoReconnect() {
        autoReconnecting = false
        controlLostJob?.cancel()
        controlLostJob = null
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun updateState(newState: CastState) {
        castState = newState
        if (!isShuttingDown) {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, buildNotification(notificationTextFor(newState)))
            }
        }
        serviceScope.launch {
            stateListener?.invoke(newState)
        }
    }

    private fun requestImmediateKeyFrame() {
        encoder?.requestSyncFrame()
        surfaceScaler?.requestRedrawToEncoder()
    }

    private fun emitLog(msg: String) {
        val entry = "[${timeFormat.format(Date())}] $msg"
        val snapshotListeners: List<(String) -> Unit>
        synchronized(logLock) {
            if (logBuffer.size >= MAX_LOG_LINES) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(entry)
            snapshotListeners = logListeners.toList()
        }
        persistentLogger?.appendLine(entry)
        snapshotListeners.forEach { it.invoke(entry) }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun removeForegroundNotification() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    /**
     * Shuts down casting, virtual display, foreground notification, and stops the service.
     * Used when the user swipes the app away from recents or exits while idle.
     */
    fun shutdownAndStopSelf() {
        isShuttingDown = true
        bleManager.stopScanning()
        stopCasting(releaseDisplay = true, blocking = true)
        removeForegroundNotification()
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // User explicitly swiped/killed the app from recents: tear down everything
        // synchronously (including VirtualDisplay & Amap) and remove foreground notification.
        shutdownAndStopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isShuttingDown = true
        bleManager.stopScanning()
        DashboardNotificationListener.NotificationBridge.unregister()
        stopCasting(releaseDisplay = true, blocking = true)
        removeForegroundNotification()
        persistentLogger?.close()
        persistentLogger = null
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "ns125la_cast"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_LOG_LINES = 500
        private const val ENCODER_BACKPRESSURE_THRESHOLD = 2
        private const val NWG150_BOTTOM_INSET_RATIO = 0.16f
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val VIRTUAL_DISPLAY_KEEPALIVE_MS = 15_000L

        private const val PORTRAIT_WIDTH = 960
        private const val PORTRAIT_HEIGHT = 1840
        private const val LANDSCAPE_RENDER_SCALE = 2
        // Must stay identical across portrait/landscape so VirtualDisplay.resize()
        // never triggers CONFIG_DENSITY (which recreates Amap's Activity and aborts navigation).
        private const val UNIFIED_DPI = 400
    }
}
