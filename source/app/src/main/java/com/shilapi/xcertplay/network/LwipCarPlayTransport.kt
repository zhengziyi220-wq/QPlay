package com.shilapi.xcertplay.network

import android.util.Log
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 有线 CarPlay 免 VPN 传输层：lwIP 用户态 IPv6 栈终结 iPhone 的 TCP/UDP，
 * 再本地转发到现有 Java AirPlay socket（127.0.0.1 同端口）。
 *
 * 转发后 Java 侧看到的对端统一是 127.0.0.1，AirPlaySession 的 peer 地址、
 * event/screen/iAP tunnel 的 acceptFrom(expected) 校验因此仍然自洽。
 * UDP 入站经每端口一个代理 socket 转发，Java 回包给代理、代理再经 lwIP
 * 发回 iPhone；出站主动发起（NTP 请求、麦克风 RTP）由发送方改走
 * [trySendUdp]（见 NtpClock / MicrophoneUplink 的 loopback 目的地判断）。
 *
 * 设计说明见 docs/CarPlay有线免VPN-lwIP设计.md。
 */
/** NCM 帧收发抽象，生产实现是 [NcmUsbBridge]，单元测试用假实现。 */
internal interface NcmFrameIo : Closeable {
    fun recv(timeoutMillis: Long): ByteArray?
    fun send(frame: ByteArray, timeoutMillis: Int)
}

