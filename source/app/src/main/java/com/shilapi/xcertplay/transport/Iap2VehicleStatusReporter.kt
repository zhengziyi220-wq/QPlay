package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.iap2.message.Iap2VehicleStatusMessages
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.vehicle.Iap2VehicleStatusProvider
import com.shilapi.xcertplay.vehicle.VehicleSignalSnapshot
import com.shilapi.xcertplay.vehicle.VehicleStatusSendPolicy

/**
 * VehicleStatus 上报状态机（有线/无线控制循环共用，与 location 的处理同构）：
 * 手机 StartVehicleStatusUpdates(0xA100) 后开始，Stop(0xA102)/断连停止；
 * [tick] 由控制循环每轮调用，内部按 [VehicleStatusSendPolicy] 节流
 * （实质变化或 30s 心跳才发，没有可上报字段不发空消息）。
 *
 * 只读诊断会话期间 provider 被 SuppressingVehicleStatusProvider 包裹，
 * latestSnapshot 返回 null，这里自然不发 —— 诊断不向手机发数据。
 */
class Iap2VehicleStatusReporter(
    private val provider: Iap2VehicleStatusProvider?,
    private val send: (Iap2Frame) -> Unit,
    private val onProgress: (String) -> Unit = {},
) {
    var isActive: Boolean = false
        private set

    private var requested: Set<Int> = emptySet()
    private var lastSentSnapshot: VehicleSignalSnapshot? = null
    private var lastSentAtMs: Long = 0L
    private var snapshotLogged = false
    private var noReportableFieldLogged = false

    fun onStart(frame: Iap2Frame, nowMs: Long = System.currentTimeMillis()) {
        requested = try {
            Iap2VehicleStatusMessages.requestedParameters(frame)
        } catch (error: Exception) {
            onProgress("iap2 vehicle start decode failed: ${error.message}")
            setOf(Iap2VehicleStatusMessages.PARAM_OUTSIDE_TEMPERATURE)
        }
        isActive = true
        lastSentSnapshot = null
        snapshotLogged = false
        noReportableFieldLogged = false
        val started = try {
            provider?.start() == true
        } catch (error: Exception) {
            onProgress("iap2 vehicle provider start failed: ${error.message}")
            false
        }
        onProgress(
            "iap2 rx=0xa100 start-vehicle-status-updates requested=$requested providerStarted=$started",
        )
        tick(nowMs)
    }

    fun onStop() {
        if (!isActive) return
        isActive = false
        onProgress("iap2 rx=0xa102 stop-vehicle-status-updates")
        stopProvider()
    }

    /** 控制循环每轮调用；发送失败异常向上抛（与 location 发送同口径，链路已坏）。 */
    fun tick(nowMs: Long = System.currentTimeMillis()) {
        if (!isActive) return
        val snapshot = try {
            provider?.latestSnapshot()
        } catch (error: Exception) {
            onProgress("iap2 vehicle snapshot failed: ${error.message}")
            null
        } ?: return
        if (!snapshotLogged) {
            snapshotLogged = true
            onProgress("iap2 vehicle snapshot ${snapshot.summary()}")
        }
        if (!snapshot.hasReportableField) {
            if (!noReportableFieldLogged) {
                noReportableFieldLogged = true
                onProgress(
                    "iap2 vehicle no reportable field (outside temp unavailable); " +
                        "speed/gear are local-only, not sent",
                )
            }
            return
        }
        val elapsed = if (lastSentSnapshot == null) {
            Long.MAX_VALUE
        } else {
            nowMs - lastSentAtMs
        }
        if (!VehicleStatusSendPolicy.shouldSend(lastSentSnapshot, snapshot, elapsed)) return
        val frame = Iap2VehicleStatusMessages.vehicleStatusUpdate(snapshot, requested) ?: return
        send(frame)
        lastSentSnapshot = snapshot
        lastSentAtMs = nowMs
        onProgress("iap2 tx=0xa101 vehicle-status-update ${snapshot.summary()}")
    }

    /** 断连收尾：停 provider，不再发送。 */
    fun close() {
        isActive = false
        stopProvider()
    }

    private fun stopProvider() {
        try {
            provider?.stop()
        } catch (_: Exception) {
            // 收尾静默。
        }
    }
}
