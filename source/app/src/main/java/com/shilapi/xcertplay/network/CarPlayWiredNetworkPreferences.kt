package com.shilapi.xcertplay.network

import android.content.Context
import androidx.core.content.edit

/**
 * CarPlay 有线连接走哪条路（仿 HiCar 的 WiredNetworkPreferences）。下一次连接生效。
 *
 * - [AUTO]：双模自动（仿红旗 H5 包，0.9.0 新增，新默认）。已拿到 VPN 授权、或隐藏
 *   prepareVpn 特权路径成功时优先 TUN（内核栈吞吐更好）；没授权/特权路径失败/
 *   establish 失败时**不弹 VPN 授权窗**，静默降级 lwIP 用户态。注意 TUN 会占用
 *   安卓唯一的 VPN 槽位，可能顶掉 Clash 等代理——介意就选 [USER_STACK]。
 * - [USER_STACK]：lwIP 用户态 IPv6 协议栈，完全不碰 VPN：不弹授权、不占槽位。
 * - [TUN]：旧路径，VpnService TUN 桥到内核网络栈。选它时走正常 VPN 授权弹窗。
 *
 * 迁移：0.9.0 前已存过 user_stack/tun 的用户保留原选择；从未选过（无存储值）
 * 的新默认是 [AUTO]。
 */
enum class CarPlayWiredNetworkMode(val storageValue: String) {
    AUTO("auto"),
    USER_STACK("user_stack"),
    TUN("tun"),
    ;

    companion object {
        fun fromStorage(value: String?): CarPlayWiredNetworkMode =
            entries.firstOrNull { it.storageValue == value } ?: AUTO
    }
}

/** 一次有线连接实际走的网络模式。 */
enum class ActualWiredNetwork { TUN, LWIP }

data class WiredNetworkDecision(
    val actual: ActualWiredNetwork,
    /** 给日志/状态看的原因，如「自动：VPN 未授权，降级 lwIP」。 */
    val reason: String,
)

/**
 * 模式选择/降级决策（纯函数，可单测）。[vpnAuthorized] = VpnService.prepare()
 * 返回 null（用户已授权）；[hiddenPrepareSucceeded] = 隐藏 prepareVpn 特权反射成功。
 * establish 本身失败时的二次降级在 CarPlayVpnService.attach 里处理（仅 AUTO）。
 */
object WiredNetworkDecisionPolicy {
    fun decide(
        mode: CarPlayWiredNetworkMode,
        vpnAuthorized: Boolean,
        hiddenPrepareSucceeded: Boolean,
    ): WiredNetworkDecision = when (mode) {
        CarPlayWiredNetworkMode.USER_STACK ->
            WiredNetworkDecision(ActualWiredNetwork.LWIP, "手动用户态协议栈（真免 VPN）")
        CarPlayWiredNetworkMode.TUN -> WiredNetworkDecision(
            ActualWiredNetwork.TUN,
            when {
                vpnAuthorized -> "手动 TUN（VPN 已授权）"
                hiddenPrepareSucceeded -> "手动 TUN（隐藏 prepareVpn 特权授权）"
                else -> "手动 TUN（未授权，establish 将失败，请在设置里重新选择以拉起授权窗）"
            },
        )
        CarPlayWiredNetworkMode.AUTO -> when {
            vpnAuthorized ->
                WiredNetworkDecision(ActualWiredNetwork.TUN, "自动：VPN 已授权，优先 TUN")
            hiddenPrepareSucceeded ->
                WiredNetworkDecision(ActualWiredNetwork.TUN, "自动：隐藏 prepareVpn 成功，优先 TUN")
            else -> WiredNetworkDecision(
                ActualWiredNetwork.LWIP,
                "自动：VPN 未授权且隐藏 prepareVpn 失败（普通安装预期），不弹窗降级 lwIP",
            )
        }
    }
}

class CarPlayWiredNetworkPreferences(context: Context) {
    private val prefs =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var mode: CarPlayWiredNetworkMode
        get() = CarPlayWiredNetworkMode.fromStorage(prefs.getString(KEY_MODE, null))
        set(value) = prefs.edit { putString(KEY_MODE, value.storageValue) }

    private companion object {
        const val FILE = "carplay_wired_network"
        const val KEY_MODE = "mode"
    }
}
