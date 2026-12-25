package com.shilapi.xcertplay.network

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * lwIP 转发层回环测试：假引擎模拟 native 栈回调，真 loopback socket 模拟
 * Java AirPlay 侧。native 栈本身的 TCP/UDP/NDP 由 cpp/host_test 覆盖。
 */
class LwipCarPlayTransportTest {

    private class FakeEngine : LwipEngine {
        lateinit var callbacks: LwipEngine.Callbacks
        val tcpSent = LinkedBlockingQueue<Pair<Int, ByteArray>>()
        val udpSent = LinkedBlockingQueue<Triple<Int, Int, ByteArray>>()
        val inputFrames = LinkedBlockingQueue<ByteArray>()
        val tcpClosed = LinkedBlockingQueue<Int>()

        override fun start(
            linkLocal: ByteArray,
            mac: ByteArray,
            callbacks: LwipEngine.Callbacks,
        ): Boolean {
            this.callbacks = callbacks
            return true
        }

        override fun inputFrame(frame: ByteArray) {
            inputFrames.offer(frame)
        }

        override fun tcpSend(connId: Int, data: ByteArray) {
            tcpSent.offer(connId to data)
            callbacks.onTcpDrained(connId, 0)
        }

        override fun tcpClose(connId: Int) {
            tcpClosed.offer(connId)
        }
        override fun tcpResume(connId: Int) = Unit

        override fun udpSend(localPort: Int, peerPort: Int, data: ByteArray) {
            udpSent.offer(Triple(localPort, peerPort, data))
        }

        override fun close() = Unit
    }

    private class FakeNcm : NcmFrameIo {
        val sent = LinkedBlockingQueue<ByteArray>()
        override fun recv(timeoutMillis: Long): ByteArray? {
            Thread.sleep(10)
            return null
        }

        override fun send(frame: ByteArray, timeoutMillis: Int) {
            sent.offer(frame)
        }

        override fun close() = Unit
    }

    private fun startedTransport(): Triple<LwipCarPlayTransport, FakeEngine, FakeNcm> {
        val engine = FakeEngine()
        val ncm = FakeNcm()
        val transport = LwipCarPlayTransport(ncm, engine)
        val linkLocal = ByteArray(16).also { it[0] = 0xfe.toByte(); it[1] = 0x80.toByte(); it[15] = 1 }
        assertTrue(transport.start(linkLocal, ByteArray(6)))
        return Triple(transport, engine, ncm)
    }

    @Test
    fun tcpForwardingBothWays() {
        val (transport, engine, _) = startedTransport()
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        try {
            val accepted = engine.callbacks.onTcpAccept(
                connId = 1,
                dstPort = server.localPort,
                peerAddr = ByteArray(16),
                peerPort = 50000,
            )
            assertTrue(accepted)
            val javaSide = server.accept()
            javaSide.soTimeout = 3000

            // iPhone -> Java
            assertTrue(engine.callbacks.onTcpData(1, "hello".toByteArray()))
            val buf = ByteArray(5)
            var read = 0
            while (read < 5) {
                val n = javaSide.getInputStream().read(buf, read, 5 - read)
                assertTrue(n > 0)
                read += n
            }
            assertEquals("hello", String(buf))
            // 转发后对端是 loopback，acceptFrom(expected=127.0.0.1) 校验自洽
            assertTrue(javaSide.inetAddress.isLoopbackAddress)

            // Java -> iPhone
            javaSide.getOutputStream().write("world".toByteArray())
            javaSide.getOutputStream().flush()
            val sent = engine.tcpSent.poll(3, TimeUnit.SECONDS)
            assertEquals(1, sent?.first)
            assertArrayEquals("world".toByteArray(), sent?.second)

            engine.callbacks.onTcpClosed(1)
            javaSide.close()
        } finally {
            server.close()
            transport.close()
        }
    }

