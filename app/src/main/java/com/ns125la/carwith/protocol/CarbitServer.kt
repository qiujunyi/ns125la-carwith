package com.ns125la.carwith.protocol

import android.net.Network
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Implements the EasyConnection/Carbit server stack:
 *  - Outbound handshake to dashboard:10930
 *  - Local TCP servers on 10922 (PXC), 10921 (RV Ctrl), 10920 (RV Data)
 */
class CarbitServer(
    private val scope: CoroutineScope,
    private val onNegotiatedSize: (width: Int, height: Int, fps: Int, bitRate: Int) -> Unit,
    private val onDashboardInfo: (huName: String, channel: String) -> Unit = { _, _ -> },
    private val onPeerConnected: () -> Unit = {},
    private val onStreamingChanged: (Boolean) -> Unit = {},
    private val onRequestKeyFrame: () -> Unit = {},
    private val onBindConflict: (port: Int, message: String) -> Unit = { _, _ -> },
    private val onControlPlaneChanged: (Boolean) -> Unit = {},
    private val onLog: (String) -> Unit
) {
    private data class EncodedFrame(
        val data: ByteArray,
        val timestampMs: Long,
        val isKeyFrame: Boolean
    )

    @Volatile private var configuredAtMs = 0L
    private val firstFrameSent = AtomicBoolean(false)
    private val frameQueue = LinkedBlockingQueue<EncodedFrame>(MAX_QUEUE_FRAMES)
    private val activeControlSockets = mutableSetOf<Socket>()
    private val activeDataSockets = mutableSetOf<Socket>()
    private val pxcWriteLock = Any()

    @Volatile
    private var activePxcOutput: java.io.OutputStream? = null

    @Volatile
    var isDashboardNotifyEnabled: Boolean = false
        private set

    private var pxcServer: ServerSocket? = null
    private var rvCtrlServer: ServerSocket? = null
    private var rvDataServer: ServerSocket? = null
    private var jobs = mutableListOf<Job>()

    @Volatile
    var isStreaming = false
        private set

    @Volatile
    private var isMovieMode = false

    @Volatile
    private var awaitingKeyFrame = true

    private val overflowDropCount = AtomicInteger(0)
    private val controlClients = AtomicInteger(0)

    @Volatile
    private var lastDropLogMs = 0L

    fun pendingFrameCount(): Int = frameQueue.size

    fun enqueueH264Frame(nalBytes: ByteArray, timestampMs: Long, isKeyFrame: Boolean) {
        if (!isStreaming) return

        if (awaitingKeyFrame) {
            if (!isKeyFrame) return
            awaitingKeyFrame = false
        }

        val frame = EncodedFrame(nalBytes, timestampMs, isKeyFrame)
        if (!frameQueue.offer(frame)) {
            val drops = overflowDropCount.incrementAndGet()
            frameQueue.clear()
            if (isKeyFrame) {
                // New frame is already an IDR keyframe; safe to restart reference chain immediately.
                frameQueue.offer(frame)
            } else {
                // Dropping P-frames breaks H.264 reference chain -> drop until next IDR and request one now.
                awaitingKeyFrame = true
                onRequestKeyFrame()
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastDropLogMs >= 3000L) {
                lastDropLogMs = now
                onLog("帧队列溢出丢帧 (累计=$drops)，已触发 IDR 关键帧恢复防花屏")
            }
        }
    }

    fun prepareForKeyFrame() {
        frameQueue.clear()
        awaitingKeyFrame = true
        onRequestKeyFrame()
    }

    fun clearFrameQueue() {
        frameQueue.clear()
        awaitingKeyFrame = true
    }

    fun start(
        localP2pAddr: InetAddress,
        dashboardIp: String = "192.168.13.1",
        p2pNetwork: Network? = null
    ): Boolean {
        stop()

        // 1. Start local listeners on 10922, 10921, 10920 with SO_REUSEADDR
        var bindingPort = RvProtocol.PORT_PXC_CTRL
        try {
            bindingPort = RvProtocol.PORT_PXC_CTRL
            pxcServer = openReusableServerSocket(localP2pAddr, RvProtocol.PORT_PXC_CTRL)
            bindingPort = RvProtocol.PORT_RV_CTRL
            rvCtrlServer = openReusableServerSocket(localP2pAddr, RvProtocol.PORT_RV_CTRL)
            bindingPort = RvProtocol.PORT_RV_DATA
            rvDataServer = openReusableServerSocket(localP2pAddr, RvProtocol.PORT_RV_DATA)
        } catch (e: BindException) {
            stop()
            val msg = if (e.message.orEmpty().contains("EADDRNOTAVAIL")) "车机网络地址尚未就绪: $bindingPort" else "监听端口 $bindingPort 失败: ${e.message}"
            onLog("BindException on port $bindingPort: ${e.message}")
            onBindConflict(bindingPort, msg)
            return false
        } catch (e: Exception) {
            stop()
            val msg = "监听端口 $bindingPort 失败: ${e.message}"
            onLog(msg)
            onBindConflict(bindingPort, msg)
            return false
        }
        onLog("Listening on ${localP2pAddr.hostAddress}: 10922 / 10921 / 10920")

        jobs += scope.launch(Dispatchers.IO) { acceptPxcLoop() }
        jobs += scope.launch(Dispatchers.IO) { acceptRvCtrlLoop() }
        jobs += scope.launch(Dispatchers.IO) { acceptRvDataLoop() }

        // 2. Connect to dashboard:10930 for pre-handshake
        jobs += scope.launch(Dispatchers.IO) {
            perform10930Handshake(dashboardIp, p2pNetwork)
        }
        return true
    }

    private fun openReusableServerSocket(bindAddr: InetAddress, port: Int): ServerSocket {
        // Android may publish DHCP link properties before the address is bindable.
        repeat(6) { attempt ->
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(bindAddr, port), 4)
                return socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                if (e !is BindException || !e.message.orEmpty().contains("EADDRNOTAVAIL") || attempt == 5) throw e
                onLog("SCF150: 本机地址尚未就绪，重试绑定 $port (${attempt + 1}/5)")
                SystemClock.sleep(100)
            }
        }
        error("Unable to bind $port")
    }

    fun stop() {
        val wasStreaming = isStreaming
        isStreaming = false
        isMovieMode = false
        awaitingKeyFrame = true
        if (wasStreaming) onStreamingChanged(false)
        jobs.forEach { it.cancel() }
        jobs.clear()
        synchronized(pxcWriteLock) {
            activePxcOutput = null
        }
        isDashboardNotifyEnabled = false
        synchronized(activeControlSockets) {
            activeControlSockets.forEach { runCatching { it.close() } }
            activeControlSockets.clear()
        }
        synchronized(activeDataSockets) {
            activeDataSockets.forEach { runCatching { it.close() } }
            activeDataSockets.clear()
        }
        runCatching { pxcServer?.close() }
        runCatching { rvCtrlServer?.close() }
        runCatching { rvDataServer?.close() }
        pxcServer = null
        rvCtrlServer = null
        rvDataServer = null
        frameQueue.clear()
    }

    private fun perform10930Handshake(dashboardIp: String, network: Network?) {
        val maxAttempts = 3
        for (attempt in 1..maxAttempts) {
            try {
                val sock = Socket()
                network?.bindSocket(sock)
                sock.connect(InetSocketAddress(dashboardIp, RvProtocol.PORT_MDNS_HANDSHAKE), 3000)
                sock.soTimeout = 5000
                val json = JSONObject().apply {
                    put("phoneType", "Android")
                    put("packageName", "com.sundirohonda.app")
                }.toString()
                val req = CmdBaseHead(
                    CmdBaseHead.CMD_MDNS_HANDSHAKE_REQ,
                    json.toByteArray(StandardCharsets.UTF_8)
                )
                req.writeTo(sock.getOutputStream())
                val rly = CmdBaseHead.readFrom(sock.getInputStream())
                val rlyStr = String(rly.payload, StandardCharsets.UTF_8)
                onLog("10930 handshake OK: $rlyStr")
                onPeerConnected()
                sock.close()
                return
            } catch (e: Exception) {
                onLog("10930 handshake error ($attempt/$maxAttempts): ${e.message}")
                Log.e(TAG, "10930 handshake error", e)
                if (attempt < maxAttempts) {
                    runCatching { Thread.sleep(600) }
                }
            }
        }
    }

    private fun CoroutineScope.acceptPxcLoop() {
        while (isActive) {
            val client = runCatching { pxcServer?.accept() }.getOrNull() ?: break
            launch(Dispatchers.IO) { handlePxcClient(client) }
        }
    }

    /**
     * Actively sends read-only ECP_P2C_QUERY_* probes over the active 10922 PXC channel
     * so we can see in logs whether the NS125LA firmware supports themes, wallpapers, etc.
     */
    fun probeDashboardCapabilities(): Boolean {
        val out = synchronized(pxcWriteLock) { activePxcOutput } ?: return false
        scope.launch(Dispatchers.IO) {
            val probes = listOf(
                0x00020530 to "QUERY_THEME_INFO",
                0x00020510 to "QUERY_WALLPAPER_INFO",
                0x00020570 to "QUERY_AI_PET_INFO"
            )
            onLog("开始探测仪表能力 (${probes.size} 项)...")
            for ((cmdId, label) in probes) {
                try {
                    synchronized(pxcWriteLock) {
                        if (activePxcOutput !== out) return@launch
                        CmdBaseHead(cmdId).writeTo(out)
                    }
                    onLog("PXC probe sent 0x%08X ($label)".format(cmdId))
                    Thread.sleep(150)
                } catch (e: Exception) {
                    onLog("PXC probe $label 失败: ${e.message}")
                    break
                }
            }
        }
        return true
    }

    /**
     * Pushes a phone notification (WeChat / incoming call) to the NS125LA dashboard
     * using OEM command ECP_P2C_PHONE_NOTIFICATION_MESSAGE (0x00020420).
     */
    fun sendPhoneNotification(
        appName: String,
        title: String,
        content: String,
        dateTime: String,
        iconPngBytes: ByteArray? = null,
        force: Boolean = false
    ): Boolean {
        val out = synchronized(pxcWriteLock) { activePxcOutput } ?: return false
        if (!force && !isDashboardNotifyEnabled) return false
        val payload = buildPhoneNotificationPayload(appName, title, content, dateTime, iconPngBytes)
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(pxcWriteLock) {
                    if (activePxcOutput !== out) return@launch
                    CmdBaseHead(CMD_P2C_PHONE_NOTIFICATION_MESSAGE, payload).writeTo(out)
                }
                onLog("已推送通知到仪表 [$appName] $title: ${content.take(40)} (icon=${iconPngBytes?.size ?: 0}B)")
            } catch (e: Exception) {
                onLog("推送通知到仪表失败: ${e.message}")
            }
        }
        return true
    }

    private fun handlePxcClient(sock: Socket) {
        onLog("PXC client connected: ${sock.inetAddress.hostAddress}")
        onPeerConnected()
        val output = sock.getOutputStream()
        try {
            synchronized(activeControlSockets) { activeControlSockets.add(sock) }
            trackControlClient(alive = true)
            sock.keepAlive = true
            sock.tcpNoDelay = true
            val input = sock.getInputStream()
            var isFirstPacket = true
            while (true) {
                val cmd = CmdBaseHead.readFrom(input)
                val hexCmd = "0x%08X".format(cmd.cmdType)
                val isJsonOrText = cmd.payload.isNotEmpty() &&
                    (cmd.payload[0] == '{'.code.toByte() || cmd.payload[0] == '['.code.toByte())
                val preview = if (isJsonOrText) {
                    String(cmd.payload, StandardCharsets.UTF_8).take(4096)
                } else {
                    "len=${cmd.payload.size}"
                }
                if (cmd.cmdType != CmdBaseHead.CMD_HEARTBEAT && cmd.cmdType != CmdBaseHead.CMD_R2A_SCREEN_TOUCH) {
                    onLog("PXC recv $hexCmd ($preview)")
                }

                if (isFirstPacket && cmd.cmdType != CmdBaseHead.CMD_HEARTBEAT && (cmd.cmdType and 0x0000FFFF) == 0) {
                    isFirstPacket = false
                    if (cmd.cmdType == CMD_PXC_P2C_CHANNEL_INIT) {
                        synchronized(pxcWriteLock) { activePxcOutput = output }
                        onLog("PXC P2C 主动推送通道就绪 (0x00020000)")
                    }
                    val ackCmd = cmd.cmdType + 1
                    synchronized(pxcWriteLock) { CmdBaseHead(ackCmd).writeTo(output) }
                    onLog("PXC connect ack 0x%08X".format(ackCmd))
                    continue
                }
                isFirstPacket = false

                when (cmd.cmdType) {
                    CmdBaseHead.CMD_HEARTBEAT -> {
                        synchronized(pxcWriteLock) {
                            CmdBaseHead(CmdBaseHead.CMD_HEARTBEAT + 1).writeTo(output)
                        }
                    }
                    CMD_PXC_UNSUPPORT -> {
                        onLog("PXC: dashboard replied UNSUPPORT (0x80000010)")
                    }
                    0x00010010 -> { // ECP_C2P_CLIENT_INFO -> 0x00010011 with phone JSON + RSA HUID
                        runCatching {
                            val reqJson = JSONObject(String(cmd.payload, StandardCharsets.UTF_8))
                            val huName = reqJson.optString("HUName", "")
                            val channel = reqJson.optString("channel", "")
                            onDashboardInfo(huName, channel)
                        }
                        val replyBytes = buildClientInfoReply(cmd.payload)
                        synchronized(pxcWriteLock) {
                            CmdBaseHead(0x00010011, replyBytes).writeTo(output)
                        }
                        onLog("PXC ack 0x00010011 (len=${replyBytes.size})")
                    }
                    CMD_C2P_CHECK_SN -> {
                        synchronized(pxcWriteLock) {
                            CmdBaseHead(CMD_C2P_CHECK_SN + 1).writeTo(output)
                        }
                        val sn = runCatching {
                            JSONObject(String(cmd.payload, StandardCharsets.UTF_8)).optString("sn", "")
                        }.getOrDefault("")
                        onLog("PXC ack 0x000103E1 (sn=$sn) -> 立即回复 SN 校验通过以消除 10s 等待")
                        sendCheckSnResult(sn)
                    }
                    CMD_C2P_QUERY_TIME -> {
                        val timeBytes = buildQueryTimeReply()
                        synchronized(pxcWriteLock) {
                            CmdBaseHead(CMD_C2P_QUERY_TIME + 1, timeBytes).writeTo(output)
                        }
                        onLog("PXC ack 0x00010451 (已同步手机时间至仪表)")
                    }
                    CMD_C2P_REQUEST_PHONE_NOTIFY -> {
                        val enabled = runCatching {
                            JSONObject(String(cmd.payload, StandardCharsets.UTF_8)).optInt("enabled", 0) == 1
                        }.getOrDefault(false)
                        isDashboardNotifyEnabled = enabled
                        synchronized(pxcWriteLock) {
                            CmdBaseHead(CMD_C2P_REQUEST_PHONE_NOTIFY + 1).writeTo(output)
                        }
                        onLog("仪表消息推送开关 -> enabled=$enabled (已回复 0x00010741)")
                    }
                    CmdBaseHead.CMD_R2A_MIRROR_START -> {
                        onLog("PXC: MIRROR_START")
                    }
                    CmdBaseHead.CMD_R2A_MIRROR_STOP -> {
                        onLog("PXC: MIRROR_STOP")
                        isStreaming = false
                        onStreamingChanged(false)
                    }
                    CmdBaseHead.CMD_R2A_RVINFO -> {
                        onLog("PXC: RVINFO")
                    }
                    CmdBaseHead.CMD_R2A_SCREEN_TOUCH -> {
                        // No reply per ReceiveCmdProcessor.needReceiveReply
                    }
                    else -> {
                        if (needReceiveReply(cmd.cmdType)) {
                            val ackCmd = cmd.cmdType + 1
                            synchronized(pxcWriteLock) { CmdBaseHead(ackCmd).writeTo(output) }
                            onLog("PXC ack 0x%08X".format(ackCmd))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            onLog("PXC client closed: ${e.message}")
        } finally {
            synchronized(activeControlSockets) { activeControlSockets.remove(sock) }
            trackControlClient(alive = false)
            synchronized(pxcWriteLock) {
                if (activePxcOutput === output) activePxcOutput = null
            }
            runCatching { sock.close() }
        }
    }

    private fun trackControlClient(alive: Boolean) {
        val left = if (alive) controlClients.incrementAndGet() else controlClients.decrementAndGet()
        if (alive && left == 1) {
            runCatching { onControlPlaneChanged(true) }
        } else if (!alive && left <= 0) {
            controlClients.set(0)
            runCatching { onControlPlaneChanged(false) }
        }
    }

    private fun CoroutineScope.acceptRvCtrlLoop() {
        while (isActive) {
            val client = runCatching { rvCtrlServer?.accept() }.getOrNull() ?: break
            launch(Dispatchers.IO) { handleRvCtrlClient(client) }
        }
    }

    private fun handleRvCtrlClient(sock: Socket) {
        onLog("RV Ctrl connected: ${sock.inetAddress.hostAddress}")
        onPeerConnected()
        try {
            trackControlClient(alive = true)
            sock.tcpNoDelay = true
            val input = sock.getInputStream()
            val output = sock.getOutputStream()

            while (true) {
                val req = RvProtocol.ReqBase.readFrom(input)
                val payload = if (req.cmdLength > 0) {
                    RvProtocol.readFully(input, req.cmdLength.toInt() and 0xFFFF)
                } else ByteArray(0)

                when (req.cmdType) {
                    RvProtocol.REQ_RV_CONFIG_CAPTURE -> {
                        val cfg = RvProtocol.ReqConfigCapture.parse(payload)
                        val width = if (cfg.realDeviceWidth > 0) cfg.realDeviceWidth.toInt() else 1024
                        val height = if (cfg.realDeviceHeight > 0) cfg.realDeviceHeight.toInt() else 512
                        // NS125LA reports rawWantFps=0 in NormalMode (pull-per-frame ~22-25fps);
                        // default to 24fps instead of 30fps to match dashboard pace & cut heat/drops.
                        val fps = if (cfg.wantFps in 10..60) cfg.wantFps else 30
                        val bitRate = if (cfg.bitRate > 100_000) cfg.bitRate else 3_000_000
                        isMovieMode = false
                        onLog(
                            "RV ConfigCapture: ${width}x${height} @${fps}fps " +
                                "(rawWantFps=${cfg.wantFps}, br=$bitRate, extProto=${cfg.supportExtendProtocol})"
                        )
                        configuredAtMs = SystemClock.elapsedRealtime()
                        onNegotiatedSize(width, height, fps, bitRate)

                        val rly = RvProtocol.RlyConfigCapture(
                            encoder = RvProtocol.ENCODER_MEDIACODEC,
                            captureWidth = width.toShort(),
                            captureHeight = height.toShort(),
                            supportExtendProtocol = cfg.supportExtendProtocol
                        ).toByteArray()
                        output.write(RvProtocol.buildCtrlPacket(RvProtocol.RLY_RV_CONFIG_CAPTURE, req.cmdToken, rly))
                        output.flush()
                        sendSwitchFront()
                    }
                    RvProtocol.REQ_CONFIG_CAPTURE_EXTEND -> {
                        val reqStr = String(payload, StandardCharsets.UTF_8)
                        val reqJson = runCatching { JSONObject(reqStr) }.getOrNull()
                        val supportFunc = reqJson?.optInt("supportFunction", 0) ?: 0
                        isMovieMode = false
                        val replyObj = JSONObject().apply {
                            put("state", 0)
                            put("supportFunction", supportFunc and 1.inv())
                            if (reqJson?.has("viewAreaConfig") == true) {
                                put("viewAreaConfig", JSONObject().put("state", 0))
                            }
                        }
                        onLog("RV ConfigExtend: supportFunction=$supportFunc, movieMode=$isMovieMode, req=${reqStr.take(1000)}")
                        val rlyJson = replyObj.toString().toByteArray(StandardCharsets.UTF_8)
                        output.write(RvProtocol.buildCtrlPacket(RvProtocol.RLY_CONFIG_CAPTURE_EXTEND, req.cmdToken, rlyJson))
                        output.flush()
                    }
                    RvProtocol.REQ_RV_DATA_START -> {
                        onLog("RV DataStart received -> streaming active (movieMode=$isMovieMode, configWaitMs=${if (configuredAtMs > 0L) SystemClock.elapsedRealtime() - configuredAtMs else -1L})")
                        firstFrameSent.set(false)
                        overflowDropCount.set(0)
                        frameQueue.clear()
                        awaitingKeyFrame = true
                        isStreaming = true
                        onRequestKeyFrame()
                        onStreamingChanged(true)
                        output.write(RvProtocol.buildCtrlPacket(RvProtocol.RLY_RV_DATA_START, req.cmdToken))
                        output.flush()
                    }
                    else -> onLog("RV Ctrl unhandled request 0x%04X (len=%d)".format(req.cmdType.toInt() and 0xffff, payload.size))
                }
            }
        } catch (e: Exception) {
            onLog("RV Ctrl closed: ${e.message}")
        } finally {
            synchronized(activeControlSockets) { activeControlSockets.remove(sock) }
            trackControlClient(alive = false)
            runCatching { sock.close() }
        }
    }

    private fun CoroutineScope.acceptRvDataLoop() {
        while (isActive) {
            val client = runCatching { rvDataServer?.accept() }.getOrNull() ?: break
            Thread({ handleRvDataClient(client) }, "RV-Data").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        }
    }

    private fun handleRvDataClient(sock: Socket) {
        runCatching { Process.setThreadPriority(-2) }
        synchronized(activeDataSockets) { activeDataSockets.add(sock) }
        val movieMode = isMovieMode
        onLog("RV Data connected: ${sock.inetAddress.hostAddress} (movieMode=$movieMode)")
        try {
            sock.tcpNoDelay = true
            sock.keepAlive = true
            sock.soTimeout = 30000
            if (movieMode) {
                runRvDataMovieMode(sock)
            } else {
                runRvDataNormalMode(sock)
            }
        } catch (e: Exception) {
            onLog("RV Data closed: ${e.message}")
        } finally {
            synchronized(activeDataSockets) { activeDataSockets.remove(sock) }
            val hasOtherDataSocket = synchronized(activeDataSockets) { activeDataSockets.isNotEmpty() }
            if (!hasOtherDataSocket && isStreaming) {
                isStreaming = false
                frameQueue.clear()
                awaitingKeyFrame = true
                onStreamingChanged(false)
            }
            runCatching { sock.close() }
        }
    }

    /**
     * NormalMode (supportFunction bit0 == 0):
     * Dashboard pulls each frame with 0x0072; server replies 4B LE size + pure H.264 (or INT_ZERO).
     */
    private fun runRvDataNormalMode(sock: Socket) {
        val input = sock.getInputStream()
        val output = sock.getOutputStream()
        while (true) {
            val req = RvProtocol.ReqBase.readFrom(input)
            if (req.cmdLength > 0) {
                RvProtocol.readFully(input, req.cmdLength.toInt() and 0xFFFF)
            }
            if (req.cmdType == RvProtocol.REQ_RV_DATA_NEXT) {
                val frame = frameQueue.poll(FRAME_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    output.write(
                        RvProtocol.packH264Frame(
                            h264Bytes = frame.data,
                            timestampMs = frame.timestampMs,
                            includeTimestamp = false
                        )
                    )
                } else {
                    output.write(RvProtocol.INT_ZERO)
                }
                output.flush()
                if (frame != null && firstFrameSent.compareAndSet(false, true)) {
                    onLog("SCF150: 首个视频帧已发送 (bytes=${frame.data.size}, key=${frame.isKeyFrame})")
                }
            }
        }
    }

    /**
     * MovieMode (supportFunction bit0 == 1):
     * Matches OEM dual-thread credit-window streaming:
     *  - Reader thread receives 0x0072 with extData(1) = ackFrames credit and wakes sender.
     *  - Sender thread continuously pushes (4B LE (size+8)) + H.264 + (8B LE elapsedRealtime)
     *    while credit > 0, eliminating per-frame RTT latency.
     */
    private fun runRvDataMovieMode(sock: Socket) {
        val input = sock.getInputStream()
        val output = sock.getOutputStream()
        val running = AtomicBoolean(true)
        val ackCredit = AtomicInteger(0)
        val creditLock = Object()

        val senderThread = Thread({
            runCatching { Process.setThreadPriority(-2) }
            try {
                while (running.get() && !sock.isClosed) {
                    if (ackCredit.get() <= 0) {
                        synchronized(creditLock) {
                            if (ackCredit.get() <= 0 && running.get()) {
                                creditLock.wait(150)
                            }
                        }
                        continue
                    }
                    val frame = frameQueue.poll(FRAME_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS) ?: continue
                    output.write(
                        RvProtocol.packH264Frame(
                            h264Bytes = frame.data,
                            timestampMs = frame.timestampMs,
                            includeTimestamp = true
                        )
                    )
                    output.flush()
                    ackCredit.decrementAndGet()
                }
            } catch (e: Exception) {
                if (running.get()) {
                    onLog("RV Data movie sender closed: ${e.message}")
                    runCatching { sock.close() }
                }
            }
        }, "RV-Data-Sender").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        try {
            while (running.get() && !sock.isClosed) {
                val req = RvProtocol.ReqBase.readFrom(input)
                val extData = if (req.cmdLength > 0) {
                    RvProtocol.readFully(input, req.cmdLength.toInt() and 0xFFFF)
                } else {
                    ByteArray(0)
                }
                if (req.cmdType == RvProtocol.REQ_RV_DATA_NEXT) {
                    val parsedAck = RvProtocol.parseAckFrames(extData)
                    // Fallback to 1 credit if dashboard sends 0x0072 without extData ack count
                    ackCredit.set(if (parsedAck > 0) parsedAck else 1)
                    synchronized(creditLock) { creditLock.notifyAll() }
                }
            }
        } finally {
            running.set(false)
            synchronized(creditLock) { creditLock.notifyAll() }
            runCatching { senderThread.join(300) }
        }
    }

    private fun sendCheckSnResult(sn: String) {
        val out = synchronized(pxcWriteLock) { activePxcOutput } ?: return
        val json = buildString {
            append("{\"isOk\":true,\"errCode\":0,\"errMsg\":\"\",")
            append("\"id\":\"").append(escapeJson(sn)).append("\",")
            append("\"client_set\":\"easy_conn\"}")
        }
        val payload = json.toByteArray(StandardCharsets.UTF_8)
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(pxcWriteLock) {
                    if (activePxcOutput !== out) return@launch
                    CmdBaseHead(CMD_P2C_CHECK_SN_RESULT, payload).writeTo(out)
                }
                onLog("PXC sent 0x000201C0 (CHECK_SN_RESULT isOk=true)")
            } catch (e: Exception) {
                onLog("PXC send CHECK_SN_RESULT 失败: ${e.message}")
            }
        }
    }

    /**
     * Sends ECP_P2C_SWITCH_FRONT (0x000201D0) on the 10922 P2C channel to nudge the dashboard
     * into foreground mirror view immediately after ConfigCapture.
     */
    private fun sendSwitchFront() {
        val out = synchronized(pxcWriteLock) { activePxcOutput } ?: return
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(pxcWriteLock) {
                    if (activePxcOutput !== out) return@launch
                    CmdBaseHead(CMD_P2C_SWITCH_FRONT).writeTo(out)
                }
                onLog("PXC sent 0x000201D0 (SWITCH_FRONT)")
            } catch (e: Exception) {
                onLog("PXC send SWITCH_FRONT 失败: ${e.message}")
            }
        }
    }

    private fun buildClientInfoReply(reqPayload: ByteArray): ByteArray {
        val reqJson = runCatching {
            JSONObject(String(reqPayload, StandardCharsets.UTF_8))
        }.getOrNull()
        val huid = reqJson?.optString("HUID", "").orEmpty()
        val supportFunc = reqJson?.optInt("supportFunction", 0) ?: 0
        val reply = JSONObject().apply {
            put("pxcVersion", "1.0.2")
            put("phoneUUID", "ns125la-carwith-001")
            put("phoneBrand", Build.BRAND ?: "Xiaomi")
            put("phoneModel", Build.MODEL ?: "2211133C")
            put("phoneOsVersion", Build.VERSION.SDK_INT.toString())
            put("phoneOs", "Android")
            put("package", "com.sundirohonda.app")
            put("versionCode", 100)
            put("token", 0)
            put("pubkey", RsaHuidHelper.publicKeyBase64)
            put("encryptedHUID", RsaHuidHelper.encryptHuid(huid))
            put("bluetoothName", "")
            put("supportH264IFrame", true)
            put("supportFunction", supportFunc)
            put("supportFunctionEx", 0)
            put("appVersionFingerPrint", "1.0.0")
        }
        return reply.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun needReceiveReply(cmdType: Int): Boolean {
        // Odd cmdTypes are responses (req + 1) to our own P2C probes/requests, never ACK them.
        if ((cmdType and 1) != 0) return false
        val highByte = cmdType and 0xFF000000.toInt()
        // 0x80xxxxxx = error/unsupport notifications (e.g. 0x80000010 ECP_UNSUPPORT),
        // 0x60xxxxxx = one-way push notifications; replying causes ping-pong loops.
        if (highByte == 0x80000000.toInt() || highByte == 0x60000000) return false
        return when (cmdType) {
            0x00040010,
            0x00030020,
            0x00030030,
            0x00030040,
            0x000102B0 -> false
            else -> true
        }
    }

    companion object {
        private const val TAG = "CarbitServer"
        private const val CMD_PXC_P2C_CHANNEL_INIT = 0x00020000
        private const val CMD_C2P_CHECK_SN = 0x000103E0
        private const val CMD_C2P_QUERY_TIME = 0x00010450
        private const val CMD_P2C_CHECK_SN_RESULT = 0x000201C0
        private const val CMD_P2C_SWITCH_FRONT = 0x000201D0
        private const val CMD_PXC_UNSUPPORT = 0x80000010.toInt()
        const val CMD_C2P_REQUEST_PHONE_NOTIFY = 0x00010740
        const val CMD_P2C_PHONE_NOTIFICATION_MESSAGE = 0x00020420
        private const val DEFAULT_NORMAL_MODE_FPS = 24
        private const val MAX_QUEUE_FRAMES = 6
        private const val FRAME_POLL_TIMEOUT_MS = 15L

        /**
         * Builds the UTF-8 JSON payload for ECP_C2P_QUERY_TIME reply (0x00010451),
         * matching OEM Carman SDK so the dashboard syncs phone clock & timezone accurately.
         */
        fun buildQueryTimeReply(
            nowUtcMs: Long = System.currentTimeMillis(),
            timeZone: java.util.TimeZone = java.util.TimeZone.getDefault()
        ): ByteArray {
            val localOffsetMs = nowUtcMs + timeZone.getOffset(nowUtcMs)
            val fmt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss:SSS", java.util.Locale.US).apply {
                this.timeZone = timeZone
            }
            val dateTime = fmt.format(java.util.Date(nowUtcMs))
            val json = buildString {
                append("{\"time\":").append(nowUtcMs)
                append(",\"currentTime\":").append(localOffsetMs)
                append(",\"currentTimeZone\":\"").append(escapeJson(timeZone.id)).append("\"")
                append(",\"dateTime\":\"").append(escapeJson(dateTime)).append("\"}")
            }
            return json.toByteArray(StandardCharsets.UTF_8)
        }

        /**
         * Builds the binary + UTF-8 JSON payload for ECP_P2C_PHONE_NOTIFICATION_MESSAGE (0x00020420):
         * - Without icon: [0x00] + [UTF-8 JSON]
         * - With PNG icon: [0x01] + [2B LE format=1] + [4B LE pngLen] + [pngBytes] + [UTF-8 JSON]
         * JSON fields match OEM NotifyInfo: appName, title, context, dateTime.
         */
        fun buildPhoneNotificationPayload(
            appName: String,
            title: String,
            content: String,
            dateTime: String,
            iconPngBytes: ByteArray? = null
        ): ByteArray {
            val jsonStr = buildString {
                append("{\"appName\":\"").append(escapeJson(appName)).append("\",")
                append("\"title\":\"").append(escapeJson(title)).append("\",")
                append("\"context\":\"").append(escapeJson(content)).append("\",")
                append("\"dateTime\":\"").append(escapeJson(dateTime)).append("\"}")
            }
            val jsonBytes = jsonStr.toByteArray(StandardCharsets.UTF_8)

            val iconHeader = if (iconPngBytes != null && iconPngBytes.isNotEmpty()) {
                java.nio.ByteBuffer.allocate(1 + 2 + 4 + iconPngBytes.size)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .put(1.toByte())
                    .putShort(1.toShort())
                    .putInt(iconPngBytes.size)
                    .put(iconPngBytes)
                    .array()
            } else {
                byteArrayOf(0)
            }
            return iconHeader + jsonBytes
        }

        private fun escapeJson(value: String): String {
            val sb = StringBuilder(value.length)
            for (ch in value) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            return sb.toString()
        }
    }
}
