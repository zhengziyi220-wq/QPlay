package com.qplay.hicar.wireless

/** 设置改了的待办重连判定（纯逻辑，JVM 单测覆盖；接线见 WirelessController.restartAfterSettingsChange）。 */
object WirelessRestartPolicy {
    /**
     * 当前尝试收尾完要不要按新设置重连：有待办、协议还是 HiCar、档位还是
     * 无线、有线没在跑。切走协议/切有线档/有线已起时重连等于双跑，不重连。
     */
    fun shouldRestart(
        pending: Boolean,
        protocolIsHiCar: Boolean,
        gearWired: Boolean,
        wiredActive: Boolean,
    ): Boolean = pending && protocolIsHiCar && !gearWired && !wiredActive
}
