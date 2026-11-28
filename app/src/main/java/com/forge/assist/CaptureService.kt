package com.forge.assist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 前台服务：控制栏 + 截图授权 + 识别循环 + 点击。
 * 创建逻辑按连点器简化：onCreate 直接建通知、前台化、加悬浮窗。
 */
class CaptureService : Service() {

    companion object {
        private const val TAG = "CaptureService"
        const val ACTION_ACTIVATE = "com.forge.assist.ACTIVATE"
        const val ACTION_PERMISSION_DENIED = "com.forge.assist.PERMISSION_DENIED"
        const val ACTION_STOP = "com.forge.assist.STOP"
        const val ACTION_TOGGLE = "com.forge.assist.TOGGLE"
        const val ACTION_TOGGLE_DRAW = "com.forge.assist.TOGGLE_DRAW"
        const val ACTION_SELF_CHECK = "com.forge.assist.SELF_CHECK"
        const val CHANNEL_ID = "forge_assist"
        const val NOTI_ID = 1001
        const val PREF_NAME = "forge_roi"

        @Volatile var instance: CaptureService? = null
        @Volatile var pendingProjection: MediaProjection? = null
        @Volatile var pendingRc: Int = -1
        @Volatile var pendingData: Intent? = null
        @Volatile var EXCLUDE_FROM_CAPTURE = true
        /** 测试开关：开启后只跑模板匹配，匹配成功就点，不走主引擎。 */
        @Volatile var templateTest = false
        /** 唯一坐标基准：物理屏像素。框选/裁图/绘制/点击全部换算到它，
         *  不再依赖任何 View 实测宽，也不假设各窗口宽度恰好相等。 */
        @Volatile var physW = 0
        @Volatile var physH = 0
        /** 全屏 overlay 窗口在物理屏上的原点偏移（刘海/挖孔安全区平移）。
         *  状态行会显示它，真机一眼可核对。 */
        @Volatile var originX = 0
        @Volatile var originY = 0
        @Volatile var originVw = 0
        @Volatile var originVh = 0
        @Volatile var cutoutX = 0
        @Volatile var cutoutY = 0

        /** 刘海屏：overlay 窗口默认会被系统避开 cutout，横屏表现为整体右移
         *  （华为「应用顶扩显示」关闭时尤其明显），竖屏表现为下移。
         *  API30+ 用 ALWAYS，28/29 用 SHORT_EDGES 主动声明延伸到耳朵区。 */
        fun applyCutoutMode(lp: WindowManager.LayoutParams) {
            if (Build.VERSION.SDK_INT >= 30) {
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        /** 求「本 View 左上角在物理屏上的坐标」。
         *  不单独信 getLocationOnScreen()（官方明确：刘海/letterbox 下窗口原点≠屏幕原点，
         *  且部分 ROM 的屏幕坐标系本身以安全区为原点）。组合三种信息：
         *   ① 屏幕系与窗口系之差 = 窗口被整体平移的量（两者作用于同一 View，可靠）；
         *   ② 窗口宽高与 physW/physH 之差 = 被裁到安全区的量；
         *   ③ DisplayCutout 的 safeInsetLeft/Top（横屏左 / 竖屏上，旋转时系统自动互换）。
         *  最终 offX/offY 同时写回诊断字段，状态行可见。 */
        fun resolveOrigin(v: View): IntArray {
            val pw = physW; val ph = physH
            val vw = v.width; val vh = v.height
            var ox = 0; var oy = 0
            var cx = 0; var cy = 0
            if (pw > 0 && ph > 0) {
                if (Build.VERSION.SDK_INT >= 28) {
                    try {
                        val dc = v.rootWindowInsets?.displayCutout
                        if (dc != null) { cx = dc.safeInsetLeft; cy = dc.safeInsetTop }
                    } catch (_: Throwable) {}
                }
                val ls = IntArray(2); val lw = IntArray(2)
                try { v.getLocationOnScreen(ls) } catch (_: Throwable) {}
                try { v.getLocationInWindow(lw) } catch (_: Throwable) {}
                val dx = ls[0] - lw[0]
                val dy = ls[1] - lw[1]
                when {
                    dx != 0 || dy != 0 -> { ox = dx; oy = dy }
                    vw > 0 && vh > 0 && (vw < pw - 1 || vh < ph - 1) -> {
                        ox = cx; oy = cy
                        if (ox == 0 && oy == 0) {
                            // 低版本厂商私有刘海：用尺寸差兜底（只可能是左/上）
                            ox = Math.max(0, pw - vw); oy = Math.max(0, ph - vh)
                        }
                    }
                }
            }
            originX = ox; originY = oy; originVw = vw; originVh = vh
            cutoutX = cx; cutoutY = cy
            return intArrayOf(ox, oy)
        }

        /** 每个叠加窗口都必须在 addView 之前单独排除捕获：MediaProjection 拿到的是
         *  SurfaceFlinger 合成后的帧，没有图层元数据，事后按颜色擦除只是补救、不是隔离。
         *  FLAG_SECURE 会让整屏变黑，不能用。反射失败不再静默吞掉：状态行和日志都能看到，
         *  避免「以为排除了、其实控制栏还在喂给引擎」。 */
        @Volatile var excludeOk = false
        @Volatile var excludeFail = 0
        fun excludeFromCapture(lp: WindowManager.LayoutParams) {
            if (!EXCLUDE_FROM_CAPTURE) return
            if (Build.VERSION.SDK_INT < 30) return
            try {
                val m = WindowManager.LayoutParams::class.java.getMethod(
                    "setExcludeFromCapture", Boolean::class.javaPrimitiveType)
                m.invoke(lp, true)
                excludeOk = true
            } catch (t: Throwable) {
                excludeFail++
                Log.w(TAG, "excludeFromCapture failed", t)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("forge-capture")
    private lateinit var captureHandler: Handler

    private var wm: WindowManager? = null
    private var panel: ControlPanel? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var serviceDraw: RoiDrawOverlay? = null
    private var serviceDrawParams: WindowManager.LayoutParams? = null
    private var editorView: BoxEditorView? = null
    private var editorParams: WindowManager.LayoutParams? = null

    @Volatile var running = false
        private set
    private val inFlight = AtomicBoolean(false)
    private var rgbaBuf: IntArray? = null
    private var frameW = 0
    private var frameH = 0

    // 框选引擎：只吃用户框内像素。roi/cross 全部归一化，十字中心即点击点。
    private var barNominal = 0.52f
    private var engine = RoiEngine(barNominal)
    private val templateEngine = TemplateEngine()
    private var roi = floatArrayOf(0.30f, 0.32f, 0.70f, 0.62f)
    private var cross = floatArrayOf(0.50f, 0.86f)
    @Volatile private var boxEditing = false
    /** 「框开/框关」控制的绘制层显隐。运行时可关掉，用来验证绘制层是否被抓回裁图。 */
    @Volatile private var drawVisible = true

    private var debugMode = false
    private var debugRec: DebugRecorder? = null
    private var runStartMs = 0L

    private var projection: MediaProjection? = null
    private var mpCallback: MediaProjection.Callback? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var screenW = 0
    private var screenH = 0
    private var densityDpi = 1

    private var fgStarted = false
    private var fgType = 0
    private var permissionPending = false
    private var permissionTimeout: Runnable? = null
    private var statusText = "未开始"
    private var lastFrameStatusAt = 0L
    private var lastFrameStatus = ""
    private var unlockSince = 0L
    private var unlockAlarmSent = false
    private var blackAlarmSent = false
    private var sampledTotal = 0L
    private var sampledNonBlack = 0L
    private var configReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        captureThread.start()
        captureHandler = Handler(captureThread.looper)
        instance = this
        loadRoiPrefs()
        createChannel()
        ensureControlForeground()
        addPanel()
        registerConfigReceiver()
        updateNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureControlForeground()
        when (intent?.action) {
            ACTION_TOGGLE -> toggleEngine()
            ACTION_STOP -> shutdownAll("已停止")
            ACTION_TOGGLE_DRAW -> toggleDrawVisible()
            ACTION_SELF_CHECK -> selfCheck()
            ACTION_PERMISSION_DENIED -> onCaptureDenied()
            ACTION_ACTIVATE -> {
                addPanel()
                val p = pendingProjection
                val rc = pendingRc
                val data = pendingData
                if (p != null) {
                    pendingProjection = null; pendingRc = -1; pendingData = null
                    activateProjection(p)
                } else if (rc != -1 && data != null) {
                    pendingRc = -1; pendingData = null
                    onCaptureConsent(rc, data)
                }
            }
            else -> { addPanel(); updatePanel() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        running = false
        inFlight.set(false)
        clearPending()
        unregisterConfigReceiver()
        mainHandler.removeCallbacksAndMessages(null)
        removeDrawOverlayNow()
        removePanel()
        captureHandler.post { releaseCapture() }
        releaseProjection()
        try { captureThread.quitSafely() } catch (_: Throwable) {}
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        fgStarted = false; fgType = 0
        super.onDestroy()
    }

    // ================= 前台服务 =================

    private fun ensureControlForeground() {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ensureForeground(type)
    }

    private fun ensureProjectionForeground() {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ensureForeground(type)
    }

    private fun ensureForeground(type: Int) {
        if (fgStarted && fgType == type) return
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTI_ID, buildNotification(), type)
            else startForeground(NOTI_ID, buildNotification())
            fgStarted = true; fgType = type
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed type=$type", t)
            try { startForeground(NOTI_ID, buildNotification()); fgStarted = true; fgType = 0 } catch (_: Throwable) {}
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "锻造助手", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val toggle = PendingIntent.getService(this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_TOGGLE), pi)
        val stop = PendingIntent.getService(this, 2, Intent(this, CaptureService::class.java).setAction(ACTION_STOP), pi)
        val content = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), pi)
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("锻造助手")
            .setContentText(statusText)
            .setContentIntent(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, if (running) "暂停" else "开始", toggle)
            .addAction(0, "停止", stop)
        if (permissionPending) {
            val auth = PendingIntent.getActivity(this, 4, Intent(this, PermissionBridgeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), pi)
            b.addAction(0, "去授权", auth)
        }
        return b.build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTI_ID, buildNotification())
        } catch (_: Throwable) {}
    }

