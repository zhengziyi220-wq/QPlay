package com.qplay.hicar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate

/** 从系统读车机的蓝牙地址属性和屏幕参数。 */
internal object DeviceInfo {

    /**
     * 自动读车机蓝牙地址，依次尝试（渠道优先级见 [BluetoothAutoChannel]）：
     * 1. 系统设置里的 [BluetoothAddressPolicy.SECURE_SETTING_KEY]（部分车机/ROM 把真实地址存在这里，普通应用可读）；
     * 2. 已知系统属性 [BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS]（德赛西威等车机写在 persist.* 里）；
     * 3. 厂商属性全表 [BluetoothAddressPolicy.VENDOR_PROPERTY_KEYS]；
     * 4. `BluetoothAdapter.address`（部分车机/老安卓给真地址；假地址会被过滤）。
     * 都读不到返回 null，由调用方退回手填地址。系统属性的读取接口没有公开，只能反射；安卓 9 起受限，但这类调用属于
     * 允许调用、系统只记一行警告的一类，将来被拦也只影响这里。安卓 12+ 未授予 BLUETOOTH_CONNECT 时读适配器
     * 地址抛 SecurityException——吞掉降级，不为读地址额外弹权限。日志记录命中的渠道，方便车机上排查。
     */
    @SuppressLint("PrivateApi", "MissingPermission")
    fun autoBluetoothAddress(context: Context? = null): AutoBluetoothAddress? {
        val candidates = mutableListOf<BluetoothCandidate>()
        candidates += BluetoothCandidate(
            BluetoothAutoChannel.SECURE_SETTING,
            "Settings.Secure ${BluetoothAddressPolicy.SECURE_SETTING_KEY}",
            context?.let {
                try {
                    Settings.Secure.getString(it.contentResolver, BluetoothAddressPolicy.SECURE_SETTING_KEY)
                } catch (e: RuntimeException) {
                    null
                } catch (e: SecurityException) {
                    null
                }
            },
        )
        val propertyKeys = BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS + BluetoothAddressPolicy.VENDOR_PROPERTY_KEYS
        val propertyValues = try {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            propertyKeys.map { key -> try { get.invoke(null, key) as? String } catch (e: Exception) { null } }
        } catch (e: ReflectiveOperationException) {
            propertyKeys.map { null }
        } catch (e: RuntimeException) {
            propertyKeys.map { null }
        }
        propertyKeys.zip(propertyValues).forEachIndexed { index, (key, value) ->
            val channel = if (index < BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS.size) {
                BluetoothAutoChannel.SYSTEM_PROPERTY
            } else {
                BluetoothAutoChannel.VENDOR_PROPERTY
            }
            candidates += BluetoothCandidate(channel, key, value)
        }
        candidates += BluetoothCandidate(
            BluetoothAutoChannel.ADAPTER,
            "BluetoothAdapter.address",
            context?.let {
                try {
                    (it.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.address
                } catch (e: SecurityException) {
                    null
                } catch (e: RuntimeException) {
                    null
                }
            },
        )
        val resolved = BluetoothAddressPolicy.resolveAuto(candidates)
        android.util.Log.i(
            "OpenHC-DeviceInfo",
            "蓝牙地址自动获取：${resolved?.let { "${it.address}（${it.channel}/${it.detail}）" } ?: "未读到"}；" +
                "候选=${candidates.joinToString(",") { "${it.detail}=${it.value ?: "null"}" }}",
        )
        return resolved
    }

    /** 自动获取到的车机蓝牙地址（不带来源）；读不到返回 null。语义同旧版，供既有调用方使用。 */
    fun systemBluetoothAddress(context: Context? = null): String? = autoBluetoothAddress(context)?.address

    /** 默认屏幕（车机主屏）的实际像素、DPI 和按刷新率算出的帧率。 */
    fun screen(context: Context): ScreenSpec {
        val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 在安卓 12 被标为过时（新接口要界面 Context），但仍然返回整块屏幕的实际像素，
            // 应用 Context 上也能用。
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = context.resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, DisplayRefreshRate.declaredFps(context))
    }
}