internal class LwipCarPlayTransport(
    private val ncm: NcmFrameIo,
    private val engine: LwipEngine = LwipNative(),
    private val onError: (Throwable) -> Unit = {},
) : Closeable {

    constructor(
        ncm: NcmUsbBridge,
        onError: (Throwable) -> Unit = {},
    ) : this(
        object : NcmFrameIo {
            override fun recv(timeoutMillis: Long): ByteArray? = ncm.recv(timeoutMillis)
            override fun send(frame: ByteArray, timeoutMillis: Int) =
                ncm.send(frame, timeoutMillis)
            override fun close() = ncm.close()
        },
        LwipNative(),
        onError,
    )

    private val running = AtomicBoolean(false)

    @Volatile
    private var peerKnown = false
    private val outputQueue = ArrayBlockingQueue<ByteArray>(OUTPUT_QUEUE_MAX)
    private val droppedOutputFrames = AtomicLong(0)
    private val conns = ConcurrentHashMap<Int, TcpConn>()
    private val udpProxies = ConcurrentHashMap<Int, UdpProxy>()

    @Volatile
    private var recvThread: Thread? = null

    @Volatile
    private var sendThread: Thread? = null

    fun start(linkLocal: ByteArray, mac: ByteArray): Boolean {
        if (!running.compareAndSet(false, true)) return false
        outputQueue.clear()
        val started = try {
            engine.start(linkLocal, mac, callbacks)
        } catch (error: Throwable) {
            Log.w(TAG, "lwIP engine start failed", error)
            false
        }
        if (!started) {
            running.set(false)
            return false
        }
        active = this
        sendThread = Thread(::runSender, "carplay-lwip-out").apply {
            isDaemon = true
            start()
        }
        recvThread = Thread(::runReceiver, "carplay-lwip-in").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "lwIP wired transport started (no VPN)")
        return true
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        if (active === this) active = null
        conns.values.forEach { it.abort() }
        conns.clear()
        udpProxies.values.forEach { it.close() }
        udpProxies.clear()
        engine.close()
        ncm.close()
        recvThread?.interrupt()
        sendThread?.interrupt()
        Log.i(TAG, "lwIP wired transport closed, droppedOutput=${droppedOutputFrames.get()}")
    }

    /**
     * 出站主动 UDP（NTP 请求 / 麦克风）：经绑同一本地端口的 lwIP PCB 发出，
     * 并确保该端口的代理 socket 存在以便入站回复能转发回来。
     */
    fun sendUdp(localPort: Int, peerPort: Int, data: ByteArray): Boolean {
        if (!running.get() || !peerKnown) return false
        if (!isForwardableUdpPort(localPort)) {
            // 本地端口不是我们绑的临时端口：吞掉并记日志，绝不返回 false 让
            // 调用方把包发到 127.0.0.1 上的同号本地服务。
            logBlocked("UDP egress", localPort)
            return true
        }
        val proxy = udpProxy(localPort) ?: return true // 超限已记日志，吞包防回落 loopback
        proxy.lastPeerPort = peerPort
        engine.udpSend(localPort, peerPort, data)
        return true
    }

    /** 被白名单挡下的端口日志节流：扫描式探测不能刷爆日志。 */
    private val blockedLogLock = Object()
    private var blockedCount = 0L
    private var blockedLogAtMillis = 0L

    private fun logBlocked(kind: String, port: Int) {
        synchronized(blockedLogLock) {
            blockedCount++
            val now = System.currentTimeMillis()
            if (now - blockedLogAtMillis < BLOCKED_LOG_INTERVAL_MILLIS) return
            blockedLogAtMillis = now
            Log.w(
                TAG,
                "lwIP forward blocked $kind port=$port (not AirPlay; total blocked=$blockedCount)",
            )
        }
    }

    private fun runReceiver() {
        try {
            while (running.get()) {
                val frame = ncm.recv(RECV_TIMEOUT_MILLIS) ?: continue
                engine.inputFrame(frame)
            }
        } catch (error: Throwable) {
            if (running.get()) onError(error)
        }
    }

    private fun runSender() {
        try {
            while (running.get()) {
                val frame = outputQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                ncm.send(frame, SEND_TIMEOUT_MILLIS)
            }
        } catch (error: Throwable) {
            if (running.get()) onError(error)
        }
    }

    private val udpProxyLock = Object()

    /**
     * 每端口一个代理 socket + 一条接收线程。数量必须有上限：iPhone 向
     * 大量临时端口发 UDP 就能逐个建代理，线程/socket 无界增长。
     * 超限返回 null 并记日志，调用方丢包。正常会话实际用到的是
     * timing/keepAlive/音频 data+control（每流 2 个）/麦克风，远低于上限；
     * 空闲代理 120 秒自退（见 UdpProxy），轮换端口不会长期占位。
     */
    private fun udpProxy(localPort: Int): UdpProxy? {
        // 不用 computeIfAbsent：那是 API 24+ 的默认方法，老车机上会崩。
        // 创建路径加锁串行化，保证上限检查与占位原子（入站/出站多线程并发）。
        synchronized(udpProxyLock) {
            udpProxies[localPort]?.let { return it }
            if (udpProxies.size >= MAX_UDP_PROXIES) {
                // 满时先淘汰可淘汰者（未建立的喷洒/轮换旧端口、长空闲者），
                // 不让端口轮换/喷洒把合法新流顶满 120 秒；已建立且近期活跃
                // 的流永不淘汰（见 UdpProxyEvictionPolicy）。
                val victimPort = UdpProxyEvictionPolicy.pickVictim(
                    udpProxies.values.map { it.snapshot() },
                    System.currentTimeMillis(),
                )
                val victim = victimPort?.let { udpProxies.remove(it) }
                if (victim == null) {
                    Log.w(
                        TAG,
                        "lwIP UDP proxy limit $MAX_UDP_PROXIES reached, dropping port=$localPort",
                    )
                    return null
                }
                victim.close()
                Log.i(TAG, "lwIP UDP proxy evicted idle/unestablished port=$victimPort for port=$localPort")
            }
            val created = UdpProxy(localPort)
            val existing = udpProxies.putIfAbsent(localPort, created)
            if (existing != null) {
                created.close()
                return existing
            }
            return created
        }
    }

    private val callbacks = object : LwipEngine.Callbacks {
        override fun onOutputFrame(frame: ByteArray) {
            if (!outputQueue.offer(frame)) {
                droppedOutputFrames.incrementAndGet()
            }
        }

        override fun onTcpAccept(connId: Int, dstPort: Int, peerAddr: ByteArray, peerPort: Int): Boolean {
        // loopback 转发白名单：只放行 AirPlay 端口。否则 iPhone 可经 lwIP
        // 直达车机 127.0.0.1 任意服务（ADB 5555、Web 显示 18080 等）。
        if (!isForwardableTcpPort(dstPort)) {
            logBlocked("TCP", dstPort)
            return false
        }
        peerKnown = true
        // Accept immediately and connect on a side thread: this callback
        // runs on the single stack thread, a blocking connect would stall
        // NDP/ACK/retransmit timers for the whole link. Inbound data
        // queues in the TcpConn until the loopback socket is ready.
        val conn = TcpConn(connId)
        conns[connId] = conn
        conn.startWriter()
        Thread({
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(LOOPBACK, dstPort), CONNECT_TIMEOUT_MILLIS)
                conn.attachSocket(socket)
                Log.i(TAG, "TCP forward conn=$connId -> 127.0.0.1:$dstPort (peer port $peerPort)")
            } catch (e: Exception) {
                Log.w(TAG, "TCP forward conn=$connId -> 127.0.0.1:$dstPort failed: ${e.message}")
                conns.remove(connId)
                conn.abort()
                engine.tcpClose(connId)
            }
        }, "lwip-connect-$connId").apply { isDaemon = true; start() }
        return true
    }

        override fun onTcpData(connId: Int, data: ByteArray): Boolean {
            val conn = conns[connId] ?: return false
            return conn.offerInbound(data)
        }

        override fun onTcpPeerFin(connId: Int) {
            // 半关闭：writer 排空入站后给 Java 侧 EOF，reader 方向保持
            // 打开，Java 侧的响应仍能发回 iPhone。
            conns[connId]?.onPeerFin()
        }

        override fun onTcpClosed(connId: Int) {
            conns.remove(connId)?.onClosed()
        }

        override fun onTcpDrained(connId: Int, queuedBytes: Long) {
            conns[connId]?.onDrained(queuedBytes)
        }

        override fun onUdpData(
            localPort: Int,
            peerAddr: ByteArray,
            peerPort: Int,
            data: ByteArray,
        ) {
            if (!isForwardableUdpPort(localPort)) {
                logBlocked("UDP", localPort)
                return
            }
            peerKnown = true
            val proxy = udpProxy(localPort) ?: return
            proxy.lastPeerPort = peerPort
            proxy.forwardInbound(data)
        }
    }

    /** 一条转发中的 TCP 连接：lwIP <-> loopback socket，双向泵 + 背压。 */
    private inner class TcpConn(private val connId: Int) {
        @Volatile
        private var socket: Socket? = null
        private val inbound = LinkedBlockingQueue<ByteArray>()
        private val inboundBytes = AtomicLong(0)
        @Volatile
        private var peerFin = false
        @Volatile
        private var closed = false
        @Volatile
        private var inboundBlocked = false
        private val outboundQueued = AtomicLong(0)
        private val outboundLock = Object()

        fun attachSocket(s: Socket) {
            socket = s
            synchronized(outboundLock) { outboundLock.notifyAll() }
            Thread({ readerLoop(s) }, "lwip-tcp-read-$connId")
                .apply { isDaemon = true; start() }
        }

        fun abort() {
            closed = true
            synchronized(outboundLock) { outboundLock.notifyAll() }
            runCatching { socket?.close() }
        }

        fun offerInbound(data: ByteArray): Boolean {
            if (closed) return true // drop, connection is gone anyway
            if (inboundBytes.get() > INBOUND_QUEUE_MAX_BYTES) {
                inboundBlocked = true
                return false
            }
            inboundBytes.addAndGet(data.size.toLong())
            inbound.offer(data)
            return true
        }

        /** Peer FIN: drain queued inbound, then EOF to Java; the reader
         * direction stays open so a Java-side response still gets out. */
        fun onPeerFin() {
            peerFin = true
        }

        fun onClosed() {
            closed = true
            synchronized(outboundLock) { outboundLock.notifyAll() }
            runCatching { socket?.close() }
        }

        fun onDrained(queued: Long) {
            outboundQueued.set(queued)
            synchronized(outboundLock) { outboundLock.notifyAll() }
        }

        fun startWriter() {
            Thread({ writerLoop() }, "lwip-tcp-write-$connId")
                .apply { isDaemon = true; start() }
        }

        private fun writerLoop() {
            try {
                while (!closed) {
                    val s = socket
                    if (s == null) {
                        synchronized(outboundLock) { outboundLock.wait(500) }
                        continue
                    }
                    val chunk = inbound.poll(200, TimeUnit.MILLISECONDS)
                    if (chunk == null) {
                        if (peerFin) {
                            runCatching { s.shutdownOutput() }
                            return
                        }
                        continue
                    }
                    val out = s.getOutputStream()
                    out.write(chunk)
                    out.flush()
                    inboundBytes.addAndGet(-chunk.size.toLong())
                    if (inboundBlocked &&
                        inboundBytes.get() < INBOUND_QUEUE_MAX_BYTES / 2
                    ) {
                        inboundBlocked = false
                        engine.tcpResume(connId)
                    }
                }
            } catch (e: Exception) {
                if (!closed) {
                    Log.w(TAG, "TCP write conn=$connId failed: ${e.message}")
                    engine.tcpClose(connId)
                }
            }
        }

        private fun readerLoop(s: Socket) {
            val buffer = ByteArray(64 * 1024)
            try {
                val input = s.getInputStream()
                while (!closed) {
                    // Pace loopback reads against the native send queue so
                    // a slow peer cannot grow memory without bound. The
                    // native side also hard-bounds its command queue.
                    synchronized(outboundLock) {
                        while (!closed && outboundQueued.get() > OUTBOUND_QUEUE_MAX_BYTES) {
                            outboundLock.wait(500)
                        }
                    }
                    if (closed) break
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) {
                        val data = buffer.copyOf(n)
                        outboundQueued.addAndGet(n.toLong())
                        engine.tcpSend(connId, data)
                    }
                }
            } catch (e: Exception) {
                if (!closed) Log.w(TAG, "TCP read conn=$connId failed: ${e.message}")
            } finally {
                // Java side done (EOF or error): local close. The native
                // side finishes after its queue drains and reports
                // onTcpClosed, which closes the socket for real.
                if (!closed) engine.tcpClose(connId)
            }
        }
    }

    private inner class UdpProxy(private val localPort: Int) : Closeable {
        @Volatile
        var lastPeerPort: Int = 0

        private val socket = DatagramSocket(
            InetSocketAddress(LOOPBACK, 0),
        )
        private val proxyClosed = AtomicBoolean(false)

        @Volatile
        private var lastActivityMillis = System.currentTimeMillis()

        // 流建立证据（淘汰判定用）：入站包数 / Java 侧回包数。
        private val inboundCount = java.util.concurrent.atomic.AtomicLong(0)
        private val outboundCount = java.util.concurrent.atomic.AtomicLong(0)

        fun snapshot(): UdpProxyEvictionPolicy.Candidate =
            UdpProxyEvictionPolicy.Candidate(
                port = localPort,
                lastActivityMillis = lastActivityMillis,
                inboundCount = inboundCount.get(),
                outboundCount = outboundCount.get(),
            )

        init {
            Thread(::runProxyReceiver, "carplay-lwip-udp-$localPort").apply {
                isDaemon = true
                start()
            }
        }

        fun forwardInbound(data: ByteArray) {
            if (proxyClosed.get()) return
            inboundCount.incrementAndGet()
            lastActivityMillis = System.currentTimeMillis()
            try {
                socket.send(DatagramPacket(data, data.size, LOOPBACK, localPort))
            } catch (_: Exception) {
            }
        }

        private fun runProxyReceiver() {
            val buffer = ByteArray(UDP_BUFFER_BYTES)
            socket.soTimeout = 5_000
            while (!proxyClosed.get() && running.get()) {
                // Ephemeral ports rotate every session; idle proxies
                // retire themselves instead of accumulating forever.
                if (System.currentTimeMillis() - lastActivityMillis >
                    UDP_PROXY_IDLE_MILLIS
                ) {
                    udpProxies.remove(localPort, this)
                    close()
                    return
                }
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: Exception) {
                    if (proxyClosed.get()) return
                    continue
                }
                outboundCount.incrementAndGet()
                lastActivityMillis = System.currentTimeMillis()
                val peerPort = lastPeerPort
                if (peerPort > 0) {
                    engine.udpSend(
                        localPort,
                        peerPort,
                        packet.data.copyOf(packet.length),
                    )
                }
            }
        }

        override fun close() {
            if (!proxyClosed.compareAndSet(false, true)) return
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "xcertplay-lwip"
        private const val OUTPUT_QUEUE_MAX = 512
        private const val RECV_TIMEOUT_MILLIS = 1_000L
        private const val SEND_TIMEOUT_MILLIS = 2_000
        private const val CONNECT_TIMEOUT_MILLIS = 2_000
        private const val READ_CHUNK_BYTES = 64 * 1024
        private const val UDP_BUFFER_BYTES = 65_536
        private const val UDP_PROXY_IDLE_MILLIS = 120_000L
        private const val INBOUND_QUEUE_MAX_BYTES = 2L * 1024 * 1024
        private const val OUTBOUND_QUEUE_MAX_BYTES = 512L * 1024
        private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

        /** UDP 代理（socket+线程）数量上限，依据见 [udpProxy]。 */
        const val MAX_UDP_PROXIES = 16
        private const val BLOCKED_LOG_INTERVAL_MILLIS = 10_000L

        /** AirPlay RTSP 固定监听端口（AirPlayConfig.port 默认值）。 */
        const val RTSP_PORT = 7000

        /**
         * 临时端口段：探测本机 ip_local_port_range，不再假设 >=32768。
         * 核查结论（2026-12-18 逐个看过监听代码）：除 RTSP 7000 外，
         * AirPlay 全部监听都是 bind(0) 的临时端口，SETUP 应答里告诉
         * iPhone —— event/screen/iAP/音频 data+control/timing/keepAlive，
         * 麦克风出站本地 socket 同样 bind(0)，RTSP 7000 被占时也回落
         * bind(0)。但临时段起点是设备配置：部分车机 ip_local_port_range
         * 起点低于 32768，bind(0) 落在 32768 以下会被旧白名单误挡。
         * 故启动时探测本机段（native 侧同口径探测，见
         * qlwip_probe_ephemeral_range），探测不到回落历史默认
         * 32768..65535。已知固定服务 ADB 5555 / Web 显示 18080 即使落入
         * 探测段也恒挡，1024 以下恒挡（7000 除外）。残余风险：其它应用
         * 恰好在临时段监听的服务仍可达 —— 无动态注册表时这是下限。
         */
        const val EPHEMERAL_PORT_MIN = 32768
        const val EPHEMERAL_PORT_MAX = 65535
        const val ADB_PORT = 5555
        const val WEB_DISPLAY_PORT = 18080

        /** 探测到的本机临时端口段（进程内缓存；探测失败为默认段）。 */
        val ephemeralRange: IntRange by lazy {
            probeEphemeralRange() ?: EPHEMERAL_PORT_MIN..EPHEMERAL_PORT_MAX
        }

        /** 解析 ip_local_port_range 内容（"32768\t60999"）；非法返回 null。 */
        fun parseEphemeralRange(text: String?): IntRange? {
            val parts = text?.trim()?.split(Regex("\\s+")) ?: return null
            if (parts.size != 2) return null
            val lo = parts[0].toIntOrNull() ?: return null
            val hi = parts[1].toIntOrNull() ?: return null
            if (lo <= 0 || hi > 65535 || lo > hi || hi < 1024) return null
            // 特权段恒不放行：普通应用 bind(0) 不会落到 1024 以下。
            return maxOf(lo, 1024)..hi
        }

        private fun probeEphemeralRange(): IntRange? = runCatching {
            parseEphemeralRange(
                java.io.File("/proc/sys/net/ipv4/ip_local_port_range").readText(),
            )
        }.getOrNull()

        fun isForwardableTcpPort(port: Int, range: IntRange = ephemeralRange): Boolean =
            port != ADB_PORT && port != WEB_DISPLAY_PORT &&
                (port == RTSP_PORT || port in range)

        fun isForwardableUdpPort(port: Int, range: IntRange = ephemeralRange): Boolean =
            port != ADB_PORT && port != WEB_DISPLAY_PORT && port in range

        /** 当前活跃的 lwIP 传输（仅有线 lwIP 模式非空），供 UDP 出站发送方查询。 */
        @Volatile
        var active: LwipCarPlayTransport? = null
            private set

        /**
         * UDP 出站拦截入口：lwIP 模式下目的地是 loopback（转发后的对端）时，
         * 改经 lwIP 发出并返回 true；否则返回 false，调用方走原 socket。
         * 无线 / TUN 模式下 [active] 为空，行为与改造前一致。
         */
        fun trySendUdp(
            localPort: Int,
            destination: InetSocketAddress,
            data: ByteArray,
        ): Boolean {
            val transport = active ?: return false
            if (destination.address?.isLoopbackAddress != true) return false
            return transport.sendUdp(localPort, destination.port, data)
        }
    }
}