    @Test
    fun tcpHalfCloseKeepsOutboundOpen() {
        val (transport, engine, _) = startedTransport()
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        try {
            assertTrue(engine.callbacks.onTcpAccept(3, server.localPort, ByteArray(16), 50000))
            val javaSide = server.accept()
            javaSide.soTimeout = 3000
            assertTrue(engine.callbacks.onTcpData(3, "req".toByteArray()))
            engine.callbacks.onTcpPeerFin(3)
            // Java 侧读到请求后 EOF
            val buf = ByteArray(16)
            var total = 0
            while (true) {
                val n = javaSide.getInputStream().read(buf, total, buf.size - total)
                if (n < 0) break
                total += n
            }
            assertEquals("req", String(buf, 0, total))
            // 半关闭下 Java 响应仍能发回 iPhone
            javaSide.getOutputStream().write("resp".toByteArray())
            javaSide.getOutputStream().flush()
            val sent = engine.tcpSent.poll(3, TimeUnit.SECONDS)
            assertEquals(3, sent?.first)
            assertArrayEquals("resp".toByteArray(), sent?.second)
            javaSide.close()
        } finally {
            server.close()
            transport.close()
        }
    }

    @Test
    fun tcpAcceptRejectedWhenNoJavaListener() {
        val (transport, engine, _) = startedTransport()
        try {
            // 找一个没人监听的端口。accept 回调在栈线程上立即返回 true
            // （异步 connect），连接失败后应通知 native 关闭该连接。
            val probe = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            val deadPort = probe.localPort
            probe.close()
            assertTrue(
                engine.callbacks.onTcpAccept(2, deadPort, ByteArray(16), 50000),
            )
            assertEquals(2, engine.tcpClosed.poll(3, TimeUnit.SECONDS))
        } finally {
            transport.close()
        }
    }

