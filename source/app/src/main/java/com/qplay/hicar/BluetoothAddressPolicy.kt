package com.qplay.hicar

import io.github.gcbond.openhc.core.common.identity.BluetoothAddress

/** 车机蓝牙地址取自哪里。 */
enum class BluetoothSource {
    /** 车机系统属性。 */
    SYSTEM_PROPERTY,

    /** 用户在设置里手填。 */
    MANUAL,

    /** 都没有：按取不到处理（线上发 `02:00:00:00:00:00`，设备 ID 按退化规则算），有线照样能连。 */
    UNAVAILABLE,
}

/** 选定的车机蓝牙地址。[address] 是大写、冒号分隔的文本；取不到时为 null。 */
data class BluetoothChoice(val address: String?, val source: BluetoothSource)

/** 自动获取车机蓝牙地址的渠道，按优先级从高到低排列。 */
enum class BluetoothAutoChannel {
    /** 系统设置 `Settings.Secure` 的 `bluetooth_address`。 */
    SECURE_SETTING,

    /** 已知车机系统属性（[BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS]）。 */
    SYSTEM_PROPERTY,

    /** 国产车机厂商系统属性（[BluetoothAddressPolicy.VENDOR_PROPERTY_KEYS]）。 */
    VENDOR_PROPERTY,

    /** `BluetoothAdapter.address`（多数安卓只给假地址，校验通过才用）。 */
    ADAPTER,
}

/** 一个自动获取候选值：[detail] 是具体出处（设置键名/属性名/接口名），供日志与界面显示来源。 */
data class BluetoothCandidate(val channel: BluetoothAutoChannel, val detail: String, val value: String?)

/** 自动获取到的车机蓝牙地址及其渠道。[address] 已整理成大写冒号分隔。 */
data class AutoBluetoothAddress(val address: String, val channel: BluetoothAutoChannel, val detail: String)

/**
 * 车机蓝牙地址怎么定。纯逻辑。
 *
 * 安卓 6.0 起普通应用读不到本机蓝牙地址（系统只给 `02:00:00:00:00:00`）。自动获取按渠道优先级依次尝试：
 * 系统设置 `bluetooth_address` → 已知系统属性（[SYSTEM_PROPERTY_KEYS]）→ 厂商属性全表
 * （[VENDOR_PROPERTY_KEYS]）→ `BluetoothAdapter.address`（校验非假地址才用），取第一个有效的。
 * 用户在设置里手填了有效地址时优先用手填的
 * （车主可以借此覆盖系统的值，例如让本应用和车机上另一个投屏应用用不同的身份）；没填就用系统属性；都没有按取不到处理。
 *
 * 地址参与 carInfo、控制通道握手、认证身份和设备信息里的本机标识：**地址变了，手机会把车机当成另一台车**，
 * 之前的配对记录对不上，要重新输入连接码。
 */
object BluetoothAddressPolicy {
    /** 存车机蓝牙地址的系统属性，按顺序读，取第一个有效的。 */
    val SYSTEM_PROPERTY_KEYS = listOf("persist.sys.bt_addr", "persist.vehicle.bt.mac_addr")

    /**
     * 国产车机厂商写蓝牙 MAC 的系统属性全表（源自 BluetoothHelper 已有清单），
     * 在 [SYSTEM_PROPERTY_KEYS] 之后按顺序读，取第一个有效的。
     */
    val VENDOR_PROPERTY_KEYS = listOf(
        "persist.sys.bt.mac",
        "persist.sys.btmac",
        "persist.vendor.bt.mac",
        "sys.bt.mac",
        "persist.sys.bluetooth.mac",
        "ro.boot.btmacaddr",
        "vendor.bt.bdaddr",
        "persist.zj.BTmac",
        "persist.zlink.carplay.mac",
        "sys.bt.bdaddr",
    )

    /** 部分 ROM 把本机蓝牙地址放在系统设置里（`Settings.Secure`），普通应用可读。 */
    const val SECURE_SETTING_KEY = "bluetooth_address"

    /** 几个系统属性读到的值（按 [SYSTEM_PROPERTY_KEYS] 的顺序）里第一个有效的地址；都无效返回 null。 */
    fun firstValid(values: List<String?>): String? = values.firstNotNullOfOrNull { normalize(it) }

    /**
     * 按候选顺序（调用方已按渠道优先级排好：系统设置 → 已知属性 → 厂商属性 → 适配器）
     * 取第一个有效地址；假地址（`02:00:00:00:00:00`/全 0/全 F）由 [normalize] 过滤。
     * 都无效返回 null。纯逻辑，可单测。
     */
    fun resolveAuto(candidates: List<BluetoothCandidate>): AutoBluetoothAddress? =
        candidates.firstNotNullOfOrNull { candidate ->
            normalize(candidate.value)?.let { AutoBluetoothAddress(it, candidate.channel, candidate.detail) }
        }

    /** 全 0、全 F：属性没初始化或读错了。 */
    private val INVALID = setOf("00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", BluetoothAddress.UNAVAILABLE)

    fun choose(systemProperty: String?, manual: String?): BluetoothChoice {
        normalize(manual)?.let { return BluetoothChoice(it, BluetoothSource.MANUAL) }
        normalize(systemProperty)?.let { return BluetoothChoice(it, BluetoothSource.SYSTEM_PROPERTY) }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }

    /**
     * 无线连接用的地址：系统里读到的优先，读不到才用手填的。二维码里的地址手机要拿去直接连车机蓝牙，
     * 必须是车机真实地址；有线那边手填优先（可以借它换一个身份），无线不行。
     */
    fun chooseForWireless(systemProperty: String?, manual: String?): BluetoothChoice {
        normalize(systemProperty)?.let { return BluetoothChoice(it, BluetoothSource.SYSTEM_PROPERTY) }
        normalize(manual)?.let { return BluetoothChoice(it, BluetoothSource.MANUAL) }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }

    /** 第一个字节的「本地管理」位为 1：这类地址是软件编出来的，不会是蓝牙芯片的出厂地址。 */
    fun isLocallyAdministered(address: String): Boolean =
        BluetoothAddress.parse(address)[0].toInt() and 0x02 != 0

    /**
     * 整理成 `AA:BB:CC:DD:EE:FF`：接受冒号或 `-` 分隔、大小写，也接受不带分隔的 12 位十六进制；
     * 前后空白去掉。格式不对，或是全 0、全 F、`02:00:00:00:00:00` 这类占位值，返回 null。
     */
    fun normalize(text: String?): String? {
        val trimmed = text?.trim() ?: return null
        val withSeparators = if (trimmed.length == 12 && trimmed.all { it.isAsciiHex() }) {
            trimmed.chunked(2).joinToString(":")
        } else {
            trimmed
        }
        val bytes = try {
            BluetoothAddress.parse(withSeparators)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val formatted = BluetoothAddress.format(bytes)
        return formatted.takeIf { it !in INVALID }
    }

    private fun Char.isAsciiHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
