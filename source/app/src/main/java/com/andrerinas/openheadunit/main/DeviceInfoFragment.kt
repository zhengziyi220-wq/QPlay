package com.andrerinas.openheadunit.main

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.google.android.material.appbar.MaterialToolbar
import com.qplay.app.DeviceInfoReport
import com.qplay.app.QrDiagnosticSnapshot
import com.qplay.app.QrLogCodec
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * 设置 → 信息 → 「查看设备信息」。
 *
 * <p>0.3.10：车机用户遇到「装得上但打开就崩溃」时，不需要 adb、不需要文件管理器、
 * 更不需要进得去 app 之外的任何东西 —— 这一页把设备画像、原生库实况、兼容性结论和
 * 最近一次崩溃堆栈直接显示在屏幕上，截图 / 复制 / 分享三种方式都能交给开发者。
 */
class DeviceInfoFragment : Fragment(R.layout.fragment_device_info) {

    private var reportText: String = ""

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener {
            findNavController().popBackStack()
        }

        val content = view.findViewById<TextView>(R.id.device_info_content)
        fun refresh() {
            reportText = try {
                DeviceInfoReport.build(requireContext())
            } catch (t: Throwable) {
                "Failed to collect device info: $t"
            }
            content.text = reportText
        }
        refresh()

        view.findViewById<View>(R.id.copy_device_info).setOnClickListener {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.device_info), reportText))
                Toast.makeText(requireContext(), R.string.device_info_copied, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(requireContext(), R.string.device_info_copy_failed, Toast.LENGTH_LONG).show()
            }
        }

        view.findViewById<View>(R.id.share_device_info).setOnClickListener {
            runCatching {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, reportText)
                    putExtra(Intent.EXTRA_SUBJECT, getString(R.string.device_info_share_subject))
                }, getString(R.string.device_info_share_title)))
            }.onFailure {
                Toast.makeText(requireContext(), R.string.device_info_share_failed, Toast.LENGTH_LONG).show()
            }
        }

        view.findViewById<View>(R.id.refresh_device_info).setOnClickListener {
            refresh()
            Toast.makeText(requireContext(), R.string.device_info_refreshed, Toast.LENGTH_SHORT).show()
        }

        view.findViewById<View>(R.id.offline_qr_device_info).setOnClickListener {
            val summary = runCatching { QrDiagnosticSnapshot.build(requireContext()) }.getOrNull()
            if (summary == null) {
                Toast.makeText(requireContext(), R.string.device_info_qr_failed, Toast.LENGTH_SHORT).show()
            } else {
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.device_info_qr_preview)
                    .setMessage(summary)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.device_info_qr_generate) { _, _ -> showOfflineQr(summary) }
                    .show()
            }
        }

        // BLE 自检（0.6.8，issue #2）：显式发 10 秒传统广播，结果写进 BleAdvertiseStatus。
        // 回调是异步的：提交后立刻刷一次（能看到「已提交」），3 秒后刷真实回调结果，
        // 11 秒后刷自检结束态。页面已退出时不再刷新。
        view.findViewById<View>(R.id.ble_self_test).setOnClickListener {
            runCatching {
                App.provide(requireContext()).icocaBridge.bleSelfTest()
            }.onFailure {
                Toast.makeText(requireContext(), "BLE self-test failed: $it", Toast.LENGTH_LONG).show()
            }
            refresh()
            Toast.makeText(requireContext(), R.string.device_info_ble_self_test_started, Toast.LENGTH_LONG).show()
            view.postDelayed({ if (isAdded) refresh() }, 3_000L)
            view.postDelayed({ if (isAdded) refresh() }, 11_000L)
        }
    }

    private fun showOfflineQr(summary: String) {
        val ctx = context ?: return
        val codes = runCatching { QrLogCodec.encode(summary) }.getOrDefault(emptyList())
        if (codes.isEmpty()) {
            Toast.makeText(ctx, R.string.device_info_qr_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val dialogView = LayoutInflater.from(ctx).inflate(R.layout.dialog_offline_diag_qr, null)
        val image = dialogView.findViewById<ImageView>(R.id.offline_diag_qr_image)
        val page = dialogView.findViewById<TextView>(R.id.offline_diag_qr_page)
        val prev = dialogView.findViewById<View>(R.id.offline_diag_qr_prev)
        val next = dialogView.findViewById<View>(R.id.offline_diag_qr_next)
        var index = 0

        fun render() {
            val bitmap = runCatching { qrBitmap(codes[index]) }.getOrNull()
            image.setImageBitmap(bitmap)
            page.text = if (bitmap == null) getString(R.string.device_info_qr_failed)
                else getString(R.string.device_info_qr_page, index + 1, codes.size)
            prev.isEnabled = index > 0
            next.isEnabled = index + 1 < codes.size
        }

        prev.setOnClickListener { if (index > 0) { index--; render() } }
        next.setOnClickListener { if (index + 1 < codes.size) { index++; render() } }
        dialogView.findViewById<View>(R.id.offline_diag_qr_copy).setOnClickListener {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.device_info_qr_title), codes.joinToString("\n")))
                Toast.makeText(ctx, R.string.device_info_copied, Toast.LENGTH_SHORT).show()
            } else Toast.makeText(ctx, R.string.device_info_copy_failed, Toast.LENGTH_SHORT).show()
        }
        prev.visibility = if (codes.size > 1) View.VISIBLE else View.GONE
        next.visibility = prev.visibility
        render()
        AlertDialog.Builder(ctx)
            .setTitle(R.string.device_info_qr_title)
            .setView(dialogView)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun qrBitmap(content: String): Bitmap {
        val matrix = QRCodeWriter().encode(
            content, BarcodeFormat.QR_CODE, 768, 768,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4)
        )
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            pixels[y * w + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
