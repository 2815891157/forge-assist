package com.forge.assist

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

class PermissionBridgeActivity : Activity() {
    private val reqCapture = 2001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture && resultCode == RESULT_OK && data != null) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = try { mpm.getMediaProjection(resultCode, data) } catch (e: Exception) { null }
            if (p != null) {
                val svc = CaptureService.instance
                if (svc != null) {
                    svc.activateWithProjection(p)
                } else {
                    CaptureService.pendingProjection = p
                    CaptureService.pendingRc = resultCode
                    CaptureService.pendingData = data
                    val i = Intent(this, CaptureService::class.java).apply {
                        action = CaptureService.ACTION_ACTIVATE
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
                    else startService(i)
                }
            } else {
                Toast.makeText(this, "截图授权失败", Toast.LENGTH_LONG).show()
            }
        } else {
            startService(Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACTION_PERMISSION_DENIED
            })
            Toast.makeText(this, "未授权截图，未启动识别", Toast.LENGTH_LONG).show()
        }
        finishAndRemoveTask()
    }
}
