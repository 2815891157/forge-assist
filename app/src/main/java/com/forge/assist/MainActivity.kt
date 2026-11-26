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
import android.os.Handler
import android.os.Looper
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
    private lateinit var swTest: Switch

    private val prefName = CaptureService.PREF_NAME
    private val prefDebug = "debugMode"
    private val prefTest = "templateTest"
    private var notifRequested = false

    private val isDebugOn: Boolean
        get() = getSharedPreferences(prefName, MODE_PRIVATE).getBoolean(prefDebug, false)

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
        swTest = Switch(this).apply {
            text = "测试：改用模板匹配引擎（可单独开启）"
            textSize = 16f
            isChecked = getSharedPreferences(prefName, MODE_PRIVATE).getBoolean(prefTest, false)
        }
        val testHint = TextView(this).apply {
            text = "开启后不再使用当前判定引擎，改用按上传的判定条特写做模板匹配的一套独立测试引擎。与调试模式互不依赖。"
            textSize = 12f
            setPadding(0, 6, 0, 10)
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
        root.addView(swDebug, lp())
        root.addView(dbgHint)
        root.addView(swTest, lp())
        root.addView(testHint)
        root.addView(btnA11y, lp())
        root.addView(btnOverlay, lp())
        root.addView(btnStart, lp())
        setContentView(root)

        swDebug.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(prefName, MODE_PRIVATE).edit().putBoolean(prefDebug, checked).apply()
        }
        swTest.setOnCheckedChangeListener { _, checked ->
            getSharedPreferences(prefName, MODE_PRIVATE).edit().putBoolean(prefTest, checked).apply()
            CaptureService.templateTest = checked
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
        btnStart.setOnClickListener { startAssist() }
    }

    /** 通知权限必须在 Activity 真正可见之后申请；onCreate 里直接 requestPermissions
     *  在部分 ROM 上会被静默吞掉。整个生命周期只弹一次。 */
    override fun onStart() {
        super.onStart()
        if (!notifRequested) {
            notifRequested = true
            Handler(Looper.getMainLooper()).post {
                if (!isFinishing && !isDestroyed) requestNotificationPermission()
            }
        }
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
            "测试：${if (getSharedPreferences(prefName, MODE_PRIVATE).getBoolean(prefTest, false)) "开（模板匹配引擎）" else "关"}\n" +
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
