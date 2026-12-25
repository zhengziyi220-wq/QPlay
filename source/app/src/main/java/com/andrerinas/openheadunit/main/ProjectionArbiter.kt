package com.andrerinas.openheadunit.main

import android.content.Context
import android.hardware.usb.UsbManager
import android.util.Log
import com.andrerinas.openheadunit.utils.ProjectionMode

/**
 * 三模式（CarLink / CarLife / CarPlay）的 USB AOA 会话所有权仲裁。
 *
 * 根因（现场实测）：三个模式共用同一个 USB AOA 配件会话。手机端 accessory 的 ident 由
 * 「先连上的模式」写入；后连的模式发现 manufacturerName 与自己的期望值不符，会重发一次
 * ident —— 手机端 ACCESSORY_STRING_COUNT 从 6 累加到 11，最终 Accessory handshake timeout。
 * AOA 协议本身没有「主机让设备退出配件模式」的命令，主机侧唯一能自救的是**不并发建链**；
 * 已经卡死的会话只能拔插一次数据线（或等手机侧约 60s 超时）。
 *
 * 本对象只做进程内租约：acquire() 成功才允许写 ident / 起链路，切模式前先 release()。
 * 调用点都在主线程（handler.post / Activity 生命周期），一个 @Volatile 字段足够，不引入锁。
 */
object ProjectionArbiter {

    private const val TAG = "ProjectionArbiter"

    /** AOA accessory 模式：手机被切成配件时 VID 会变成 Google 的 0x18D1，普通枚举仍是厂商 VID。 */
    private const val AOA_ACCESSORY_VID = 0x18D1

    /** 当前租约持有者；null = 没有模式在碰 USB 配件会话。 */
    @Volatile
    private var owner: ProjectionMode? = null

    /**
     * 租约世代：每次成功 acquire（含同模式重申请）递增。
     * 旧 controller 的异步 teardown（handler.post 的 disconnect）执行时
     * 带上请求时的世代核对：期间新会话已 acquire（世代变了）就不能拆新会话。
     */
    @Volatile
    private var generation: Long = 0L

    /** 当前租约世代（异步 teardown 请求时捕获）。 */
    fun generation(): Long = generation

    /**
     * 申请会话所有权。无主或已属同模式 → true 并记 owner；被别的模式占用 → 记警告并返回 false。
     *
     * 刻意不排队、不等待：被拒说明旧链路没停干净或调用顺序有 bug，应该由调用方先 release；
     * 若在这里等，两条链路仍可能在等的同时各写一次 ident。
     */
    fun acquire(mode: ProjectionMode): Boolean {
        val current = owner
        if (current == null || current == mode) {
            owner = mode
            generation++
            Log.i(TAG, "acquire(${mode.name}) ok（${current ?: "none"} -> ${mode.name}）")
            return true
        }
        Log.w(
            TAG,
            "acquire(${mode.name}) refused：USB 配件会话被 ${current.name} 占用，" +
                "AOA 同一时刻只允许一个 ident 写入者"
        )
        return false
    }

    /** 归还所有权；只允许持有者释放，避免后来者误清前者的租约。 */
    fun release(mode: ProjectionMode) {
        if (owner == mode) {
            owner = null
            generation++
            Log.i(TAG, "release(${mode.name})：USB 配件会话所有权已归还")
        }
    }

    /**
     * 带世代归还：世代已变说明租约已被新会话接手，旧 teardown 不许释放。
     * 返回是否真的释放了。
     */
    fun release(mode: ProjectionMode, expectedGeneration: Long): Boolean {
        if (generation != expectedGeneration) {
            Log.i(TAG, "release(${mode.name}, gen=$expectedGeneration) 跳过：租约已是新世代 $generation")
            return false
        }
        release(mode)
        return owner == null
    }

    /**
     * 异步 teardown 还能不能拆 [mode] 的会话：当前持有者仍是 [mode] 且世代
     * 已变 = 新会话接手了，不能拆；持有者已是别的模式/无主 = 旧会话收尾照常
     * （只是不能释放别人的租约，release 本身已守卫）。
     */
    fun teardownStillValid(mode: ProjectionMode, expectedGeneration: Long): Boolean =
        !(owner == mode && generation != expectedGeneration)

    /** 当前持有者；null = 无主。切模式与诊断用。 */
    fun owner(): ProjectionMode? = owner

    /**
     * 车机作为 host 是否仍能看到一个处于 AOA 配件模式的 USB 设备。
     *
     * 判据只有 vendorId == 0x18D1：手机普通枚举用的是厂商自己的 VID（小米/OPPO/vivo/Apple），
     * 只有真的被切成 accessory 才会变成 Google 的 0x18D1，因此刚插上、还没进配件模式的手机
     * 不会被误报。
     */
    @Suppress("DEPRECATION") // UsbManager.deviceList 自 API 29 起标记 deprecated，但 minSdk 16 只能用它
    fun accessoryStillAttached(ctx: Context): Boolean {
        val usb = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val devices = usb.deviceList ?: return false
        for (device in devices.values) {
            if (device.vendorId == AOA_ACCESSORY_VID) {
                Log.w(
                    TAG,
                    "accessoryStillAttached：vid=0x${Integer.toHexString(device.vendorId)} " +
                        "pid=0x${Integer.toHexString(device.productId)}（手机仍停在 AOA 配件模式）"
                )
                return true
            }
        }
        return false
    }

    /** 固定中文提示：AOA 没有主机侧退出命令，用户唯一自救手段就是拔插一次数据线。 */
    fun usbStuckHint(): String =
        "USB 配件会话仍被占用：请拔插一次数据线再连（AOA 无主机侧退出命令）"
}
