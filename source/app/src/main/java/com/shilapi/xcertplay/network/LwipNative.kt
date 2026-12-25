package com.shilapi.xcertplay.network

import android.util.Log

/**
 * 用户态 IPv6 协议栈（lwIP）的引擎接口。生产实现是 [LwipNative]（JNI），
 * 单元测试用假引擎验证转发层。回调全部在 native 栈线程上触发。
 */
// 注意：接口与回调方法必须保持 public，JNI 侧按方法名+签名反射查找，
// internal 的名字修饰会让 GetMethodID 找不到。
interface LwipEngine {
    interface Callbacks {
        /** 一帧要发回 NCM 链路的以太网帧。 */
        fun onOutputFrame(frame: ByteArray)

        /** iPhone 发起的 TCP 连接（目的端口 dstPort）。返回 false 表示拒绝（abort）。 */
        fun onTcpAccept(connId: Int, dstPort: Int, peerAddr: ByteArray, peerPort: Int): Boolean

        /** TCP 入站数据。返回 false 施加背压，数据会被扣住，[tcpResume] 后重投。 */
        fun onTcpData(connId: Int, data: ByteArray): Boolean

        /** 连接结束（对端 FIN / 错误 / 本地关闭完成），每条连接只触发一次。 */
        /** Peer FIN: inbound EOF, outbound still open (half-close). */
        fun onTcpPeerFin(connId: Int)
        fun onTcpClosed(connId: Int)

        /** 出站队列深度变化，转发层据此解除 loopback 读取的节流。 */
        fun onTcpDrained(connId: Int, queuedBytes: Long)

        /** UDP 入站数据报（目的为本地 localPort）。 */
        fun onUdpData(localPort: Int, peerAddr: ByteArray, peerPort: Int, data: ByteArray)
    }

    /** 启动栈。linkLocal 为车机 fe80::/64 地址（16 字节），mac 为车机以太网 MAC。 */
    fun start(linkLocal: ByteArray, mac: ByteArray, callbacks: Callbacks): Boolean
    fun inputFrame(frame: ByteArray)
    fun tcpSend(connId: Int, data: ByteArray)
    fun tcpClose(connId: Int)
    fun tcpResume(connId: Int)
    fun udpSend(localPort: Int, peerPort: Int, data: ByteArray)
    fun close()
}

/**
 * JNI 实现：libqplay_lwip.so（lwIP 2.2.1，BSD 3-clause，见 third_party/lwip）。
 * native 侧自带栈线程与命令队列，本类只做转发。加载失败（老车机低于 API 24 等）
 * 时 [available] 为 false，调用方回退旧 TUN 路径。
 */
internal class LwipNative : LwipEngine {
    @Volatile
    private var handle: Long = 0

    // Serializes entry points against close(): without it a thread can
    // read the handle, then call into native after nativeDestroy freed
    // the bridge (use-after-free on every disconnect race).
    private val lock = Any()

    override fun start(linkLocal: ByteArray, mac: ByteArray, callbacks: LwipEngine.Callbacks): Boolean {
        if (!available) return false
        handle = nativeCreate(callbacks, linkLocal, mac)
        return handle != 0L
    }

    override fun inputFrame(frame: ByteArray) {
        synchronized(lock) {
            val h = handle
            if (h != 0L) nativeInputFrame(h, frame)
        }
    }

    override fun tcpSend(connId: Int, data: ByteArray) {
        synchronized(lock) {
            val h = handle
            if (h != 0L) nativeTcpSend(h, connId, data)
        }
    }

    override fun tcpClose(connId: Int) {
        synchronized(lock) {
            val h = handle
            if (h != 0L) nativeTcpClose(h, connId)
        }
    }

    override fun tcpResume(connId: Int) {
        synchronized(lock) {
            val h = handle
            if (h != 0L) nativeTcpResume(h, connId)
        }
    }

    override fun udpSend(localPort: Int, peerPort: Int, data: ByteArray) {
        synchronized(lock) {
            val h = handle
            if (h != 0L) nativeUdpSend(h, localPort, peerPort, data)
        }
    }

    override fun close() {
        synchronized(lock) {
            val h = handle
            handle = 0
            if (h != 0L) nativeDestroy(h)
        }
    }

    private external fun nativeCreate(
        callbacks: LwipEngine.Callbacks,
        linkLocal: ByteArray,
        mac: ByteArray,
    ): Long

    private external fun nativeDestroy(handle: Long)
    private external fun nativeInputFrame(handle: Long, frame: ByteArray)
    private external fun nativeTcpSend(handle: Long, connId: Int, data: ByteArray)
    private external fun nativeTcpClose(handle: Long, connId: Int)
    private external fun nativeTcpResume(handle: Long, connId: Int)
    private external fun nativeUdpSend(handle: Long, localPort: Int, peerPort: Int, data: ByteArray)

    companion object {
        private const val TAG = "xcertplay-lwip"

        val available: Boolean = try {
            System.loadLibrary("qplay_lwip")
            true
        } catch (error: Throwable) {
            Log.w(TAG, "libqplay_lwip load failed, wired CarPlay falls back to TUN", error)
            false
        }
    }
}
