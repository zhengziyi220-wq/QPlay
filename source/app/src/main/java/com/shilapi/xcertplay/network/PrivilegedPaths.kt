package com.shilapi.xcertplay.network

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Process
import android.util.Log

/**
 * 红旗 H5 包同款特权路径（0.9.0 移植）：USB 自授权 + 隐藏 prepareVpn 免 VPN 弹窗。
 *
 * 现实：两条都依赖系统签名/priv-app 白名单（MANAGE_USB 是 signature|privileged，
 * prepareVpn 服务端要求 CONTROL_VPN/系统身份）。普通安装时反射大概率抛
 * SecurityException 或被隐藏 API 拦截——这里全部吞掉返回 false，调用方静默降级
 * 到正常流程（USB 权限弹窗 / lwIP 用户态），绝不能把普通安装搞坏。
 * 清单里已声明 MANAGE_USB（ICCOA SDK 样本同款），priv-app 部署时才可能授予。
 */
object PrivilegedPaths {
    private const val TAG = "PrivilegedPaths"

    /**
     * 尝试特权自授权 USB 设备（免系统授权弹窗）。AOSP 签名：
     * UsbManager.grantPermission(UsbDevice, String) @hide、grantPermission(UsbDevice)
     * @hide、grantPermission(UsbDevice, int uid) @hide，均要求 MANAGE_USB。
     * 成功（且 hasPermission 复核为真）返回 true；任何失败返回 false 走弹窗流程。
     */
    @JvmStatic
    fun tryGrantUsbPermission(context: Context, usbManager: UsbManager, device: UsbDevice): Boolean {
        if (usbManager.hasPermission(device)) return true
        val attempts: List<Pair<String, Array<out Any>>> = listOf(
            "grantPermission(device, package)" to arrayOf(device, context.packageName),
            "grantPermission(device, uid)" to arrayOf(device, Process.myUid()),
            "grantPermission(device)" to arrayOf(device),
        )
        for ((label, args) in attempts) {
            try {
                val paramTypes = args.map { arg ->
                    when (arg) {
                        is UsbDevice -> UsbDevice::class.java
                        is String -> String::class.java
                        is Int -> Int::class.javaPrimitiveType!!
                        else -> arg.javaClass
                    }
                }.toTypedArray()
                val method = UsbManager::class.java.getMethod("grantPermission", *paramTypes)
                method.isAccessible = true
                method.invoke(usbManager, *args)
                if (usbManager.hasPermission(device)) {
                    Log.i(TAG, "USB 自授权成功（$label）：${device.deviceName}")
                    return true
                }
                Log.i(TAG, "USB 自授权 $label 已调用但 hasPermission 仍为 false")
            } catch (error: Throwable) {
                // 普通安装预期：SecurityException（无 MANAGE_USB）/ NoSuchMethod / 隐藏 API 拦截。
                Log.i(TAG, "USB 自授权 $label 失败（普通安装预期，降级弹窗）：${error.cause ?: error}")
            }
        }
        return false
    }

    /**
     * 尝试隐藏 prepareVpn 免 VPN 授权弹窗。AOSP 签名（VpnManager @hide）：
     * prepareVpn(String oldPackage, String newPackage, int userId): Boolean，
     * 服务端要求 CONTROL_VPN；老版本在 ConnectivityManager 上同签名。
     * prepare 成功后还要 setVpnPackageAuthorization(pkg, userId, TYPE_VPN_SERVICE=1)
     * 授予 ACTIVATE_VPN 授权，establish 才放行（VpnService.prepareAndAuthorize 同款两步）。
     * 全部成功返回 true；任何失败返回 false，调用方静默降级。
     */
    fun tryHiddenPrepareVpn(context: Context): Boolean {
        val pkg = context.packageName
        val userId = Process.myUid() / 100_000 // UserHandle.getUserId(uid)
        // 服务对象候选：VpnManager（"vpn_management"）与 ConnectivityManager（老版本）。
        val services = listOfNotNull(
            runCatching { context.getSystemService("vpn_management") }.getOrNull(),
            runCatching { context.getSystemService(Context.CONNECTIVITY_SERVICE) }.getOrNull(),
        )
        for (service in services) {
            try {
                val prepare = service.javaClass.getMethod(
                    "prepareVpn",
                    String::class.java, String::class.java, Int::class.javaPrimitiveType,
                )
                prepare.isAccessible = true
                val prepared = prepare.invoke(service, null, pkg, userId) as? Boolean
                if (prepared != true) {
                    Log.i(TAG, "隐藏 prepareVpn(${service.javaClass.simpleName}) 返回 $prepared")
                    continue
                }
                // 第二步授权；老版本可能没有此方法，失败不否定 prepare 本身，
                // establish 失败时 AUTO 档还会降级 lwIP。
                runCatching {
                    val authorize = service.javaClass.getMethod(
                        "setVpnPackageAuthorization",
                        String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    )
                    authorize.isAccessible = true
                    authorize.invoke(service, pkg, userId, 1) // TYPE_VPN_SERVICE
                }.onFailure {
                    Log.i(TAG, "setVpnPackageAuthorization 失败（继续尝试 establish）：${it.cause ?: it}")
                }
                Log.i(TAG, "隐藏 prepareVpn 成功（${service.javaClass.simpleName}）")
                return true
            } catch (error: Throwable) {
                Log.i(
                    TAG,
                    "隐藏 prepareVpn(${service.javaClass.simpleName}) 失败" +
                        "（普通安装预期，静默降级）：${error.cause ?: error}",
                )
            }
        }
        return false
    }
}
