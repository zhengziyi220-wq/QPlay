package com.shilapi.xcertplay.network

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayListenerIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AirPlayTcpAccepted
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.airplay.isInternalAirPlayPeer
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.andrerinas.openheadunit.R as UiR
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hosts the AirPlay TCP listener for wired NCM and local-only Wi-Fi transports.
 *
 * Wired has two network paths (see CarPlayWiredNetworkPreferences): the lwIP
 * user-space IPv6 stack (default, no VPN at all) and the legacy VpnService TUN
 * bridge. The class keeps its historical name because the manifest service
 * declaration and the Tesla tunnel still live here.
 */
open class CarPlayVpnService : VpnService() {
    inner class LocalBinder : Binder() {
        val service: CarPlayVpnService
            get() = this@CarPlayVpnService
    }

    sealed class AttachResult {
        /** [actual] 本次实际走的模式；[note] 决策/降级原因（日志与状态显示）。 */
        data class Started(
            val port: Int,
            val actual: ActualWiredNetwork = ActualWiredNetwork.TUN,
            val note: String = "",
        ) : AttachResult()

        data object AlreadyStarted : AttachResult()

        data class Failed(val message: String) : AttachResult()
    }

    private data class AirPlayAttachment(
        val address: InetAddress,
        val config: AirPlayConfig,
        val identity: AirPlayIdentity,
        val pairings: PairingStore,
        val mfi: MfiAuthenticator?,
        val listener: AirPlaySessionListener,
        val media: AirPlayMediaHandler,
        val listenerIdentity: AirPlayListenerIdentity? = null,
    )

    private val binder = LocalBinder()
    private val active = AtomicBoolean(false)
    private val sessionsLock = Any()
    private val sessions = mutableSetOf<AirPlaySession>()
    @Volatile private var attachment: AirPlayAttachment? = null
    private var serverSocket: ServerSocket? = null
    private var bridge: Ipv6NcmBridge? = null
    private var lwipTransport: LwipCarPlayTransport? = null
    private var tun: ParcelFileDescriptor? = null
    private var attachGeneration = 0
    private var teslaAddress: String? = null
    private var installedTeslaAddress: String? = null
    private var teslaAnchor: ParcelFileDescriptor? = null
    private var teslaAnchorDuplicate: ParcelFileDescriptor? = null
    private var teslaPlaceholder: ParcelFileDescriptor? = null
    private var teslaFailure: String? = null
    private var destroying = false
    @Volatile
    var teslaVpnStatus = TeslaHttpStatus(mode = TeslaHttpMode.VPN)
        private set

