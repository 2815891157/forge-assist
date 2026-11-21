package com.forge.assist

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast

/**
 * 无障碍服务：负责真正的手指注入（dispatchGesture）和识别结果的绘制层。
 *
 * 修复点：
 *  1. dispatchGesture 原来只判断了返回 false，没有 catch 异常。无障碍服务正在被系统
 *     解绑（用户在设置里关开关 / 系统回收）时它会抛 IllegalStateException 或
 *     SecurityException → 直接崩溃。现在分别捕获并给出可执行的提示。
 *  2. SecurityException 的真实原因是 OEM（小米/华为/OV 等）缓存了旧版本 APK 的
 *     AccessibilityServiceInfo：升级 APK 后没有重新开关无障碍开关，canPerformGestures
 *     仍然是 false → 识别得到却永远点不动，而且没有任何提示。onServiceConnected 里
 *     主动回写一次 serviceInfo 触发重新注册，并在失败时明确告诉用户去重开开关。
 *  3. 轨迹路径原来只有一个 moveTo（零长度线段），部分 ROM 的输入子系统会直接丢弃，
 *     表现同样是"识别到了但不点"。改成带极小位移的线段 + 可配置按压时长。
 *  4. onDestroy 里原来是 mainHandler.post { hideDrawInternal() }：服务销毁后消息可能
 *     不再执行 → 全屏绘制层窗口泄漏（屏幕上残留识别框，只能杀进程）。onDestroy 本来
 *     就在主线程，改成同步移除。
 *  5. showDrawInternal 每次先 hide 再 add，导致每次开始都闪一帧。改成已挂载时只更新
 *     缩放，不再重建窗口。
 *  6. 绘制层 alpha 与 CaptureService 自绘的那一层统一（旧版一条路径 0.79、另一条 1.0，
 *     走不走无障碍视觉完全不同）。
 *  7. 绘制层加 FLAG_SECURE，避免我们画的框被 MediaProjection 抓回去喂给识别引擎
 *     （自回声：自己的框被当成目标）。
 */
class TapService : AccessibilityService() {

