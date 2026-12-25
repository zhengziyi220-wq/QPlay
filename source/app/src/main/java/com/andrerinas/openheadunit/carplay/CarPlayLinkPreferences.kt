package com.andrerinas.openheadunit.carplay

import android.content.Context
import androidx.core.content.edit
import com.qplay.hicar.AutoBluetoothAddress
import com.qplay.hicar.BluetoothAddressPolicy
import com.qplay.hicar.BluetoothAutoChannel
import com.shilapi.xcertplay.orchestration.CarPlayTransport
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import com.shilapi.xcertplay.transport.Iap2WirelessIdentification

/**
 * CarPlay 有线/无线与身份预设的独立设置（H5 有线适配子任务 A）。
 *
 * 故意不复用 CarLink 的 `Settings.usbLinkPreferred`：那颗档位同时驱动 ICCOA
 * 通道切换（`switchLinkChannel`）与 CarLife 断链，CarPlay 借用会串扰——
 * 用户在 CarPlay 页切有线，CarLink 也被切成有线档，反之亦然。这里用独立
 * 文件 + 独立键，首页 `link_mode_tabs` 按当前模式读写各自的偏好。
 *
 * 生效时机（设置页文案需如实标注）：
 * - [transportWired]：首页切档时若 CarPlay 会话正在跑立即重启会话生效；
 *   没在跑则下一次打开投屏 / 插线拉起时生效。
 * - [identityPreset]：下一次 CarPlay 连接生效（identification / AirPlay
 *   deviceName 随连接发出）。**换身份等于换一台车**：iPhone 侧旧配对记录
 *   （「设置 → 通用 → CarPlay 车载」里的旧名字）对不上，可能要「忘记此车」
 *   后重新配对。
 */
class CarPlayLinkPreferences(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * CarPlay 走有线（USB）还是无线。默认无线，保持 0.10.1 及以前的旧行为；
     * 有线是显式 opt-in（插线 + iPhone 授权 + 重枚举，链路与无线完全不同）。
     */
    var transportWired: Boolean
        get() = prefs.getBoolean(KEY_TRANSPORT_WIRED, DEFAULT_TRANSPORT_WIRED)
        set(value) = prefs.edit { putBoolean(KEY_TRANSPORT_WIRED, value) }

    /** 宣告给 iPhone 的车辆身份预设。默认红旗 H5（本机目标车型）。 */
    var identityPreset: CarPlayIdentityPreset
        get() = CarPlayIdentityPreset.fromStored(
            prefs.getString(KEY_IDENTITY_PRESET, null),
        )
        set(value) = prefs.edit { putString(KEY_IDENTITY_PRESET, value.storedValue) }

    companion object {
        const val FILE = "carplay_link"

        const val KEY_TRANSPORT_WIRED = "carplay_transport_wired"
        const val KEY_IDENTITY_PRESET = "carplay_identity_preset"

        const val DEFAULT_TRANSPORT_WIRED = false
        val DEFAULT_IDENTITY_PRESET = CarPlayIdentityPreset.HONGQI_H5
    }
}

/**
 * 车辆身份预设：一组必须一起换的宣告值。
 *
 * - [identificationName] / [manufacturer] / [modelIdentifier] 进 iAP2 identification；
 * - [label] 是 lockdown 配对的 Label（iPhone 配对记录里显示的名字）；
 * - [hostName] 进 CarPlayRuntimeConfig（当前协议层只校验非空，保留 ASCII）；
 * - [deviceName] 是 AirPlay deviceName（mDNS / /info 里 iPhone 看到的名字）。
 *
 * [deviceName] 与 [identificationName] 变化都会影响 iPhone 侧配对记录的归属：换预设后
 * iPhone 可能把本机当成另一台车，旧记录需手动「忘记此车」。
 */
enum class CarPlayIdentityPreset(
    val storedValue: String,
    /** 设置页显示名（一眼能看懂）。 */
    val displayName: String,
    val identificationName: String,
    val manufacturer: String,
    val modelIdentifier: String,
    val label: String,
    val hostName: String,
    val deviceName: String,
) {
    HONGQI_H5(
        storedValue = "hongqi_h5",
        displayName = "红旗 H5",
        identificationName = "红旗 H5",
        manufacturer = "一汽红旗",
        modelIdentifier = "HongqiH5,1",
        label = "红旗 H5",
        hostName = "HongqiH5",
        deviceName = "红旗 H5",
    ),

    /** 0.10.1 及以前写死的旧身份，留作回退。 */
    QPLAY(
        storedValue = "qplay",
        displayName = "QPlay",
        identificationName = "QPlay",
        manufacturer = "QPlay",
        modelIdentifier = "QPlay1,1",
        label = "QPlay",
        hostName = "QPlay",
        deviceName = "QPlay",
    ),
    ;

    companion object {
        /** 存量值缺失/未知一律回默认预设，不抛异常（设置文件可被旧版本写坏）。 */
        fun fromStored(value: String?): CarPlayIdentityPreset =
            entries.firstOrNull { it.storedValue == value?.trim()?.lowercase() }
                ?: CarPlayLinkPreferences.DEFAULT_IDENTITY_PRESET
    }
}

