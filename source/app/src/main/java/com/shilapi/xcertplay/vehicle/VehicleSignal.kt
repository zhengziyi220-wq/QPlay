package com.shilapi.xcertplay.vehicle

import kotlin.math.abs

/** 档位（归一化后）。MANUAL 含手动 1..n 档，不区分具体档位。 */
enum class VehicleGear { UNKNOWN, PARK, REVERSE, NEUTRAL, DRIVE, MANUAL }

enum class VehicleSpeedSource { CAR_PROPERTY, GPS_WEAKENED, NONE }

/**
 * 一次车辆信号快照。字段为 null = 这次读不到（无服务/无权限/过期），绝不填假值。
 *
 * 注意 iAP2 VehicleStatusUpdate 的标准字段只有续航(3)/车外温度(4)/续航警告(5)，
 * 没有车速与档位字段（见 Iap2VehicleStatusMessages 注释）。所以 [speedKmh]/[gear]
 * 只进本地状态/日志/诊断，不编码进 A101 —— 不臆造 tag 发给手机。车速到手机的
 * 正规通道是 iAP2 LocationInformation 的 NMEA 速度字段。
 */
data class VehicleSignalSnapshot(
    val speedKmh: Double? = null,
    val speedSource: VehicleSpeedSource = VehicleSpeedSource.NONE,
    val gear: VehicleGear? = null,
    val outsideTemperatureCelsius: Double? = null,
    val rangeKm: Int? = null,
    val rangeWarning: Boolean? = null,
    val timestampMs: Long = 0L,
) {
    /** 有没有能编码进 VehicleStatusUpdate 的字段。 */
    val hasReportableField: Boolean
        get() = outsideTemperatureCelsius != null || rangeKm != null || rangeWarning != null

    fun summary(): String =
        "vehicle speedKmh=${speedKmh?.let { "%.1f".format(it) } ?: "none"}($speedSource) " +
            "gear=${gear ?: "none"} outsideTempC=${outsideTemperatureCelsius ?: "none"} " +
            "rangeKm=${rangeKm ?: "none"} rangeWarning=${rangeWarning ?: "none"}"
}

/**
 * 车辆信号清洗/合并（纯函数，可单测）。
 *
 * - CarProperty 车速：m/s → km/h，合理域外丢弃；负值（倒车时部分 HAL 给负）取绝对值，
 *   方向由档位表达。
 * - GPS 车速弱化填充：只在 CarProperty 无车速时用；过期（>5s）、精度差（>50m）、
 *   无速度字段的定位一律不用；用上时做 EMA 平滑（α=0.35）+ 1.5km/h 死区，
 *   避免停车时 GPS 漂移报出假车速、也避免跳变。
 * - 车外温度合理域 -60..80°C，域外视为传感器未就绪丢弃（很多 HAL 未就绪时给 0/极值，
 *   但 0°C 本身合法，不能靠值猜，只能靠域外过滤）。
 */
object VehicleSignalPolicy {

    const val MAX_PLAUSIBLE_SPEED_KMH = 260.0
    const val MIN_PLAUSIBLE_TEMP_C = -60.0
    const val MAX_PLAUSIBLE_TEMP_C = 80.0
    const val GPS_MAX_AGE_MS = 5_000L
    const val GPS_MAX_ACCURACY_METERS = 50.0
    const val GPS_SMOOTHING_ALPHA = 0.35
    const val GPS_DEADBAND_KMH = 1.5

    /** CarProperty PERF_VEHICLE_SPEED（m/s）→ km/h；无效返回 null。 */
    fun carSpeedKmh(metersPerSecond: Float?): Double? {
        if (metersPerSecond == null || !metersPerSecond.isFinite()) return null
        val kmh = abs(metersPerSecond.toDouble()) * 3.6
        return kmh.takeIf { it <= MAX_PLAUSIBLE_SPEED_KMH }
    }

    fun outsideTemperatureCelsius(raw: Float?): Double? {
        if (raw == null || !raw.isFinite()) return null
        val value = raw.toDouble()
        return value.takeIf { it in MIN_PLAUSIBLE_TEMP_C..MAX_PLAUSIBLE_TEMP_C }
    }

    /**
     * Android VehicleGear 原始值 → 归一化档位。
     * GEAR_UNKNOWN=0, NEUTRAL=1, REVERSE=2, PARK=4, DRIVE=8, MANUAL_1..=16,32,64...
     */
    fun gearFromRaw(raw: Int?): VehicleGear? = when (raw) {
        null, 0 -> null
        1 -> VehicleGear.NEUTRAL
        2 -> VehicleGear.REVERSE
        4 -> VehicleGear.PARK
        8 -> VehicleGear.DRIVE
        else -> if (raw >= 16) VehicleGear.MANUAL else null
    }

    data class GpsSpeedSample(
        val speedMetersPerSecond: Double?,
        val accuracyMeters: Double?,
        val ageMs: Long,
    )