    companion object {
        private const val TAG = "TapService"

        /** 按压时长。旧版 20ms 在不少游戏里会被判成抖动，默认放宽到 45ms；需要更快可改回 20 */
        @Volatile
        var tapStrokeMs: Long = 45L

        /** 绘制层透明度，和 CaptureService 保持一致 */
        const val OVERLAY_ALPHA = 0.79f

        @Volatile
        var instance: TapService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var drawView: DrawOverlay? = null
    private var drawWm: WindowManager? = null
    private var scaleX = 1f
    private var scaleY = 1f
    private var gestureWarned = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // 触发一次重新注册，规避 OEM 缓存旧的 ServiceInfo（丢失 canPerformGestures）导致
        // 升级后"识别到但点不动"。失败不影响主流程。
        try {
            serviceInfo = serviceInfo
        } catch (_: Throwable) {
        }
        // 服务重连时把可能残留的绘制层清掉，保证只有一层
        hideDrawInternal()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 本服务不需要窗口事件，识别数据全部来自 MediaProjection
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        // 同步移除，post 出去可能永远不执行 → 窗口泄漏
        hideDrawInternal()
        val was = instance
        if (instance === this) instance = null
        // 用户在系统设置里关掉无障碍开关 / 被系统解绑 → 让引擎立刻停下来，
        // 不留"还在识别、但永远点不动"的中间态。
        if (was === this) {
            try {
                CaptureService.instance?.onTapServiceGone()
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    /** 显示/更新绘制层 */
    fun showDraw(sx: Float, sy: Float) {
        runOnMain { showDrawInternal(sx, sy) }
    }

    /** 屏幕旋转后图像缩放比变了，只需要更新缩放，不必重建窗口 */
    fun updateScale(sx: Float, sy: Float) {
        runOnMain {
            scaleX = sx
            scaleY = sy
            drawView?.let {
                it.imgScaleX = sx
                it.imgScaleY = sy
                it.invalidate()
            }
        }
    }

    fun updateDraw(r: ForgeDetector.FrameResult) {
        runOnMain {
            drawView?.let {
                it.result = r
                it.invalidate()
            }
        }
    }

    fun hideDraw() {
        runOnMain { hideDrawInternal() }
    }

    private fun showDrawInternal(sx: Float, sy: Float) {
        scaleX = sx
        scaleY = sy
        val existing = drawView
        if (existing != null && drawWm != null) {
            // 已挂载：只更新缩放，不重建（旧版每次 hide+add，开始识别时闪一下）
            existing.imgScaleX = sx
            existing.imgScaleY = sy
            existing.invalidate()
            return
        }
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val view = DrawOverlay(this).apply {
                imgScaleX = sx
                imgScaleY = sy
            }
            var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            if (CaptureService.EXCLUDE_FROM_CAPTURE) flags = flags or CaptureService.FLAG_SECURE_VALUE
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                // TYPE_ACCESSIBILITY_OVERLAY：不需要悬浮窗权限，且默认在应用层之上
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            lp.alpha = OVERLAY_ALPHA
            wm.addView(view, lp)
            drawWm = wm
            drawView = view
        } catch (t: Throwable) {
            Log.w(TAG, "showDraw failed", t)
            hideDrawInternal()
        }
    }

    private fun hideDrawInternal() {
        val v = drawView
        val wm = drawWm
        drawView = null
        drawWm = null
        if (v != null && wm != null) {
            try {
                wm.removeViewImmediate(v)
            } catch (t: Throwable) {
                Log.w(TAG, "removeDraw failed", t)
            }
        }
    }

    /**
     * 注入一次点击。
     *
     * 注意：这里保留旧版语义 —— 只有在识别运行中才允许注入，避免暂停后还乱点。
     */
    fun tap(x: Float, y: Float, callback: ((Boolean) -> Unit)? = null) {
        val cap = CaptureService.instance
        if (cap == null || !cap.running) {
            callback?.invoke(false)
            return
        }

        // 只拦明显非法值。不要用 resources.displayMetrics 判上界：Service 拿到的是
        // 应用可用区域（不含/含系统栏因 ROM 而异，横屏游戏时更不可靠），拿它当真实屏幕
        // 尺寸会把屏幕底部的合法点击全部丢弃 —— 表现又是"识别到了但不点"。
        // tapX/tapY 已由识别引擎限制在轨道范围内，这里只需兜 NaN/负数。
        if (x.isNaN() || y.isNaN() || x < 0f || y < 0f) {
            Log.w(TAG, "tap invalid coords: $x,$y")
            callback?.invoke(false)
            return
        }

        val path = Path().apply {
            moveTo(x, y)
            // 零长度线段会被部分 ROM 丢弃，加 1px 位移；按钮判定区远大于 1px，不影响命中
            lineTo(x + 1f, y + 1f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, tapStrokeMs.coerceAtLeast(15L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val ok = try {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    callback?.invoke(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    callback?.invoke(false)
                }
            }, null)
        } catch (e: SecurityException) {
            warnGesture("需要在系统设置里重新开启「锻造助手」无障碍开关")
            Log.w(TAG, "dispatchGesture SecurityException", e)
            callback?.invoke(false)
            false
        } catch (e: IllegalStateException) {
            // 服务正在解绑 / 未连接完成
            Log.w(TAG, "dispatchGesture IllegalStateException", e)
            callback?.invoke(false)
            false
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGesture failed", t)
            callback?.invoke(false)
            false
        }

        if (!ok) callback?.invoke(false)
    }

    private fun warnGesture(msg: String) {
        if (gestureWarned) return
        gestureWarned = true
        runOnMain {
            Toast.makeText(applicationContext, "自动点击失败：$msg", Toast.LENGTH_LONG).show()
        }
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post { block() }
    }
}