/** CarPlay 蓝牙地址最终取自哪里（日志与诊断用）。 */
enum class CarPlayBtMacSource {
    /** HiCar 四级自动渠道（Settings.Secure → 已知属性 → 厂商属性 → 适配器）。 */
    AUTO,

    /** 用户在 HiCar 首页手填的地址（自动渠道读不到时）。 */
    MANUAL,

    /** prefs 里此前存下的真实地址（自动/手填这次都读不到时保稳定）。 */
    STORED,

    /** 全都读不到：回退本地管理位假地址，仅作报文占位。 */
    FALLBACK_FAKE,
}

/** 选定的 CarPlay 蓝牙地址。[needsPersist] 为真时调用方应把 [address] 写回 prefs。 */
data class CarPlayBtMacChoice(
    val address: String,
    val source: CarPlayBtMacSource,
    /** 来源细节（渠道/属性名等），日志标注用。 */
    val detail: String,
    val needsPersist: Boolean,
    /**
     * [needsPersist] 时应与地址一并存下的来源标记（如 `AUTO:SECURE_SETTING`/
     * `MANUAL`），下次启动靠它判定候选渠道可信度、防身份横跳。
     * 不需要落盘时为 null（保留原标记）。
     */
    val persistSource: String? = null,
)

/**
 * CarPlay 链路决策纯函数（可单测）：transport 选择、identification 组装、
 * 蓝牙地址选择、USB 插线路由判定。Android 侧只负责读 prefs / 系统值后调用。
 */
object CarPlayLinkPolicy {

    /** Apple USB VID。 */
    const val APPLE_VENDOR_ID = 0x05AC

    /**
     * 有线时 identification 声明的 CarPlay USB 接口号。
     * iPhone 重枚举后 CarPlay 接口固定为 3（H5 原厂包与协议层有线链路同口径）。
     */
    const val WIRED_USB_INTERFACE_NUMBER = 3

    /** 无线时保持旧值 0（无线 identification 不走 USB 接口，此值仅占位）。 */
    const val WIRELESS_USB_INTERFACE_NUMBER = 0

    /**
     * 读不到真实蓝牙地址时的占位假地址（本地管理位）。
     * 与 0.10.1 以前写死并存进 prefs 的值相同——识别旧存量靠它。
     */
    const val FALLBACK_BT_MAC = "02:00:00:00:00:02"

    /** 历史上写进 prefs 的假地址集合：命中即视为「没存过」，必须刷新。 */
    private val FAKE_BT_MACS = setOf(
        FALLBACK_BT_MAC,
        "02:00:00:00:00:00",
    )

    fun transportFor(wired: Boolean): CarPlayTransport =
        if (wired) CarPlayTransport.WIRED else CarPlayTransport.WIRELESS

    fun usbInterfaceNumberFor(wired: Boolean): Int =
        if (wired) WIRED_USB_INTERFACE_NUMBER else WIRELESS_USB_INTERFACE_NUMBER

    /**
     * 组装 iAP2 identification。
     *
     * 有线与无线的差别只有两处，其余（身份预设/序列号/车辆状态）共用：
     * - 有线：`wireless=null`（不声明 Bluetooth / WirelessCarPlay 组件），
     *   接口号 [WIRED_USB_INTERFACE_NUMBER]；
     * - 无线：带 wireless 组件（蓝牙 MAC + SSID），接口号保持旧值 0。
     */
    fun buildIdentification(
        preset: CarPlayIdentityPreset,
        wired: Boolean,
        serialNumber: String,
        btMac: String,
        ssid: String,
        vehicleStatusEnabled: Boolean,
    ): Iap2IdentificationConfig = Iap2IdentificationConfig(
        name = preset.identificationName,
        modelIdentifier = preset.modelIdentifier,
        manufacturer = preset.manufacturer,
        serialNumber = serialNumber,
        firmwareVersion = "1.0.0",
        hardwareVersion = "1.0",
        carPlayUsbInterfaceNumber = usbInterfaceNumberFor(wired),
        language = "zh",
        wireless = if (wired) null else Iap2WirelessIdentification(btMac, ssid),
        vehicleStatusEnabled = vehicleStatusEnabled,
    )

