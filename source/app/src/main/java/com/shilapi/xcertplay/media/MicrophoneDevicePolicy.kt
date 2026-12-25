package com.shilapi.xcertplay.media

/**
 * 麦克风输入设备偏好的纯决策（H5 对齐：优先内置麦 TYPE_BUILTIN_MIC），
 * 不碰 Android API，可直接 JVM 单测。Android 层把 AudioDeviceInfo.type
 * 列表与 TYPE_BUILTIN_MIC 常量传进来，拿到下标再 setPreferredDevice。
 */
internal object MicrophoneDevicePolicy {
    /**
     * 返回首个内置麦在 [deviceTypes] 中的下标；没有内置麦返回 null
     * （不设偏好，交给系统路由）。多个内置麦时取系统枚举的第一个。
     */
    fun preferredBuiltinMicIndex(deviceTypes: List<Int>, builtinMicType: Int): Int? =
        deviceTypes.indexOf(builtinMicType).takeIf { it >= 0 }
}