    /**
     * GPS 车速弱化：返回平滑后的 km/h，或 null（样本不可用）。
     * [previousWeakenedKmh] 是上一次弱化结果，null 表示无历史（直接用当前值过死区）。
     */
    fun weakenedGpsSpeedKmh(sample: GpsSpeedSample, previousWeakenedKmh: Double?): Double? {
        val mps = sample.speedMetersPerSecond ?: return null
        if (!mps.isFinite() || mps < 0) return null
        if (sample.ageMs < 0 || sample.ageMs > GPS_MAX_AGE_MS) return null
        val accuracy = sample.accuracyMeters
        if (accuracy != null && (!accuracy.isFinite() || accuracy > GPS_MAX_ACCURACY_METERS)) {
            return null
        }
        val rawKmh = mps * 3.6
        if (rawKmh > MAX_PLAUSIBLE_SPEED_KMH) return null
        val smoothed = if (previousWeakenedKmh == null) {
            rawKmh
        } else {
            previousWeakenedKmh + GPS_SMOOTHING_ALPHA * (rawKmh - previousWeakenedKmh)
        }
        return if (smoothed < GPS_DEADBAND_KMH) 0.0 else smoothed
    }

    /**
     * 合并一次取数：CarProperty 优先，GPS 只填车速空缺（且开关打开）。
     * 返回快照 + 新的 GPS 弱化状态（调用方保存，下次传入）。
     */
    fun merge(
        carSpeedMetersPerSecond: Float?,
        gearRaw: Int?,
        outsideTemperatureRaw: Float?,
        gpsSample: GpsSpeedSample?,
        gpsFallbackEnabled: Boolean,
        previousWeakenedGpsKmh: Double?,
        timestampMs: Long,
    ): Pair<VehicleSignalSnapshot, Double?> {
        val carKmh = carSpeedKmh(carSpeedMetersPerSecond)
        var weakened = previousWeakenedGpsKmh
        val (speedKmh, source) = when {
            carKmh != null -> carKmh to VehicleSpeedSource.CAR_PROPERTY
            gpsFallbackEnabled && gpsSample != null -> {
                weakened = weakenedGpsSpeedKmh(gpsSample, previousWeakenedGpsKmh)
                if (weakened != null) {
                    weakened to VehicleSpeedSource.GPS_WEAKENED
                } else {
                    null to VehicleSpeedSource.NONE
                }
            }
            else -> null to VehicleSpeedSource.NONE
        }
        val snapshot = VehicleSignalSnapshot(
            speedKmh = speedKmh,
            speedSource = source,
            gear = gearFromRaw(gearRaw),
            outsideTemperatureCelsius = outsideTemperatureCelsius(outsideTemperatureRaw),
            timestampMs = timestampMs,
        )
        return snapshot to weakened
    }
}

/**
 * VehicleStatusUpdate 发送节流（纯函数）：字段有实质变化才发，另加 30s 心跳；
 * 没有可上报字段永不发（不发空消息骚扰手机）。
 */
object VehicleStatusSendPolicy {

    const val HEARTBEAT_MS = 30_000L
    const val TEMP_CHANGE_THRESHOLD_C = 1.0

    fun shouldSend(
        previousSent: VehicleSignalSnapshot?,
        next: VehicleSignalSnapshot,
        elapsedSinceLastSendMs: Long,
    ): Boolean {
        if (!next.hasReportableField) return false
        if (previousSent == null) return true
        if (elapsedSinceLastSendMs >= HEARTBEAT_MS) return true
        if (previousSent.rangeKm != next.rangeKm) return true
        if (previousSent.rangeWarning != next.rangeWarning) return true
        val prevTemp = previousSent.outsideTemperatureCelsius
        val nextTemp = next.outsideTemperatureCelsius
        if ((prevTemp == null) != (nextTemp == null)) return true
        if (prevTemp != null && nextTemp != null &&
            abs(prevTemp - nextTemp) >= TEMP_CHANGE_THRESHOLD_C
        ) {
            return true
        }
        return false
    }
}

/**
 * 车辆状态 provider 接口（与 Iap2LocationProvider 同构）：
 * 手机发 StartVehicleStatusUpdates 后 start()，Stop/断连时 stop()。
 * start 返回 false = 没有任何数据源（无 Car 服务且 GPS 不可用），调用方只记日志。
 */
interface Iap2VehicleStatusProvider : AutoCloseable {
    fun start(): Boolean
    fun stop()
    fun latestSnapshot(): VehicleSignalSnapshot?
    override fun close() = stop()
}

/**
 * 只读诊断会话期间抑制上报的装饰器：latestSnapshot 返回 null，
 * 控制循环因此不发 VehicleStatusUpdate。start/stop 照常透传（本地采集不停）。
 */
class SuppressingVehicleStatusProvider(
    private val delegate: Iap2VehicleStatusProvider,
    private val suppress: () -> Boolean,
) : Iap2VehicleStatusProvider {
    override fun start(): Boolean = delegate.start()
    override fun stop() = delegate.stop()
    override fun latestSnapshot(): VehicleSignalSnapshot? =
        if (suppress()) null else delegate.latestSnapshot()
}