    fun isAppleUsbDevice(vendorId: Int): Boolean = vendorId == APPLE_VENDOR_ID

    /**
     * USB 插线是否应拉起 CarPlay 有线流程：Apple 设备 + 当前模式 CarPlay +
     * 有线档 + 不在 HiCar Tab（HiCar Tab 优先，与 MainActivity 既有分流一致）。
     */
    fun shouldRouteUsbAttachToCarPlay(
        vendorId: Int,
        isCarPlayMode: Boolean,
        transportWired: Boolean,
        hiCarTabSelected: Boolean,
    ): Boolean =
        isAppleUsbDevice(vendorId) && isCarPlayMode && transportWired && !hiCarTabSelected

    /**
     * UsbPlugMonitor 是否应跳过对该设备的授权请求：CarPlay 有线档下 Apple
     * 设备的授权由协议层 IphoneUsbHost 自己管（自授权 → 弹窗 → 重枚举），
     * 监测点再抢一次弹窗会出现双框/抢权限。其余情况保持旧行为不变。
     */
    fun shouldSkipUsbPermissionRequest(
        vendorId: Int,
        isCarPlayMode: Boolean,
        transportWired: Boolean,
        hiCarTabSelected: Boolean,
    ): Boolean = shouldRouteUsbAttachToCarPlay(
        vendorId, isCarPlayMode, transportWired, hiCarTabSelected,
    )

    /** 该地址是不是历史假地址/占位值（大小写、分隔符不敏感）。 */
    fun isFakeBtMac(address: String?): Boolean {
        val normalized = BluetoothAddressPolicy.normalize(address) ?: return true
        return normalized in FAKE_BT_MACS
    }

    /** 自动渠道可信 rank（与 CarIdPolicy.Source 同序：适配器最低、系统设置最高）。 */
    private fun autoRank(channel: BluetoothAutoChannel): Int = when (channel) {
        BluetoothAutoChannel.ADAPTER -> 1
        BluetoothAutoChannel.VENDOR_PROPERTY -> 2
        BluetoothAutoChannel.SYSTEM_PROPERTY -> 3
        BluetoothAutoChannel.SECURE_SETTING -> 4
    }

