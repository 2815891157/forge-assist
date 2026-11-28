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
 *  6. 两条绘制路径的窗口 alpha 都保持 1、纯色硬边，不把调试线混成非纯色。
 *  7. 绘制层用 excludeFromCapture 排除抓帧；不能加 FLAG_SECURE（会让整屏无法录屏）。
 *     兜底是 CaptureService.scrubDebugColors：把混进裁图的纯色调试线填平。
 */
class TapService : AccessibilityService() {

    companion object {
        private const val TAG = "TapService"

        /** 按压时长。旧版 20ms 在不少游戏里会被判成抖动，默认放宽到 45ms；需要更快可改回 20 */
        @Volatile
        var tapStrokeMs: Long = 45L

        @Volatile
        var instance: TapService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var drawView: RoiDrawOverlay? = null
    private var drawWm: WindowManager? = null
    private var drawParams: WindowManager.LayoutParams? = null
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
    fun showDraw(roi: FloatArray) {
        runOnMain { showDrawInternal(roi) }
    }

    fun updateDraw(r: RoiEngine.Result, roi: FloatArray) {
        runOnMain {
            drawView?.let {
                it.result = r
                it.roi = roi.copyOf()
                it.invalidate()
            }
        }
    }

    fun invalidateDraw() {
        runOnMain { drawView?.invalidate() }
    }

    fun hideDraw() {
        runOnMain { hideDrawInternal() }
    }

    private fun showDrawInternal(roi: FloatArray) {
        val existing = drawView
        if (existing != null && drawWm != null) {
            existing.roi = roi.copyOf()
            existing.invalidate()
            return
        }
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val view = RoiDrawOverlay(this).apply {
                this.roi = roi.copyOf()
            }
            var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            // 刘海/挖孔：TYPE_ACCESSIBILITY_OVERLAY 同样会被系统避开 cutout（横屏右移），
            // 必须显式钉成物理屏尺寸 + 原点(0,0) + cutout 模式，不能依赖 MATCH_PARENT。
            val pw = CaptureService.physW
            val ph = CaptureService.physH
            val lp = WindowManager.LayoutParams(
                if (pw > 0) pw else WindowManager.LayoutParams.MATCH_PARENT,
                if (ph > 0) ph else WindowManager.LayoutParams.MATCH_PARENT,
                // TYPE_ACCESSIBILITY_OVERLAY：不需要悬浮窗权限，且默认在应用层之上
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            lp.x = 0; lp.y = 0
            CaptureService.applyCutoutMode(lp)
            // 同 CaptureService：窗口 alpha 必须为 1，否则纯色调试线被混色后无法从裁图扣除。
            CaptureService.excludeFromCapture(lp)
            wm.addView(view, lp)
            drawWm = wm
            drawView = view
            drawParams = lp
        } catch (t: Throwable) {
            Log.w(TAG, "showDraw failed", t)
            hideDrawInternal()
        }
    }

    /** 横竖屏切换后由 CaptureService 调用：把已挂载的绘制层重新钉到新的物理尺寸。 */
    fun refreshDrawGeometry(w: Int, h: Int) {
        runOnMain {
            val lp = drawParams ?: return@runOnMain
            val v = drawView ?: return@runOnMain
            val wm = drawWm ?: return@runOnMain
            try {
                lp.width = w; lp.height = h
                lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
                lp.x = 0; lp.y = 0
                CaptureService.applyCutoutMode(lp)
                wm.updateViewLayout(v, lp)
                v.invalidate()
            } catch (t: Throwable) {
                Log.w(TAG, "refreshDrawGeometry failed", t)
            }
        }
    }

    private fun hideDrawInternal() {
        val v = drawView
        val wm = drawWm
        drawView = null
        drawWm = null
        drawParams = null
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
