package com.andrerinas.openheadunit.main

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppPermissions
import com.qplay.app.DisplayProfilePolicy
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.qplay.app.floating.FloatingBallService
import com.qplay.app.update.UpdateChecker
import com.qplay.app.update.UpdatePromptController
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * 设置根页（2026-12-05 用户要求）：通用设置入口。
 *  - 连接设置 / 设备信息 / 自动连接 / 显示与性能 / 权限 / 关于 / 检查更新 / 悬浮球 / 投屏下滑。
 *  - HiCar 配置入口已随 2026-12-07 调整收进「连接设置」页（和连接方式放一起）。
 *  - CarPlay / CarLink 模式设置入口在本页（0.10.1 修复：此前入口卡被移除，
 *    ModeSettingsFragment 里的 HEVC/仪表副屏/音频/麦克风等设置根本进不去）。
 */
class DriveSettingsFragment : Fragment(R.layout.fragment_drive_settings) {

    private lateinit var updateController: UpdatePromptController

    // 悬浮球需要「显示在其他应用上层」权限。从系统设置页回来后按实际授权结果落盘。
    private val overlayLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val ctx = context ?: return@registerForActivityResult
        val sw = view?.findViewById<MaterialSwitch>(R.id.da_floating_ball_switch) ?: return@registerForActivityResult
        val granted = AppPermissions.isOverlayGranted(ctx)
        sw.isChecked = granted
        App.provide(ctx).settings.floatingBallEnabled = granted
        if (granted) {
            FloatingBallService.start(ctx)
            Toast.makeText(ctx, R.string.floating_ball_enabled, Toast.LENGTH_SHORT).show()
        } else {
            FloatingBallService.stop(ctx)
            Toast.makeText(ctx, R.string.floating_ball_permission_required, Toast.LENGTH_LONG).show()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener {
            requireActivity().finish()
        }
        mapOf(
            R.id.da_connection_setup to R.id.connectionSetupFragment,
            // 设备信息单独拎出来放在「连接设置」正下方（2026-12-02 用户要求），
            // 不再藏在「显示与性能」→ 完整列表 → 滚到底部的「信息」分类里。
            R.id.da_device_info to R.id.deviceInfoFragment,
            R.id.da_automation to R.id.autoStartFragment,
            R.id.da_display to R.id.settingsFragment,
            R.id.da_permissions to R.id.permissionsFragment,
            R.id.da_diagnostics to R.id.diagnosticsFragment,
            R.id.da_about to R.id.aboutFragment,
        ).forEach { (card, destination) ->
            view.findViewById<View>(card).setOnClickListener {
                findNavController().navigate(destination)
            }
        }
        // 模式设置：同一 destination 按 mode 参数分 CarPlay / CarLink 两区。
        view.findViewById<View>(R.id.da_carplay_settings).setOnClickListener {
            findNavController().navigate(
                R.id.modeSettingsFragment,
                Bundle().apply { putString("mode", "carplay") },
            )
        }
        view.findViewById<View>(R.id.da_carlink_settings).setOnClickListener {
            findNavController().navigate(
                R.id.modeSettingsFragment,
                Bundle().apply { putString("mode", "carlink") },
            )
        }
        view.findViewById<View>(R.id.da_hicar_settings).setOnClickListener {
            findNavController().navigate(
                R.id.modeSettingsFragment,
                Bundle().apply { putString("mode", "hicar") },
            )
        }

        // 检查更新：与设置列表「信息」类目共用 UpdatePromptController（门禁/对话框/文案一份实现）。
        updateController = UpdatePromptController(object : UpdatePromptController.Host {
            override fun contextOrNull(): Context? = runCatching { requireContext() }.getOrNull()
            override fun onUpdateStateChanged() = refreshUpdateBadge(view)
            override fun launchIntent(intent: Intent) {
                startActivity(intent)
            }
        })
        view.findViewById<View>(R.id.da_update).setOnClickListener { updateController.start() }
        refreshUpdateBadge(view)

        bindFloatingBallSwitch(view)
        bindProjectionSwipeSwitch(view)
        bindDisplayRecommendations(view)
    }

