package com.qplay.diagnostics

import android.content.Context
import androidx.core.content.edit

/**
 * 模块 C（车辆信号 / 诊断工程化 / 方向盘键转 CarPlay）的独立设置封装。
 *
 * 故意不进 `Settings.kt`：协调者整合设置 UI 时只读本文件即可拿到全部键名、默认值与
 * 建议文案（见 [ModuleCSettingText]），UI 写入也走这里的 setter，避免两处键名漂移。
 * 存储文件与主设置分开，删掉本模块不会污染主设置。
 *
 * 生效时机（UI 文案需如实标注）：
 * - [vehicleStatusEnabled]：下一次 CarPlay 连接生效（iAP2 identification 声明随连接发出）。
 * - [vehicleGpsSpeedFallbackEnabled]：即时（provider 每次取数时读）。
 * - [steeringCarPlayMediaEnabled]：即时（SteeringWheelKeyForwarder.refresh / 下一次按键）。
 * - [ncmDumpEnabled] / [ncmDumpMaxMb]：即时（抓帧器监听 prefs 变化；改上限对新文件生效，
 *   已在写的文件沿用打开时的上限）。
 * - [logMaxTotalMb] / [logMaxFiles]：下一次 AppLog.init 或日志轮转时生效。
 */
class ModuleCPreferences(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * 车辆信号上报（iAP2 VehicleStatusUpdate）。默认关，理由：
     * 1) 打开会在 iAP2 identification 里多声明 VehicleStatus 组件，iPhone 若不接受
     *    会拒绝整份 identification —— 必须由用户显式开启后实车验证，不能默认改变
     *    已跑通的连接声明；
     * 2) CarPropertyManager 的车速/档位/车外温度多为特权权限，普通安装大概率读不到，
     *    自动探测会「声明了却发不出数据」。默认关 + 手动开是诚实口径。
     */
    var vehicleStatusEnabled: Boolean
        get() = prefs.getBoolean(KEY_VEHICLE_STATUS_ENABLED, DEFAULT_VEHICLE_STATUS_ENABLED)
        set(value) = prefs.edit { putBoolean(KEY_VEHICLE_STATUS_ENABLED, value) }

    /**
     * CarProperty 读不到车速时用 GPS 车速弱化填充（平滑+死区+过期丢弃）。
     *
     * 它是 [vehicleStatusEnabled] 的子开关：provider 只在车辆信号上报开启时
     * 才构造，单独开 GPS 填充没有任何消费者。此前默认开、车辆信号默认关，
     * 出厂即是「显示开、实际死」。现在默认值随车辆信号走（见
     * [ModuleCPolicy.gpsSpeedFallbackDefault]）：两者出厂同为关；用户开启
     * 车辆信号后填充默认开（不用再找第二个开关）；用户显式关过填充则
     * 键已落盘，之后开关车辆信号都尊重显式值。选「默认一致」而非解耦：
     * 解耦意味着 GPS 开就得在 identification 里声明 VehicleStatus，
     * 等于默认改变已跑通的连接声明，正是车辆信号默认关要避免的风险。
     */
    var vehicleGpsSpeedFallbackEnabled: Boolean
        get() = prefs.getBoolean(
            KEY_VEHICLE_GPS_SPEED_FALLBACK_ENABLED,
            ModuleCPolicy.gpsSpeedFallbackDefault(vehicleStatusEnabled),
        )
        set(value) = prefs.edit { putBoolean(KEY_VEHICLE_GPS_SPEED_FALLBACK_ENABLED, value) }

    /** GPS 填充实际是否生效：车辆信号与填充开关都开才算（UI 文案/运行时共用）。 */
    val vehicleGpsSpeedEffective: Boolean
        get() = ModuleCPolicy.gpsSpeedEffective(
            vehicleStatusEnabled, vehicleGpsSpeedFallbackEnabled,
        )

    /** 方向盘媒体键转 CarPlay HID media。默认开；CarLink 在线时仍走原 CarLink 通道。 */
    var steeringCarPlayMediaEnabled: Boolean
        get() = prefs.getBoolean(
            KEY_STEERING_CARPLAY_MEDIA_ENABLED,
            DEFAULT_STEERING_CARPLAY_MEDIA_ENABLED,
        )
        set(value) = prefs.edit { putBoolean(KEY_STEERING_CARPLAY_MEDIA_ENABLED, value) }

    /** 有线 NCM 抓帧（pcapng 落盘）。默认关：帧含完整 IP 流量，只在排查时开。 */
    var ncmDumpEnabled: Boolean
        get() = prefs.getBoolean(KEY_NCM_DUMP_ENABLED, DEFAULT_NCM_DUMP_ENABLED)
        set(value) = prefs.edit { putBoolean(KEY_NCM_DUMP_ENABLED, value) }

    /** 单个抓帧文件上限 MB，写满即停写（保留开头握手段），不覆盖轮转。 */
    var ncmDumpMaxMb: Int
        get() = ModuleCPolicy.clampNcmDumpMaxMb(
            prefs.getInt(KEY_NCM_DUMP_MAX_MB, DEFAULT_NCM_DUMP_MAX_MB),
        )
        set(value) = prefs.edit {
            putInt(KEY_NCM_DUMP_MAX_MB, ModuleCPolicy.clampNcmDumpMaxMb(value))
        }

    /** AppLog 文件日志总量上限 MB（轮转删除最旧）。 */
    var logMaxTotalMb: Int
        get() = ModuleCPolicy.clampLogMaxTotalMb(
            prefs.getInt(KEY_LOG_MAX_TOTAL_MB, DEFAULT_LOG_MAX_TOTAL_MB),
        )
        set(value) = prefs.edit {
            putInt(KEY_LOG_MAX_TOTAL_MB, ModuleCPolicy.clampLogMaxTotalMb(value))
        }

    /** AppLog 文件日志最多保留文件数。 */
    var logMaxFiles: Int
        get() = ModuleCPolicy.clampLogMaxFiles(
            prefs.getInt(KEY_LOG_MAX_FILES, DEFAULT_LOG_MAX_FILES),
        )
        set(value) = prefs.edit {
            putInt(KEY_LOG_MAX_FILES, ModuleCPolicy.clampLogMaxFiles(value))
        }

    /**
     * 10 分钟只读诊断会话的开始时刻（epoch ms，0 = 无会话）。内部状态，不是设置项：
     * 不出现在设置 UI；存 prefs 是为了进程被杀重启后仍能算出剩余/过期。
     */
    var diagnosticSessionStartedAtMs: Long
        get() = prefs.getLong(KEY_DIAGNOSTIC_SESSION_STARTED_AT_MS, 0L)
        set(value) = prefs.edit { putLong(KEY_DIAGNOSTIC_SESSION_STARTED_AT_MS, value) }

    companion object {
        const val FILE = "qplay_module_c"

        const val KEY_VEHICLE_STATUS_ENABLED = "vehicle_status_enabled"
        const val KEY_VEHICLE_GPS_SPEED_FALLBACK_ENABLED = "vehicle_gps_speed_fallback_enabled"
        const val KEY_STEERING_CARPLAY_MEDIA_ENABLED = "steering_carplay_media_enabled"
        const val KEY_NCM_DUMP_ENABLED = "ncm_dump_enabled"
        const val KEY_NCM_DUMP_MAX_MB = "ncm_dump_max_mb"
        const val KEY_LOG_MAX_TOTAL_MB = "log_max_total_mb"
        const val KEY_LOG_MAX_FILES = "log_max_files"
        const val KEY_DIAGNOSTIC_SESSION_STARTED_AT_MS = "diagnostic_session_started_at_ms"

        const val DEFAULT_VEHICLE_STATUS_ENABLED = false
        /** 出厂默认与车辆信号一致为关；车辆信号开启后未显式设置时默认开，见 getter。 */
        const val DEFAULT_VEHICLE_GPS_SPEED_FALLBACK_ENABLED = false
        const val DEFAULT_STEERING_CARPLAY_MEDIA_ENABLED = true
        const val DEFAULT_NCM_DUMP_ENABLED = false
        const val DEFAULT_NCM_DUMP_MAX_MB = 32
        const val DEFAULT_LOG_MAX_TOTAL_MB = 20
        const val DEFAULT_LOG_MAX_FILES = 5
    }
}

