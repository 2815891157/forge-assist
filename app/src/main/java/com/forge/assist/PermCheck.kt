package com.forge.assist

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager

/**
 * 权限判定：一律"实测优先、多来源兜底"，并且把判定依据一起交出来。
 *
 * 为什么不能只信 Settings.canDrawOverlays()：
 * MIUI / EMUI / ColorOS 等 ROM 有自己的一套悬浮窗授权开关，用户明明已经在系统设置里
 * 允许了"显示在其他应用上层"，`Settings.canDrawOverlays()` 仍然可能返回 false。
 * 一旦据此判定"没有权限"，就会出现"我明明给了权限你却说我没给"，而且用户怎么重试都没用。
 * 唯一可靠的办法是真的去加一个窗口试试。
 *
 * 无障碍同理：字符串设置项有 ROM 写法差异（带空格、简写类名、多条服务），
 * 系统自己的 getEnabledAccessibilityServiceList() 才是权威来源。
 */
object PermCheck {

    /** 悬浮窗判定结果：结论 + 依据（只探测一次） */
    data class OverlayStatus(val granted: Boolean, val detail: String)

    fun overlayStatus(ctx: Context): OverlayStatus {
        val setting = try { Settings.canDrawOverlays(ctx) } catch (_: Throwable) { false }
        val probe = overlayProbe(ctx)
        val detail = when {
            setting && probe -> "系统设置项=已授权，实测加窗=成功"
            !setting && probe -> "系统设置项=未授权，但实测加窗=成功（ROM 误报，按已授权处理）"
            setting && !probe -> "系统设置项=已授权，但实测加窗=失败（本机可能还单独锁了「后台弹出界面」）"
            else -> "系统设置项=未授权，实测加窗=失败"
        }
        return OverlayStatus(granted = setting || probe, detail = detail)
    }

    fun overlayOk(ctx: Context): Boolean = overlayStatus(ctx).granted

    /** 1x1、全透明、不可触摸、放在屏幕外的探测窗口；成功立即移除 */
    fun overlayProbe(ctx: Context): Boolean {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val v = View(ctx)
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = 0f
            x = -100
            y = -100
        }
        return try {
            wm.addView(v, lp)
            wm.removeViewImmediate(v)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 无障碍：三个来源任一为真即视为已开启 */
    fun a11yOk(ctx: Context): Boolean {
        if (TapService.instance != null) return true
        if (a11yFromSystemList(ctx)) return true
        return a11yFromSetting(ctx) != null
    }

    /** 判定依据 + 未命中时把读到的原始值交出来，便于远程定位 */
    fun a11yDetail(ctx: Context): String {
        if (TapService.instance != null) return "无障碍服务实例已连接（最硬证据）"
        a11ySettingEntry(ctx)?.let { return "系统无障碍列表/设置项已启用：$it" }
        val raw = readSetting(ctx)
        return "未找到本应用的无障碍服务。系统设置项读到：${A11yParser.preview(raw)}"
    }

    private fun expected(ctx: Context): ComponentName = ComponentName(ctx, TapService::class.java)

    private fun readSetting(ctx: Context): String? = try {
        Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services")
    } catch (_: Throwable) {
        null
    }

    private fun a11yFromSetting(ctx: Context): String? = a11ySettingEntry(ctx)

    private fun a11ySettingEntry(ctx: Context): String? {
        val raw = readSetting(ctx) ?: return null
        val m = A11yParser.parse(
            raw,
            ctx.packageName,
            TapService::class.java.name
        )
        return (m as? A11yParser.Match.Hit)?.entry
    }

    private fun a11yFromSystemList(ctx: Context): Boolean = a11yListEntry(ctx) != null

    private fun a11yListEntry(ctx: Context): String? {
        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return null
        val want = expected(ctx)
        return try {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .orEmpty()
                .firstOrNull { info ->
                    val cn = try {
                        ComponentName.unflattenFromString(info.id ?: return@firstOrNull false)
                    } catch (_: Throwable) {
                        null
                    } ?: return@firstOrNull false
                    cn.packageName == want.packageName &&
                        (cn.className == want.className ||
                            cn.className == "." + want.className.substringAfterLast('.'))
                }?.id
        } catch (_: Throwable) {
            null
        }
    }
}
