package com.subburner.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.arthenica.ffmpegkit.FFmpegKit

class MainActivity : Activity() {

    private val presets = listOf("ultrafast", "superfast", "veryfast", "faster", "fast", "medium", "slow")
    private val scales = listOf("Original", "1080p", "720p", "480p")
    private val encodings = listOf("Auto", "UTF-8", "Windows-1256 (Arabic)", "Windows-1252 (Western)")

    private var videoUri: Uri? = null
    private var subUri: Uri? = null

    private lateinit var tvVideo: TextView
    private lateinit var tvSub: TextView
    private lateinit var tvCaps: TextView
    private lateinit var tvQ: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var etName: EditText
    private lateinit var etSize: EditText
    private lateinit var etOutline: EditText
    private lateinit var etFont: EditText
    private lateinit var rb265: RadioButton
    private lateinit var spPreset: Spinner
    private lateinit var spScale: Spinner
    private lateinit var spEnc: Spinner
    private lateinit var seekQ: SeekBar
    private lateinit var cbHw: CheckBox
    private lateinit var cbTest: CheckBox
    private lateinit var bar: ProgressBar
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
        }
        checkFfmpeg()
    }

    override fun onResume() {
        super.onResume()
        BurnState.listener = { runOnUiThread { refresh() } }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        BurnState.listener = null
    }

    // ---------------- UI ----------------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(28))
        }
        fun <T : View> add(v: T): T { root.addView(v); return v }
        fun label(t: String) = add(TextView(this).apply { text = t; textSize = 13f; setPadding(0, dp(14), 0, dp(2)) })
        fun spinner(items: List<String>, sel: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(sel)
        }
        fun field(hint: String, num: Boolean = false, def: String = "") = EditText(this).apply {
            this.hint = hint; setText(def); setSingleLine(true)
            if (num) inputType = InputType.TYPE_CLASS_NUMBER
        }

        add(TextView(this).apply { text = "Subtitle Burner"; textSize = 24f })
        tvCaps = add(TextView(this).apply { text = "Checking FFmpeg..."; textSize = 12f })

        label("Video")
        add(Button(this).apply { text = "Choose video"; setOnClickListener { pick(1) } })
        tvVideo = add(TextView(this).apply { text = "-" })

        label("Subtitle file (.srt / .ass / .vtt)")
        add(Button(this).apply { text = "Choose subtitle"; setOnClickListener { pick(2) } })
        tvSub = add(TextView(this).apply { text = "-" })

        label("Output name (saved to Movies/SubtitleBurner)")
        etName = add(field("name", def = "output"))

        label("Font size")
        etSize = add(field("28", num = true, def = "28"))
        label("Outline")
        etOutline = add(field("2", num = true, def = "2"))
        label("Font name (optional)")
        etFont = add(field("e.g. Noto Naskh Arabic"))

        label("Subtitle encoding")
        spEnc = add(spinner(encodings, 0))

        label("Video codec")
        val rb264 = RadioButton(this).apply { text = "H.264"; id = View.generateViewId() }
        rb265 = RadioButton(this).apply { text = "H.265 (HEVC)"; id = View.generateViewId() }
        add(RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(rb264); addView(rb265)
            check(rb264.id)
            setOnCheckedChangeListener { _, id -> seekQ.progress = (if (id == rb265.id) 26 else 23) - 16 }
        })

        label("Speed (slower = smaller file)")
        spPreset = add(spinner(presets, 2))
        label("Resolution")
        spScale = add(spinner(scales, 0))

        tvQ = label("Quality")
        seekQ = add(SeekBar(this).apply {
            max = 20; progress = 7
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    tvQ.text = "Quality: ${p + 16}   (lower = better quality, bigger file)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        tvQ.text = "Quality: 23   (lower = better quality, bigger file)"

        cbHw = add(CheckBox(this).apply { text = "Hardware encoding (much faster, bigger file)"; isChecked = true })
        cbTest = add(CheckBox(this).apply { text = "Test mode: only the first 2 minutes" })

        bar = add(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; setPadding(0, dp(16), 0, 0)
        })
        tvStatus = add(TextView(this).apply { text = "Ready" })

        val row = add(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL })
        btnStart = Button(this).apply { text = "Start"; setOnClickListener { start() } }
        btnCancel = Button(this).apply {
            text = "Cancel"; isEnabled = false
            setOnClickListener { FFmpegKit.cancel() }
        }
        row.addView(btnStart); row.addView(btnCancel)

        tvLog = add(TextView(this).apply { textSize = 11f; setTextIsSelectable(true) })
        return ScrollView(this).apply { addView(root) }
    }

    private fun refresh() {
        bar.progress = BurnState.percent
        tvStatus.text = BurnState.status
        tvLog.text = BurnState.log
        btnStart.isEnabled = !BurnState.running
        btnCancel.isEnabled = BurnState.running
    }

    private fun checkFfmpeg() {
        Thread {
            val msg = try {
                val filters = FFmpegKit.execute("-hide_banner -filters").output ?: ""
                val enc = FFmpegKit.execute("-hide_banner -encoders").output ?: ""
                fun ok(b: Boolean) = if (b) "OK" else "MISSING"
                "FFmpeg: subtitles ${ok(filters.contains(" subtitles "))}, " +
                    "x264 ${ok(enc.contains("libx264"))}, x265 ${ok(enc.contains("libx265"))}, " +
                    "hardware ${ok(enc.contains("h264_mediacodec"))}"
            } catch (t: Throwable) {
                "FFmpeg failed to load: ${t.message}"
            }
            runOnUiThread { tvCaps.text = msg }
        }.start()
    }

    // ---------------- file picking ----------------
    private fun pick(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (req == 1) "video/*" else "*/*"
        }
        startActivityForResult(i, req)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (ignored: Exception) {}
        val name = displayName(uri)
        if (requestCode == 1) {
            videoUri = uri
            tvVideo.text = name
            etName.setText(name.substringBeforeLast('.') + "_sub")
        } else {
            subUri = uri
            tvSub.text = name
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: "file"
        }
        return uri.lastPathSegment ?: "file"
    }

    // ---------------- start ----------------
    private fun start() {
        val v = videoUri
        val s = subUri
        if (v == null) { toast("Choose a video first"); return }
        if (s == null) { toast("Choose a subtitle file first"); return }
        val name = etName.text.toString().trim().removeSuffix(".mp4")
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (name.isEmpty()) { toast("Type an output name"); return }

        val i = Intent(this, BurnService::class.java).apply {
            putExtra(BurnService.X_VIDEO, v.toString())
            putExtra(BurnService.X_SUB, s.toString())
            putExtra(BurnService.X_NAME, name)
            putExtra(BurnService.X_SIZE, etSize.text.toString().toIntOrNull() ?: 28)
            putExtra(BurnService.X_OUTLINE, etOutline.text.toString().toIntOrNull() ?: 2)
            putExtra(BurnService.X_FONT, etFont.text.toString().trim())
            putExtra(BurnService.X_H265, rb265.isChecked)
            putExtra(BurnService.X_PRESET, presets[spPreset.selectedItemPosition])
            putExtra(BurnService.X_SCALE, scales[spScale.selectedItemPosition])
            putExtra(BurnService.X_CRF, seekQ.progress + 16)
            putExtra(BurnService.X_SUBENC, encodings[spEnc.selectedItemPosition])
            putExtra(BurnService.X_HW, cbHw.isChecked)
            putExtra(BurnService.X_TEST, cbTest.isChecked)
        }
        BurnState.begin()
        startForegroundService(i)
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