    /**
     * 选 CarPlay 宣告用的蓝牙地址，身份稳定优先、防渠道横跳。
     *
     * 无存量真实地址时优先级：自动渠道 > HiCar 手填 > 假地址占位
     * （无线 identification 里的蓝牙 MAC 是 iPhone 回连/识别车机的依据，
     * 必须是真实地址；手填是自动读不到时的补救；存量假地址直接作废）。
     *
     * 有存量真实地址时不再无条件跟随本次候选：自动渠道时有时无、或
     * 高渠道某次读不到只剩适配器时，此前每轮都覆盖存量，bt_mac 在
     * 两个地址间来回横跳，iPhone 把车机当两台车反复重配对。现在只有
     * **更高可信**的候选才能纠正存量（与 CarIdPolicy 同口径）：
     * - 存量来源标记 [storedSource]（`AUTO:<渠道>`/`MANUAL`，无标记=
     *   旧存量 rank 0）：自动候选 rank 须高于存量 rank 才换；旧存量
     *   只被属性级以上（rank≥2）纠正，适配器漂移不换；
     * - 存量来自手填：自动真实地址出现即换（手填只是补救），之后
     *   手填不再覆盖自动存量（防自动时有时无时横跳）；无自动时
     *   手填改动视为用户编辑，生效；
     * - 候选与存量相同但来源更可信时只升级来源标记，不换地址。
     */
    fun chooseBtMac(
        auto: AutoBluetoothAddress?,
        manual: String?,
        stored: String?,
        storedSource: String? = null,
    ): CarPlayBtMacChoice {
        val storedReal = BluetoothAddressPolicy.normalize(stored)
            ?.takeUnless { it in FAKE_BT_MACS }
        val autoReal = auto?.let { candidate ->
            BluetoothAddressPolicy.normalize(candidate.address)
                ?.takeUnless { it in FAKE_BT_MACS }
                ?.let { candidate.copy(address = it) }
        }
        val manualReal = BluetoothAddressPolicy.normalize(manual)
            ?.takeUnless { it in FAKE_BT_MACS }

        val storedIsManual = storedSource == "MANUAL"
        val storedRank = when {
            storedIsManual -> 0
            storedSource?.startsWith("AUTO:") == true -> runCatching {
                autoRank(BluetoothAutoChannel.valueOf(storedSource.removePrefix("AUTO:")))
            }.getOrDefault(0)
            else -> 0
        }

        fun keepStored(detail: String) = CarPlayBtMacChoice(
            address = storedReal!!,
            source = CarPlayBtMacSource.STORED,
            detail = detail,
            needsPersist = false,
        )

        if (autoReal != null) {
            val rank = autoRank(autoReal.channel)
            val tag = "AUTO:${autoReal.channel}"
            when {
                storedReal == null -> return CarPlayBtMacChoice(
                    address = autoReal.address,
                    source = CarPlayBtMacSource.AUTO,
                    detail = "${autoReal.channel}/${autoReal.detail}",
                    needsPersist = true,
                    persistSource = tag,
                )
                autoReal.address == storedReal -> return CarPlayBtMacChoice(
                    address = storedReal,
                    source = CarPlayBtMacSource.AUTO,
                    detail = "${autoReal.channel}/${autoReal.detail}（与存量一致）",
                    // 地址不变，只在来源更可信时升级标记，堵住后续低渠道漂移。
                    needsPersist = storedIsManual || rank > storedRank,
                    persistSource = tag,
                )
                storedIsManual || (storedRank > 0 && rank > storedRank) ||
                    (storedRank == 0 && rank >= 2) -> return CarPlayBtMacChoice(
                    address = autoReal.address,
                    source = CarPlayBtMacSource.AUTO,
                    detail = "${autoReal.channel}/${autoReal.detail}" +
                        "（更高可信渠道纠正存量，身份变化需重新配对）",
                    needsPersist = true,
                    persistSource = tag,
                )
                else -> return keepStored(
                    "prefs 存量真实地址（本次自动候选 ${autoReal.channel} " +
                        "可信度不高于存量来源 ${storedSource ?: "旧存量"}，保稳定不横跳）",
                )
            }
        }

        if (manualReal != null) {
            when {
                storedReal == null -> return CarPlayBtMacChoice(
                    address = manualReal,
                    source = CarPlayBtMacSource.MANUAL,
                    detail = "HiCar 手填蓝牙地址",
                    needsPersist = true,
                    persistSource = "MANUAL",
                )
                manualReal == storedReal -> return keepStored("prefs 存量真实地址（与手填一致）")
                storedIsManual -> return CarPlayBtMacChoice(
                    address = manualReal,
                    source = CarPlayBtMacSource.MANUAL,
                    detail = "HiCar 手填蓝牙地址（用户改动生效）",
                    needsPersist = true,
                    persistSource = "MANUAL",
                )
                else -> return keepStored(
                    "prefs 存量真实地址（自动存量优先于手填，保稳定不横跳）",
                )
            }
        }

        if (storedReal != null) {
            return keepStored("prefs 存量真实地址")
        }

        return CarPlayBtMacChoice(
            address = FALLBACK_BT_MAC,
            source = CarPlayBtMacSource.FALLBACK_FAKE,
            detail = "自动渠道/手填/存量均无真实地址，回退假地址占位",
            // 存量是假地址时也写回（值不变但标记已刷新过，避免每次都当新存量）；
            // 存量为空同理。已是假地址则不必重复写。
            needsPersist = BluetoothAddressPolicy.normalize(stored) != FALLBACK_BT_MAC,
            persistSource = "FALLBACK_FAKE",
        )
    }
}

/**
 * 给协调者整合设置页的建议文案（中文，一眼能看懂）。本文件不建 UI；
 * key 与 [CarPlayLinkPreferences] 一一对应。
 */
object CarPlayLinkSettingText {
    data class Entry(val key: String, val title: String, val summary: String)

    val entries: List<Entry> = listOf(
        Entry(
            CarPlayLinkPreferences.KEY_TRANSPORT_WIRED,
            "CarPlay 连接方式",
            "无线（蓝牙配对 + 车机热点）或有线（USB 数据线插 iPhone）。" +
                "首页 CarPlay 页的「无线 / USB 有线」档位与这里是同一个开关；" +
                "会话正在跑时切换会立即重启会话，没在跑则下次连接生效。",
        ),
        Entry(
            CarPlayLinkPreferences.KEY_IDENTITY_PRESET,
            "CarPlay 车辆身份",
            "宣告给 iPhone 的车型名字（红旗 H5 / QPlay），下次连接生效。" +
                "换身份后 iPhone 可能把车机当成另一台车，需要在 iPhone「设置 → 通用 → " +
                "CarPlay 车载」里忘记旧车后重新配对。",
        ),
    )
}