    /** No packet reader is attached to these IPv4 TUNs. Only the NCM TUN exchanges packets. */
    protected open fun establishTeslaTunnel(address: String): ParcelFileDescriptor =
        Builder()
            .setSession(getString(UiR.string.ui_wheelplay_tesla_experimental))
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6)
            .allowBypass()
            .addAddress(address, 32)
            .addRoute(address, 32)
            .establish()
            ?: throw IOException(
                getString(UiR.string.ui_tesla_vpn_permission_is_missing_authorize_it_in_settings)
            )

    protected open fun duplicateTeslaTunnel(fd: ParcelFileDescriptor): ParcelFileDescriptor =
        fd.dup()

    protected open fun isTeslaAddressPresent(address: String): Boolean =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { iface ->
            // The retained anchor is deliberately DOWN; do not filter by isUp.
            iface.inetAddresses.toList().any { it.hostAddress == address }
        }

    /** Called by the independent Web owner, including while no iPhone is attached. */
    @Synchronized
    fun setTeslaAddress(address: String?, retry: Boolean = false): TeslaHttpStatus {
        require(
            address == null ||
                TeslaHttpConfig.isHttpAddress(address) &&
                    address != TeslaHttpConfig.VPN_PLACEHOLDER_ADDRESS
        )
        if (address != teslaAddress || retry) teslaFailure = null
        teslaAddress = address
        reconcileTeslaLocked()
        return teslaVpnStatus
    }

    private fun reconcileTeslaLocked() {
        val address = teslaAddress
        if (address == null || destroying) {
            closeTeslaLocked()
            teslaVpnStatus = TeslaHttpStatus(mode = TeslaHttpMode.VPN)
            return
        }
        try {
            teslaFailure?.let { throw IOException(it) }
            // Do not call prepare() from reconciliation: a pre-consented app can take VPN
            // ownership back from another app. establish() itself fails if no longer prepared.
            if (installedTeslaAddress != address) {
                if (tun != null) {
                    teslaVpnStatus =
                        TeslaHttpStatus(
                            error =
                                getString(
                                    UiR.string
                                        .ui_disconnect_wired_carplay_before_applying_rootless_mode_or_a
                                ),
                            mode = TeslaHttpMode.VPN,
                        )
                    return
                }
                closeTeslaLocked()
                teslaAnchor = establishTeslaTunnel(address)
                teslaAnchorDuplicate = duplicateTeslaTunnel(teslaAnchor!!)
                installedTeslaAddress = address
            }
            if (tun == null && teslaPlaceholder == null) {
                teslaPlaceholder = establishTeslaTunnel(TeslaHttpConfig.VPN_PLACEHOLDER_ADDRESS)
            }
            if (!isTeslaAddressPresent(address))
                throw IOException(
                    getString(UiR.string.ui_the_system_did_not_retain_the_access_ip_this)
                )
            teslaVpnStatus = TeslaHttpStatus(address = address, mode = TeslaHttpMode.VPN)
        } catch (error: Exception) {
            teslaFailure =
                error.message ?: getString(UiR.string.ui_rootless_vpn_configuration_failed)
            closeTeslaLocked()
            teslaVpnStatus = TeslaHttpStatus(error = teslaFailure, mode = TeslaHttpMode.VPN)
        }
    }

    private fun closeTeslaLocked() {
        // Close every reference: the anchor disappears only after its last FD is closed.
        listOf(teslaPlaceholder, teslaAnchorDuplicate, teslaAnchor).forEach { fd ->
            runCatching { fd?.close() }.onFailure { Log.w(TAG, "Tesla TUN close failed", it) }
        }
        teslaPlaceholder = null
        teslaAnchorDuplicate = null
        teslaAnchor = null
        installedTeslaAddress = null
    }

    /** Establish last; creating an IPv4 placeholder after this would deactivate the NCM link. */
    @Synchronized
    protected fun activateWiredTunnel(linkLocal: String): ParcelFileDescriptor {
        val wired = establishTunnel(linkLocal)
        tun = wired
        teslaPlaceholder?.close()
        teslaPlaceholder = null
        return wired
    }

    /** Only the original wired CarPlay IPv6 link uses Android's VPN API. */
    protected open fun establishTunnel(linkLocal: String): ParcelFileDescriptor =
        Builder()
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6)
            .setSession(SESSION_NAME)
            .setMtu(TUN_MTU)
            .setBlocking(true)
            .addAddress(linkLocal, LINK_PREFIX)
            .addRoute(LINK_LOCAL_ROUTE, LINK_PREFIX)
            // DiPlay #168: reject failed scoping instead of establishing a tunnel for every UID.
            .addAllowedApplication(packageName)
            .establish()
            ?: throw IOException(getString(UiR.string.ui_carplay_vpn_permission_is_missing))

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == SERVICE_INTERFACE) super.onBind(intent) else binder

    @Synchronized
    fun attach(
        ncm: NcmUsbBridge,
        linkLocal: String,
        hostMac: ByteArray,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
        mode: CarPlayWiredNetworkMode = CarPlayWiredNetworkMode.AUTO,
    ): AttachResult {
        releaseLocked()
        active.set(true)
        val generation = ++attachGeneration
        return try {
            val address = InetAddress.getByName(linkLocal)
            if (address !is Inet6Address || !address.isLinkLocalAddress) {
                throw IllegalArgumentException("linkLocal must be a link-local IPv6 literal")
            }
            require(hostMac.size == 6) { "hostMac must be 6 bytes" }

            // 双模（0.9.0，仿红旗 H5）：AUTO 已授权/隐藏 prepareVpn 成功时优先 TUN，
            // 否则不弹窗静默降级 lwIP；手动用户态真免 VPN；手动 TUN 不降级。
            // lwIP：用户态栈终结连接转发 127.0.0.1，RTSP 绑 loopback，不建 TUN。
            val vpnAuthorized = mode != CarPlayWiredNetworkMode.USER_STACK &&
                runCatching { prepare(this) == null }.getOrDefault(false)
            val hiddenPrepared = mode != CarPlayWiredNetworkMode.USER_STACK &&
                !vpnAuthorized && PrivilegedPaths.tryHiddenPrepareVpn(this)
            var decision = WiredNetworkDecisionPolicy.decide(mode, vpnAuthorized, hiddenPrepared)
            Log.i(TAG, "有线网络决策 mode=$mode → ${decision.actual}（${decision.reason}）")

            fun startLwip(): InetAddress? {
                val transport = LwipCarPlayTransport(ncm) { error ->
                    onTransportError(generation, listener, error)
                }
                if (!transport.start(address.address, hostMac)) {
                    transport.close()
                    return null
                }
                lwipTransport = transport
                return InetAddress.getByName("127.0.0.1")
            }

            var bindAddress: InetAddress? = null
            if (decision.actual == ActualWiredNetwork.LWIP) {
                bindAddress = startLwip() ?: run {
                    releaseLocked()
                    return AttachResult.Failed(
                        "lwIP 用户态协议栈启动失败（native 库不可用），" +
                            "可在 CarPlay 设置里把有线网络方式切回 TUN",
                    )
                }
            } else {
                try {
                    val tunFd = activateWiredTunnel(linkLocal)
                    val ipv6Bridge =
                        Ipv6NcmBridge(ncm, tunFd, hostMac) { error ->
                            onTransportError(generation, listener, error)
                        }
                    ipv6Bridge.start()
                    bridge = ipv6Bridge
                    bindAddress = address
                } catch (error: Exception) {
                    if (mode != CarPlayWiredNetworkMode.AUTO) throw error
                    // AUTO 二次降级：establish 返回 null/抛错不报错，静默切 lwIP。
                    Log.w(TAG, "AUTO 档 TUN 建立失败，降级 lwIP：${error.message}")
                    runCatching { tun?.close() }; tun = null
                    decision = WiredNetworkDecision(
                        ActualWiredNetwork.LWIP,
                        "自动：TUN 建立失败（${error.message}），降级 lwIP",
                    )
                    bindAddress = startLwip() ?: run {
                        releaseLocked()
                        return AttachResult.Failed(
                            "TUN 建立失败且 lwIP 用户态协议栈启动失败（native 库不可用）",
                        )
                    }
                }
            }

            val port = startAirPlayServer(
                generation,
                AirPlayAttachment(bindAddress!!, config, identity, pairings, mfi, listener, media),
            )
            Log.i(TAG, "有线网络实际模式=${decision.actual}（${decision.reason}）")
            AttachResult.Started(port, decision.actual, decision.reason)
        } catch (error: Exception) {
            releaseLocked()
            AttachResult.Failed(error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * Starts the AirPlay listener on the local-only Wi-Fi AP address without establishing a VPN or
     * NCM bridge.
     */
    @Synchronized
    fun attachWireless(
        bindAddress: InetAddress,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,
        listenerIdentity: AirPlayListenerIdentity? = null,
    ): AttachResult {
        if (active.get()) {
            Log.i(TAG, "replacing stale local-only Wi-Fi attachment")
            releaseLocked()
        }
        active.set(true)
        val generation = ++attachGeneration
        return try {
            val port = startAirPlayServer(
                generation,
                AirPlayAttachment(
                    bindAddress,
                    config,
                    identity,
                    pairings,
                    mfi,
                    listener,
                    media,
                    listenerIdentity,
                ),
            )
            AttachResult.Started(port)
        } catch (error: Exception) {
            releaseLocked()
            AttachResult.Failed(error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * Releases the active AirPlay listener and whichever VPN/NCM transport resources are active.
     */
    @Synchronized
    fun detach() {
        releaseLocked()
    }

    fun isAttached(): Boolean = active.get() && attachment != null

    @Synchronized
    override fun onRevoke() {
        teslaFailure =
            getString(UiR.string.ui_vpn_permission_revoked_authorize_it_in_settings_and_try)
        val listener = if (bridge != null) attachment?.listener else null
        // Wireless and lwIP wired AirPlay do not depend on the VPN: only
        // the TUN bridge dies with a revoke. Closing the lwIP transport
        // here would black-hole a live session when another VPN (e.g.
        // Clash) takes the slot -- exactly the coexistence this enables.
        if (bridge != null) releaseLocked() else closeVpnTunnelLocked()
        closeTeslaLocked()
        teslaVpnStatus = TeslaHttpStatus(error = teslaFailure, mode = TeslaHttpMode.VPN)
        listener?.onTransportError("CarPlay VPN permission revoked")
        super.onRevoke()
    }

    @Synchronized
    override fun onDestroy() {
        destroying = true
        releaseLocked()
        super.onDestroy()
    }

    private fun startAirPlayServer(generation: Int, replacement: AirPlayAttachment): Int {
        val server = bindAirPlayListener(replacement.address, replacement.config.port)
        val port = server.localPort
        attachment = replacement.copy(config = replacement.config.copy(port = port))
        serverSocket = server
        Thread({ acceptLoop(generation, server) }, "airplay-accept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "AirPlay listener port=$port requestedPort=${replacement.config.port}")
        return port
    }

    private fun acceptLoop(generation: Int, server: ServerSocket) {
        try {
            while (active.get()) {
                val socket: Socket = server.accept()
                Log.i(TAG, "airplay connection accepted from ${socket.remoteSocketAddress}")
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.setSoLinger(true, 0)
                val session =
                    synchronized(this) {
                        if (
                            !active.get() ||
                                generation != attachGeneration ||
                                serverSocket !== server
                        ) {
                            socket.close()
                            return
                        }
                        val current = attachment
                        if (current == null) {
                            socket.close()
                            return
                        }
                        current.listenerIdentity?.let { owner ->
                            current.listener.onTcpAccepted(
                                AirPlayTcpAccepted(
                                    owner,
                                    isInternalAirPlayPeer(socket.inetAddress, current.address),
                                    System.nanoTime(),
                                )
                            )
                        }
                        AirPlaySession(
                                socket = socket,
                                config = current.config,
                                identity = current.identity,
                                pairings = current.pairings,
                                mfi = current.mfi,
                                listener =
                                    object : AirPlaySessionListener by current.listener {
                                        override fun onSessionEnded(session: AirPlaySession) {
                                            removeSession(session)
                                            current.listener.onSessionEnded(session)
                                        }
                                    },
                                media = current.media,
                            )
                            .also(::addSession)
                    }
                session.start()
            }
        } catch (error: IOException) {
            if (active.get()) {
                attachment?.listener?.let { onTransportError(generation, it, error) }
            }
        }
    }

    private fun addSession(session: AirPlaySession) {
        synchronized(sessionsLock) { sessions.add(session) }
    }

    private fun removeSession(session: AirPlaySession?) {
        if (session == null) return
        synchronized(sessionsLock) { sessions.remove(session) }
    }

    private fun closeSessionsLocked() {
        synchronized(sessionsLock) {
            sessions.toList().forEach { session ->
                try {
                    session.close()
                } catch (error: Exception) {
                    Log.w(TAG, "AirPlay session replacement failed", error)
                }
            }
            sessions.clear()
        }
    }

    private fun onTransportError(
        generation: Int,
        listener: AirPlaySessionListener,
        error: Throwable,
    ) {
        val message = error.message ?: error.javaClass.simpleName
        Log.e(TAG, "CarPlay transport stopped: $message", error)
        Thread(
                {
                    synchronized(this) {
                        if (generation != attachGeneration) return@Thread
                        releaseLocked()
                    }
                    listener.onTransportError(message)
                },
                "airplay-teardown",
            )
            .apply {
                isDaemon = true
                start()
            }
    }

    /**
     * Caller must hold this service's monitor. Closes only resources active for this attachment.
     */
    private fun releaseLocked() {
        attachGeneration += 1
        active.set(false)
        attachment = null
        serverSocket?.close()
        serverSocket = null
        closeSessionsLocked()
        closeTunnelLocked()
        reconcileTeslaLocked()
    }

    private fun closeTunnelLocked() {
        closeVpnTunnelLocked()
        lwipTransport?.close()
        lwipTransport = null
    }

    /** TUN/VPN resources only; the lwIP transport needs no VPN consent. */
    private fun closeVpnTunnelLocked() {
        bridge?.close()
        bridge = null
        tun?.close()
        tun = null
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        private const val LINK_PREFIX = 64
        private const val LINK_LOCAL_ROUTE = "fe80::"
        private const val SESSION_NAME = "xcertplay CarPlay"
        private const val TUN_MTU = 1500

        /** Returns the VPN consent intent, or null when consent is already granted. */
        fun prepare(context: Context): Intent? = VpnService.prepare(context)
    }
}