/** 数值钳制（纯函数，可单测）：UI 传什么进来都不会把上限设成 0 或天文数字。 */
object ModuleCPolicy {
    /** GPS 填充未显式设置时的默认值：随车辆信号开关走，出厂同为关。 */
    fun gpsSpeedFallbackDefault(vehicleStatusEnabled: Boolean): Boolean = vehicleStatusEnabled

    /** GPS 填充有效值：子开关语义，两者都开才生效。 */
    fun gpsSpeedEffective(vehicleStatusEnabled: Boolean, gpsFallbackEnabled: Boolean): Boolean =
        vehicleStatusEnabled && gpsFallbackEnabled

    const val NCM_DUMP_MAX_MB_MIN = 4
    const val NCM_DUMP_MAX_MB_MAX = 256
    const val LOG_MAX_TOTAL_MB_MIN = 5
    const val LOG_MAX_TOTAL_MB_MAX = 100
    const val LOG_MAX_FILES_MIN = 2
    const val LOG_MAX_FILES_MAX = 20

    fun clampNcmDumpMaxMb(value: Int): Int =
        value.coerceIn(NCM_DUMP_MAX_MB_MIN, NCM_DUMP_MAX_MB_MAX)

    fun clampLogMaxTotalMb(value: Int): Int =
        value.coerceIn(LOG_MAX_TOTAL_MB_MIN, LOG_MAX_TOTAL_MB_MAX)

