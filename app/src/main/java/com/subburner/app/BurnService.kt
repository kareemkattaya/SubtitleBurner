package com.subburner.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow

/** Foreground service: keeps the encode alive while the screen is off / app is in background. */
class BurnService : Service() {

    companion object {
        const val X_VIDEO = "video"
        const val X_SUB = "sub"
        const val X_NAME = "name"
        const val X_SIZE = "size"
        const val X_OUTLINE = "outline"
        const val X_FONT = "font"
        const val X_H265 = "h265"
        const val X_PRESET = "preset"
        const val X_SCALE = "scale"
        const val X_CRF = "crf"
        const val X_SUBENC = "subenc"
        const val X_HW = "hw"
        const val X_TEST = "test"
        const val X_CONVERT = "convert"
        const val X_COPY = "copy"
        const val X_HWDEC = "hwdec"
        private const val CH = "burn"
        private const val NID = 1
    }

    private var wake: PowerManager.WakeLock? = null
    private val tail = ArrayDeque<String>()
    private val subLog = ArrayDeque<String>()
    private val subRe = Regex("(?i)libass|fontconfig|Parsed_subtitles|\\bfont|ass_|subtitle|Video:")
    private var lastUi = 0L
    private var subInfo = ""
    private var fontsDir = ""
    private var testStart = 0.0
    private var startMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH, "Subtitle burning", NotificationManager.IMPORTANCE_LOW)
        )
        // Must be called quickly after startForegroundService()
        startForeground(NID, notif("Starting...", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        if (intent == null || BurnState.running) {
            if (!BurnState.running) stopSelf()
            return START_NOT_STICKY
        }
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "subburner:job")
            .apply { acquire(8 * 60 * 60 * 1000L) }
        BurnState.begin()
        Thread { work(intent) }.start()
        return START_NOT_STICKY
    }

    private fun notif(text: String, pct: Int, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Subtitle Burner")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(ongoing)
        if (ongoing) b.setProgress(100, pct, pct == 0)
        return b.build()
    }

    private fun fmt(sec: Double): String {
        val s = sec.toLong().coerceAtLeast(0)
        return "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
    }

    // ---------------- main job ----------------
    private fun work(i: Intent) {
        try {
            val name = i.getStringExtra(X_NAME) ?: "output"
            val test = i.getBooleanExtra(X_TEST, false)
            val convert = i.getBooleanExtra(X_CONVERT, false)
            var subPath = ""
            if (!convert) {
                BurnState.update(0, "Setting up fonts...")
                fontsDir = prepareFonts()
                BurnState.update(0, "Reading subtitle...")
                subPath = prepareSub(Uri.parse(i.getStringExtra(X_SUB)), i.getStringExtra(X_SUBENC) ?: "Auto")
            }
            BurnState.update(0, "Opening video...")
            val videoUri = Uri.parse(i.getStringExtra(X_VIDEO))
            // A SAF parameter can only be opened once, so the probe and the real run each get their own.
            val probeArg = FFmpegKitConfig.getSafParameterForRead(this, videoUri)

            // Quick look at the video (codec + height) - guarded by a timeout so it can never block the job
            var vCodec = ""
            var vHeight = 0L
            val probe = Thread {
                try {
                    val info = FFprobeKit.getMediaInformation(probeArg).mediaInformation
                    val v = info?.streams?.firstOrNull { it.type == "video" }
                    vCodec = v?.codec ?: ""
                    vHeight = v?.height ?: 0L
                } catch (e: Throwable) {
                    // ignore: we simply fall back to defaults
                }
            }
            probe.start()
            probe.join(15000)
            if (vCodec.isNotEmpty()) addLog("Video: $vCodec, height $vHeight")
            val inArg = FFmpegKitConfig.getSafParameterForRead(this, videoUri)

            // Total length is read from FFmpeg's own log ("Duration: hh:mm:ss") - no separate probe step
            var total = if (test) 60.0 else 0.0
            var gotDuration = false
            val durRe = Regex("Duration:\\s*(\\d+):(\\d+):([\\d.]+)")

            val outFile = File(cacheDir, "out.mp4")
            outFile.delete()
            val args = buildArgs(i, inArg, subPath, outFile, test, vCodec, vHeight)
            BurnState.update(0, "Starting FFmpeg...")
            startMs = System.currentTimeMillis()
            lastUi = 0L

            FFmpegKit.executeWithArgumentsAsync(
                args.toTypedArray(),
                { session -> onDone(session, outFile, name) },
                { log ->
                    addLog(log.message)
                    if (!gotDuration) {
                        val m = durRe.find(log.message ?: "")
                        if (m != null) {
                            gotDuration = true
                            val d = m.groupValues[1].toDouble() * 3600 + m.groupValues[2].toDouble() * 60 +
                                m.groupValues[3].toDouble()
                            total = if (test) 60.0 else d
                        }
                    }
                },
                { st ->
                    val now = System.currentTimeMillis()
                    if (now - lastUi >= 1500) {
                        lastUi = now
                        val t = st.time.toDouble() / 1000.0
                        val sp = st.speed.toDouble()
                        val spStr = "%.2f".format(sp)
                        val elapsed = (now - startMs) / 1000.0
                        val pct = if (total > 0) (t / total * 100).toInt().coerceIn(0, 100) else 0
                        val msg: String
                        val brief: String
                        if (total > 0 && sp > 0) {
                            val remain = ((total - t) / sp).coerceAtLeast(0.0)
                            val endsAt = SimpleDateFormat("h:mm a", Locale.getDefault())
                                .format(Date(now + (remain * 1000).toLong()))
                            msg = "$pct%  \u2022  ${spStr}x\nElapsed ${fmt(elapsed)}  \u2022  ETA ${fmt(remain)}  \u2022  ends ~$endsAt"
                            brief = "$pct%  \u2022  ETA ${fmt(remain)}"
                        } else {
                            msg = "${fmt(t)} processed  \u2022  ${spStr}x\nElapsed ${fmt(elapsed)}"
                            brief = "${fmt(t)} processed"
                        }
                        BurnState.update(pct, msg)
                        getSystemService(NotificationManager::class.java).notify(NID, notif(brief, pct, true))
                    }
                }
            )
        } catch (e: Throwable) {
            addLog(e.toString())
            complete(false, "Failed: ${e.message}")
        }
    }

    private fun addLog(m: String?) {
        if (m == null) return
        for (line in m.trim().lines()) {
            if (line.isBlank()) continue
            tail.addLast(line)
            if (tail.size > 14) tail.removeFirst()
            if (subRe.containsMatchIn(line) && !line.startsWith("Subtitle file:")) {
                subLog.addLast(line)
                if (subLog.size > 20) subLog.removeFirst()
            }
        }
    }

    private fun buildArgs(
        i: Intent, inArg: String, subPath: String, out: File, test: Boolean, vCodec: String, vHeight: Long
    ): List<String> {
        val size = i.getIntExtra(X_SIZE, 28)
        val outline = i.getIntExtra(X_OUTLINE, 2)
        val font = i.getStringExtra(X_FONT) ?: ""
        val h265 = i.getBooleanExtra(X_H265, false)
        val hw = i.getBooleanExtra(X_HW, false)
        val crf = i.getIntExtra(X_CRF, 23)
        val preset = i.getStringExtra(X_PRESET) ?: "veryfast"
        val scaleH = when (i.getStringExtra(X_SCALE)) { "1080p" -> 1080; "720p" -> 720; "480p" -> 480; else -> 0 }

        // Android has no usable fontconfig here, so we ship a font and name it explicitly.
        val convert = i.getBooleanExtra(X_CONVERT, false)
        var vf = ""
        if (!convert) {
            val style = "FontSize=$size,Outline=$outline,FontName=" + (if (font.isNotBlank()) font else "DejaVu Sans")
            vf = "subtitles=$subPath:fontsdir=$fontsDir:force_style='$style'"
        }
        // Phone hardware encoders usually top out at 1080p, so "Original" is capped at 1080p in hardware mode.
        val copy = convert && i.getBooleanExtra(X_COPY, false)
        val hwDec = !copy && i.getBooleanExtra(X_HWDEC, false)
        val decoder = if (!hwDec) "" else when (vCodec) {
            "hevc" -> "hevc_mediacodec"
            "h264" -> "h264_mediacodec"
            else -> ""
        }
        val scaleF = when {
            copy -> ""
            scaleH > 0 -> "scale=-2:$scaleH"
            hw && (vHeight <= 0L || vHeight > 1080L) -> "scale=-2:'min(ih,1080)'"
            else -> ""
        }
        if (scaleF.isNotEmpty()) vf = if (vf.isEmpty()) scaleF else "$scaleF,$vf"

        val a = mutableListOf("-hide_banner", "-y")
        if (decoder.isNotEmpty()) a += listOf("-c:v", decoder)   // hardware decoding
        a += listOf("-i", inArg)
        if (vf.isNotEmpty()) a += listOf("-vf", vf)
        a += "-sn"
        if (copy) {
            // No re-encode: only the audio is converted, so this takes minutes instead of hours
            a += listOf("-c:v", "copy")
            if (vCodec == "hevc") a += listOf("-tag:v", "hvc1")
        } else if (hw) {
            // Hardware encoder has no CRF, so map the quality slider to a bitrate
            val kbps = (6000 * 0.9.pow((crf - 16).toDouble())).toInt().coerceAtLeast(500)
            a += listOf("-c:v", if (h265) "hevc_mediacodec" else "h264_mediacodec", "-b:v", "${kbps}k", "-g", "60")
        } else {
            a += listOf("-c:v", if (h265) "libx265" else "libx264", "-preset", preset, "-crf", crf.toString(),
                "-pix_fmt", "yuv420p")
            if (h265) a += listOf("-x265-params", "log-level=error")
        }
        if (h265 && !copy) a += listOf("-tag:v", "hvc1")
        a += listOf("-c:a", "aac", "-b:a", "192k", "-ac", "2", "-movflags", "+faststart")
        if (test) a += listOf("-ss", testStart.toString(), "-t", "60")
        a += out.absolutePath
        return a
    }

    /** Copies the bundled fonts (assets/fonts) into app cache so libass can read them. */
    private fun prepareFonts(): String {
        val dir = File(cacheDir, "fonts")
        dir.mkdirs()
        for (n in assets.list("fonts") ?: emptyArray()) {
            if (!n.endsWith(".ttf", true) && !n.endsWith(".otf", true)) continue
            val f = File(dir, n)
            if (!f.exists()) assets.open("fonts/$n").use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        }
        return dir.absolutePath
    }

    /** Copies the subtitle into app cache as UTF-8 (fixes Arabic subtitles saved in old encodings). */
    private fun prepareSub(uri: Uri, choice: String): String {
        val raw = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val text: String = when (choice) {
            "UTF-8" -> String(raw, Charsets.UTF_8)
            "Windows-1256 (Arabic)" -> String(raw, Charset.forName("windows-1256"))
            "Windows-1252 (Western)" -> String(raw, Charset.forName("windows-1252"))
            else -> {
                if (raw.size >= 2 && ((raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) ||
                            (raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()))
                ) {
                    String(raw, Charsets.UTF_16)
                } else {
                    try {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(raw)).toString()
                    } catch (e: Exception) {
                        String(raw, Charset.forName("windows-1256"))
                    }
                }
            }
        }.removePrefix("\uFEFF")

        var dn = ""
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) dn = c.getString(0) ?: ""
        }
        val ext = dn.substringAfterLast('.', "srt").lowercase().let {
            if (it in listOf("srt", "ass", "ssa", "vtt")) it else "srt"
        }
        val f = File(cacheDir, "sub.$ext")
        f.writeText(text, Charsets.UTF_8)
        val cues = Regex("-->").findAll(text).count()
        val first = Regex("(\\d+:\\d+:\\d+[,.]\\d+)\\s*-->").find(text)?.groupValues?.get(1) ?: "none"
        first.split(":", ",", ".").takeIf { it.size >= 3 }?.let {
            testStart = maxOf(0.0, (it[0].toIntOrNull() ?: 0) * 3600.0 + (it[1].toIntOrNull() ?: 0) * 60.0 +
                (it[2].toIntOrNull() ?: 0) - 3.0)
        }
        subInfo = "Subtitle file: ${text.length} chars, $cues cues, first cue at $first"
        return f.absolutePath
    }

    private fun onDone(session: FFmpegSession, outFile: File, name: String) {
        val rc = session.returnCode
        try {
            when {
                ReturnCode.isSuccess(rc) -> {
                    save(outFile, name)
                    complete(true, "Done! Saved in Movies/SubtitleBurner/$name.mp4")
                }
                ReturnCode.isCancel(rc) -> complete(false, "Cancelled")
                else -> complete(false, "Failed (code ${rc?.value}) - see log below")
            }
        } catch (e: Exception) {
            addLog(e.toString())
            complete(false, "Saving failed: ${e.message}")
        } finally {
            outFile.delete()
            cacheDir.listFiles()?.filter { it.name.startsWith("sub.") }?.forEach { it.delete() }
        }
    }

    private fun save(f: File, name: String) {
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SubtitleBurner")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)
            ?: throw IllegalStateException("Could not create output file")
        contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        v.clear()
        v.put(MediaStore.Video.Media.IS_PENDING, 0)
        contentResolver.update(uri, v, null, null)
    }

    private fun complete(ok: Boolean, msg: String) {
        val diag = listOf(subInfo) + subLog + (if (ok) emptyList<String>() else tail.toList())
        BurnState.end(ok, msg, diag.filter { it.isNotBlank() }.joinToString("\n"))
        try { wake?.release() } catch (ignored: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).notify(NID + 1, notif(msg, 100, false))
        stopSelf()
    }
}