    // ================= 控制栏 =================

    /** 全屏 overlay 一律显式钉死为「物理屏尺寸 + 原点 (0,0)」。
     *  MATCH_PARENT 会被 ROM 按安全区解释（刘海横屏右移），正是偏移来源。 */
    private fun fullW() = screenW.takeIf { it > 0 } ?: physW.takeIf { it > 0 }
        ?: WindowManager.LayoutParams.MATCH_PARENT
    private fun fullH() = screenH.takeIf { it > 0 } ?: physH.takeIf { it > 0 }
        ?: WindowManager.LayoutParams.MATCH_PARENT

    private fun applyFullScreenGeometry(lp: WindowManager.LayoutParams) {
        lp.width = fullW(); lp.height = fullH()
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 0; lp.y = 0
        applyCutoutMode(lp)
    }

    private fun addPanel() {
        if (panel != null) return
        try {
            val w = wm ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also { wm = it }
            refreshMetrics()
            val p = ControlPanel(this,
                onToggle = { toggleEngine() },
                onClose = { shutdownAll("已关闭") },
                onBoxToggle = { toggleBox() },
                onDrawToggle = { toggleDrawVisible() },
                onCalibrate = { calibrateBar() })
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = dp(12)
            lp.y = dp(100)
            // 控制栏不是全屏窗口，但同样要声明 cutout 模式，否则横屏被系统右移后
            // parkPanelOutsideRoi 的物理坐标计算也会跟着错。
            applyCutoutMode(lp)
            // 控制栏此前是唯一没排除捕获的常驻悬浮窗：白字/深灰底/圆形按钮混进 ROI
            // 顶部后被 isHammer 当成「白锤」亮源，和真小球抢列投影，表现就是判定线
            // 在左右两端来回闪、只有走到中间才偶尔跟上。
            excludeFromCapture(lp)
            w.addView(p, lp)
            panel = p; panelParams = lp
            updatePanel()
        } catch (t: Throwable) {
            Log.e(TAG, "addPanel failed", t)
            setStatus("控制栏创建失败：" + (t.message ?: ""), true)
            toast("控制栏创建失败：" + (t.message ?: ""))
        }
    }