    /** Reuse the existing CarLink display settings. Nothing changes until explicit confirmation. */
    private fun bindDisplayRecommendations(view: View) {
        view.findViewById<View>(R.id.da_display_recommendations).setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val choices = listOf(
                DisplayProfilePolicy.detect(Build.VERSION.SDK_INT, Build.MODEL, Build.MANUFACTURER, Build.BOARD),
                DisplayProfilePolicy.Profile.GENERIC,
                DisplayProfilePolicy.Profile.TS7,
                DisplayProfilePolicy.Profile.LEGACY,
            )
            fun profileLabel(profile: DisplayProfilePolicy.Profile): String = ctx.getString(when (profile) {
                DisplayProfilePolicy.Profile.GENERIC -> R.string.display_profile_generic
                DisplayProfilePolicy.Profile.TS7 -> R.string.display_profile_ts7
                DisplayProfilePolicy.Profile.LEGACY -> R.string.display_profile_legacy
            })
            fun detail(profile: DisplayProfilePolicy.Profile): String = ctx.getString(
                R.string.display_profile_values, profile.fps, if (profile.hevc) "HEVC" else "H.264",
            )
            val labels = choices.mapIndexed { index, profile ->
                val label = profileLabel(profile)
                val title = if (index == 0) ctx.getString(R.string.display_profile_auto, label) else label
                "$title · ${detail(profile)}"
            }.toTypedArray()
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.display_profile_title)
                .setItems(labels) { _, which ->
                    val selected = choices[which]
                    val current = App.provide(ctx).settings
                    val existing = ctx.getString(
                        R.string.display_profile_values, current.castFps,
                        if (current.castHevc) "HEVC" else "H.264",
                    )
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.display_profile_title)
                        .setMessage(ctx.getString(R.string.display_profile_confirm, existing, detail(selected)))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.display_profile_apply) { _, _ ->
                            if (isAdded && this.view != null) {
                                current.castFps = selected.fps
                                current.castHevc = selected.hevc
                                Toast.makeText(ctx, R.string.display_profile_applied, Toast.LENGTH_SHORT).show()
                            }
                        }
                        .show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun bindProjectionSwipeSwitch(view: View) {
        val sw = view.findViewById<MaterialSwitch>(R.id.da_projection_swipe_switch) ?: return
        val ctx = context ?: return
        sw.isChecked = App.provide(ctx).settings.projectionSwipeToDesktop
        sw.setOnCheckedChangeListener { _, checked ->
            val c = context ?: return@setOnCheckedChangeListener
            App.provide(c).settings.projectionSwipeToDesktop = checked
            Toast.makeText(
                c,
                if (checked) R.string.projection_swipe_to_desktop_on else R.string.projection_swipe_to_desktop_off,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun bindFloatingBallSwitch(view: View) {
        val sw = view.findViewById<MaterialSwitch>(R.id.da_floating_ball_switch) ?: return
        val ctx = context ?: return
        // 用赋值而不是 setOnCheckedChangeListener，避免初始化回调用户没点就改设置。
        sw.isChecked = App.provide(ctx).settings.floatingBallEnabled
        sw.setOnCheckedChangeListener { _, checked ->
            val c = context ?: return@setOnCheckedChangeListener
            if (checked && !AppPermissions.isOverlayGranted(c)) {
                sw.isChecked = false
                val intent = Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                try {
                    overlayLauncher.launch(intent.apply { data = Uri.parse("package:${c.packageName}") })
                } catch (_: Exception) {
                    overlayLauncher.launch(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                }
                Toast.makeText(c, R.string.floating_ball_permission_required, Toast.LENGTH_LONG).show()
                return@setOnCheckedChangeListener
            }
            App.provide(c).settings.floatingBallEnabled = checked
            if (checked) FloatingBallService.start(c) else FloatingBallService.stop(c)
            Toast.makeText(
                c,
                if (checked) R.string.floating_ball_enabled else R.string.floating_ball_disabled,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onResume() {
        super.onResume()
        // 红点态可能被冷启动自动检测/上一轮手动检测改变，每次回前台重取
        view?.let { refreshUpdateBadge(it) }
    }

    override fun onDestroyView() {
        updateController.release()
        super.onDestroyView()
    }

    private fun refreshUpdateBadge(view: View) {
        val badge = view.findViewById<View>(R.id.da_update_badge) ?: return
        val ctx = runCatching { requireContext() }.getOrNull() ?: return
        badge.visibility = if (UpdateChecker.pendingRelease(ctx) != null) View.VISIBLE else View.GONE
    }
}
