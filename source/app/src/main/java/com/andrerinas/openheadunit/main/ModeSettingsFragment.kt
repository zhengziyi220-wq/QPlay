package com.andrerinas.openheadunit.main

import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.carlife.CarLifeManager
import com.andrerinas.openheadunit.utils.Settings
import com.google.android.material.appbar.MaterialToolbar
import com.shilapi.xcertplay.network.CarPlayWiredNetworkMode
import com.shilapi.xcertplay.network.CarPlayWiredNetworkPreferences
import com.shilapi.xcertplay.network.CarPlayVpnService

/**
 * 2026-12-05 用户要求：设置拆成「通用设置」+「模式设置」。
 * 0.12.0：HiCar 设置（清晰度/帧率/界面大小/全屏/声音延后/压低档位/上报频段/
 * 蓝牙手填）逐行接回本页 mode="hicar"（入口：首页 HiCar 面板「HiCar 设置」按钮；
 * 设置根页入口待协调者加），CarLink 补 HEVC 行，三区共用「开机进上次协议」统一开关。
 * 全部读写对应 Preferences 类属性，不裸写 key。
 *
 * mode: "carlink" | "carplay" | "hicar"
 */
class ModeSettingsFragment : Fragment(R.layout.fragment_mode_settings) {

    private var mode = "carlink"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = resolveMode(savedInstanceState?.getString(ARG_MODE), arguments?.getString(ARG_MODE))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // mode 显式存一份：旋转/进程重建后 arguments 可能只剩 nav_graph 的
        // defaultValue=carlink，此前 CarPlay/HiCar 设置页旋转后串到 CarLink 区。
        outState.putString(ARG_MODE, mode)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // 视图重建（旋转）时再核对一次保存的 mode，不依赖 onCreate 是否重跑。
        mode = resolveMode(savedInstanceState?.getString(ARG_MODE), mode)
        view.findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = when (mode) {
                "carplay" -> getString(R.string.mode_settings_carplay)
                "hicar" -> "HiCar 设置"
                else -> getString(R.string.mode_settings_carlink)
            }
            setNavigationOnClickListener { findNavController().navigateUp() }
        }
        view.findViewById<View>(R.id.section_carlink).isVisible = mode == "carlink"
        view.findViewById<View>(R.id.section_carplay).isVisible = mode == "carplay"

        if (mode == "carlink") bindCarLinkSettings(view)
        if (mode == "carplay") bindCarPlaySettings(view)
        if (mode == "hicar") bindHiCarSettings(view)
    }

    override fun onResume() {
        super.onResume()
        view?.let {
            if (mode == "carlink") refreshCarLinkSettings(it)
            if (mode == "carplay") refreshCarPlaySettings(it)
            if (mode == "hicar") bindHiCarSettings(it)
        }
    }

    /** 「开机进上次协议」统一开关行（三区共用同一开关/key）。 */
    private fun addBootEnterRow(parent: android.widget.LinearLayout) {
        val ctx = requireContext()
        addRow(parent, "开机进上次协议", {
            onOff(com.andrerinas.openheadunit.app.AutoEnterCarPlay.isEnabled(ctx)) +
                " · 开机/点火后自动进上次用的协议（CarLink/CarPlay/HiCar）；" +
                "需悬浮窗权限界面才出得来"
        }) {
            // setEnabled 内部已调 BootStart.syncReceiver 同步 HiCar 开机接收器。
            com.andrerinas.openheadunit.app.AutoEnterCarPlay.setEnabled(
                ctx, !com.andrerinas.openheadunit.app.AutoEnterCarPlay.isEnabled(ctx))
        }
    }

    // --- CarLink 设置 ------------------------------------------------------

    private fun bindCarLinkSettings(root: View) {
        val app = App.provide(requireContext())
        // 连接方式（无线 / 有线）：通道严格互斥，切档即生效。
        // 当前协议不是 CarLink 时只写偏好，绝不误起 ICCOA（CarLife 模式点这里曾误起）。
        root.findViewById<View>(R.id.mode_carlink_transport).setOnClickListener {
            val wantUsb = !app.settings.usbLinkPreferred
            if (app.settings.usbLinkPreferred == wantUsb) return@setOnClickListener
            com.qplay.app.ProtocolEpoch.bump()
            app.settings.usbLinkPreferred = wantUsb
            val current = com.qplay.app.CurrentProtocol.protocol(requireContext())
            AppLog.i(
                "ModeSettings(CarLink): 连接方式 → " + (if (wantUsb) "有线" else "无线") +
                    "（当前协议 $current）",
            )
            if (com.qplay.app.UsbArbitrationPolicy.shouldSwitchIccoaChannel(current)) {
                runCatching { app.icocaBridge.switchLinkChannel(wantUsb) }
            } else {
                Toast.makeText(
                    requireContext(),
                    "已保存，下次进 CarLink 时按新连接方式起链",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            if (CarLifeManager.isSessionActive() || CarLifeManager.state.value.connected) {
                runCatching { CarLifeManager.disconnect() }
                AppLog.i("ModeSettings(CarLink): 已断开 CarLife 旧链路")
            }
            if (current == com.qplay.app.UsbArbitrationPolicy.Protocol.CARLIFE) {
                // 切无线重挂待机监听，切有线真停（残留监听会老协议自动建链）。
                CarLifeManager.ensureStandby(
                    requireContext().applicationContext, wireless = !wantUsb,
                )
            }
            refreshCarLinkSettings(root)
            (activity as? MainActivity)?.rescanPluggedDevices("设置页连接方式切档")
        }
        // 分辨率（2K / 1080p）：改档拆 SDK 并立即按新档重启链路（与首页一致，
        // 旧实现只拆不建，链路死到下次回首页 onResume）。
        root.findViewById<View>(R.id.mode_carlink_resolution).setOnClickListener {
            val want1080 = app.settings.castResolution != 1
            if (app.settings.castResolution == (if (want1080) 1 else 0)) return@setOnClickListener
            app.settings.castResolution = if (want1080) 1 else 0
            AppLog.i("ModeSettings(CarLink): 分辨率 → " + (if (want1080) "1080p" else "2K"))
            if (com.qplay.app.CurrentProtocol.protocol(requireContext()) ==
                com.qplay.app.UsbArbitrationPolicy.Protocol.CARLINK
            ) {
                runCatching { app.icocaBridge.reinitForResolution() }
                (activity as? MainActivity)?.restartLinkAfterProtocolSwitch("设置页改分辨率后重启")
            }
            Toast.makeText(requireContext(), R.string.cast_res_changed, Toast.LENGTH_SHORT).show()
            refreshCarLinkSettings(root)
        }
        // 帧率（30帧 / 60帧）：只写偏好，下次连接生效。
        root.findViewById<View>(R.id.mode_carlink_fps).setOnClickListener {
            val fps = if (app.settings.castFps == 30) 60 else 30
            if (app.settings.castFps == fps) return@setOnClickListener
            app.settings.castFps = fps
            AppLog.i("ModeSettings(CarLink): 帧率 → " + fps + "fps（下次连接生效）")
            refreshCarLinkSettings(root)
        }
        bindCarLinkExtraSettings(root)
        refreshCarLinkSettings(root)
    }

    /** CarLink 扩展行：HEVC + 开机进上次协议（程序化加行，不改布局）。 */
    private fun bindCarLinkExtraSettings(root: View) {
        val section = root.findViewById<android.widget.LinearLayout>(R.id.section_carlink)
        var parent = section.findViewWithTag<android.widget.LinearLayout>(CARLINK_EXTRA_TAG)
        if (parent == null) {
            parent = android.widget.LinearLayout(requireContext()).apply {
                tag = CARLINK_EXTRA_TAG
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2)
            }
            section.addView(parent)
        }
        parent.removeAllViews()
        val settings = Settings(requireContext())
        addRow(parent, "CarLink 视频编码（HEVC）", {
            onOff(settings.castHevc) +
                " · 开=H.265 同画质更省带宽，无硬解自动使用 H.264；" +
                "关=H.264（车机解码吃力时关）。下次连接生效，无需重启应用"
        }) {
            settings.castHevc = !settings.castHevc
            AppLog.i("ModeSettings(CarLink): HEVC → ${settings.castHevc}（下次连接生效）")
        }
        addRow(parent, "升级后重新配对提示", {
            "本次升级后首次连接可能需要重新配对（手机上重新确认一次即可）"
        }) { }
        addBootEnterRow(parent)
    }

    // --- HiCar 设置（模块 C 清单，逐行读写 Preferences 类属性）--------------

    private fun bindHiCarSettings(root: View) {
        // 布局里没有 HiCar 区块：程序化容器挂到根 LinearLayout（ScrollView 的子级）。
        val scroll = root as? android.widget.ScrollView ?: return
        val column = scroll.getChildAt(0) as? android.widget.LinearLayout ?: return
        var parent = column.findViewWithTag<android.widget.LinearLayout>(HICAR_SECTION_TAG)
        if (parent == null) {
            parent = android.widget.LinearLayout(requireContext()).apply {
                tag = HICAR_SECTION_TAG
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2)
            }
            column.addView(parent)
        }
        parent.removeAllViews()
        val ctx = requireContext()
        val wireless = com.qplay.hicar.WirelessPreferences(ctx)
        val appSettings = com.qplay.hicar.AppSettings(ctx)
        val clarityPrefs = com.qplay.hicar.ClarityPreferences(ctx)
        val audioPrefs = com.qplay.hicar.AudioPreferences(ctx)

        addRow(parent, "连接方式（无线 / USB 有线）", {
            (if (wireless.hicarWired) "USB 有线" else "无线") + "（点按切换；切换会停止当前 HiCar 连接）"
        }) {
            // 与首页切档一致：先停两条会话再写档位（旧实现只写偏好，
            // 旧档位会话还在后台跑、待办拨号还会在新档位下触发）。
            com.qplay.app.ProtocolEpoch.bump()
            val hiCarApp = requireActivity().application as? com.qplay.hicar.HiCarApp
            hiCarApp?.wireless?.stop()
            hiCarApp?.connection?.takeIf { it.state.value.active }?.stop()
            wireless.hicarWired = !wireless.hicarWired
            hiCarApp?.wireless?.onGearChanged()
            AppLog.i(
                "ModeSettings(HiCar): 连接方式 → " +
                    if (wireless.hicarWired) "USB 有线" else "无线",
            )
            Toast.makeText(
                requireContext(),
                if (wireless.hicarWired) "已切换到 USB 有线，插上数据线连接" else "已切换到无线",
                Toast.LENGTH_SHORT,
            ).show()
            (activity as? MainActivity)?.rescanPluggedDevices("设置页 HiCar 切档")
        }
        addRow(parent, "清晰度", {
            when (clarityPrefs.clarity) {
                com.qplay.hicar.VideoClarity.STANDARD -> "标准（手机决定码率）"
                com.qplay.hicar.VideoClarity.HIGH -> "高（12 Mbps）"
                com.qplay.hicar.VideoClarity.HIGHEST -> "最高（15 Mbps）"
            } + "（点按切换，下次连接生效；越高手机越耗电发热）"
        }) {
            clarityPrefs.clarity = when (clarityPrefs.clarity) {
                com.qplay.hicar.VideoClarity.STANDARD -> com.qplay.hicar.VideoClarity.HIGH
                com.qplay.hicar.VideoClarity.HIGH -> com.qplay.hicar.VideoClarity.HIGHEST
                com.qplay.hicar.VideoClarity.HIGHEST -> com.qplay.hicar.VideoClarity.STANDARD
            }
        }
        addRow(parent, "投屏帧率", {
            (if (appSettings.fps == 0) "自动（按屏幕刷新率）" else "${appSettings.fps} 帧") +
                "（点按切换 自动/30/60，下次连接生效）"
        }) {
            appSettings.fps = when (appSettings.fps) {
                0 -> 30
                30 -> 60
                else -> 0
            }
        }
        addRow(parent, "界面大小", {
            "${appSettings.uiScalePercent}%（点按切换 100/85/75/65，越小一屏放得越多，下次连接生效）"
        }) {
            val choices = com.qplay.hicar.DisplayPlan.UI_SCALE_CHOICES
            val idx = choices.indexOf(appSettings.uiScalePercent)
            appSettings.uiScalePercent = choices[(idx + 1).mod(choices.size)]
        }
        addRow(parent, "全屏显示", {
            onOff(appSettings.fullScreen) + " · 开=藏起状态栏/导航栏铺满整屏，下次连接生效"
        }) {
            appSettings.fullScreen = !appSettings.fullScreen
        }
        addRow(parent, "声音延后", {
            "${audioPrefs.delayMillis}ms（点按切换；声音比画面早时往上调，下次连接生效）"
        }) {
            val choices = com.qplay.hicar.AudioPreferences.DELAY_CHOICES
            val idx = choices.indexOf(audioPrefs.delayMillis)
            audioPrefs.delayMillis = choices[(idx + 1).mod(choices.size)]
        }
        addRow(parent, "助手播报时压低音乐", {
            when (audioPrefs.duckingLevel) {
                com.qplay.hicar.DuckingLevel.QUIET -> "安静 · 音乐剩12%"
                com.qplay.hicar.DuckingLevel.STANDARD -> "标准 · 音乐剩65%"
                com.qplay.hicar.DuckingLevel.LOUD -> "响亮 · 音乐剩40%"
            } + "（点按切换）"
        }) {
            audioPrefs.duckingLevel = when (audioPrefs.duckingLevel) {
                com.qplay.hicar.DuckingLevel.STANDARD -> com.qplay.hicar.DuckingLevel.QUIET
                com.qplay.hicar.DuckingLevel.QUIET -> com.qplay.hicar.DuckingLevel.LOUD
                com.qplay.hicar.DuckingLevel.LOUD -> com.qplay.hicar.DuckingLevel.STANDARD
            }
        }
        addRow(parent, "上报频段", {
            (if (wireless.carHotspotFiveGhz) "5 GHz" else "2.4 GHz") +
                "（点按切换）· 默认 WiFi 直连档下不起作用；仅车机自带热点" +
                "（填好名称/密码）时才用，须与热点实际频段一致；只改报给手机的频率，" +
                "不改热点本身，热点频段在车机系统设置里改。下次连接生效"
        }) {
            wireless.carHotspotFiveGhz = !wireless.carHotspotFiveGhz
        }
        addRow(parent, "车机蓝牙地址（手填）", {
            (appSettings.manualBluetoothAddress ?: "未填（自动获取）") +
                "（点按填写；有线优先手填地址，无线优先系统真实地址）"
        }) {
            val input = android.widget.EditText(ctx).apply {
                hint = "如 AA:BB:CC:DD:EE:FF，留空=自动获取"
                setText(appSettings.manualBluetoothAddress.orEmpty())
            }
            android.app.AlertDialog.Builder(ctx).setTitle("车机蓝牙地址（手填）")
                .setMessage("有线优先手填地址，无线优先系统真实地址。留空则自动获取。")
                .setView(input)
                .setPositiveButton("保存") { _, _ ->
                    val raw = input.text.toString().trim()
                    if (raw.isEmpty()) {
                        appSettings.manualBluetoothAddress = null
                        bindHiCarSettings(root)
                    } else {
                        val normalized =
                            com.qplay.hicar.BluetoothAddressPolicy.normalize(raw)
                        if (normalized == null) {
                            Toast.makeText(ctx, "蓝牙地址格式不对，未保存", Toast.LENGTH_SHORT).show()
                        } else {
                            appSettings.manualBluetoothAddress = normalized
                            bindHiCarSettings(root)
                        }
                    }
                }
                .setNegativeButton("取消", null).show()
        }
        addBootEnterRow(parent)
    }

    private fun refreshCarLinkSettings(root: View) {
        val settings = Settings(requireContext())
        root.findViewById<TextView>(R.id.mode_carlink_transport_value).text =
            getString(if (settings.usbLinkPreferred) R.string.link_mode_usb else R.string.link_mode_wireless)
        root.findViewById<TextView>(R.id.mode_carlink_resolution_value).text =
            getString(if (settings.castResolution == 1) R.string.cast_res_1080 else R.string.cast_res_2k)
        root.findViewById<TextView>(R.id.mode_carlink_fps_value).text =
            getString(if (settings.castFps == 60) R.string.cast_fps_60 else R.string.cast_fps_30) +
                " · 下次连接生效，无需重启应用"
    }

    // --- CarPlay 设置 -----------------------------------------------------

    private fun bindCarPlaySettings(root: View) {
        // 有线网络方式三档循环：自动（TUN 优先、失败静默降级 lwIP，新默认）/
        // 用户态协议栈（lwIP，真免 VPN）/ TUN（走正常 VPN 授权弹窗）。
        // 点击切换，下一次连接生效。选 TUN 时当场拉起系统授权窗（未授权才拉）。
        root.findViewById<View>(R.id.mode_carplay_wired_net).setOnClickListener {
            val prefs = CarPlayWiredNetworkPreferences(requireContext())
            prefs.mode = when (prefs.mode) {
                CarPlayWiredNetworkMode.AUTO -> CarPlayWiredNetworkMode.USER_STACK
                CarPlayWiredNetworkMode.USER_STACK -> CarPlayWiredNetworkMode.TUN
                CarPlayWiredNetworkMode.TUN -> CarPlayWiredNetworkMode.AUTO
            }
            if (prefs.mode == CarPlayWiredNetworkMode.TUN) {
                runCatching {
                    CarPlayVpnService.prepare(requireContext())?.let { startActivity(it) }
                }.onFailure {
                    AppLog.w("ModeSettings(CarPlay): VPN 授权窗拉起失败：${it.message}")
                }
            }
            AppLog.i("ModeSettings(CarPlay): 有线网络方式 → ${prefs.mode}（下次连接生效）")
            Toast.makeText(
                requireContext(),
                R.string.hicar_wired_net_saved,
                Toast.LENGTH_SHORT,
            ).show()
            refreshCarPlaySettings(root)
        }
        refreshCarPlaySettings(root)
        bindCarPlayExtraSettings(root)
    }

    private fun refreshCarPlaySettings(root: View) {
        val mode = CarPlayWiredNetworkPreferences(requireContext()).mode
        root.findViewById<TextView>(R.id.mode_carplay_wired_net_value).text =
            getString(
                when (mode) {
                    CarPlayWiredNetworkMode.AUTO -> R.string.carplay_wired_net_auto
                    CarPlayWiredNetworkMode.USER_STACK -> R.string.carplay_wired_net_stack
                    CarPlayWiredNetworkMode.TUN -> R.string.carplay_wired_net_tun
                },
            )
    }

    // --- CarPlay 扩展设置（0.10.0 红旗包移植项）--------------------------
    private fun addRow(parent: android.widget.LinearLayout, title: String, value: () -> String, onClick: () -> Unit) {
        val ctx = requireContext()
        val row = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(20.dp(), 16.dp(), 20.dp(), 16.dp())
            setBackgroundResource(R.drawable.da_card)
            isClickable = true; isFocusable = true
            layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10.dp() }
        }
        val t = TextView(ctx).apply { text = title; textSize = 20f; setTextColor(ctx.getColor(R.color.da_text)) }
        val v = TextView(ctx).apply { textSize = 15f; setTextColor(ctx.getColor(R.color.da_muted)) }
        row.addView(t); row.addView(v); parent.addView(row)
        fun refresh() { v.text = value() }
        row.setOnClickListener { onClick(); refresh() }
        refresh()
    }
    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()
    private fun onOff(b: Boolean) = if (b) "开（点按关闭）" else "关（点按开启）"

    private fun bindCarPlayExtraSettings(root: View) {
        val parent = root.findViewById<android.widget.LinearLayout>(R.id.carplay_extra_settings)
        parent.removeAllViews()
        val ctx = requireContext()
        val display = com.shilapi.xcertplay.airplay.CarPlayDisplayPreferences(ctx)
        val audio = com.shilapi.xcertplay.media.CarPlayAudioPreferences(ctx)
        val moduleC = com.qplay.diagnostics.ModuleCPreferences(ctx)
        val settingsPrefs = ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)

        val linkPrefs = com.andrerinas.openheadunit.carplay.CarPlayLinkPreferences(ctx)
        addRow(parent, "连接方式（无线 / USB 有线）", {
            (if (linkPrefs.transportWired) "USB 有线" else "无线") +
                "（点按切换；首页 CarPlay 页也有档位，会话中切换自动重连）"
        }) {
            linkPrefs.transportWired = !linkPrefs.transportWired
            com.andrerinas.openheadunit.carplay.CarPlayRuntime.restartIfRunning(ctx)
        }
        addRow(parent, "车辆身份", {
            linkPrefs.identityPreset.displayName +
                "（点按切换；下次连接生效，换身份后 iPhone 可能要「忘记此车」重配）"
        }) {
            linkPrefs.identityPreset =
                if (linkPrefs.identityPreset ==
                    com.andrerinas.openheadunit.carplay.CarPlayIdentityPreset.HONGQI_H5)
                    com.andrerinas.openheadunit.carplay.CarPlayIdentityPreset.QPLAY
                else com.andrerinas.openheadunit.carplay.CarPlayIdentityPreset.HONGQI_H5
        }
        addBootEnterRow(parent)
        addRow(parent, "CarPlay 视频编码（HEVC）", { onOff(display.hevcEnabled) + " · 无解码器自动退 H.264，下次连接生效" }) {
            display.hevcEnabled = !display.hevcEnabled
        }
        addRow(parent, "屏幕物理宽度", {
            "${display.physicalWidthMm}mm（点按 +25，到 400 回 100；影响界面控件大小，下次连接生效）"
        }) {
            display.physicalWidthMm = if (display.physicalWidthMm >= 400) 100 else display.physicalWidthMm + 25
        }
        addRow(parent, "界面缩放", {
            "${"%.1f".format(display.scale)}×（点按 +0.2，到 2.0 回 0.6，下次连接生效）"
        }) {
            display.scale = if (display.scale >= 1.99f) 0.6f else display.scale + 0.2f
        }
        addRow(parent, "投屏帧率", { "${display.fps} 帧（点按切换 30/45/60，下次连接生效）" }) {
            display.fps = when (display.fps) { 30 -> 45; 45 -> 60; else -> 30 }
        }
        // 安全区存键口径与运行时统一：优先运行时记录的 Surface 尺寸，
        // 从未连接过才按横屏估算（首次连接时运行时会迁移旧键）。
        fun carPlayDisplaySize(): Pair<Int, Int> = display.settingsDisplaySize(
            resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels,
        )
        addRow(parent, "CarPlay 安全区", {
            val (w, h) = carPlayDisplaySize()
            val basis = if (display.runtimeDisplaySize() != null) {
                "${w}x$h"
            } else {
                "${w}x$h 横屏估算，连接一次后自动对齐"
            }
            val r = display.safeArea(w, h)
            if (r == null) "全屏（$basis，点按设置边缘留白）"
            else "左${r.left} 上${r.top} 右${w - r.right} 下${h - r.bottom}（$basis，点按修改）"
        }) {
            val (w, h) = carPlayDisplaySize()
            val cur = display.safeArea(w, h)
            val input = android.widget.EditText(ctx).apply {
                hint = "左,上,右,下 留白像素，留空=全屏"
                setText(if (cur == null) "" else "${cur.left},${cur.top},${w - cur.right},${h - cur.bottom}")
            }
            android.app.AlertDialog.Builder(ctx).setTitle("CarPlay 安全区（${w}x$h）")
                .setMessage("iPhone 界面避开的边缘留白，按投屏分辨率保存，下次连接生效。留空恢复全屏。")
                .setView(input)
                .setPositiveButton("保存") { _, _ ->
                    // 校验收口在 SafeAreaPolicy：负数/留白超屏/非数字都提示并保留旧值，
                    // 不再构造 SafeAreaRect 崩溃，也不再把非数字当留空静默清除。
                    when (val parsed = com.shilapi.xcertplay.airplay.SafeAreaPolicy
                        .parseInsetsInput(input.text.toString(), w, h)) {
                        is com.shilapi.xcertplay.airplay.SafeAreaPolicy.InsetsInput.Clear -> {
                            display.setSafeArea(w, h, null)
                            Toast.makeText(ctx, "安全区已恢复全屏", Toast.LENGTH_SHORT).show()
                        }
                        is com.shilapi.xcertplay.airplay.SafeAreaPolicy.InsetsInput.Valid -> {
                            if (!display.setSafeArea(w, h, parsed.rect)) {
                                Toast.makeText(ctx, "安全区无效（太小或超出屏幕），已保留原设置",
                                    Toast.LENGTH_SHORT).show()
                            }
                        }
                        is com.shilapi.xcertplay.airplay.SafeAreaPolicy.InsetsInput.Invalid ->
                            Toast.makeText(ctx, "${parsed.reason}，已保留原设置",
                                Toast.LENGTH_LONG).show()
                    }
                    bindCarPlayExtraSettings(root)
                }
                .setNegativeButton("取消", null).show()
        }
        addRow(parent, "允许在安全区外绘制", {
            val (w, h) = carPlayDisplaySize()
            onOff(display.drawUiOutsideSafeArea(w, h))
        }) {
            val (w, h) = carPlayDisplaySize()
            display.setDrawUiOutsideSafeArea(w, h, !display.drawUiOutsideSafeArea(w, h))
        }
        addRow(parent, "CarPlay 原生仪表副屏", {
            onOff(settingsPrefs.getBoolean("carplay-cluster-native-enabled", false)) +
                " · 需副屏，失败降级镜像，下次连接生效"
        }) {
            settingsPrefs.edit().putBoolean("carplay-cluster-native-enabled",
                !settingsPrefs.getBoolean("carplay-cluster-native-enabled", false)).apply()
        }
        addRow(parent, "仪表副屏帧率", { "${settingsPrefs.getInt("carplay-cluster-fps", 30)} 帧（点按切换）" }) {
            val cur = settingsPrefs.getInt("carplay-cluster-fps", 30)
            settingsPrefs.edit().putInt("carplay-cluster-fps", if (cur >= 60) 15 else cur + 15).apply()
        }
        addRow(parent, "音频焦点", { onOff(audio.audioFocusEnabled) }) { audio.audioFocusEnabled = !audio.audioFocusEnabled }
        addRow(parent, "导航播报压低音乐", { onOff(audio.navDuckingEnabled) }) { audio.navDuckingEnabled = !audio.navDuckingEnabled }
        addRow(parent, "压低程度", {
            when (audio.navDuckingLevel) {
                com.shilapi.xcertplay.media.NavDuckingLevel.QUIET -> "安静·音乐剩12%"
                com.shilapi.xcertplay.media.NavDuckingLevel.LOUD -> "响亮·音乐剩40%"
                com.shilapi.xcertplay.media.NavDuckingLevel.STANDARD -> "标准·音乐剩65%"
            } + "（点按切换）"
        }) {
            audio.navDuckingLevel = when (audio.navDuckingLevel) {
                com.shilapi.xcertplay.media.NavDuckingLevel.STANDARD ->
                    com.shilapi.xcertplay.media.NavDuckingLevel.QUIET
                com.shilapi.xcertplay.media.NavDuckingLevel.QUIET ->
                    com.shilapi.xcertplay.media.NavDuckingLevel.LOUD
                com.shilapi.xcertplay.media.NavDuckingLevel.LOUD ->
                    com.shilapi.xcertplay.media.NavDuckingLevel.STANDARD
            }
        }
        addRow(parent, "音乐缓冲", {
            "${audio.mediaBufferMs}ms（点按切换；越小延迟越低、弱网越易断续，下一条音乐生效）"
        }) {
            val presets = listOf(50, 100, 200, 300, 500)
            val idx = presets.indexOf(audio.mediaBufferMs)
            audio.mediaBufferMs = presets[(idx + 1).mod(presets.size)]
        }
        addRow(parent, "车载音频总线映射", {
            onOff(audio.automotiveBusMappingEnabled) + " · AAOS 车机才开，下次连接生效"
        }) { audio.automotiveBusMappingEnabled = !audio.automotiveBusMappingEnabled }
        addRow(parent, "麦克风增益", { "${audio.micGainPercent}%（点按 +25%，到 300% 回 0%）" }) {
            audio.micGainPercent = if (audio.micGainPercent >= 300) 0 else audio.micGainPercent + 25
        }
        addRow(parent, "麦克风静默自检", { onOff(audio.micSilenceCheckEnabled) + " · 无声自动换输入源" }) {
            audio.micSilenceCheckEnabled = !audio.micSilenceCheckEnabled
        }
        addRow(parent, "麦克风编码", { "${audio.micCodecPreference.storageValue}（点按切换，下次连接生效）" }) {
            val all = com.shilapi.xcertplay.media.MicCodecPreference.entries
            audio.micCodecPreference = all[(all.indexOf(audio.micCodecPreference) + 1) % all.size]
        }
        addRow(parent, "测试麦克风", { "点按开始 15 秒电平测试" }) { testMicrophone(audio.micGainPercent) }
        addRow(parent, "车辆信号上报", {
            onOff(moduleC.vehicleStatusEnabled) +
                " · 车外温度等，下次连接生效；GPS 车速填充是它的子开关"
        }) {
            moduleC.vehicleStatusEnabled = !moduleC.vehicleStatusEnabled
            // 车辆信号开关变化会影响 GPS 行的默认值/生效文案，整区刷新。
            bindCarPlayExtraSettings(root)
        }
        addRow(parent, "GPS 车速填充", {
            onOff(moduleC.vehicleGpsSpeedFallbackEnabled) + when {
                moduleC.vehicleGpsSpeedEffective -> " · 读不到车辆车速时用 GPS 车速填充"
                moduleC.vehicleGpsSpeedFallbackEnabled ->
                    " · 需先开启车辆信号上报才生效"
                else -> " · 车辆信号的子开关，开启车辆信号后才工作"
            }
        }) {
            moduleC.vehicleGpsSpeedFallbackEnabled = !moduleC.vehicleGpsSpeedFallbackEnabled
            if (moduleC.vehicleGpsSpeedFallbackEnabled && !moduleC.vehicleStatusEnabled) {
                Toast.makeText(ctx, "已预开：开启车辆信号上报后 GPS 车速填充才生效",
                    Toast.LENGTH_SHORT).show()
            }
        }
        addRow(parent, "方向盘键控制 CarPlay", { onOff(moduleC.steeringCarPlayMediaEnabled) }) {
            moduleC.steeringCarPlayMediaEnabled = !moduleC.steeringCarPlayMediaEnabled
            // 会话中开关即时生效：重算 MediaSession 接管/释放，不等下次连接状态变化。
            App.provide(requireContext()).steeringWheelKeyForwarder.refresh()
        }
        addRow(parent, "有线抓帧（NCM）", {
            onOff(moduleC.ncmDumpEnabled) + " · 上限 ${moduleC.ncmDumpMaxMb}MB，存 diagnostics 目录"
        }) { moduleC.ncmDumpEnabled = !moduleC.ncmDumpEnabled }
        addRow(parent, "10 分钟诊断会话", {
            com.qplay.diagnostics.ModuleCDiagnostics.diagnosticSessionSummary() + "（点按开始/停止）"
        }) {
            if (com.qplay.diagnostics.ModuleCDiagnostics.isDiagnosticSessionActive()) {
                com.qplay.diagnostics.ModuleCDiagnostics.stopDiagnosticSession(ctx)
            } else {
                com.qplay.diagnostics.ModuleCDiagnostics.startDiagnosticSession(ctx)
            }
        }
        addRow(parent, "局域网 Web 显示", {
            onOff(settingsPrefs.getBoolean("carplay-web-display-enabled", false)) +
                " · 明文 HTTP+token，下次连接生效"
        }) {
            settingsPrefs.edit().putBoolean("carplay-web-display-enabled",
                !settingsPrefs.getBoolean("carplay-web-display-enabled", false)).apply()
        }
        // 地址（含 token）只在这里显示/复制，不进日志。服务随 CarPlay 会话
        // 启动，地址在连接后生成；未连接时说明状态而不是给一个假地址。
        addRow(parent, "Web 显示地址（点按复制）", {
            val url = com.andrerinas.openheadunit.carplay.WebDisplayController.refreshAccessUrl()
            when {
                url != null -> url +
                    "（同一局域网/车机热点下的浏览器打开；含 token，勿外发）"
                settingsPrefs.getBoolean("carplay-web-display-enabled", false) ->
                    "已开启：下次 CarPlay 连接后生成地址（端口 " +
                        com.andrerinas.openheadunit.carplay.WebDisplayController.sanitizePort(
                            settingsPrefs.getInt(
                                com.andrerinas.openheadunit.carplay.WebDisplayController.KEY_PORT,
                                com.andrerinas.openheadunit.carplay.WebDisplayController.DEFAULT_PORT,
                            ),
                        ) + "）"
                else -> "未开启：先打开上面的「局域网 Web 显示」"
            }
        }) {
            val url = com.andrerinas.openheadunit.carplay.WebDisplayController.refreshAccessUrl()
            if (url == null) {
                Toast.makeText(
                    ctx,
                    "地址尚未生成：开启 Web 显示并连接 CarPlay 后再复制",
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                val clipboard = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("QPlay Web 显示地址", url),
                )
                Toast.makeText(ctx, "已复制 Web 显示地址", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private var micTester: com.shilapi.xcertplay.media.MicrophoneLevelTester? = null
    private fun testMicrophone(gainPercent: Int) {
        val ctx = requireContext()
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 9101)
            Toast.makeText(ctx, "请先允许录音权限，再点测试", Toast.LENGTH_SHORT).show()
            return
        }
        micTester?.close()
        val tester = com.shilapi.xcertplay.media.MicrophoneLevelTester(gainPercent = gainPercent)
        micTester = tester
        Toast.makeText(ctx, "麦克风测试中，请说话…", Toast.LENGTH_SHORT).show()
        tester.start(
            onLevel = { },
            onFinished = { summary ->
                activity?.runOnUiThread {
                    Toast.makeText(ctx,
                        if (summary.allSilent) "没测到声音：检查录音权限/麦克风是否被语音助手占用"
                        else "麦克风有声音，峰值 ${"%.1f".format(summary.maxPeakDbfs)} dBFS",
                        Toast.LENGTH_LONG).show()
                }
            },
        )
    }

    override fun onDestroyView() {
        micTester?.close(); micTester = null
        super.onDestroyView()
    }

    companion object {
        /** 保存值优先于导航参数/当前值；非法值回退 carlink。 */
        internal fun resolveMode(saved: String?, fallback: String?): String =
            saved.takeIf { it in MODES } ?: fallback.takeIf { it in MODES } ?: "carlink"

        private const val ARG_MODE = "mode"
        private val MODES = setOf("carlink", "carplay", "hicar")
        private const val CARLINK_EXTRA_TAG = "carlink-extra-settings"
        private const val HICAR_SECTION_TAG = "hicar-settings-section"
    }
}