package com.iris.zeehodash

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** PXC 投屏会话回调；回调线程不固定，实现方需自行切回主线程。 */
interface PxcListener {
    fun onLog(line: String)
    fun onStatus(status: String)
    fun onReady(width: Int, height: Int)
    fun onKey(code: Int, type: Int)
    fun onTouch(x: Int, y: Int, slot: Int, down: Boolean)
    fun onStopped(error: String?)
}

/** 按仪表逐帧拉取节奏同步提供 Annex B H.264 访问单元。 */
fun interface FrameProvider {
    /** 返回 Annex B H.264 访问单元（带 00 00 00 01 起始码）；失败返回 null。 */
    fun produce(width: Int, height: Int): ByteArray?
}

/**
 * 极核（亿连 EasyConn / PXC）投屏客户端。
 *
 * 流程：自动发现（或使用给定 IP）→ 监听 10922/10711/10710 → 向 仪表:10930 发探测握手
 * → 等待仪表反向回连控制/辅助/视频三条 TCP → 身份签名、媒体协商 → 逐帧 0x72 拉流推 H.264。
 *
 * 所有网络 IO 都在后台线程进行；每条 socket 的写操作由各自的 [SafeSocket] 写锁串行化。
 * 任何未捕获异常都会关闭全部资源并回调一次 [PxcListener.onStopped]。
 */