    private fun removePanel() {
        val v = panel ?: return
        panel = null; panelParams = null
        try { wm?.removeViewImmediate(v) } catch (_: Throwable) {}
    }

    /** 第二道保险：部分 ROM 会忽略 setExcludeFromCapture。与其事后按颜色擦，
     *  不如让常驻控制栏根本不落在用户框选的 ROI 里。只在相交时才挪，
     *  用户自己拖到安全位置时完全无感。 */
    private fun parkPanelOutsideRoi() {
        val v = panel ?: return
        val lp = panelParams ?: return
        val pw = physW.takeIf { it > 0 } ?: return
        val ph = physH.takeIf { it > 0 } ?: return
        val vw = (v.width.takeIf { it > 0 } ?: dp(200)).toFloat()
        val vh = (v.height.takeIf { it > 0 } ?: dp(56)).toFloat()
        val rx0 = roi[0] * pw; val ry0 = roi[1] * ph
        val rx1 = roi[2] * pw; val ry1 = roi[3] * ph
        val cx = lp.x.toFloat(); val cy = lp.y.toFloat()
        val hit = cx < rx1 && cx + vw > rx0 && cy < ry1 && cy + vh > ry0
        if (!hit) return
        val rightX = (pw - vw - dp(8)).coerceAtLeast(0f).toInt()
        val bottomY = (ph - vh - dp(8)).coerceAtLeast(0f).toInt()
        val topRightHit = rx1 > rightX && ry0 < vh + dp(8)
        lp.x = rightX
        lp.y = if (topRightHit) bottomY else 0
        try { wm?.updateViewLayout(v, lp) } catch (t: Throwable) { Log.w(TAG, "parkPanelOutsideRoi failed", t) }
    }

    /** 编辑层是全屏窗口，会盖住控制栏；把控制栏重新加一遍即可回到最上层。 */
    private fun bringPanelToFront() {
        val v = panel ?: return
        val lp = panelParams ?: return
        try {
            wm?.removeViewImmediate(v)
            wm?.addView(v, lp)
        } catch (t: Throwable) {
            Log.w(TAG, "bringPanelToFront failed", t)
        }
    }

    private fun updatePanel() {
        panel?.setRunning(running)
        panel?.setStatus(statusText)
        panel?.setDrawEnabled(drawVisible)
    }

