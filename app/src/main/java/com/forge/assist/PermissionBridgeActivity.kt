package com.forge.assist

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * 只负责弹系统录屏授权框，把结果交给 CaptureService。
 * 去掉 noHistory/config 旋转陷阱，避免授权回来结果丢失。
 */
class PermissionBridgeActivity : Activity() {
    private val reqCapture = 2001
    private var delivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
        } catch (t: Throwable) {
            delivered = true
            Toast.makeText(this, "无法弹出录屏授权：" + (t.message ?: ""), Toast.LENGTH_LONG).show()
            notifyDenied()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        if (resultCode == RESULT_OK && data != null) {
            delivered = true
            val svc = CaptureService.instance
            if (svc != null) {
                svc.onCaptureConsent(resultCode, data)
            } else {
                CaptureService.pendingRc = resultCode
                CaptureService.pendingData = data
                try {
                    val i = Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_ACTIVATE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
                } catch (t: Throwable) {
                    Toast.makeText(this, "服务启动失败：" + (t.message ?: ""), Toast.LENGTH_LONG).show()
                }
            }
        } else {
            delivered = true
            notifyDenied()
            Toast.makeText(this, "未授权截图", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    private fun notifyDenied() {
        try {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_PERMISSION_DENIED))
        } catch (_: Throwable) {
        }
    }
}