    fun clampLogMaxFiles(value: Int): Int =
        value.coerceIn(LOG_MAX_FILES_MIN, LOG_MAX_FILES_MAX)
}

/**
 * 给协调者整合设置 UI 的建议文案（中文，一眼能看懂）。不在本模块里建 UI；
 * 协调者可直接引用或抄进 strings。key 与 [ModuleCPreferences] 的键一一对应。
 */
object ModuleCSettingText {
    data class Entry(val key: String, val title: String, val summary: String)

    val entries: List<Entry> = listOf(
        Entry(
            ModuleCPreferences.KEY_VEHICLE_STATUS_ENABLED,
            "车辆信号上报",
            "把车外温度等车辆状态发给 iPhone（下次连接生效）。需要车机开放车辆数据权限，读不到时不发。",
        ),
        Entry(
            ModuleCPreferences.KEY_VEHICLE_GPS_SPEED_FALLBACK_ENABLED,
            "GPS 车速填充",
            "车辆信号上报的子开关：需先开启车辆信号上报，读不到车辆车速时用 GPS 车速平滑填充。",
        ),
        Entry(
            ModuleCPreferences.KEY_STEERING_CARPLAY_MEDIA_ENABLED,
            "方向盘键控制 CarPlay",
            "CarPlay 连接时，方向盘的切歌/播放暂停键发给 iPhone。CarLink 连接时仍按原方式。",
        ),
        Entry(
            ModuleCPreferences.KEY_NCM_DUMP_ENABLED,
            "有线抓帧（NCM）",
            "把有线 CarPlay 的网络帧存成 pcapng 文件排查问题，写满上限自动停。平时请关。",
        ),
        Entry(
            ModuleCPreferences.KEY_NCM_DUMP_MAX_MB,
            "抓帧文件上限",
            "单个抓帧文件最大 MB 数（4–256），写满停写、不覆盖。",
        ),
        Entry(
            ModuleCPreferences.KEY_LOG_MAX_TOTAL_MB,
            "日志总量上限",
            "日志文件总共最多占多少 MB（5–100），超了删最旧的。",
        ),
        Entry(
            ModuleCPreferences.KEY_LOG_MAX_FILES,
            "日志文件个数",
            "最多保留几个日志文件（2–20）。",
        ),
    )
}
