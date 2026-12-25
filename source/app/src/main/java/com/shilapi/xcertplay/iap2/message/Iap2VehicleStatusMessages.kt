package com.shilapi.xcertplay.iap2.message

import com.shilapi.xcertplay.iap2.catalog.Iap2Endpoints
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.vehicle.VehicleSignalSnapshot
import kotlin.math.roundToInt

/**
 * iAP2 VehicleStatus 最小消息层（模块 C 新增；此前只有端点登记，无 schema/无发送通道）。
 *
 * 标准字段（与 identification 的 VehicleStatus 组件 group 21 同号）：
 * - 3 range：U16，剩余续航 km
 * - 4 outsideTemperature：I16，车外温度（整 °C；缩放未实车验证，见下）
 * - 5 rangeWarning：U8 bool，低续航警告
 *
 * 没有车速/档位字段：快照里的 speed/gear 不编码进本消息，不臆造 tag。
 * 车外温度按整 °C 四舍五入编码；若实车发现 iPhone 显示差 10 倍，
 * 改 [encodeOutsideTemperature] 一处即可（疑似 0.1°C 缩放时乘 10）。
 */
object Iap2VehicleStatusMessages {

    const val START_VEHICLE_STATUS_UPDATES = 0xa100
    const val VEHICLE_STATUS_UPDATE = 0xa101
    const val STOP_VEHICLE_STATUS_UPDATES = 0xa102

    const val PARAM_RANGE = 3
    const val PARAM_OUTSIDE_TEMPERATURE = 4
    const val PARAM_RANGE_WARNING = 5

    /**
     * 解析 StartVehicleStatusUpdates 里手机请求了哪些字段（void 参数的 ID 集合）。
     * 空 body = 没点名，按「声明过的都发」处理，返回全部已知字段。
     * 未知 ID 原样保留在集合里（调用方只按已知字段过滤，不会误发）。
     */
    fun requestedParameters(frame: Iap2Frame): Set<Int> {
        require(frame.messageId == START_VEHICLE_STATUS_UPDATES) {
            "Expected StartVehicleStatusUpdates, got 0x${frame.messageId.toString(16)}"
        }
        val ids = Iap2Messages.reader(frame).list().map { it.id }.toSet()
        return ids.ifEmpty {
            setOf(PARAM_RANGE, PARAM_OUTSIDE_TEMPERATURE, PARAM_RANGE_WARNING)
        }
    }

    /**
     * 由快照构建 VehicleStatusUpdate；只编码 [requested] 点名且快照里有的字段。
     * 没有可编码字段返回 null（调用方不发空消息）。
     */
    fun vehicleStatusUpdate(
        snapshot: VehicleSignalSnapshot,
        requested: Set<Int>,
    ): Iap2Frame? {
        val rangeKm = snapshot.rangeKm?.takeIf { PARAM_RANGE in requested }
        val temperature = snapshot.outsideTemperatureCelsius
            ?.takeIf { PARAM_OUTSIDE_TEMPERATURE in requested }
        val rangeWarning = snapshot.rangeWarning?.takeIf { PARAM_RANGE_WARNING in requested }
        if (rangeKm == null && temperature == null && rangeWarning == null) return null
        return Iap2Messages.build(Iap2Endpoints.VEHICLE_STATUS_UPDATE) {
            optionalU16(PARAM_RANGE, rangeKm?.coerceIn(0, 0xffff))
            optionalI16(PARAM_OUTSIDE_TEMPERATURE, temperature?.let(::encodeOutsideTemperature))
            optionalU8(PARAM_RANGE_WARNING, rangeWarning?.let { if (it) 1 else 0 })
        }
    }

    /** 车外温度编码：整 °C。缩放口径未实车验证，集中在此一处便于修正。 */
    fun encodeOutsideTemperature(celsius: Double): Int =
        celsius.roundToInt().coerceIn(-60, 80)
}