    private fun setStatus(msg: String, error: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mainHandler.post { setStatus(msg, error) }; return }
        statusText = msg
        panel?.setStatus(msg, error)
        updateNotification()
    }

    // ================= 启停 =================

    private fun toggleEngine() {
        if (running) pauseEngine() else startEngine()
    }

    private fun startEngine() {
        if (running) return
        if (TapService.instance == null) {
            setStatus("无障碍未连接，无法自动点击", true)
            toast("请先开启无障碍服务")
            openAccessibilitySettings()
            return
        }
        val p = projection
        if (p == null) { requestCapturePermission(); return }
        ensureProjectionForeground()
        running = true
        runStartMs = SystemClock.elapsedRealtime()
        debugMode = getSharedPreferences(PREF_NAME, MODE_PRIVATE).getBoolean("debugMode", false)
        templateTest = getSharedPreferences(PREF_NAME, MODE_PRIVATE).getBoolean("templateTest", false)
        if (templateTest) toast("测试：改用模板匹配引擎")
        if (debugMode) {
            // 调试模式只管从开始录到结束：开时不弹任何提示，也不因编码帧有无而干预。
            stopRecorder()
            debugRec = DebugRecorder(this) { msg -> mainHandler.post { toast(msg) } }.also { it.start() }
        }
        updatePanel()
        setStatus(if (debugMode) "启动中…（调试录制）" else "启动中…")
        // 引擎吃到的帧里不能有任何我们自己画的东西；排除捕获被 ROM 忽略时靠位置避让兜底。
        parkPanelOutsideRoi()
        captureHandler.post { doStartCapture(p) }
    }

    private fun pauseEngine() {
        if (!running) return
        running = false
        inFlight.set(false)
        captureHandler.post { releaseCapture() }
        removeDrawOverlayNow()
        stopRecorder()
        setStatus("已暂停（点开始继续）")
        updatePanel()
    }

    private fun stopRecorder() {
        val r = debugRec
        debugRec = null
        try { r?.stop() } catch (t: Throwable) { Log.w(TAG, "stopRecorder failed", t) }
    }

    private fun shutdownAll(reason: String) {
        running = false
        inFlight.set(false)
        stopRecorder()
        clearPending()
        captureHandler.post { releaseCapture() }
        mainHandler.post {
            removeBoxEditor()
            removeDrawOverlayNow()
            releaseProjection()
            removePanel()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
            fgStarted = false; fgType = 0
            if (instance === this) instance = null
            toast(reason)
            stopSelf()
        }
    }

    fun onTapServiceGone() {
        if (!running) return
        pauseEngine()
        setStatus("无障碍服务已断开", true)
    }

    // ================= 截图授权 =================

    private fun requestCapturePermission() {
        if (permissionPending) { launchBridge(); return }
        permissionPending = true
        setStatus("等待录屏授权…")
        updateNotification()
        val timeout = Runnable {
            if (permissionPending) { clearPending(); setStatus("录屏授权超时，请重试", true) }
        }
        permissionTimeout = timeout
        mainHandler.postDelayed(timeout, 30_000)
        launchBridge()
    }

    private fun launchBridge() {
        try {
            startActivity(Intent(this, PermissionBridgeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        } catch (t: Throwable) {
            clearPending()
            setStatus("无法打开授权页：" + (t.message ?: ""), true)
            toast("请从通知栏点“去授权”")
        }
    }

    fun onCaptureConsent(resultCode: Int, data: Intent) {
        mainHandler.post {
            clearPending()
            ensureProjectionForeground()
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = try { mpm.getMediaProjection(resultCode, data) } catch (t: Throwable) { Log.e(TAG, "getMediaProjection", t); null }
            if (p == null) {
                ensureControlForeground()
                setStatus("截图授权失败，请重试", true)
                toast("截图授权失败：请再点一次开始")
                return@post
            }
            activateProjection(p)
        }
    }

    fun onCaptureDenied() {
        clearPending()
        ensureControlForeground()
        setStatus("未授权截图")
        toast("未授权截图")
    }

    fun activateProjection(p: MediaProjection) {
        if (running) { try { p.stop() } catch (_: Throwable) {} ; return }
        releaseProjection()
        projection = p
        registerProjectionCallback(p)
        ensureProjectionForeground()
        addPanel()
        startEngine()
    }

    private fun registerProjectionCallback(p: MediaProjection) {
        if (mpCallback != null) return
        val cb = object : MediaProjection.Callback() {
            override fun onStop() { mainHandler.post { onProjectionStopped(p) } }
        }
        p.registerCallback(cb, mainHandler)
        mpCallback = cb
    }

    private fun onProjectionStopped(p: MediaProjection) {
        if (projection !== p) return
        running = false
        inFlight.set(false)
        captureHandler.post { releaseCapture() }
        removeDrawOverlayNow()
        // 系统收回截图权限也算「结束」：把已经录到的帧正常收尾保存，别留 pending 空文件。
        stopRecorder()
        releaseProjection()
        ensureControlForeground()
        setStatus("截图权限被系统收回，请重新开始", true)
        toast("截图被系统停止，请重新点开始")
        updatePanel()
    }

    private fun releaseProjection() {
        val p = projection ?: return
        projection = null
        try { mpCallback?.let { p.unregisterCallback(it) } } catch (_: Throwable) {}
        mpCallback = null
        try { p.stop() } catch (_: Throwable) {}
    }

    private fun clearPending() {
        permissionPending = false
        permissionTimeout?.let { mainHandler.removeCallbacks(it) }
        permissionTimeout = null
    }

    // ================= 截图与识别 =================

    private fun doStartCapture(p: MediaProjection) {
        try {
            if (!running || projection !== p) return
            refreshMetrics()
            // 全分辨率：金环/白锤/竖线只有几像素宽，半分辨率插值会把颜色响应抹平，
            // 引擎 detectPointer 直接失效。density 与 buffer 尺寸配套（都是物理屏），
            // VirtualDisplay 内应用看到的 dp 尺寸才和真实屏幕一致，不会重新布局。
            val cw = screenW.let { it - (it % 2) }.coerceAtLeast(2)
            val ch = screenH.let { it - (it % 2) }.coerceAtLeast(2)
            releaseCapture()
            // 缓冲加大：调试录制/主线程忙时不至于把中间帧全丢掉。
            val reader = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 6)
            reader.setOnImageAvailableListener({ r -> processImage(r) }, captureHandler)
            imageReader = reader
            virtualDisplay = p.createVirtualDisplay("forge-capture", cw, ch, densityDpi.coerceAtLeast(1), 16, reader.surface, null, captureHandler)
            mainHandler.post {
                if (running) {
                    applyDrawVisibility()
                    setStatus("识别中…")
                    updatePanel()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "start capture failed", t)
            running = false
            releaseCapture()
            mainHandler.post { removeDrawOverlayNow(); setStatus("启动失败：" + (t.message ?: ""), true); updatePanel() }
        }
    }

    private fun releaseCapture() {
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
    }

    private class Crop(val data: IntArray, val w: Int, val h: Int)

    /** 绘制层若未被 setExcludeFromCapture 排除，纯色调试线就会混进裁图，
     *  引擎与调试录像同时吃到。这里用最近的非调试像素把纯色线填平（垂直+水平各正反两遍）。
     *  不能用 FLAG_SECURE：那会让整块屏幕无法被 MediaProjection 录制。 */
    private fun isDebugColor(r: Int, g: Int, b: Int): Boolean =
        (r > 230 && g < 60 && b < 60) || (g > 230 && r < 60 && b < 60) ||
        (r > 225 && g > 225 && b < 60) || (r > 200 && b > 200 && g < 80) ||
        (g > 225 && b > 225 && r < 60)

    private fun scrubDebugColors(d: IntArray, w: Int, h: Int) {
        fun bad(v: Int): Boolean {
            val r = (v ushr 16) and 255; val g = (v ushr 8) and 255; val b = v and 255
            return isDebugColor(r, g, b)
        }
        // 逐像素短路（步长 3 会漏掉 2dp 细线），没有绘制线就整帧跳过。
        var any = false
        for (v in d) { if (bad(v)) { any = true; break } }
        if (!any) return

        // 水平优先：判定线/色块边都是贯穿全高的竖线，垂直填充会因为上下都没有
        // 干净像素而把整列填成黑，反而制造一条假暗带。先按行用左右邻像素填平。
        // 每行/列的填充初值取该行/列第一个干净像素，不再用黑色兜底。
        for (y in 0 until h) {
            val base = y * w
            var seed = 0xFF000000.toInt()
            for (x in 0 until w) if (!bad(d[base + x])) { seed = d[base + x]; break }
            var last = seed
            for (x in 0 until w) { val i = base + x; if (bad(d[i])) d[i] = last else last = d[i] }
            last = seed
            for (x in w - 1 downTo 0) { val i = base + x; if (bad(d[i])) d[i] = last else last = d[i] }
        }
        // 再补垂直：横贯的轮廓上下边、胶囊描边等残留。
        for (x in 0 until w) {
            var seed = 0xFF000000.toInt()
            for (y in 0 until h) if (!bad(d[y * w + x])) { seed = d[y * w + x]; break }
            var last = seed
            for (y in 0 until h) { val i = y * w + x; if (bad(d[i])) d[i] = last else last = d[i] }
            last = seed
            for (y in h - 1 downTo 0) { val i = y * w + x; if (bad(d[i])) d[i] = last else last = d[i] }
        }
    }

    @Volatile private var lastCropRect: IntArray? = null
    @Volatile private var latestResult: RoiEngine.Result? = null
    private val drawRunnable = Runnable {
        val r = latestResult ?: return@Runnable
        if (running) { showResult(r); maybeUpdateFrameStatus(r) }
    }

    /** 运行中切「测试」：清掉模板上升沿状态，保证切过去后第一次匹配就能点。 */
    fun onTemplateSwitch(on: Boolean) {
        templateTest = on
        templateEngine.reset()
        mainHandler.post { refreshDraw() }
    }

    /** 开关切换时让绘制层重画一次（测试模式的说明文字/主模式的色块要跟着换）。 */
    fun refreshDraw() {
        mainHandler.post {
            serviceDraw?.invalidate()
            TapService.instance?.invalidateDraw()
        }
    }

    /** 只把用户框内的像素交给引擎。roi 是相对物理屏归一化的，
     *  buffer 是物理屏的等比缩放，因此 roi*bufferW 就是正确的 buffer 像素坐标。
     *  框选层、绘制层、点击一律用 physW/physH，全链路只有一个基准。 */
    private fun cropRoi(px: IntArray, w: Int, h: Int): Crop? {
        if (w < 8 || h < 8) return null
        val x0 = (roi[0] * w).toInt().coerceIn(0, w - 2)
        val y0 = (roi[1] * h).toInt().coerceIn(0, h - 2)
        val x1 = (roi[2] * w).toInt().coerceIn(x0 + 2, w)
        val y1 = (roi[3] * h).toInt().coerceIn(y0 + 2, h)
        lastCropRect = intArrayOf(x0, y0, x1, y1, w, h)
        val bw = x1 - x0; val bh = y1 - y0
        val data = IntArray(bw * bh)
        for (y in 0 until bh) System.arraycopy(px, (y0 + y) * w + x0, data, y * bw, bw)
        return Crop(data, bw, bh)
    }

    private fun processImage(reader: ImageReader) {
        if (!running) return
        val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        try {
            if (!running) return
            val w = img.width; val h = img.height
            frameW = w; frameH = h
            val px = extractRgba(img, w, h) ?: return
            if (boxEditing) return
            val c = cropRoi(px, w, h) ?: return
            // 抹掉混进裁图的纯色调试线：引擎和调试录像都吃这一份干净数据
            scrubDebugColors(c.data, c.w, c.h)
            val now = SystemClock.elapsedRealtime()
            // 调试录制：与喂给引擎的是同一份（已去绘制线）数据，原样入队
            if (debugMode && c.data.isNotEmpty()) {
                debugRec?.enqueue(c.data, c.w, c.h, (now - runStartMs) * 1000L)
            }
            if (templateTest) {
                // 测试模式只做一件事：模板匹配成功（上升沿）就发一次点击。
                // 不调主引擎、不算判定线、不调 shouldTap。
                if (templateEngine.match(c.data, c.w, c.h)) requestTapAtCross()
                // 不构造 Result、不进主绘制链路：绘制层自己读 templateTest 画一行说明。
                return
            }
            val r = engine.feed(c.data, c.w, c.h, now)
            // 只画最新一帧：普通 post 会在主线程忙时堆积多个旧 Runnable。
            // 不做任何位置推算，只保证队列里最多一个、且它读的是最新结果。
            latestResult = r
            mainHandler.removeCallbacks(drawRunnable)
            mainHandler.post(drawRunnable)
            // 引擎只建议「点不点」，落点永远在用户放的十字中心
            if (running && RoiEngine.shouldTap(r, 0L)) requestTapAtCross()
        } catch (t: Throwable) {
            Log.w(TAG, "processImage failed", t)
        } finally {
            try { img.close() } catch (_: Throwable) {}
        }
    }

    private fun maybeUpdateFrameStatus(r: RoiEngine.Result) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameStatusAt < 800L) return
        lastFrameStatusAt = now
        val base = when {
            r.hold -> "用户选卡中 · 引擎待机"
            !r.ok -> "识别中 · 未量到判定条"
            else -> "识别中 · 填充 ${String.format("%.2f", r.barFill)}"
        }
        val cr = lastCropRect
        val excl = when {
            excludeFail > 0 -> " [排除捕获失败×$excludeFail→已避让]"
            excludeOk -> " [已排除捕获]"
            else -> " [未排除捕获→已避让]"
        }
        val tag = (if (templateTest)
            " [模板测试 相似 " + String.format("%.2f", templateEngine.lastBest) + "]" else "") + excl
        // 刘海/挖孔诊断：屏=物理屏、窗=全屏 overlay 实测尺寸、原点=窗口在物理屏上的偏移。
        // 横屏若出现「原点 90/0」或「窗 2310x1080 屏 2400x1080」，就是安全区平移被识别到。
        val geom = " 屏${physW}x${physH} 窗${originVw}x${originVh} 原点${originX}/${originY} 刘海${cutoutX}/${cutoutY}"
        val msg = if (debugMode && cr != null)
            "$base$tag$geom 裁[${cr[0]},${cr[1]}~${cr[2]},${cr[3]}]/${cr[4]}x${cr[5]}"
        else base + tag + geom
        if (msg != lastFrameStatus) { lastFrameStatus = msg; statusText = msg; panel?.setStatus(msg) }
    }

    /** 点击点 = 用户十字标的中心（屏幕像素），与引擎输出坐标无关。 */
    private fun requestTapAtCross() {
        if (!running) return
        if (!inFlight.compareAndSet(false, true)) return
        val x = cross[0] * physW
        val y = cross[1] * physH
        val expiry = Runnable { inFlight.set(false) }
        mainHandler.postDelayed(expiry, 160)
        mainHandler.post {
            val svc = TapService.instance
            if (svc == null || !running) { mainHandler.removeCallbacks(expiry); inFlight.set(false); return@post }
            svc.tap(x, y) { mainHandler.removeCallbacks(expiry); inFlight.set(false) }
        }
    }

    // ---------------- 框位 / 标定 的持久化 ----------------

    private fun loadRoiPrefs() {
        try {
            val p = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
            parseFloats(p.getString("roi", ""), 4)?.let { roi = it }
            parseFloats(p.getString("cross", ""), 2)?.let { cross = it }
            barNominal = p.getFloat("barNominal", barNominal)
            engine = RoiEngine(barNominal)
        } catch (_: Throwable) {
        }
    }

    private fun saveRoiPrefs() {
        try {
            getSharedPreferences(PREF_NAME, MODE_PRIVATE).edit()
                .putString("roi", roi.joinToString(","))
                .putString("cross", cross.joinToString(","))
                .putFloat("barNominal", barNominal)
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun parseFloats(s: String?, n: Int): FloatArray? {
        if (s.isNullOrBlank()) return null
        val a = s.split(',').mapNotNull { it.toFloatOrNull() }
        return if (a.size == n) FloatArray(n) { a[it] } else null
    }

    /** 「标」按钮：当前框内应是满宽青色时间条，量一次 barNominal 并持久化。 */
    private fun calibrateBar() {
        // 原来在主线程读 capture 线程正在写的 rgbaBuf（数据竞争）。整段挪到取帧线程。
        captureHandler.post {
            val px = rgbaBuf
            val w = frameW
            val h = frameH
            if (px == null || w < 8 || h < 8) { toast("还没有画面，先开始识别"); return@post }
            val c = cropRoi(px, w, h) ?: return@post
            val v = RoiEngine.measureBarNominal(c.data, c.w, c.h)
            if (v <= 0f) { toast("框内没量到青条，调整框后再标"); return@post }
            barNominal = v
            engine = RoiEngine(barNominal)
            saveRoiPrefs()
            toast("标定完成 barNominal=${String.format("%.3f", v)}")
        }
    }

    private fun extractRgba(img: Image, w: Int, h: Int): IntArray? {
        if (w <= 0 || h <= 0) return null
        val need = w * h
        val out = rgbaBuf?.takeIf { it.size == need } ?: IntArray(need).also { rgbaBuf = it }
        return try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pxStride = plane.pixelStride
            val limit = buf.limit()
            val alpha = 0xFF shl 24
            var sampled = 0L; var nonBlack = 0L
            // ImageReader 用 PixelFormat.RGBA_8888：plane 内存字节序固定是 R,G,B,A。
            // 旧版在 pxStride==4 时按 32 位整数读成 0xAARRGGBB，但真机 ByteBuffer
            // 是 native(小端)序，实际得到 0xAABBGGRR，ushr24 取到的是 A(0xFF)
            // → R 恒 255、整帧爆红；cropRoi 再把这份数据原样喂给引擎和调试录制。
            // 现在整行批量读成字节数组逐点取，不依赖任何 byte order 假设，
            // 且每行只有一次 bulk get，比逐像素三次 absolute get 更快。
            val rowBytes = w * pxStride
            val rowBuf = ByteArray(rowBytes)
            // 引擎只吃 ROI，没必要把整帧逐像素拆包。只解 ROI 覆盖的行，
            // 其余行不会被 cropRoi 读取。全分辨率下这一步省掉约 70% 逐像素工作量。
            val ry0 = (roi[1] * h).toInt().coerceIn(0, h - 1)
            val ry1 = (roi[3] * h).toInt().coerceIn(ry0 + 1, h)
            outer@ for (y in ry0 until ry1) {
                val rowStart = y * rowStride
                if (rowStart + rowBytes > limit) break@outer
                buf.position(rowStart)
                buf.get(rowBuf, 0, rowBytes)
                var o = 0
                for (x in 0 until w) {
                    val rr = rowBuf[o].toInt() and 0xFF
                    val gg = rowBuf[o + 1].toInt() and 0xFF
                    val bb = rowBuf[o + 2].toInt() and 0xFF
                    val idx = y * w + x
                    if ((idx and 63) == 0) { sampled++; if ((rr or gg or bb) != 0) nonBlack++ }
                    out[idx] = alpha or (rr shl 16) or (gg shl 8) or bb
                    o += pxStride
                }
            }
            sampledTotal += sampled; sampledNonBlack += nonBlack
            if (sampledTotal > 1200) {
                val pct = if (sampledTotal == 0L) 100 else sampledNonBlack * 100 / sampledTotal
                sampledTotal = 0; sampledNonBlack = 0
                if (pct <= 1 && !blackAlarmSent) { blackAlarmSent = true; mainHandler.post { setStatus("画面几乎全黑：可能禁止录屏", true) } }
            }
            out
        } catch (t: Throwable) { Log.w(TAG, "extractRgba failed", t); null }
    }

    // ================= 框位编辑 + 绘制层 =================

    /** 「框」按钮：切换「用户拖框模式」与「识别运行模式」。不碰 running/悬浮球暂停。 */
    private fun toggleBox() {
        boxEditing = !boxEditing
        if (boxEditing) {
            removeDrawOverlayNow()
            addBoxEditor()
            bringPanelToFront()
            setStatus("标记/框选：拖框盖住判定条+小球+青条，拖十字到锤按钮，再点「完成」或再点「标」")
        } else {
            removeBoxEditor()
            saveRoiPrefs()
            engine.reset()
            templateEngine.reset()
            applyDrawVisibility()
            setStatus("框位已保存，识别恢复")
        }
        updatePanel()
    }

    private fun addBoxEditor() {
        if (editorView != null) return
        try {
            val w = wm ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also { wm = it }
            val v = BoxEditorView(this,
                onRoiChanged = { r -> roi = r; saveRoiPrefs() },
                onCrossChanged = { c -> cross = c; saveRoiPrefs() },
                onRequestFinish = { if (boxEditing) toggleBox() },
            ).apply { roi = this@CaptureService.roi.copyOf(); cross = this@CaptureService.cross.copyOf() }
            val lp = WindowManager.LayoutParams(
                fullW(), fullH(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            applyFullScreenGeometry(lp)
            excludeFromCapture(lp)
            w.addView(v, lp)
            editorView = v; editorParams = lp
        } catch (t: Throwable) {
            Log.w(TAG, "addBoxEditor failed", t)
            toast("框位编辑层创建失败：" + (t.message ?: ""))
        }
    }

    private fun removeBoxEditor() {
        val v = editorView ?: return
        editorView = null; editorParams = null
        try { wm?.removeViewImmediate(v) } catch (_: Throwable) {}
    }

    /** 「框开/框关」：只切绘制层，引擎/点击/取帧照常跑。
     *  按钮文字与状态提示严格同义：框开↔绘制已开启，框关↔绘制已关闭。 */
    private fun toggleDrawVisible() {
        drawVisible = !drawVisible
        if (drawVisible) applyDrawVisibility() else removeDrawOverlayNow()
        setStatus(if (drawVisible) "绘制已开启" else "绘制已关闭 · 引擎继续运行")
        updatePanel()
    }

    private fun applyDrawVisibility() {
        if (!running || boxEditing || !drawVisible) { removeDrawOverlayNow(); return }
        // 以前 tap 存在时只 showDraw、不移除已挂的 serviceDraw，
        // 两个不同窗口的绘制层同时存在 → 两条青线各自等自己的 VSync → 看着像"追不上"。
        removeServiceDrawOnly()
        val tap = TapService.instance
        if (tap != null) tap.showDraw(roi) else addServiceDrawOverlay()
    }

    private fun removeServiceDrawOnly() {
        serviceDraw?.let { try { wm?.removeViewImmediate(it) } catch (_: Throwable) {} }
        serviceDraw = null; serviceDrawParams = null
    }

    private fun showResult(r: RoiEngine.Result) {
        // 只更新真正在显示的那一份，绝不两条路径都喂。
        if (serviceDraw != null) {
            serviceDraw?.let {
                it.result = r
                it.roi = roi.copyOf()
                it.invalidate()
            }
        } else {
            TapService.instance?.updateDraw(r, roi)
        }
    }

    private fun addServiceDrawOverlay() {
        if (serviceDraw != null) return
        try {
            val w = wm ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also { wm = it }
            val v = RoiDrawOverlay(this).apply {
                roi = this@CaptureService.roi.copyOf()
            }
            val lp = WindowManager.LayoutParams(
                fullW(), fullH(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            applyFullScreenGeometry(lp)
            // 绝对不能设窗口 alpha：0.79 会把所有"纯色调试线"混成非纯色，
            // 引擎 isOverlay / scrubDebugColors 全部扣不掉，自己画的线被抓回裁图喂引擎。
            // View 背景是透明的，不画背景的地方本来就不遮挡画面，alpha 保持 1 是安全的。
            excludeFromCapture(lp)
            w.addView(v, lp)
            serviceDraw = v; serviceDrawParams = lp
        } catch (t: Throwable) { Log.w(TAG, "addServiceDrawOverlay failed", t) }
    }

    private fun removeDrawOverlayNow() {
        TapService.instance?.hideDraw()
        serviceDraw?.let { try { wm?.removeViewImmediate(it) } catch (_: Throwable) {} }
        serviceDraw = null; serviceDrawParams = null
    }

    // ================= 自检/辅助 =================

    private fun selfCheck() {
        addPanel()
        val ov = PermCheck.overlayStatus(this)
        val a11y = PermCheck.a11yOk(this)
        val msg = "控制栏:${if (panel != null) "已显示" else "失败"} 无障碍:${if (a11y) "已连接" else "未连接"} $ov.detail"
        setStatus(msg)
        toast(msg)
    }

    private fun registerConfigReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { onConfigChanged() }
        }
        try {
            val f = IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(receiver, f)
            configReceiver = receiver
        } catch (_: Throwable) {}
    }

    private fun unregisterConfigReceiver() {
        val r = configReceiver ?: return
        configReceiver = null
        try { unregisterReceiver(r) } catch (_: Throwable) {}
    }

    private fun onConfigChanged() {
        mainHandler.post {
            refreshMetrics()
            // 横竖屏切换后 cutout 的 safeInsetLeft/Top 会互换、物理宽高也会变，
            // 已挂载的 overlay 必须重新钉到新的物理尺寸，否则又用上一朝向的窗口 → 左偏。
            refreshOverlayGeometry()
            val p = projection
            if (running && p != null) captureHandler.post { releaseCapture(); if (running) doStartCapture(p) }
            parkPanelOutsideRoi()
        }
    }

    private fun refreshOverlayGeometry() {
        val w = wm ?: return
        val pairs = arrayOf<Pair<WindowManager.LayoutParams?, View?>>(
            editorParams to editorView, serviceDrawParams to serviceDraw)
        for ((lp, v) in pairs) {
            if (lp == null || v == null) continue
            try {
                applyFullScreenGeometry(lp)
                w.updateViewLayout(v, lp)
                v.invalidate()
            } catch (t: Throwable) { Log.w(TAG, "refresh overlay geometry failed", t) }
        }
        TapService.instance?.refreshDrawGeometry(fullW(), fullH())
    }

    @Suppress("DEPRECATION")
    private fun refreshMetrics() {
        val windowManager = wm ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also { wm = it }
        val m = DisplayMetrics()
        try { windowManager.defaultDisplay.getRealMetrics(m) } catch (_: Throwable) { windowManager.defaultDisplay.getMetrics(m) }
        var pw = m.widthPixels
        var ph = m.heightPixels
        // 只在"当前是横屏但 metrics 报了竖屏尺寸"时才互换，反之亦然。
        // 旧版无条件 pw<ph 就交换，竖屏设备上会把 VirtualDisplay 建成横屏，
        // 整帧被压扁，框选与裁图彻底对不上。
        val rot = try { windowManager.defaultDisplay.rotation } catch (_: Throwable) { 0 }
        val landscape = rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270
        if (pw > 0 && ph > 0 && ((landscape && pw < ph) || (!landscape && pw > ph))) {
            val t = pw; pw = ph; ph = t
        }
        // doStartCapture 把宽高偶数化后建 ImageReader；框选/绘制/点击的基准必须
        // 用同一份偶数化值，否则裁图与绿框之间永远差 0~1px。
        if (pw > 0) screenW = pw - (pw % 2)
        if (ph > 0) screenH = ph - (ph % 2)
        physW = screenW
        physH = screenH
        if (m.densityDpi > 0) densityDpi = m.densityDpi
    }

    private fun openAccessibilitySettings() {
        try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(msg: String) {
        mainHandler.post { try { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {} }
    }
}
