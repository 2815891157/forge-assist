package com.forge.assist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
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

class CaptureService : Service() {
    companion object {
        const val ACTION_TOGGLE = "com.forge.assist.TOGGLE"
        const val ACTION_STOP = "com.forge.assist.STOP"
        const val CHANNEL_ID = "forge_assist"
        const val NOTI_ID = 1001
        @Volatile var instance: CaptureService? = null
    }

    private var projection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private val detector = ForgeDetector()

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var wm: WindowManager
    private var drawView: DrawOverlay? = null
    private var drawParams: WindowManager.LayoutParams? = null
    private var ballView: BallView? = null
    private var ballParams: WindowManager.LayoutParams? = null

    private var screenW = 0
    private var screenH = 0
    private var scaleX = 1f
    private var scaleY = 1f

    @Volatile var running = false
    private var inFlight = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        startForeground(NOTI_ID, buildNotification())
        when (intent?.action) {
            ACTION_TOGGLE -> { toggleRunning(); return START_STICKY }
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
        }
        val data = intent?.getParcelableExtra<Intent>("resultData")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val rc = intent.getIntExtra("resultCode", -1)
        setupOverlays()
        setupProjection(rc, data)
        return START_STICKY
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
        val toggleIntent = Intent(this, CaptureService::class.java).setAction(ACTION_TOGGLE)
        val stopIntent = Intent(this, CaptureService::class.java).setAction(ACTION_STOP)
        val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val piToggle = PendingIntent.getService(this, 1, toggleIntent, flag)
        val piStop = PendingIntent.getService(this, 2, stopIntent, flag)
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
        running = !running
        mainHandler.post {
            ballView?.running = running
            ballView?.invalidate()
            if (!running) {
                drawView?.result = null
                drawView?.invalidate()
            }
        }
        updateNotification()
        Toast.makeText(this, if (running) "已启动" else "已暂停", Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    private fun setupOverlays() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels

        drawView = DrawOverlay(this)
        drawParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        wm.addView(drawView, drawParams)

        ballView = BallView(this, onToggle = { toggleRunning() }, onMove = { dx, dy -> moveBall(dx, dy) })
        ballParams = WindowManager.LayoutParams(
            150, 150,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - 240
            y = screenH / 3
        }
        wm.addView(ballView, ballParams)
    }

    private fun moveBall(dx: Float, dy: Float) {
        val p = ballParams ?: return
        p.x += dx.toInt()
        p.y += dy.toInt()
        try { wm.updateViewLayout(ballView, p) } catch (e: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun setupProjection(rc: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(rc, data)

        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        var cw = screenW / 2
        var ch = screenH / 2
        cw -= cw % 2
        ch -= ch % 2
        scaleX = screenW.toFloat() / cw
        scaleY = screenH.toFloat() / ch
        drawView?.imgScaleX = scaleX
        drawView?.imgScaleY = scaleY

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

    private fun processImage(reader: ImageReader) {
        val img: Image = reader.acquireLatestImage() ?: return
        try {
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
                drawView?.result = r
                drawView?.invalidate()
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
        if (inFlight) return
        inFlight = true
        val x = r.tapX * scaleX
        val y = r.tapY * scaleY
        val expiry = Runnable { inFlight = false }
        captureHandler?.postDelayed(expiry, 120)
        mainHandler.post {
            val svc = TapService.instance
            if (svc == null) {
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
        drawView?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        ballView?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        captureThread?.quitSafely()
        super.onDestroy()
    }
}