    /**
     * 顺序隔离：本用例排在填满 UDP 代理表的
     * [udpProxyRotationEvictsUnestablishedInsteadOfBlockingLegitFlow] 之后时，
     * 前一用例的 16 条代理接收线程可能还在退出、静态 active 也可能尚未清，
     * 与本用例的真 UDP loopback 收发抢时序（3 秒超时下偶发红）。开跑前等
     * 它们排空再开始，使结果与用例执行顺序无关；等不到不硬失败，仍跑本体
     * 断言如实红/绿，不靠等待掩盖问题。独立 fork 单跑本用例时无残留，
     * 立即返回。
     */
    private fun awaitPreviousTransportDrained() {
        val deadlineMillis = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadlineMillis) {
            val lingeringProxyThreads = Thread.getAllStackTraces().keys.any {
                it.isAlive && it.name.startsWith("carplay-lwip-udp-")
            }
            if (!lingeringProxyThreads && LwipCarPlayTransport.active == null) return
            Thread.sleep(20)
        }
        assertNull(
            "previous LwipCarPlayTransport still active before UDP test",
            LwipCarPlayTransport.active,
        )
    }

    @Test
    fun udpForwardingBothWaysAndEgress() {
        // 环境门（CI 排除）：本用例要真 UDP loopback 收发，沙箱/CI 环境禁
        // UDP 时只会超时红，与代码回归无关。CI（variants.yml）传
        // -Dqplay.test.skipUdpLoopback=true（经 build.gradle.kts 转发到
        // 单测 JVM）时在此 Assume 跳过 —— 测试报告里记 skipped，不记
        // passed，CI 门禁不覆盖本用例；发版前须在可 UDP 的环境本地跑：
        // ./gradlew :app:testGithubDebugUnitTest \
        //   --tests "*LwipCarPlayTransportTest.udpForwardingBothWaysAndEgress"
        assumeFalse(
            "skipped by qplay.test.skipUdpLoopback=true: real UDP loopback " +
                "unavailable/timing-sensitive in sandbox/CI, not covered by CI gate",
            System.getProperty("qplay.test.skipUdpLoopback") == "true",
        )
        awaitPreviousTransportDrained()
        val (transport, engine, _) = startedTransport()
        val javaUdp = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        // 超时放宽到 10 秒：断言内容不变，只是不让机器负载/用例顺序决定红绿。
        javaUdp.soTimeout = 10_000
        try {
            // iPhone -> Java（音频/NTP 入站）
            engine.callbacks.onUdpData(
                localPort = javaUdp.localPort,
                peerAddr = ByteArray(16),
                peerPort = 50001,
                data = "ping".toByteArray(),
            )
            val packet = DatagramPacket(ByteArray(64), 64)
            javaUdp.receive(packet)
            assertEquals("ping", String(packet.data, 0, packet.length))

            // Java 回包给代理 -> iPhone
            javaUdp.send(
                DatagramPacket(
                    "pong".toByteArray(),
                    4,
                    packet.address,
                    packet.port,
                ),
            )
            val reply = engine.udpSent.poll(10, TimeUnit.SECONDS)
            assertEquals(javaUdp.localPort, reply?.first)
            assertEquals(50001, reply?.second)
            assertArrayEquals("pong".toByteArray(), reply?.third)

            // 出站主动发起（NTP 请求/麦克风）：loopback 目的地被拦截
            assertTrue(
                LwipCarPlayTransport.trySendUdp(
                    localPort = javaUdp.localPort,
                    destination = InetSocketAddress("127.0.0.1", 50001),
                    data = "req".toByteArray(),
                ),
            )
            val egress = engine.udpSent.poll(10, TimeUnit.SECONDS)
            assertArrayEquals("req".toByteArray(), egress?.third)

            // 非 loopback 目的地不拦截
            assertFalse(
                LwipCarPlayTransport.trySendUdp(
                    localPort = javaUdp.localPort,
                    destination = InetSocketAddress("192.168.1.2", 50001),
                    data = "x".toByteArray(),
                ),
            )
        } finally {
            javaUdp.close()
            transport.close()
        }
        // 关闭后不再拦截
        assertFalse(
            LwipCarPlayTransport.trySendUdp(
                localPort = 1234,
                destination = InetSocketAddress("127.0.0.1", 50001),
                data = "x".toByteArray(),
            ),
        )
    }

    @Test
    fun portWhitelistMatchesAirPlayListeners() {
        // 默认段（探测失败回落）：RTSP 7000 + 32768..65535 放行；
        // ADB 5555、Web 显示 18080 及其它固定端口挡下。
        val def = LwipCarPlayTransport.EPHEMERAL_PORT_MIN..LwipCarPlayTransport.EPHEMERAL_PORT_MAX
        assertTrue(LwipCarPlayTransport.isForwardableTcpPort(7000, def))
        assertTrue(LwipCarPlayTransport.isForwardableTcpPort(32768, def))
        assertTrue(LwipCarPlayTransport.isForwardableTcpPort(60999, def))
        assertFalse(LwipCarPlayTransport.isForwardableTcpPort(5555, def))
        assertFalse(LwipCarPlayTransport.isForwardableTcpPort(18080, def))
        assertFalse(LwipCarPlayTransport.isForwardableTcpPort(32767, def))
        assertFalse(LwipCarPlayTransport.isForwardableTcpPort(0, def))
        // UDP: timing/keepAlive/音频全是临时端口；7000 不是 UDP 服务。
        assertTrue(LwipCarPlayTransport.isForwardableUdpPort(40000, def))
        assertFalse(LwipCarPlayTransport.isForwardableUdpPort(7000, def))
        assertFalse(LwipCarPlayTransport.isForwardableUdpPort(5555, def))
        assertFalse(LwipCarPlayTransport.isForwardableUdpPort(5353, def))
    }

    @Test
    fun probedLowEphemeralRangeAllowsBindZeroPortsButStillBlocks5555() {
        // 车机 ip_local_port_range 起点低（如 1024）：bind(0) 落 20000
        // 必须放行（旧 >=32768 假设会误挡），5555/18080 落入段内仍恒挡。
        val low = LwipCarPlayTransport.parseEphemeralRange("1024\t65535")!!
        assertEquals(1024..65535, low)
        assertTrue(LwipCarPlayTransport.isForwardableTcpPort(20000, low))
        assertTrue(LwipCarPlayTransport.isForwardableUdpPort(20000, low))
        assertFalse(LwipCarPlayTransport.isForwardableTcpPort(5555, low))
        assertFalse(LwipCarPlayTransport.isForwardableUdpPort(5555, low))
        assertFalse(LwipCarPlayTransport.isForwardableTcpPort(18080, low))
        assertFalse(LwipCarPlayTransport.isForwardableUdpPort(18080, low))
        // 特权段恒不放行，解析时钳到 1024。
        assertEquals(1024..60999, LwipCarPlayTransport.parseEphemeralRange("1 60999"))
        // 段外端口挡下（探测段上限生效）。
        val narrow = LwipCarPlayTransport.parseEphemeralRange("32768 60999")!!
        assertFalse(LwipCarPlayTransport.isForwardableTcpPort(61000, narrow))
        // 非法内容解析为 null，调用方回落默认段。
        assertEquals(null, LwipCarPlayTransport.parseEphemeralRange(null))
        assertEquals(null, LwipCarPlayTransport.parseEphemeralRange("junk"))
        assertEquals(null, LwipCarPlayTransport.parseEphemeralRange("60999 32768"))
        assertEquals(null, LwipCarPlayTransport.parseEphemeralRange("32768 99999"))
    }

    @Test
    fun udpProxyEvictionPolicyProtectsEstablishedFlows() {
        val now = 1_000_000L
        fun cand(port: Int, idleMs: Long, inbound: Long, outbound: Long) =
            UdpProxyEvictionPolicy.Candidate(port, now - idleMs, inbound, outbound)
        // 喷洒的一次性端口（无回包、1 包）最先被淘汰，取最久未活动者。
        assertEquals(
            40001,
            UdpProxyEvictionPolicy.pickVictim(
                listOf(
                    cand(40000, idleMs = 0, inbound = 50, outbound = 50),
                    cand(40001, idleMs = 5_000, inbound = 1, outbound = 0),
                    cand(40002, idleMs = 1_000, inbound = 1, outbound = 0),
                ),
                now,
            ),
        )
        // 满表已建立活跃流：不淘汰任何人。
        assertEquals(
            null,
            UdpProxyEvictionPolicy.pickVictim(
                listOf(
                    cand(40000, idleMs = 0, inbound = 50, outbound = 50),
                    cand(40001, idleMs = 1_000, inbound = 10, outbound = 0),
                ),
                now,
            ),
        )
        // 已建立但长空闲（轮换掉的旧会话）可淘汰。
        assertEquals(
            40000,
            UdpProxyEvictionPolicy.pickVictim(
                listOf(
                    cand(40000, idleMs = 121_000, inbound = 50, outbound = 50),
                    cand(40001, idleMs = 0, inbound = 50, outbound = 50),
                ),
                now,
            ),
        )
    }

    @Test
    fun tcpAcceptBlockedForNonAirPlayPort() {
        val (transport, engine, _) = startedTransport()
        try {
            assertFalse(engine.callbacks.onTcpAccept(9, 5555, ByteArray(16), 50000))
            assertFalse(engine.callbacks.onTcpAccept(10, 18080, ByteArray(16), 50000))
        } finally {
            transport.close()
        }
    }

    @Test
    fun udpProxyRotationEvictsUnestablishedInsteadOfBlockingLegitFlow() {
        val (transport, engine, _) = startedTransport()
        try {
            // 喷洒填满代理表：每端口只有 1 个入站包、无回包（未建立）。
            for (i in 0 until LwipCarPlayTransport.MAX_UDP_PROXIES) {
                engine.callbacks.onUdpData(40000 + i, ByteArray(16), 50001, "x".toByteArray())
            }
            // 合法新流出站：淘汰最旧的未建立代理挤入，而不是被顶满丢弃。
            assertTrue(
                LwipCarPlayTransport.trySendUdp(
                    localPort = 41000,
                    destination = InetSocketAddress("127.0.0.1", 50001),
                    data = "legit".toByteArray(),
                ),
            )
            val sent = engine.udpSent.poll(3, TimeUnit.SECONDS)
            assertEquals(41000, sent?.first)
            assertArrayEquals("legit".toByteArray(), sent?.third)
            // 白名单外 UDP 入站不建代理、不转发（5555 无回包可验，靠不抛错）。
            engine.callbacks.onUdpData(5555, ByteArray(16), 50001, "evil".toByteArray())
        } finally {
            transport.close()
        }
    }

    @Test
    fun outputFramesGoToNcm() {
        val (transport, engine, ncm) = startedTransport()
        try {
            engine.callbacks.onOutputFrame(byteArrayOf(1, 2, 3))
            val frame = ncm.sent.poll(3, TimeUnit.SECONDS)
            assertArrayEquals(byteArrayOf(1, 2, 3), frame)
        } finally {
            transport.close()
        }
    }
}