class PxcClient(
    private val context: Context,
    private val targetIpInput: String,
    private val listener: PxcListener
) {
    /** 必须在 start() 之前或推流期间任意时刻设置；视频线程在需要时读取。 */
    @Volatile
    var frameProvider: FrameProvider? = null

    private val appContext: Context = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val versionCode: Long by lazy {
        try {
            val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                val code = info.versionCode
                code.toLong()
            }
        } catch (_: Throwable) {
            0L
        }
    }

    private val mutex = ReentrantLock()
    private val changed = mutex.newCondition()

    @Volatile
    private var started = false

    @Volatile
    private var terminated = false

    @Volatile
    private var identity: PxcIdentity? = null

    @Volatile
    private var instrumentIp: String = ""

    // 以下字段均由 mutex 保护。
    private val resources = ArrayList<Closeable>()
    private var mediaWidth = 0
    private var mediaHeight = 0
    private var mediaSizeReady = false
    private var mediaStarted = false
    private var controlConnected = false
    private var auxConnected = false
    private var videoConnected = false
    private var readyNotified = false
    private var sequenceSent = false
    private var heartbeatStarted = false
    private var huid: String? = null
    private var signedHuid: ByteArray? = null

    /** 非阻塞启动：后台线程完成 发现→监听→探测→握手→推流。 */
    fun start() {
        val proceed = mutex.withLock {
            if (started || terminated) {
                false
            } else {
                started = true
                true
            }
        }
        if (!proceed) return
        val thread = Thread({ runSession() }, "pxc-session")
        thread.isDaemon = true
        thread.start()
    }

    /** 关闭所有 socket 与线程；可重复调用。 */
    fun stop() {
        finish(null)
    }

    // ---------------------------------------------------------------- 会话入口

    private fun runSession() {
        try {
            val created = PxcIdentity(appContext)
            identity = created
            checkAlive()

            val targetInput = targetIpInput.trim()
            val probeSocket: Socket
            if (targetInput.isEmpty()) {
                status("正在自动发现仪表…")
                val endpoint = discoverInstrument()
                instrumentIp = endpoint.ip
                probeSocket = endpoint.socket
                log("自动发现仪表 $instrumentIp")
                status("已发现仪表 $instrumentIp，正在探测")
            } else {
                val ipValue = parseIpv4(targetInput)
                    ?: throw IOException("仪表 IP 无效：$targetInput")
                instrumentIp = formatIpv4(ipValue)
                status("正在连接仪表 $instrumentIp…")
                val socket = Socket()
                try {
                    socket.tcpNoDelay = true
                    socket.connect(
                        InetSocketAddress(instrumentIp, PxcProtocol.PORT_ANNOUNCE),
                        CONNECT_TIMEOUT_MS
                    )
                } catch (e: Throwable) {
                    closeQuietly(socket)
                    throw IOException(
                        "连接仪表 $instrumentIp:${PxcProtocol.PORT_ANNOUNCE} 失败：${describe(e)}",
                        e
                    )
                }
                probeSocket = socket
            }

            try {
                checkAlive()
                registerResource(probeSocket)
            } catch (e: Throwable) {
                closeQuietly(probeSocket)
                throw e
            }
            listenAll()
            try {
                probe(probeSocket)
            } finally {
                closeQuietly(probeSocket)
            }
            prefs.edit().putString(KEY_LAST_IP, instrumentIp).apply()
            log("仪表已接受投屏请求，等待仪表反向回连")
            status("仪表已响应，等待回连…")
        } catch (e: Throwable) {
            if (terminated) return
            finish(describe(e))
        }
    }

    private fun finish(error: String?) {
        var toClose: List<Closeable>? = null
        mutex.lock()
        try {
            if (terminated) return
            terminated = true
            toClose = ArrayList(resources)
            resources.clear()
            changed.signalAll()
        } finally {
            mutex.unlock()
        }
        val closing = toClose ?: return
        for (resource in closing) {
            closeQuietly(resource)
        }
        try {
            listener.onStopped(error)
        } catch (_: Throwable) {
        }
    }

    private fun isTerminated(): Boolean = terminated

    private fun checkAlive() {
        if (terminated) throw IOException("会话已停止")
    }

    private fun registerResource(resource: Closeable) {
        val accepted = mutex.withLock {
            if (terminated) {
                false
            } else {
                resources.add(resource)
                true
            }
        }
        if (!accepted) {
            closeQuietly(resource)
            throw IOException("会话已停止")
        }
    }

    // ---------------------------------------------------------------- 自动发现

    private class Endpoint(val ip: String, val socket: Socket)

    private fun discoverInstrument(): Endpoint {
        val candidates = buildCandidates()
        if (candidates.isEmpty()) {
            throw IOException("未找到可用的局域网网卡，请先连接仪表 Wi-Fi")
        }
        log("自动发现扫描 ${candidates.size} 个候选地址")
        var start = 0
        while (start < candidates.size) {
            checkAlive()
            val end = minOf(start + SCAN_CONCURRENCY, candidates.size)
            val found = scanBatch(candidates.subList(start, end))
            if (found != null) {
                if (isTerminated()) {
                    closeQuietly(found.socket)
                    checkAlive()
                }
                return found
            }
            start = end
        }
        throw IOException("自动发现未找到仪表，请确认已连接仪表 Wi-Fi 或手动填写仪表 IP")
    }

    /** 并发连接一批候选地址的 10930 端口（每批最多 16 个，单连接超时 400ms）。 */
    private fun scanBatch(batch: List<String>): Endpoint? {
        val results = arrayOfNulls<Socket>(batch.size)
        val workers = ArrayList<Thread>(batch.size)
        for (index in batch.indices) {
            val ip = batch[index]
            val worker = Thread({
                var socket: Socket? = null
                try {
                    if (!terminated) {
                        val candidate = Socket()
                        socket = candidate
                        candidate.tcpNoDelay = true
                        candidate.connect(
                            InetSocketAddress(ip, PxcProtocol.PORT_ANNOUNCE),
                            SCAN_TIMEOUT_MS
                        )
                        if (terminated) {
                            closeQuietly(candidate)
                            socket = null
                        } else {
                            results[index] = candidate
                        }
                    }
                } catch (_: Throwable) {
                    closeQuietly(socket)
                }
            }, "pxc-scan-$index")
            worker.isDaemon = true
            workers.add(worker)
            worker.start()
        }
        for (worker in workers) {
            try {
                worker.join()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        var selectedIndex = -1
        var selectedSocket: Socket? = null
        for (index in batch.indices) {
            val socket = results[index] ?: continue
            if (selectedSocket == null) {
                selectedIndex = index
                selectedSocket = socket
            } else {
                closeQuietly(socket)
            }
        }
        val result = selectedSocket ?: return null
        return Endpoint(batch[selectedIndex], result)
    }

    private fun buildCandidates(): List<String> {
        val interfaces = collectInterfaces()
        if (interfaces.isEmpty()) {
            throw IOException("未找到非回环 IPv4 网卡，请先连接仪表 Wi-Fi")
        }
        val localIps = HashSet<Long>()
        for ((ip, _) in interfaces) {
            localIps.add(ip)
        }

        val ordered = LinkedHashSet<String>()
        fun add(value: Long) {
            if (value <= 0L || value >= 0xFFFFFFFFL) return
            if (localIps.contains(value)) return
            ordered.add(formatIpv4(value))
        }

        // 1) 上次成功连上的仪表地址。
        val saved = prefs.getString(KEY_LAST_IP, null)?.trim()
        if (!saved.isNullOrEmpty()) {
            val value = parseIpv4(saved)
            if (value != null) add(value)
        }

        // 2) 各网卡的网关 .1 / .254（含 /24 对齐网关）。
        for ((ip, prefix) in interfaces) {
            val mask = prefixToMask(prefix)
            if (mask == 0L) continue
            val network = ip and mask
            val hostMask = mask.inv() and 0xFFFFFFFFL
            if (hostMask < 3L) continue
            val broadcast = network or hostMask
            val first = network + 1
            val last = broadcast - 1
            if (first > last) continue
            add(network + 1)
            add(broadcast - 1)
            val scanMask = if (mask < 0xFFFFFF00L) 0xFFFFFF00L else mask
            val scanNet = ip and scanMask
            val scanGateway = scanNet + 1
            if (scanGateway in first..last) add(scanGateway)
            val scanGatewayAlt = scanNet + 254
            if (scanGatewayAlt in first..last) add(scanGatewayAlt)
        }

        // 3) 本机同网段地址（/24 以内）。
        for ((ip, prefix) in interfaces) {
            val mask = prefixToMask(prefix)
            val scanMask = if (mask < 0xFFFFFF00L) 0xFFFFFF00L else mask
            val hostMask = scanMask.inv() and 0xFFFFFFFFL
            val scanNet = ip and scanMask
            val scanBroadcast = scanNet or hostMask
            val first = if (hostMask == 1L) scanNet else scanNet + 1
            val last = if (hostMask == 1L) scanBroadcast else scanBroadcast - 1
            var value = first
            while (value <= last) {
                add(value)
                value += 1
            }
        }
        return ordered.toList()
    }

    private fun collectInterfaces(): List<Pair<Long, Int>> {
        val result = ArrayList<Pair<Long, Int>>()
        val enumeration = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (e: Throwable) {
            throw IOException("读取本机网卡失败：${describe(e)}", e)
        } ?: return result
        for (iface in Collections.list(enumeration)) {
            try {
                if (!iface.isUp || iface.isLoopback) continue
                for (interfaceAddress in iface.interfaceAddresses) {
                    val address = interfaceAddress.address as? Inet4Address ?: continue
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    val text = address.hostAddress ?: continue
                    val value = parseIpv4(text) ?: continue
                    val prefix = interfaceAddress.networkPrefixLength.toInt().let {
                        if (it in 1..32) it else 24
                    }
                    result.add(value to prefix)
                }
            } catch (_: Throwable) {
                // 单个网卡读取失败（权限或瞬态错误）时跳过。
            }
        }
        return result
    }

    private fun prefixToMask(prefix: Int): Long {
        if (prefix <= 0) return 0L
        if (prefix >= 32) return 0xFFFFFFFFL
        return (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
    }

    private fun parseIpv4(text: String): Long? {
        val parts = text.trim().split(".")
        if (parts.size != 4) return null
        var result = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            var value = 0
            for (ch in part) {
                if (ch < '0' || ch > '9') return null
                value = value * 10 + (ch - '0')
            }
            if (value > 255) return null
            result = (result shl 8) or value.toLong()
        }
        return result
    }

    private fun formatIpv4(value: Long): String {
        val a = (value ushr 24) and 0xFF
        val b = (value ushr 16) and 0xFF
        val c = (value ushr 8) and 0xFF
        val d = value and 0xFF
        return "$a.$b.$c.$d"
    }

    // ---------------------------------------------------------------- 监听与探测

    private fun listenAll() {
        val ports = intArrayOf(
            PxcProtocol.PORT_CONTROL,
            PxcProtocol.PORT_AUX,
            PxcProtocol.PORT_VIDEO
        )
        for (port in ports) {
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                val wildcard = InetAddress.getByAddress(ByteArray(4))
                server.bind(InetSocketAddress(wildcard, port), 8)
            } catch (e: Throwable) {
                closeQuietly(server)
                throw IOException("监听端口 $port 失败：${describe(e)}", e)
            }
            registerResource(server)
            startThread("pxc-accept-$port") { acceptLoop(server, port) }
        }
        log("TCP 已监听 ${PxcProtocol.PORT_CONTROL}/${PxcProtocol.PORT_AUX}/${PxcProtocol.PORT_VIDEO}")
    }

    private fun acceptLoop(server: ServerSocket, port: Int) {
        try {
            while (!isTerminated()) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    if (isTerminated()) return
                    throw e
                }
                val remote = socket.inetAddress?.hostAddress
                if (remote == null || remote != instrumentIp) {
                    closeQuietly(socket)
                    continue
                }
                try {
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                } catch (_: Throwable) {
                }
                val channel = SafeSocket(socket)
                try {
                    registerResource(channel)
                } catch (_: IOException) {
                    return
                }
                val handler: (() -> Unit)? = mutex.withLock {
                    when (port) {
                        PxcProtocol.PORT_CONTROL -> if (terminated || controlConnected) {
                            null
                        } else {
                            controlConnected = true
                            { controlLoop(channel) }
                        }

                        PxcProtocol.PORT_AUX -> if (terminated || auxConnected) {
                            null
                        } else {
                            auxConnected = true
                            { auxLoop(channel) }
                        }

                        PxcProtocol.PORT_VIDEO -> if (terminated || videoConnected) {
                            null
                        } else {
                            videoConnected = true
                            { videoLoop(channel) }
                        }

                        else -> null
                    }
                }
                if (handler == null) {
                    channel.close()
                    continue
                }
                log("TCP $port 已回连")
                if (port == PxcProtocol.PORT_VIDEO) {
                    checkReady()
                }
                startThread("pxc-$port") { handler() }
            }
        } catch (e: Throwable) {
            if (!isTerminated()) {
                failFrom(e, "监听端口 $port")
            }
        }
    }

    private fun probe(socket: Socket) {
        socket.soTimeout = READ_TIMEOUT_MS
        val payload = jsonBytes(
            JSONObject()
                .put("phoneType", "Android")
                .put("packageName", appContext.packageName)
        )
        val output = socket.getOutputStream()
        output.write(PxcProtocol.controlFrame(CMD_PROBE_REQUEST, 0, payload))
        output.flush()
        val input = DataInputStream(socket.getInputStream())
        val reply = PxcProtocol.readControl(input)
        if (reply.command != CMD_PROBE_REPLY) {
            throw IOException("仪表探测回复命令异常：0x${Integer.toHexString(reply.command)}")
        }
        val json = PxcProtocol.parseJson(reply.payload)
        if (!json.optBoolean("status", false)) {
            throw IOException("仪表未接受投屏请求")
        }
        log("探测握手成功（0x70000011 status=true）")
    }

    // ---------------------------------------------------------------- 控制通道 10922

    private fun controlLoop(sock: SafeSocket) {
        try {
            val currentIdentity = identity ?: throw IOException("身份未初始化")
            val input = sock.input()
            while (!isTerminated()) {
                val request = PxcProtocol.readControl(input)
                handleControl(sock, currentIdentity, request)
            }
        } catch (e: Throwable) {
            if (!isTerminated()) {
                failFrom(e, "控制通道 TCP ${PxcProtocol.PORT_CONTROL}")
            }
        }
    }

    private fun handleControl(
        sock: SafeSocket,
        currentIdentity: PxcIdentity,
        request: PxcProtocol.Control
    ) {
        val command = request.command
        val identifier = request.identifier
        when (command) {
            0x10010 -> {
                val json = try {
                    PxcProtocol.parseJson(request.payload)
                } catch (e: Exception) {
                    throw IOException("仪表设备资料 JSON 无效：${describe(e)}", e)
                }
                val name = json.opt("HUName") as? String
                val remoteHuid = json.opt("HUID") as? String
                if (name.isNullOrEmpty() ||
                    name.toByteArray(Charsets.UTF_8).size > 128 ||
                    remoteHuid.isNullOrEmpty()
                ) {
                    throw IOException("仪表设备资料不完整")
                }
                val signature = currentIdentity.sign(remoteHuid)
                mutex.withLock {
                    huid = remoteHuid
                    signedHuid = signature
                    changed.signalAll()
                }
                val reply = JSONObject()
                reply.put("pxcVersion", "1.0.2")
                reply.put("phoneUUID", currentIdentity.phoneId)
                reply.put("phoneBrand", Build.MANUFACTURER ?: "")
                reply.put("phoneModel", Build.MODEL ?: "")
                reply.put("phoneOsVersion", Build.VERSION.RELEASE ?: "")
                reply.put("phoneOs", "Android")
                reply.put("package", appContext.packageName)
                reply.put("versionCode", versionCode)
                reply.put("token", 0)
                reply.put("pubkey", currentIdentity.publicKeyBase64)
                reply.put("encryptedHUID", Base64.encodeToString(signature, Base64.NO_WRAP))
                reply.put("bluetoothName", "")
                reply.put("supportH264IFrame", true)
                reply.put("supportFunction", 128)
                reply.put("mirrorRequestReconnect", true)
                sendControlReply(sock, command, identifier, jsonBytes(reply))
                log("仪表报告 HUName=${name.take(32)}，已回复本机 RSA 身份")
            }

            0x10450 -> {
                val now = System.currentTimeMillis()
                val zone = TimeZone.getDefault()
                val reply = JSONObject()
                reply.put("time", now)
                reply.put("currentTime", now + zone.getOffset(now).toLong())
                reply.put("currentTimeZone", zone.id)
                sendControlReply(sock, command, identifier, jsonBytes(reply))
            }

            0x10350 -> {
                val key = PxcProtocol.parseKeyEvent(request.payload)
                if (key != null) {
                    emitKey(key.code, key.type)
                } else {
                    log("按键载荷无法解析（${request.payload.size} 字节）")
                }
                sendControlReply(sock, command, identifier, EMPTY_PAYLOAD)
            }

            0x20000 -> {
                sendControlReply(sock, command, identifier, EMPTY_PAYLOAD)
                startMirrorSequence(sock)
            }

            0x103e0, 0x10690, 0x10780, 0x103b0, 0x103a0, 0x10470, 0x104a0,
            0x10020, 0x10000, 0x10040, 0x10740, 0x70000000 -> {
                sendControlReply(sock, command, identifier, EMPTY_PAYLOAD)
            }

            // 对端对我们的回复，不再回复以免往返循环。
            0x20021, 0x20031, 0x204c1, 0x20491, 0x20051, 0x20591, 0x205a1, 0x70000001 -> {
            }

            CMD_UNSUPPORTED -> {
                // 仪表表示某可选控制消息不受支持，忽略并继续必要协商。
            }

            else -> {
                log(
                    "未知控制命令 0x${Integer.toHexString(command)}" +
                        "（${request.payload.size} 字节），不回复"
                )
            }
        }
    }

    private fun startMirrorSequence(sock: SafeSocket) {
        val first = mutex.withLock {
            if (terminated || sequenceSent) {
                false
            } else {
                sequenceSent = true
                true
            }
        }
        if (!first) return
        val metrics = appContext.resources.displayMetrics
        val rawWidth = if (metrics.widthPixels > 0) metrics.widthPixels else 1080
        val rawHeight = if (metrics.heightPixels > 0) metrics.heightPixels else 1920

        val ready = JSONObject()
            .put("state", 0)
            .put("msg", "")
        sock.write(PxcProtocol.controlFrame(0x204c0, 1, jsonBytes(ready)))

        val mode2 = JSONObject()
            .put("displayRotation", 0)
            .put("width", minOf(rawWidth, rawHeight))
            .put("height", maxOf(rawWidth, rawHeight))
            .put("enableAccessibility", false)
            .put("enableAOAHid", false)
            .put("mode", 2)
        sock.write(PxcProtocol.controlFrame(0x20020, 2, jsonBytes(mode2)))

        val mode1 = JSONObject()
            .put("displayRotation", 0)
            .put("width", rawWidth)
            .put("height", rawHeight)
            .put("enableAccessibility", false)
            .put("enableAOAHid", false)
            .put("mode", 1)
        sock.write(PxcProtocol.controlFrame(0x20030, 3, jsonBytes(mode1)))

        sock.write(PxcProtocol.controlFrame(0x20050, 4))
        sock.write(
            PxcProtocol.controlFrame(
                0x205a0,
                5,
                jsonBytes(JSONObject().put("isMaskVisible", false))
            )
        )
        sock.write(
            PxcProtocol.controlFrame(
                0x20590,
                6,
                jsonBytes(JSONObject().put("control", 1))
            )
        )
        startHeartbeat(sock)
        log("已发送投屏初始化序列（0x204c0/0x20020/0x20030/0x20050/0x205a0/0x20590）")
    }

    private fun startHeartbeat(sock: SafeSocket) {
        val begin = mutex.withLock {
            if (terminated || heartbeatStarted) {
                false
            } else {
                heartbeatStarted = true
                true
            }
        }
        if (!begin) return
        startThread("pxc-heartbeat") {
            var identifier = 7
            try {
                while (!isTerminated()) {
                    val due = mutex.withLock {
                        val deadline = System.nanoTime() +
                            TimeUnit.MILLISECONDS.toNanos(HEARTBEAT_INTERVAL_MS)
                        while (!terminated) {
                            val remaining = deadline - System.nanoTime()
                            if (remaining <= 0L) break
                            try {
                                changed.awaitNanos(remaining)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                        !terminated
                    }
                    if (!due) break
                    sock.write(PxcProtocol.controlFrame(0x70000000, identifier))
                    identifier += 1
                }
            } catch (e: Throwable) {
                if (!isTerminated()) {
                    failFrom(e, "心跳")
                }
            }
        }
    }

    private fun sendControlReply(
        sock: SafeSocket,
        requestCommand: Int,
        identifier: Int,
        payload: ByteArray
    ) {
        sock.write(PxcProtocol.controlFrame(requestCommand + 1, identifier, payload))
    }

    // ---------------------------------------------------------------- 辅助通道 10711

    private fun auxLoop(sock: SafeSocket) {
        try {
            val currentIdentity = identity ?: throw IOException("身份未初始化")
            val input = sock.input()
            while (!isTerminated()) {
                val request = PxcProtocol.readAux(input)
                handleAux(sock, currentIdentity, request)
            }
        } catch (e: Throwable) {
            if (!isTerminated()) {
                failFrom(e, "辅助通道 TCP ${PxcProtocol.PORT_AUX}")
            }
        }
    }

    private fun handleAux(
        sock: SafeSocket,
        currentIdentity: PxcIdentity,
        request: PxcProtocol.Aux
    ) {
        val token = request.token
        when (request.command) {
            0x10 -> {
                val payload = request.payload
                if (payload.size < 32) {
                    throw IOException("媒体配置载荷不足 32 字节")
                }
                val width = PxcProtocol.leU16(payload, 0)
                val height = PxcProtocol.leU16(payload, 2)
                if (width < 2 || width > 1920 || height < 2 || height > 1080 ||
                    width % 2 != 0 || height % 2 != 0 || width < height
                ) {
                    throw IOException("仪表媒体尺寸非法：${width}x$height")
                }
                val saved = awaitSignedHuid(SIGNED_WAIT_MS)
                    ?: throw IOException("等待仪表身份签名超时")
                val echoBytes = trimBase64Payload(payload, 32)
                if (echoBytes.isEmpty()) {
                    throw IOException("媒体身份回显为空")
                }
                val echoed = try {
                    Base64.decode(echoBytes, Base64.DEFAULT)
                } catch (e: IllegalArgumentException) {
                    throw IOException("媒体身份回显 Base64 无效：${describe(e)}", e)
                }
                if (!echoed.contentEquals(saved.first)) {
                    throw IOException("媒体身份回显不匹配")
                }
                if (!currentIdentity.verify(echoed, saved.second)) {
                    throw IOException("媒体身份回显签名校验失败")
                }
                mutex.withLock {
                    if (terminated) return
                    if (mediaStarted && mediaSizeReady &&
                        (mediaWidth != width || mediaHeight != height)
                    ) {
                        throw IOException("媒体启动后仪表更改了画面尺寸：${width}x$height")
                    }
                    mediaWidth = width
                    mediaHeight = height
                    mediaSizeReady = true
                    changed.signalAll()
                }
                sock.write(
                    PxcProtocol.auxFrame(0x11, token, PxcProtocol.mediaConfig(width, height, true))
                )
                log("媒体身份回显校验通过，画面尺寸 ${width}x$height")
                checkReady()
            }

            0x70 -> {
                sock.write(PxcProtocol.auxFrame(0x71, token))
                val firstStart = mutex.withLock {
                    if (terminated) return
                    val already = mediaStarted
                    mediaStarted = true
                    changed.signalAll()
                    !already
                }
                if (firstStart) {
                    log("仪表请求启动媒体流，已回 0x71")
                }
                checkReady()
            }

            0x40 -> {
                sock.write(PxcProtocol.auxFrame(0x41, token))
            }

            0x30 -> {
                val body = ByteArray(8)
                putLe32(body, 0, 5002)
                putLe32(body, 4, 1)
                sock.write(PxcProtocol.auxFrame(0x31, token, body))
            }

            0x60 -> {
                val body = jsonBytes(JSONObject().put("supportFunction", 0))
                sock.write(PxcProtocol.auxFrame(0x61, token, body))
            }

            0x20 -> {
                val touch = PxcProtocol.parseTouch(request.payload)
                if (touch != null) {
                    emitTouch(touch.x, touch.y, touch.slot, touch.down)
                } else {
                    log("触摸载荷无法解析（${request.payload.size} 字节）")
                }
            }

            else -> {
                sock.write(PxcProtocol.auxFrame(0x7f02, token))
                log(
                    "未知辅助命令 0x${Integer.toHexString(request.command)}" +
                        "（${request.payload.size} 字节），已回 0x7f02"
                )
            }
        }
    }

    private fun awaitSignedHuid(timeoutMs: Long): Pair<ByteArray, String>? {
        mutex.lock()
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (signedHuid == null && !terminated) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                try {
                    changed.await(remaining, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            val signature = signedHuid
            val remoteHuid = huid
            return if (signature != null && remoteHuid != null) {
                Pair(signature, remoteHuid)
            } else {
                null
            }
        } finally {
            mutex.unlock()
        }
    }

    private fun trimBase64Payload(payload: ByteArray, from: Int): ByteArray {
        var end = payload.size
        while (end > from) {
            val value = payload[end - 1].toInt() and 0xFF
            if (value == 0 || value == 0x20 || value == 0x09 || value == 0x0A || value == 0x0D) {
                end -= 1
            } else {
                break
            }
        }
        return payload.copyOfRange(from, end)
    }

    // ---------------------------------------------------------------- 视频通道 10710

    private fun videoLoop(sock: SafeSocket) {
        try {
            val input = sock.input()
            var sentPrefix = false
            while (!isTerminated()) {
                val request = PxcProtocol.readAux(input)
                if (request.command != 0x72 || request.payload.isNotEmpty()) {
                    throw IOException(
                        "视频通道收到 0x${Integer.toHexString(request.command)}" +
                            "（${request.payload.size} 字节），预期空载荷 0x72"
                    )
                }
                val size = awaitMediaSize()
                if (isTerminated()) return
                val frame = produceFrameWithWait(size.first, size.second)
                if (frame == null) {
                    val reason = if (frameProvider == null) "未设置 frameProvider" else "返回空帧"
                    throw IOException("获取 H.264 帧失败（$reason）")
                }
                if (isTerminated()) return
                val startLen = when {
                    frame.size > 4 && frame[0] == 0.toByte() && frame[1] == 0.toByte() &&
                        frame[2] == 0.toByte() && frame[3] == 1.toByte() -> 4
                    frame.size > 4 && frame[0] == 0.toByte() && frame[1] == 0.toByte() &&
                        frame[2] == 1.toByte() -> 3
                    else -> 0
                }
                if (startLen == 0 || frame.size > MAX_FRAME_BYTES) {
                    throw IOException("H.264 访问单元无效（${frame.size} 字节）")
                }
                val prefixSize = if (sentPrefix) 0 else 8
                val packet = ByteArray(prefixSize + 4 + frame.size)
                putLe32(packet, prefixSize, frame.size)
                System.arraycopy(frame, 0, packet, prefixSize + 4, frame.size)
                sock.write(packet)
                if (!sentPrefix) {
                    sentPrefix = true
                    log("首帧已发送（${frame.size} 字节）")
                }
            }
        } catch (e: Throwable) {
            if (!isTerminated()) {
                failFrom(e, "视频通道 TCP ${PxcProtocol.PORT_VIDEO}")
            }
        }
    }

    private fun awaitMediaSize(): Pair<Int, Int> {
        mutex.lock()
        try {
            val deadline = System.currentTimeMillis() + MEDIA_SIZE_WAIT_MS
            while (!mediaSizeReady && !terminated) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                try {
                    changed.await(remaining, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (mediaSizeReady) {
                return Pair(mediaWidth, mediaHeight)
            }
        } finally {
            mutex.unlock()
        }
        if (isTerminated()) throw IOException("会话已停止")
        throw IOException("视频请求到达但媒体尺寸尚未协商")
    }

    private fun produceFrameWithWait(width: Int, height: Int): ByteArray? {
        var provider = frameProvider
        if (provider == null) {
            val providerDeadline = System.currentTimeMillis() + PROVIDER_WAIT_MS
            while (provider == null && !isTerminated() &&
                System.currentTimeMillis() < providerDeadline
            ) {
                sleepQuietly(PROVIDER_POLL_MS)
                provider = frameProvider
            }
        }
        if (provider == null) return null
        val retryDeadline = System.currentTimeMillis() + FRAME_RETRY_MS
        var produced = tryProduce(provider, width, height)
        while (produced == null && !isTerminated() &&
            System.currentTimeMillis() < retryDeadline
        ) {
            sleepQuietly(FRAME_RETRY_INTERVAL_MS)
            produced = tryProduce(provider, width, height)
        }
        return produced
    }

    private fun tryProduce(provider: FrameProvider, width: Int, height: Int): ByteArray? {
        return try {
            provider.produce(width, height)
        } catch (_: Throwable) {
            null
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    // ---------------------------------------------------------------- 就绪判定与回调

    private fun checkReady() {
        var width = 0
        var height = 0
        val ready = mutex.withLock {
            if (readyNotified || terminated ||
                !mediaSizeReady || !mediaStarted || !videoConnected
            ) {
                false
            } else {
                readyNotified = true
                width = mediaWidth
                height = mediaHeight
                changed.signalAll()
                true
            }
        }
        if (!ready) return
        log("媒体协商完成 ${width}x$height")
        try {
            listener.onReady(width, height)
        } catch (_: Throwable) {
        }
    }

    private fun failFrom(error: Throwable, channel: String) {
        val detail = describe(error)
        finish("$channel：$detail")
    }

    private fun describe(error: Throwable?): String {
        if (error == null) return "未知错误"
        val text = error.message
        return if (text.isNullOrBlank()) error.javaClass.simpleName else text
    }

    private fun log(line: String) {
        try {
            listener.onLog(line)
        } catch (_: Throwable) {
        }
    }

    private fun status(text: String) {
        try {
            listener.onStatus(text)
        } catch (_: Throwable) {
        }
    }

    private fun emitKey(code: Int, type: Int) {
        try {
            listener.onKey(code, type)
        } catch (_: Throwable) {
        }
    }

    private fun emitTouch(x: Int, y: Int, slot: Int, down: Boolean) {
        try {
            listener.onTouch(x, y, slot, down)
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun startThread(name: String, body: () -> Unit) {
        val thread = Thread(body, name)
        thread.isDaemon = true
        thread.start()
    }

    private fun jsonBytes(json: JSONObject): ByteArray =
        json.toString().toByteArray(Charsets.UTF_8)

    private fun putLe32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun closeQuietly(resource: Closeable?) {
        if (resource == null) return
        try {
            resource.close()
        } catch (_: Throwable) {
        }
    }

    /** 线程安全的 socket 包装：读由单一线程持有，写由内部锁串行化。 */
    private class SafeSocket(private val socket: Socket) : Closeable {
        private val writeLock = Any()

        @Volatile
        private var closed = false

        fun input(): DataInputStream = DataInputStream(socket.getInputStream())

        fun write(data: ByteArray) {
            synchronized(writeLock) {
                if (closed) throw SocketException("socket closed")
                val output = socket.getOutputStream()
                output.write(data)
                output.flush()
            }
        }

        override fun close() {
            closed = true
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private companion object {
        const val PREFS_NAME = "pxc_client"
        const val KEY_LAST_IP = "last_ip"
        const val CONNECT_TIMEOUT_MS = 3000
        const val READ_TIMEOUT_MS = 3000
        const val SCAN_TIMEOUT_MS = 400
        const val SCAN_CONCURRENCY = 16
        const val SIGNED_WAIT_MS = 5000L
        const val MEDIA_SIZE_WAIT_MS = 5000L
        const val PROVIDER_WAIT_MS = 2000L
        const val FRAME_RETRY_MS = 1000L
        const val FRAME_RETRY_INTERVAL_MS = 100L
        const val PROVIDER_POLL_MS = 20L
        const val HEARTBEAT_INTERVAL_MS = 2000L
        const val MAX_FRAME_BYTES = 8 * 1024 * 1024
        const val CMD_PROBE_REQUEST = 0x70000010
        const val CMD_PROBE_REPLY = 0x70000011
        val CMD_UNSUPPORTED: Int = 0x80000010.toInt()
        val EMPTY_PAYLOAD = ByteArray(0)
    }
}
