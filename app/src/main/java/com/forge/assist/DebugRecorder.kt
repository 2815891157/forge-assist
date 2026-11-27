package com.forge.assist

import android.content.ContentValues
import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * 调试录制：把「原样喂给引擎」的 ROI 帧逐帧编码成 mp4。
 * 帧就是 RoiEngine.feed 收到的那一份 IntArray(ARGB)，不缩放、不加边、不叠加。
 * 唯一偏差：H.264 的 YUV420 需要偶数宽高，ROI 为奇数时最多裁 1px。
 *
 * 颜色策略：优先用系统「软件」H.264 编码器（布局固定为 I420 平面），
 * 再按 MediaCodec 给出的 Image plane 的 rowStride/pixelStride 逐点填 Y/U/V，
 * 不再假设 NV12/NV21，避免硬编码器 stride/padding 造成的整屏偏色。
 *
 * 生命周期：每次 stop 都保证释放 codec/muxer；无有效帧则删除空条目，
 * 避免残留空文件与编码器泄漏导致后续录像失败。
 */
class DebugRecorder(
    private val context: Context,
    private val onInfo: ((String) -> Unit)? = null,
) {

    companion object {
        private const val TAG = "DebugRecorder"
        private const val MIME = "video/avc"
        private const val FPS_DEFAULT = 30
        private const val IFRAME = 1
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile private var active = false

    private var codec: MediaCodec? = null
    private var codecName = ""
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var encW = 0
    private var encH = 0
    private var colorFormat = 0
    private var firstPtsUs = -1L
    private var lastEnqPts = -1L
    private var estFps = FPS_DEFAULT
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: Uri? = null
    private var outFile: File? = null
    private var frames = 0
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)

    fun start() {
        // 不要在这里调 stop()：调用方每次启用调试模式都会新建本对象，
        // 旧实现首次 start 就走 finish() → frames=0 → 弹无帧失败提示并置 active=false，
        // 等于一打开就报失败、还可能把刚启动的录制关掉。这里只做初始化。
        active = true
        frames = 0
        pending.set(0)
        firstPtsUs = -1L
        lastEnqPts = -1L
        estFps = FPS_DEFAULT
        val t = HandlerThread("DebugRecorder").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        Log.i(TAG, "start")
    }

    fun isActive() = active

    /** argb 必须与喂给引擎的是同一份数据；调用后请勿再修改它。
     *  有界队列：编码跟不上就丢这一帧，不让 Runnable 抱着 IntArray 堆积，
     *  否则一开调试模式，取帧线程被内存/GC 拖慢，帧序列和不开调试时完全不同。 */
    fun enqueue(argb: IntArray, w: Int, h: Int, ptsUs: Long) {
        if (!active || w < 2 || h < 2) return
        val hd = handler ?: return
        if (pending.get() >= 3) return
        // 声明帧率必须贴近真实帧间隔：写死 60 而真机 30fps 时，调试视频会被
        // 播放器按 2 倍速解释，拿它判断「判定线追不追得上」会被误导。
        if (lastEnqPts >= 0L) {
            val d = ptsUs - lastEnqPts
            if (d in 4_000L..200_000L) {
                val f = Math.round(1_000_000.0 / d).toInt().coerceIn(15, 120)
                estFps = (estFps * 3 + f) / 4
            }
        }
        lastEnqPts = ptsUs
        pending.incrementAndGet()
        hd.post {
            try {
                encodeFrame(argb, w, h, ptsUs)
            } catch (t: Throwable) {
                Log.w(TAG, "encodeFrame failed", t)
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    fun stop() {
        active = false
        val hd = handler
        val t = thread
        handler = null
        thread = null
        if (hd != null && t != null) {
            hd.post { finish(t) }
        } else {
            finish(t)
        }
    }

    // ---------------- 编码线程内 ----------------

    private fun encodeFrame(argb: IntArray, w: Int, h: Int, ptsUs: Long) {
        if (codec == null) {
            if (!initEncoder(w, h)) return
        }
        val c = codec ?: return
        if (w < encW || h < encH) return

        val inIdx = c.dequeueInputBuffer(10_000)
        if (inIdx < 0) return
        val pts = if (firstPtsUs < 0L) { firstPtsUs = ptsUs; 0L } else max(0L, ptsUs - firstPtsUs)

        val buf = try { c.getInputBuffer(inIdx) } catch (_: Throwable) { null }
        val cap = buf?.capacity()?.takeIf { it > 0 } ?: (encW * encH * 3 / 2)

        var queued = false
        try {
            val img = c.getInputImage(inIdx)
            if (img != null) {
                fillImage(img, argb, w)
                c.queueInputBuffer(inIdx, 0, cap, pts, 0)
                queued = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "getInputImage failed, fallback packed", t)
        }
        if (!queued) {
            if (buf == null) return
            val yuv = argbToYuv(argb, w, encW, encH, colorFormat)
            buf.clear()
            buf.put(yuv)
            c.queueInputBuffer(inIdx, 0, yuv.size, pts, 0)
        }
        frames++
        drain(c, false)
    }

    private fun initEncoder(w: Int, h: Int): Boolean {
        val ew = w and -2
        val eh = h and -2
        if (ew < 2 || eh < 2) return false
        encW = ew; encH = eh

        val name = pickCodecName()
        val c = try {
            if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(MIME)
        } catch (t: Throwable) {
            Log.w(TAG, "createEncoder failed ($name)", t); return false
        }
        codecName = c.name

        val fmts = try {
            c.codecInfo.getCapabilitiesForType(MIME).colorFormats.toSet()
        } catch (t: Throwable) { emptySet<Int>() }
        colorFormat = when {
            fmts.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            fmts.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            fmts.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            else -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        }

        val format = MediaFormat.createVideoFormat(MIME, ew, eh).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            setInteger(MediaFormat.KEY_BIT_RATE, max(2_000_000, ew * eh * 4))
            setInteger(MediaFormat.KEY_FRAME_RATE, estFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME)
        }
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
        } catch (t: Throwable) {
            Log.w(TAG, "configure/start failed ($codecName)", t)
            try { c.release() } catch (_: Throwable) {}
            return false
        }
        if (!createMuxer()) {
            try { c.stop() } catch (_: Throwable) {}
            try { c.release() } catch (_: Throwable) {}
            return false
        }
        codec = c
        Log.i(TAG, "encoder=$codecName ${ew}x${eh} color=$colorFormat")
        return true
    }

    /** 优先选软件编码器（I420 平面布局稳定）；没有则退回第一个可用编码器。 */
    private fun pickCodecName(): String? {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var fallback: String? = null
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) continue
                val software = if (Build.VERSION.SDK_INT >= 29) {
                    !info.isHardwareAccelerated
                } else {
                    val n = info.name.lowercase(Locale.US)
                    n.contains("sw") || n.contains("software") || n.contains("android") || n.contains("google")
                }
                if (software) return info.name
                if (fallback == null) fallback = info.name
            }
            fallback
        } catch (t: Throwable) {
            Log.w(TAG, "pickCodecName failed", t)
            null
        }
    }

    private fun drain(c: MediaCodec, eos: Boolean) {
        val info = MediaCodec.BufferInfo()
        var guard = 0
        while (guard++ < 1000) {
            val outIdx = try { c.dequeueOutputBuffer(info, if (eos) 10_000 else 0) } catch (t: Throwable) {
                Log.w(TAG, "dequeueOutput failed", t); break
            }
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!eos) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val m = muxer ?: continue
                    if (!muxerStarted) {
                        trackIndex = m.addTrack(c.outputFormat)
                        m.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val buf = c.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && muxerStarted && trackIndex >= 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        try { muxer?.writeSampleData(trackIndex, buf, info) } catch (t: Throwable) {
                            Log.w(TAG, "writeSampleData failed", t)
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
    }

    private fun finish(t: HandlerThread?) {
        // active 只由 start()/stop() 控制：旧线程上异步执行的 finish 若再置 false，
        // 会把新一轮已经开始录制的 enqueue 全部吞掉，表现成「自己关掉」。
        val c = codec
        codec = null
        if (c != null) {
            try {
                val inIdx = c.dequeueInputBuffer(10_000)
                if (inIdx >= 0) c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } catch (_: Throwable) {}
            try { drain(c, true) } catch (t: Throwable) { Log.w(TAG, "drain eos failed", t) }
            try { c.stop() } catch (_: Throwable) {}
            try { c.release() } catch (_: Throwable) {}   // 必须释放，否则后续录像建不出编码器
        }

        val started = muxerStarted
        releaseMuxer()
        if (started && frames > 0) {
            finalizeOutput()
            Log.i(TAG, "saved frames=$frames codec=$codecName")
            onInfo?.invoke("调试视频已保存：$frames 帧")
        } else {
            // 有没有编码帧、编码器起没起来，都不管：静默丢弃空条目即可，
            // 不弹失败提示、不关调试模式、不影响引擎与点击，录制从开始到结束照常跑。
            discardOutput()
            Log.i(TAG, "no encoded frames, discarded silently (codec=$codecName)")
        }
        try { t?.quitSafely() } catch (_: Throwable) {}
    }

    private fun createMuxer(): Boolean {
        val name = "forge_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".mp4"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ForgeAssist")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                val p = resolver.openFileDescriptor(uri, "w") ?: return false
                pendingUri = uri; pfd = p
                muxer = MediaMuxer(p.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ForgeAssist")
                if (!dir.exists()) dir.mkdirs()
                val f = File(dir, name)
                outFile = f
                muxer = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "createMuxer failed", t)
            false
        }
    }

    private fun releaseMuxer() {
        try { if (muxerStarted) muxer?.stop() } catch (t: Throwable) { Log.w(TAG, "muxer stop failed", t) }
        try { muxer?.release() } catch (_: Throwable) {}
        muxer = null; muxerStarted = false; trackIndex = -1
    }

    private fun finalizeOutput() {
        val uri = pendingUri
        if (uri != null) {
            try {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                context.contentResolver.update(uri, values, null, null)
            } catch (t: Throwable) { Log.w(TAG, "finalize MediaStore failed", t) }
        }
        try { pfd?.close() } catch (_: Throwable) {}
        pfd = null; pendingUri = null
        val f = outFile
        if (f != null) {
            try {
                MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath), arrayOf("video/mp4"), null)
            } catch (_: Throwable) {}
        }
        outFile = null
    }

    private fun discardOutput() {
        try { pfd?.close() } catch (_: Throwable) {}
        pfd = null
        val uri = pendingUri
        if (uri != null) {
            try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
        }
        pendingUri = null
        try { outFile?.delete() } catch (_: Throwable) {}
        outFile = null
    }

    // ---------------- ARGB -> YUV420（按 Image 真实布局填充） ----------------

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    private fun fillImage(img: Image, argb: IntArray, stride: Int) {
        val yp = img.planes[0]
        val up = img.planes[1]
        val vp = img.planes[2]
        val yb = yp.buffer
        val yr = yp.rowStride
        val yps = yp.pixelStride

        for (j in 0 until encH) {
            var pos = j * yr
            val row = j * stride
            for (i in 0 until encW) {
                val p = argb[row + i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val y = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16)
                yb.put(pos, clamp(y).toByte())
                pos += yps
            }
        }

        val cw = encW / 2
        val ch = encH / 2
        val ub = up.buffer
        val ur = up.rowStride
        val ups = up.pixelStride
        val vb = vp.buffer
        val vr = vp.rowStride
        val vps = vp.pixelStride

        if (ups == 1 && vps == 1) {
            // I420 平面：U、V 各自独立平面，直接按各自 stride 写
            for (j in 0 until ch) {
                var upos = j * ur
                var vpos = j * vr
                val row = (j * 2) * stride
                for (i in 0 until cw) {
                    val p = argb[row + i * 2]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    ub.put(upos, clamp((((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)).toByte())
                    vb.put(vpos, clamp((((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)).toByte())
                    upos += ups
                    vpos += vps
                }
            }
        } else if (ub === vb) {
            // 半平面且 U/V 共用同一 buffer：按 U 偶数、V 奇数交错写（NV12）
            for (j in 0 until ch) {
                var base = j * ur
                val row = (j * 2) * stride
                for (i in 0 until cw) {
                    val p = argb[row + i * 2]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    ub.put(base, clamp((((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)).toByte())
                    ub.put(base + 1, clamp((((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)).toByte())
                    base += 2
                }
            }
        } else {
            // 半平面且 U/V 是各自切片：按各自 plane 的偏移写
            for (j in 0 until ch) {
                var upos = j * ur
                var vpos = j * vr
                val row = (j * 2) * stride
                for (i in 0 until cw) {
                    val p = argb[row + i * 2]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    ub.put(upos, clamp((((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)).toByte())
                    vb.put(vpos, clamp((((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)).toByte())
                    upos += ups
                    vpos += vps
                }
            }
        }
    }

    private fun argbToYuv(argb: IntArray, stride: Int, w: Int, h: Int, fmt: Int): ByteArray {
        val ySize = w * h
        val out = ByteArray(ySize + ySize / 2)
        var yIdx = 0
        for (j in 0 until h) {
            val row = j * stride
            for (i in 0 until w) {
                val p = argb[row + i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val y = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16)
                out[yIdx++] = clamp(y).toByte()
            }
        }
        val isNv12 = fmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar ||
            fmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        if (isNv12) {
            var uv = ySize
            var j = 0
            while (j < h) {
                var i = 0
                while (i < w) {
                    val p = argb[j * stride + i]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    out[uv++] = clamp((((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)).toByte()
                    out[uv++] = clamp((((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)).toByte()
                    i += 2
                }
                j += 2
            }
        } else {
            val uBase = ySize
            val vBase = ySize + ySize / 4
            val halfW = w / 2
            var j = 0
            while (j < h) {
                var i = 0
                while (i < w) {
                    val p = argb[j * stride + i]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val idx = (j / 2) * halfW + (i / 2)
                    out[uBase + idx] = clamp((((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)).toByte()
                    out[vBase + idx] = clamp((((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)).toByte()
                    i += 2
                }
                j += 2
            }
        }
        return out
    }
}