/**
 * UDP 代理淘汰策略（纯函数，可单测）：代理表满时挑一个可淘汰者，
 * 让合法新流不被端口轮换/喷洒顶满，同时永不淘汰已建立的活跃流。
 *
 * 判定顺序：
 * 1. 未建立者（从无 Java 侧回包且入站 ≤2 包：喷洒的一次性端口、
 *    轮换掉的旧会话端口）里最久未活动者 —— 淘汰安全，该端口再有
 *    流量时会重建代理；
 * 2. 长空闲者（> [IDLE_EVICT_MILLIS]，与代理自退/native PCB 同口径）
 *    里最久未活动者；
 * 3. 都没有（满表已建立活跃流）返回 null，调用方拒绝新端口。
 */
internal object UdpProxyEvictionPolicy {
    const val IDLE_EVICT_MILLIS = 120_000L
    const val UNESTABLISHED_MAX_INBOUND = 2L

    data class Candidate(
        val port: Int,
        val lastActivityMillis: Long,
        val inboundCount: Long,
        val outboundCount: Long,
    )

    fun pickVictim(candidates: List<Candidate>, nowMillis: Long): Int? {
        val unestablished = candidates
            .filter { it.outboundCount == 0L && it.inboundCount <= UNESTABLISHED_MAX_INBOUND }
            .minByOrNull { it.lastActivityMillis }
        if (unestablished != null) return unestablished.port
        return candidates
            .filter { nowMillis - it.lastActivityMillis > IDLE_EVICT_MILLIS }
            .minByOrNull { it.lastActivityMillis }
            ?.port
    }
}
