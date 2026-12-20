package com.example.gametrans

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private val langs = listOf(
        "English" to "en", "日本語 (Japanese)" to "ja",
        "中文 (Chinese)" to "zh", "한국어 (Korean)" to "ko"
    )
    private lateinit var spinner: Spinner
    private lateinit var topBar: SeekBar
    private lateinit var heightBar: SeekBar

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                val i = Intent(this, CaptureService::class.java)
                    .putExtra(CaptureService.EXTRA_CODE, res.resultCode)
                    .putExtra(CaptureService.EXTRA_DATA, data)
                    .putExtra(CaptureService.EXTRA_LANG, langs[spinner.selectedItemPosition].second)
                    .putExtra(CaptureService.EXTRA_TOP, topBar.progress)
                    .putExtra(CaptureService.EXTRA_HEIGHT, maxOf(5, heightBar.progress))
                ContextCompat.startForegroundService(this, i)
                Toast.makeText(this, "เริ่มแล้ว สลับไปเปิดเกมได้เลย", Toast.LENGTH_LONG).show()
            }
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { requestProjection() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        fun label() = TextView(this).apply { textSize = 15f; setPadding(0, dp(14), 0, dp(4)) }
        fun bind(bar: SeekBar, lbl: TextView, fmt: (Int) -> String) {
            lbl.text = fmt(bar.progress)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { lbl.text = fmt(p) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

        root.addView(TextView(this).apply { text = "แปล subtitles เกมเป็นไทย"; textSize = 22f })
        root.addView(label().apply { text = "ภาษาในเกม" })
        spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, langs.map { it.first }
            )
        }
        root.addView(spinner)

        val topLbl = label()
        topBar = SeekBar(this).apply { max = 90; progress = 62 }
        bind(topBar, topLbl) { "พื้นที่ subtitles เริ่มที่ $it% จากขอบบน" }
        root.addView(topLbl); root.addView(topBar)

        val hLbl = label()
        heightBar = SeekBar(this).apply { max = 50; progress = 28 }
        bind(heightBar, hLbl) { "ความสูงพื้นที่ subtitles ${maxOf(5, it)}%" }
        root.addView(hLbl); root.addView(heightBar)

        root.addView(Button(this).apply {
            text = "เริ่มแปล"
            setOnClickListener { start() }
        })
        root.addView(Button(this).apply {
            text = "หยุด"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        })
        root.addView(label().apply {
            text = "• ตอนระบบถามสิทธิ์จับภาพ ให้เลือก \"ทั้งหน้าจอ\" (Entire screen)\n" +
                "• คำแปลจะลอยอยู่เหนือพื้นที่ subtitles เพื่อไม่ให้ OCR อ่านซ้ำ\n" +
                "• ครั้งแรกต้องต่อเน็ตเพื่อโหลดโมเดลแปล หลังจากนั้นใช้ออฟไลน์ได้"
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "เปิดสิทธิ์ \"แสดงทับแอปอื่น\" แล้วกลับมากด เริ่มแปล อีกครั้ง", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
