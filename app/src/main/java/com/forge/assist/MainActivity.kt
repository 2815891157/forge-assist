package com.forge.assist

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.accessibility.AccessibilityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var statusText: TextView
    private lateinit var swDebug: Switch
    private lateinit var swLegacy: Switch

    private val prefName = CaptureService.PREF_NAME
    private val prefDebug = "debugMode"
    private val prefLegacy = "legacyPointer"

    private val isDebugOn: Boolean
        get() = getSharedPreferences(prefName, MODE_PRIVATE).getBoolean(prefDebug, false)
    private val isLegacyOn: Boolean
        get() = isDebugOn && getSharedPreferences(prefName, MODE_PRIVATE).getBoolean(prefLegacy, false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(60, 120, 60, 60)
        }
        val title = TextView(this).apply {
            text = "锻造助手"
            textSize = 30f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 50)
        }
        statusText = TextView(this).apply {
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 40)
        }
        val ver = TextView(this).apply {
            text = "版本 2.1.2-debug"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20)
        }
        swDebug = Switch(this).apply {
            text = "调试模式：把喂给引擎的画面录成视频"
            textSize = 16f
            isChecked = isDebugOn
        }
        val dbgHint = TextView(this).apply {
            text = "开启后，从「开始运行」到「结束运行」，把每一帧原样喂给引擎的 ROI 图像录成 mp4，存到相册 Movies/ForgeAssist。"
            textSize = 12f
            setPadding(0, 6, 0, 10)
        }
        swLegacy = Switch(this).apply {
            text = "临时测试：老版本指针识别（仅调试模式生效）"
            textSize = 16f
            isChecked = isLegacyOn
            isEnabled = isDebugOn
        }
        val legacyHint = TextView(this).apply {
            text = "开启后，判定线完全使用 2.0 首版识别：金色小球列投影 → 最长连续段中心。不用金环/白锤、不预测选段、不加速度、不现代外推。判定条、弹窗守卫仍保持当前版。"
            textSize = 12f
            setPadding(0, 6, 0, 10)
        }
        val btnA11y = Button(this).apply { text = "1. 开启无障碍权限" }
        val btnOverlay = Button(this).apply { text = "2. 开启悬浮窗权限" }
        val btnNotif = Button(this).apply { text = "开启通知权限（可选）" }
        val btnStart = Button(this).apply { text = "启动" }
        fun lp() = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 24 }
        root.addView(title)
        root.addView(ver)
        root.addView(statusText)
        root.addView(swDebug, lp())
        root.addView(dbgHint)
        root.addView(swLegacy, lp())
        root.addView(legacyHint)
        root.addView(btnA11y, lp())
        root.addView(btnOverlay, lp())
        root.addView(btnNotif, lp())
        root.addView(btnStart, lp())
        setContentView(root)

        swDebug.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(prefName, MODE_PRIVATE).edit().putBoolean(prefDebug, checked).apply()
            swLegacy.isEnabled = checked
            if (!checked) { swLegacy.isChecked = false; CaptureService.legacyPointer = false }
        }
        swLegacy.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(prefName, MODE_PRIVATE).edit().putBoolean(prefLegacy, checked).apply()
            // 服务正在跑也能即时生效，无需重启。
            CaptureService.legacyPointer = checked && isDebugOn
        }
        btnA11y.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        btnOverlay.setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }
        btnNotif.setOnClickListener { requestNotificationPermission() }
        btnStart.setOnClickListener { startAssist() }

        requestNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val a11y = isAccessibilityEnabled()
        val ov = Settings.canDrawOverlays(this)
        statusText.text =
            "无障碍权限：${if (a11y) "已开启" else "未开启"}\n" +
            "悬浮窗权限：${if (ov) "已开启" else "未开启"}\n" +
            "调试模式：${if (isDebugOn) "开（录喂给引擎的画面）" else "关"}\n" +
            "临时测试：${if (isLegacyOn) "开（老版指针识别）" else "关"}\n" +
            "截图权限：点击悬浮球播放后授权"
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (TapService.instance != null) return true
        val expected = ComponentName(this, TapService::class.java).flattenToString()
        val shortForm = "${packageName}/${TapService::class.java.simpleName}"
        val enabled = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        } catch (e: Exception) { "" }
        val bySetting = enabled.split(':').any {
            it.equals(expected, ignoreCase = true) || it.equals(shortForm, ignoreCase = true) ||
                it.endsWith(".${TapService::class.java.simpleName}", ignoreCase = true)
        }
        if (bySetting) return true
        return try {
            val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.id.equals(expected, ignoreCase = true) || it.id.equals(shortForm, ignoreCase = true) }
        } catch (e: Exception) { false }
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && !granted(android.Manifest.permission.POST_NOTIFICATIONS)) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 3002)
        }
    }

    /** 调试模式需要把视频写进相册：低版本要写外部存储，33+ 申请媒体读取（保存本身走 MediaStore 不需额外权限）。 */
    private fun mediaPermsNeeded(): List<String> {
        if (!isDebugOn) return emptyList()
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            if (!granted(android.Manifest.permission.READ_MEDIA_VIDEO)) list.add(android.Manifest.permission.READ_MEDIA_VIDEO)
        } else if (Build.VERSION.SDK_INT < 29) {
            if (!granted(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) list.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list
    }

    private fun startAssist() {
        if (!isAccessibilityEnabled()) {
            Toast.makeText(this, "请先开启无障碍权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this) && CaptureService.instance == null) {
            Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 && !granted(android.Manifest.permission.POST_NOTIFICATIONS)) {
            need.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        need.addAll(mediaPermsNeeded())
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), 3001)
            return
        }
        startServiceAndExit()
    }

    private fun startServiceAndExit() {
        val i = Intent(this, CaptureService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
        else startService(i)
        Toast.makeText(this, "已启动，请点击悬浮球播放", Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3001) startServiceAndExit()
    }
}
