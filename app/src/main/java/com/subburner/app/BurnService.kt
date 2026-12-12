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
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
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
        private const val CH = "burn"
        private const val NID = 1
    }

    private var wake: PowerManager.WakeLock? = null
    private val tail = ArrayDeque<String>()
    private var lastPct = -1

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
            .setSmallIcon(android.R.drawable.ic_media_play)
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
            BurnState.update(0, "Setting up fonts...")
            FFmpegKitConfig.setFontDirectoryList(this, listOf("/system/fonts"), null)

            val name = i.getStringExtra(X_NAME) ?: "output"
            val test = i.getBooleanExtra(X_TEST, false)
            BurnState.update(0, "Reading subtitle...")
            val subPath = prepareSub(Uri.parse(i.getStringExtra(X_SUB)), i.getStringExtra(X_SUBENC) ?: "Auto")
            BurnState.update(0, "Opening video...")
            val inArg = FFmpegKitConfig.getSafParameterForRead(this, Uri.parse(i.getStringExtra(X_VIDEO)))

            // Total length is read from FFmpeg's own log ("Duration: hh:mm:ss") - no separate probe step
            var total = if (test) 120.0 else 0.0
            var gotDuration = false
            val durRe = Regex("Duration:\\s*(\\d+):(\\d+):([\\d.]+)")

            val outFile = File(cacheDir, "out.mp4")
            outFile.delete()
            val args = buildArgs(i, inArg, subPath, outFile, test)
            BurnState.update(0, "Starting FFmpeg...")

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
                            total = if (test) minOf(d, 120.0) else d
                        }
                    }
                },
                { st ->
                    val t = st.time.toDouble() / 1000.0
                    val sp = st.speed.toDouble()
                    val spStr = "%.2f".format(sp)
                    val pct = if (total > 0) (t / total * 100).toInt().coerceIn(0, 100) else 0
                    val key = if (total > 0) pct else (t / 10).toInt()
                    if (key != lastPct) {
                        lastPct = key
                        val eta = if (sp > 0 && total > 0) "  ETA " + fmt((total - t) / sp) else ""
                        val msg = if (total > 0) "$pct%  speed ${spStr}x$eta" else "${fmt(t)} done  speed ${spStr}x"
                        BurnState.update(pct, msg)
                        getSystemService(NotificationManager::class.java).notify(NID, notif(msg, pct, true))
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
        }
    }

    private fun buildArgs(i: Intent, inArg: String, subPath: String, out: File, test: Boolean): List<String> {
        val size = i.getIntExtra(X_SIZE, 28)
        val outline = i.getIntExtra(X_OUTLINE, 2)
        val font = i.getStringExtra(X_FONT) ?: ""
        val h265 = i.getBooleanExtra(X_H265, false)
        val hw = i.getBooleanExtra(X_HW, false)
        val crf = i.getIntExtra(X_CRF, 23)
        val preset = i.getStringExtra(X_PRESET) ?: "veryfast"
        val scaleH = when (i.getStringExtra(X_SCALE)) { "1080p" -> 1080; "720p" -> 720; "480p" -> 480; else -> 0 }

        var style = "FontSize=$size,Outline=$outline"
        if (font.isNotBlank()) style += ",FontName=$font"
        var vf = "subtitles=$subPath:force_style='$style'"
        if (scaleH > 0) vf = "scale=-2:$scaleH,$vf"

        val a = mutableListOf("-hide_banner", "-y", "-i", inArg, "-vf", vf, "-sn")
        if (hw) {
            // Hardware encoder has no CRF, so map the quality slider to a bitrate
            val kbps = (6000 * 0.9.pow((crf - 16).toDouble())).toInt().coerceAtLeast(500)
            a += listOf("-c:v", if (h265) "hevc_mediacodec" else "h264_mediacodec", "-b:v", "${kbps}k")
        } else {
            a += listOf("-c:v", if (h265) "libx265" else "libx264", "-preset", preset, "-crf", crf.toString(),
                "-pix_fmt", "yuv420p")
            if (h265) a += listOf("-x265-params", "log-level=error")
        }
        if (h265) a += listOf("-tag:v", "hvc1")
        a += listOf("-c:a", "aac", "-b:a", "192k", "-ac", "2", "-movflags", "+faststart")
        if (test) a += listOf("-t", "120")
        a += out.absolutePath
        return a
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
        BurnState.end(ok, msg, if (ok) "" else tail.joinToString("\n"))
        try { wake?.release() } catch (ignored: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).notify(NID + 1, notif(msg, 100, false))
        stopSelf()
    }
}
