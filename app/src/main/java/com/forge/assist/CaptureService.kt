package com.forge.assist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.ServiceCompat

class CaptureService : Service() {
    companion object {
        const val ACTION_TOGGLE = "com.forge.assist.TOGGLE"
        const val ACTION_STOP = "com.forge.assist.STOP"
        const val ACTION_ACTIVATE = "com.forge.assist.ACTIVATE"
        const val ACTION_PERMISSION_DENIED = "com.forge.assist.PERMISSION_DENIED"
        const val CHANNEL_ID = "forge_assist"
        const val NOTI_ID = 1001
        @Volatile var instance: CaptureService? = null
        @Volatile var pendingProjection: MediaProjection? = null
        @Volatile var pendingRc = -1
        @Volatile var pendingData: Intent? = null
    }

    private var projection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var detector = ForgeDetector()

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var wm: WindowManager
    private var serviceDraw: DrawOverlay? = null
    private var serviceDrawParams: WindowManager.LayoutParams? = null
    private var ballView: BallView? = null
    private var ballParams: WindowManager.LayoutParams? = null

    private var screenW = 0
    private var screenH = 0
    private var scaleX = 1f
    private var scaleY = 1f

    @Volatile var running = false
    private var inFlight = false
    private var permissionPending = false
    private var fgType = 0

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        when (intent?.action) {
            ACTION_ACTIVATE -> {
                ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                if (ballView == null) addBallOnly()
                val p = pendingProjection
                val rc = pendingRc
                val data = pendingData
                if (p != null) {
                    activateWithProjection(p)
                } else if (rc != -1 && data != null) {
                    activateProjection(rc, data)
                }
                return START_STICKY
            }
            ACTION_PERMISSION_DENIED -> {
                permissionPending = false
                return START_STICKY
            }
            ACTION_TOGGLE -> {
                ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                toggleRunning()
                return START_STICKY
            }
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
        }

        ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        addBallOnly()
        return START_STICKY
    }

    private fun ensureForeground(type: Int) {
        if (fgType == type) return
        try {
            ServiceCompat.startForeground(this, NOTI_ID, buildNotification(), type)
            fgType = type
        } catch (e: Exception) {
            fgType = 0
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "锻造助手", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val piToggle = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_TOGGLE), flag
        )
        val piStop = PendingIntent.getService(
            this, 2, Intent(this, CaptureService::class.java).setAction(ACTION_STOP), flag
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("锻造助手")
            .setContentText(if (running) "运行中 - 点击悬浮球暂停" else "已暂停 - 点击悬浮球开始")
            .setOngoing(true)
            .addAction(0, if (running) "暂停" else "继续", piToggle)
            .addAction(0, "停止", piStop)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTI_ID, buildNotification())
    }

    fun toggleRunning() {
        if (running) pauseEngine() else startEngine()
    }

    private fun startEngine() {
        if (running) return
        if (projection == null) {
            requestCapturePermission()
            return
        }
        running = true
        mainHandler.post {
            ballView?.running = true
            ballView?.invalidate()
        }
        try {
            detector = ForgeDetector()
            if (TapService.instance != null) {
                TapService.instance?.showDraw(scaleX, scaleY)
            } else {
                addServiceDrawOverlay()
            }
            startCapture()
            updateNotification()
            Toast.makeText(this, "已启动", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            running = false
            stopCapture()
            mainHandler.post {
                ballView?.running = false
                ballView?.invalidate()
                removeDrawOverlayNow()
            }
            updateNotification()
            Toast.makeText(this, "启动失败: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestCapturePermission() {
        if (permissionPending) return
        permissionPending = true
        val i = Intent(this, PermissionBridgeActivity::class.java)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(i)
        } catch (e: Exception) {
            permissionPending = false
            Toast.makeText(this, "无法请求截图权限，请打开应用重试", Toast.LENGTH_LONG).show()
        }
    }

    private fun activateProjection(rc: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try { mpm.getMediaProjection(rc, data) } catch (e: Exception) { null }
        if (p == null) {
            permissionPending = false
            Toast.makeText(this, "截图授权失败", Toast.LENGTH_LONG).show()
            return
        }
        activateWithProjection(p)
    }

    fun activateWithProjection(p: MediaProjection) {
        permissionPending = false
        pendingProjection = null
        pendingRc = -1
        pendingData = null
        if (running) return
        projection = p
        ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (ballView == null) addBallOnly()
        startEngine()
    }

    private fun pauseEngine() {
        if (!running) return
        running = false
        stopCapture()
        try { projection?.stop() } catch (e: Exception) {}
        projection = null
        mainHandler.post {
            ballView?.running = false
            ballView?.invalidate()
            removeDrawOverlayNow()
        }
        ensureForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        updateNotification()
        Toast.makeText(this, "已暂停，触控已恢复", Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    private fun addBallOnly() {
        if (ballView != null) return
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels
        var cw = screenW / 2
        var ch = screenH / 2
        cw -= cw % 2
        ch -= ch % 2
        scaleX = screenW.toFloat() / cw
        scaleY = screenH.toFloat() / ch

        ballView = BallView(this, onToggle = { toggleRunning() }, onMove = { dx, dy -> moveBall(dx, dy) })
        ballParams = WindowManager.LayoutParams(
            150, 150,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - 240
            y = screenH / 3
        }
        wm.addView(ballView, ballParams)
    }

    @Suppress("DEPRECATION")
    private fun addServiceDrawOverlay() {
        if (serviceDraw != null) return
        serviceDraw = DrawOverlay(this)
        serviceDraw?.imgScaleX = scaleX
        serviceDraw?.imgScaleY = scaleY
        serviceDrawParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 0.79f
        }
        wm.addView(serviceDraw, serviceDrawParams)
    }

    private fun removeDrawOverlayNow() {
        TapService.instance?.hideDraw()
        serviceDraw?.let { try { wm.removeViewImmediate(it) } catch (e: Exception) {} }
        serviceDraw = null
        serviceDrawParams = null
    }

    private fun moveBall(dx: Float, dy: Float) {
        val p = ballParams ?: return
        p.x += dx.toInt()
        p.y += dy.toInt()
        try { wm.updateViewLayout(ballView, p) } catch (e: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun startCapture() {
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        var cw = screenW / 2
        var ch = screenH / 2
        cw -= cw % 2
        ch -= ch % 2
        scaleX = screenW.toFloat() / cw
        scaleY = screenH.toFloat() / ch

        captureThread = HandlerThread("forge-capture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        imageReader = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 3)
        imageReader?.setOnImageAvailableListener({ reader -> processImage(reader) }, captureHandler)

        virtualDisplay = projection?.createVirtualDisplay(
            "forge-capture",
            cw, ch, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, captureHandler
        )
    }

    private fun stopCapture() {
        inFlight = false
        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        captureHandler?.removeCallbacksAndMessages(null)
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
    }

    private fun processImage(reader: ImageReader) {
        if (!running) return
        val img: Image = reader.acquireLatestImage() ?: return
        try {
            if (!running) return
            val w = img.width
            val h = img.height
            val pixels = extractRgba(img, w, h)
            val src = object : ForgeDetector.PixelSource {
                override fun width() = w
                override fun height() = h
                override fun rgb(x: Int, y: Int) = pixels[y * w + x] and 0x00FFFFFF
            }
            val r = detector.update(src, SystemClock.elapsedRealtime())
            mainHandler.post {
                if (running) {
                    TapService.instance?.updateDraw(r)
                    serviceDraw?.let { it.result = r; it.invalidate() }
                }
            }
            if (running && r.tap) requestTap(r)
        } catch (e: Exception) {
        } finally {
            img.close()
        }
    }

    private fun extractRgba(img: Image, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        val plane = img.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pxStride = plane.pixelStride
        buf.rewind()
        if (pxStride == 4) {
            var idx = 0
            for (y in 0 until h) {
                buf.position(y * rowStride)
                for (x in 0 until w) {
                    val r = buf.get().toInt() and 0xFF
                    val g = buf.get().toInt() and 0xFF
                    val b = buf.get().toInt() and 0xFF
                    buf.get()
                    out[idx++] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
                }
            }
        } else {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val p = y * rowStride + x * pxStride
                    buf.position(p)
                    val r = buf.get().toInt() and 0xFF
                    val g = buf.get().toInt() and 0xFF
                    val b = buf.get().toInt() and 0xFF
                    out[y * w + x] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return out
    }

    private fun requestTap(r: ForgeDetector.FrameResult) {
        if (!running || inFlight) return
        inFlight = true
        val x = r.tapX * scaleX
        val y = r.tapY * scaleY
        val expiry = Runnable { inFlight = false }
        captureHandler?.postDelayed(expiry, 120)
        mainHandler.post {
            val svc = TapService.instance
            if (svc == null || !running) {
                inFlight = false
            } else {
                svc.tap(x, y) { _ ->
                    captureHandler?.removeCallbacks(expiry)
                    inFlight = false
                }
            }
        }
    }

    override fun onDestroy() {
        instance = null
        running = false
        permissionPending = false
        stopCapture()
        removeDrawOverlayNow()
        ballView?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        ballView = null
        try { projection?.stop() } catch (e: Exception) {}
        projection = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        fgType = 0
        super.onDestroy()
    }
}
