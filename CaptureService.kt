package com.example.gametrans

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean

class CaptureService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_LANG = "lang"
        const val EXTRA_TOP = "top"
        const val EXTRA_HEIGHT = "height"
        private const val ACTION_STOP = "com.example.gametrans.STOP"
        private const val CHANNEL = "capture"
        private const val INTERVAL_MS = 120L   // scan interval: lower = faster, more battery
        private const val MIN_CHARS = 3
    }

    private lateinit var wm: WindowManager
    private lateinit var displayManager: DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workThread = HandlerThread("capture").also { it.start() }
    private val workHandler = Handler(workThread.looper)

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var overlay: TextView? = null
    private var recognizer: TextRecognizer? = null
    private var translator: Translator? = null

    private val busy = AtomicBoolean(false)
    @Volatile private var ready = false
    private var started = false
    private var lastText = ""
    private var emptyCount = 0
    private val cache = HashMap<String, String>()

    private var topPct = 62
    private var heightPct = 28
    private var screenW = 0
    private var screenH = 0
    private var densityDpi = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) workHandler.post { rebuildIfSizeChanged() }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!ready) return
            tick()
            workHandler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (started) return START_NOT_STICKY
        started = true

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Subtitle translator", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, 1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val lang = intent.getStringExtra(EXTRA_LANG) ?: "en"
        topPct = intent.getIntExtra(EXTRA_TOP, 62).coerceIn(0, 90)
        heightPct = intent.getIntExtra(EXTRA_HEIGHT, 28).coerceIn(5, 100 - topPct)

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        readMetrics()
        createOverlay()
        showText("กำลังโหลดโมเดลแปลภาษา… (ครั้งแรกต้องต่อเน็ต)")

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data).also {
            it.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { mainHandler.post { stopSelf() } }
            }, mainHandler)
        }

        recognizer = when (lang) {
            "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        val src = when (lang) {
            "ja" -> TranslateLanguage.JAPANESE
            "zh" -> TranslateLanguage.CHINESE
            "ko" -> TranslateLanguage.KOREAN
            else -> TranslateLanguage.ENGLISH
        }
        val t = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(TranslateLanguage.THAI).build()
        )
        translator = t
        t.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { showText(""); startCapture() }
            .addOnFailureListener { showText("โหลดโมเดลแปลไม่สำเร็จ ตรวจสอบอินเทอร์เน็ตแล้วลองใหม่") }
        return START_NOT_STICKY
    }

    // ---------- capture ----------

    private fun startCapture() {
        val p = projection ?: return
        readMetrics()
        updateOverlayLayout()
        val reader = newReader()
        virtualDisplay = p.createVirtualDisplay(
            "subtitle-capture", screenW, screenH, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null
        )
        displayManager.registerDisplayListener(displayListener, workHandler)
        ready = true
        workHandler.post(poll)
    }

    private fun newReader(): ImageReader =
        ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2).also { imageReader = it }

    private fun rebuildIfSizeChanged() {   // runs on workHandler (game rotated etc.)
        val oldW = screenW
        val oldH = screenH
        readMetrics()
        if (oldW == screenW && oldH == screenH) return
        val old = imageReader
        val reader = newReader()
        virtualDisplay?.resize(screenW, screenH, densityDpi)
        virtualDisplay?.surface = reader.surface
        old?.close()
        mainHandler.post { updateOverlayLayout() }
    }

    private fun tick() {
        if (!busy.compareAndSet(false, true)) return
        var image: Image? = null
        try {
            image = imageReader?.acquireLatestImage()
            if (image == null) { busy.set(false); return }
            recognize(cropRegion(image))
        } catch (e: Exception) {
            busy.set(false)
        } finally {
            image?.close()
        }
    }

    private fun cropRegion(image: Image): Bitmap {
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val top = (image.height * topPct / 100).coerceIn(0, image.height - 2)
        val h = (image.height * heightPct / 100).coerceIn(1, image.height - top - 1)
        val buf = plane.buffer
        buf.position(top * rowStride)
        val padded = Bitmap.createBitmap(rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buf)
        val out = Bitmap.createBitmap(padded, 0, 0, image.width, h)
        if (out !== padded) padded.recycle()
        return out
    }

    // ---------- OCR + translate ----------

    private fun recognize(bmp: Bitmap) {
        val rec = recognizer
        if (rec == null) { busy.set(false); return }
        rec.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { result ->
                val text = result.text.replace(Regex("\\s+"), " ").trim()
                handleText(if (text.length >= MIN_CHARS) text else "")
            }
            .addOnFailureListener { busy.set(false) }
    }

    private fun handleText(text: String) {   // main thread
        if (text.isEmpty()) {
            emptyCount++
            if (emptyCount >= 2 && lastText.isNotEmpty()) { lastText = ""; showText("") }
            busy.set(false)
            return
        }
        emptyCount = 0
        if (similar(text, lastText)) { busy.set(false); return }
        lastText = text
        cache[text]?.let { showText(it); busy.set(false); return }
        val t = translator
        if (t == null) { busy.set(false); return }
        t.translate(text)
            .addOnSuccessListener { th ->
                if (cache.size > 300) cache.clear()
                cache[text] = th
                showText(th)
                busy.set(false)
            }
            .addOnFailureListener { lastText = ""; busy.set(false) }
    }

    private fun similar(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.isEmpty() || b.isEmpty()) return false
        val maxLen = maxOf(a.length, b.length)
        if (kotlin.math.abs(a.length - b.length) > maxLen / 5) return false
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return 1.0 - prev[b.length].toDouble() / maxLen >= 0.9
    }

    // ---------- overlay ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun overlayBottomOffset() = (screenH - screenH * topPct / 100 + dp(6)).coerceAtLeast(0)

    private fun createOverlay() {
        val tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.INVISIBLE
        }
        val lp = WindowManager.LayoutParams(
            (screenW * 0.9).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or      // click-through
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        lp.y = overlayBottomOffset()   // sits just above the scanned region
        wm.addView(tv, lp)
        overlay = tv
    }

    private fun updateOverlayLayout() {
        val v = overlay ?: return
        val lp = v.layoutParams as WindowManager.LayoutParams
        lp.width = (screenW * 0.9).toInt()
        lp.y = overlayBottomOffset()
        wm.updateViewLayout(v, lp)
    }

    private fun showText(t: String) {
        mainHandler.post {
            overlay?.apply {
                text = t
                visibility = if (t.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readMetrics() {
        val dm = DisplayMetrics()
        displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        densityDpi = dm.densityDpi
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptureService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("กำลังแปล subtitles เป็นไทย")
            .addAction(android.R.drawable.ic_delete, "หยุด", stop)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        ready = false
        workHandler.removeCallbacksAndMessages(null)
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        runCatching { recognizer?.close() }
        runCatching { translator?.close() }
        runCatching { overlay?.let { wm.removeView(it) } }
        workThread.quitSafely()
        super.onDestroy()
    }
}
