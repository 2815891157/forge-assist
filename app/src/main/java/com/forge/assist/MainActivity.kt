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
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var statusText: TextView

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
            text = "版本 1.4-panel1b"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20)
        }
        val btnA11y = Button(this).apply { text = "1. 开启无障碍权限" }
        val btnOverlay = Button(this).apply { text = "2. 开启悬浮窗权限" }
        val btnStart = Button(this).apply { text = "启动" }
        fun lp() = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 24 }
        root.addView(title)
        root.addView(ver)
        root.addView(statusText)
        root.addView(btnA11y, lp())
        root.addView(btnOverlay, lp())
        root.addView(btnStart, lp())
        setContentView(root)

        btnA11y.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        btnOverlay.setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }
        btnStart.setOnClickListener { startAssist() }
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

    private fun startAssist() {
        if (!isAccessibilityEnabled()) {
            Toast.makeText(this, "请先开启无障碍权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this) && CaptureService.instance == null) {
            Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 3001)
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
