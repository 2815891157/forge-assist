package com.forge.assist

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class TapService : AccessibilityService() {
    companion object {
        private const val TAG = "TapService"
        @Volatile var instance: TapService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var drawWm: WindowManager? = null
    private var drawView: DrawOverlay? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        mainHandler.post { hideDrawInternal() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        mainHandler.post { hideDrawInternal() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun showDraw(scaleX: Float, scaleY: Float) {
        mainHandler.post { showDrawInternal(scaleX, scaleY) }
    }

    fun updateDraw(r: ForgeDetector.FrameResult) {
        mainHandler.post {
            if (drawView != null) {
                drawView?.result = r
                drawView?.invalidate()
            }
        }
    }

    fun hideDraw() {
        mainHandler.post { hideDrawInternal() }
    }

    @Suppress("DEPRECATION")
    private fun showDrawInternal(scaleX: Float, scaleY: Float) {
        hideDrawInternal()
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = DrawOverlay(this)
            view.imgScaleX = scaleX
            view.imgScaleY = scaleY
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            wm.addView(view, p)
            drawWm = wm
            drawView = view
        } catch (e: Exception) {
            Log.w(TAG, "showDraw failed", e)
            hideDrawInternal()
        }
    }

    private fun hideDrawInternal() {
        drawView?.let { v ->
            try { drawWm?.removeViewImmediate(v) } catch (e: Exception) { Log.w(TAG, "removeDraw failed", e) }
        }
        drawView = null
        drawWm = null
    }

    fun tap(x: Float, y: Float, callback: ((Boolean) -> Unit)? = null) {
        if (CaptureService.instance?.running != true) {
            callback?.invoke(false)
            return
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 20)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { callback?.invoke(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { callback?.invoke(false) }
        }, null)
        if (!ok) callback?.invoke(false)
    }
}
