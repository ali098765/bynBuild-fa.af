package com.livedub.live_dub_gemini

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

class Cfg(j: JSONObject) {
    val keys: List<String> = j.optString("keys").split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
    val model: String = j.optString("model").trim().ifEmpty { "gemini-3.5-flash" }
    val fallback: String = j.optString("fallback").trim()
    val dialect: String = j.optString("dialect", "fusha")
    val gain: Float = j.optDouble("gain", 12.0).toFloat().coerceAtLeast(1f)
    val chunk: Float = j.optDouble("chunk", 8.0).toFloat().coerceIn(3f, 15f)
    val overlay: Boolean = j.optBoolean("overlay", false)
    val font: Float = j.optDouble("font", 18.0).toFloat()
    val showOrig: Boolean = j.optBoolean("showOrig", true)
    val extra: String = j.optString("extra").trim()
}

class CaptureService : Service() {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var active = false
    private var projection: MediaProjection? = null
    private var worker: Thread? = null
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var wm: WindowManager? = null
    private var box: LinearLayout? = null
    private var trView: TextView? = null
    private var srcView: TextView? = null
    private val lines = ArrayList<String>()
    private var nextId = 0

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == "STOP") { stopAll(); return START_NOT_STICKY }
        if (i == null || active) return START_NOT_STICKY
        active = true
        val code = i.getIntExtra("code", 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            i.getParcelableExtra("data", Intent::class.java) else i.getParcelableExtra<Intent>("data")
        startFg()
        val cfg = try { Cfg(JSONObject(i.getStringExtra("cfg") ?: "{}")) } catch (e: Exception) { null }
        if (cfg == null || cfg.keys.isEmpty()) { fail("لا يوجد مفتاح Gemini"); return START_NOT_STICKY }
        if (data == null) { fail("بيانات الإذن مفقودة"); return START_NOT_STICKY }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(code, data)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { active = false }
            }, ui)
            projection = p
        } catch (e: Exception) { fail("تعذّر بدء الالتقاط"); return START_NOT_STICKY }
        if (cfg.overlay && Settings.canDrawOverlays(this)) ui.post { buildOverlay(cfg) }
        worker = Thread { work(cfg) }.also { it.start() }
        return START_NOT_STICKY
    }

    private fun fail(msg: String) {
        Bus.error(msg); Bus.state(false)
        active = false
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    private fun stopAll() {
        active = false
        if (worker == null) { Bus.state(false); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }

    @Suppress("DEPRECATION")
    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", "الترجمة المباشرة", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1,
            Intent(this, CaptureService::class.java).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "cap")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("جارٍ الترجمة")
            .setContentText("يلتقط صوت الجهاز ويترجمه عبر Gemini")
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "إيقاف", stop)
            .setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size)
        h.put("WAVE".toByteArray()); h.put("fmt ".toByteArray())
        h.putInt(16); h.putShort(1.toShort()); h.putShort(1.toShort())
        h.putInt(16000); h.putInt(32000); h.putShort(2.toShort()); h.putShort(16.toShort())
        h.put("data".toByteArray()); h.putInt(pcm.size)
        return h.array() + pcm
    }

    private fun enqueue(w: ByteArray) {
        queue.offer(w)
        while (queue.size > 10) { queue.poll(); Bus.warn("الإنترنت بطيء: تم تخطي جزء من الصوت") }
    }

    @SuppressLint("MissingPermission")
    private fun work(c: Cfg) {
        var ar: AudioRecord? = null
        try {
            val pc = AudioPlaybackCaptureConfiguration.Builder(projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            ar = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(min * 2, 32000))
                .setAudioPlaybackCaptureConfig(pc).build()
            if (ar.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("تعذّر تهيئة التقاط الصوت")
            Thread { send(c) }.start()
            ar.startRecording()
            Bus.state(true)
            Bus.status("يستمع ويترجم…")

            val buf = ShortArray(3200)
            val bytes = ByteArray(6400)
            val out = ByteArrayOutputStream()
            var gain = 1f
            var samples = 0
            var avg = -1.0
            var peak = 0
            while (active) {
                val n = ar.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                var sum = 0.0
                for (k in 0 until n) {
                    val s = buf[k].toInt()
                    sum += s.toDouble() * s
                    val a = if (s < 0) -s else s
                    if (a > peak) peak = a
                }
                val rms = sqrt(sum / n)
                avg = if (avg < 0) rms else avg * 0.9 + rms * 0.1
                val want = (3000.0 / (rms + 1.0)).coerceIn(1.0, c.gain.toDouble()).toFloat()
                gain += (want - gain) * (if (want < gain) 0.5f else 0.1f)
                for (k in 0 until n) {
                    val v = (buf[k] * gain).toInt().coerceIn(-32768, 32767)
                    bytes[2 * k] = (v and 0xff).toByte()
                    bytes[2 * k + 1] = ((v shr 8) and 0xff).toByte()
                }
                out.write(bytes, 0, n * 2)
                samples += n
                val sec = samples / 16000f
                val quiet = rms < maxOf(100.0, avg * 0.3)
                if ((sec >= c.chunk && quiet) || sec >= c.chunk + 3f) {
                    if (peak >= 20) enqueue(wav(out.toByteArray()))
                    out.reset(); samples = 0; peak = 0
                }
            }
        } catch (e: Throwable) {
            val cause = e.cause
            Bus.error("حدث خطأ: " + e.javaClass.simpleName + " - " + (e.message ?: "") +
                (if (cause != null) " | " + cause.javaClass.simpleName + ": " + (cause.message ?: "") else ""))
        } finally {
            active = false
            try { ar?.stop() } catch (_: Exception) { }
            try { ar?.release() } catch (_: Exception) { }
            try { projection?.stop() } catch (_: Exception) { }
            Bus.state(false)
            ui.post { removeOverlay(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
    }

    private fun dialectName(d: String) = when (d) {
        "iraqi" -> "Iraqi Arabic dialect (colloquial, Baghdad style), written in Arabic script"
        "egyptian" -> "Egyptian Arabic dialect (colloquial), written in Arabic script"
        "gulf" -> "Gulf (Khaleeji) Arabic dialect, written in Arabic script"
        "levantine" -> "Levantine (Shami) Arabic dialect, written in Arabic script"
        "moroccan" -> "Moroccan Arabic (Darija), written in Arabic script"
        else -> "Modern Standard Arabic (Fusha)"
    }

    private fun prompt(c: Cfg, prev: String): String {
        val sb = StringBuilder()
        sb.append("You are a real-time subtitle translator. The audio clip was captured from a phone's system audio (video, stream, game, call, etc.).\n")
        sb.append("1. Detect the spoken language automatically. It can be any language and can change between clips.\n")
        sb.append("2. Transcribe ALL speech faithfully in its original language and script, including very quiet speech, whispers, background voices and sung lyrics. Never skip or summarize anything.\n")
        sb.append("3. Translate everything into ").append(dialectName(c.dialect))
        sb.append(". Be natural, complete and faithful. Keep proper names. Do not censor. Do not add comments or notes.\n")
        sb.append("The clip may begin or end in the middle of a sentence; handle only what is audible in this clip.\n")
        sb.append("If there is no human speech at all, return empty strings.\n")
        if (prev.isNotEmpty()) sb.append("Previous subtitle, for context only (never repeat it): ").append(prev).append("\n")
        if (c.extra.isNotEmpty()) sb.append("Extra instructions from the user: ").append(c.extra).append("\n")
        sb.append("Return JSON with: language (English name of the detected language), original, translation.")
        return sb.toString()
    }

    private fun sleepMs(ms: Long) {
        var t = 0L
        while (active && t < ms) { try { Thread.sleep(100) } catch (_: InterruptedException) { } ; t += 100 }
    }

    private fun send(c: Cfg) {
        var ki = 0
        var fbUntil = 0L
        var prev = ""
        while (active) {
            val w = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
            var done = false
            var attempt = 0
            var keyFails = 0
            while (!done && active && attempt < 6) {
                attempt++
                val now = System.currentTimeMillis()
                val useFb = now < fbUntil && c.fallback.isNotEmpty()
                val model = if (useFb) c.fallback else c.model
                val key = c.keys[ki % c.keys.size]
                try {
                    val r = Gemini.translate(key, model, w, prompt(c, prev))
                    done = true
                    if (!active) return
                    if (r != null) {
                        val o = r.optString("original").trim()
                        val t = r.optString("translation").trim()
                        val lang = r.optString("language").trim()
                        if (o.isNotEmpty() || t.isNotEmpty()) {
                            prev = t.take(200)
                            Bus.emit(mapOf("t" to "item", "id" to nextId++, "lang" to lang, "src" to o, "tr" to t))
                            ui.post { addOverlay(t, o, lang) }
                        }
                    }
                } catch (e: Gemini.HttpEx) {
                    when (e.code) {
                        429 -> {
                            ki++; keyFails++
                            if (keyFails >= c.keys.size) {
                                keyFails = 0
                                if (c.fallback.isNotEmpty() && !useFb) fbUntil = now + 60000
                                Bus.warn("تجاوز حد الطلبات، أبدّل النموذج وأنتظر…")
                                sleepMs(2000L * attempt)
                            } else Bus.warn("حد الطلبات: تبديل المفتاح…")
                        }
                        401, 403 -> {
                            ki++; keyFails++
                            Bus.warn("المفتاح غير صالح أو ممنوع: " + Gemini.errMsg(e.body))
                            if (keyFails >= c.keys.size) done = true
                            sleepMs(2000)
                        }
                        400 -> {
                            if (e.body.contains("API key") || e.body.contains("API_KEY")) {
                                ki++; keyFails++
                                Bus.warn("مفتاح Gemini غير صالح")
                                if (keyFails >= c.keys.size) done = true
                            } else {
                                Bus.warn("طلب مرفوض: " + Gemini.errMsg(e.body))
                                done = true
                            }
                            sleepMs(2000)
                        }
                        404 -> {
                            Bus.warn("النموذج غير موجود: " + model)
                            if (!useFb && c.fallback.isNotEmpty()) fbUntil = now + 300000 else done = true
                            sleepMs(1500)
                        }
                        else -> {
                            Bus.warn("خطأ من Gemini (" + e.code + ")، أعيد المحاولة…")
                            sleepMs(2000L * attempt)
                        }
                    }
                } catch (e: IOException) {
                    Bus.warn("لا يوجد اتصال بالإنترنت، أعيد المحاولة…")
                    sleepMs(3000)
                } catch (e: Exception) {
                    Bus.warn("خطأ: " + (e.message ?: e.javaClass.simpleName))
                    sleepMs(2000)
                }
            }
        }
    }

    private fun addOverlay(t: String, o: String, lang: String) {
        if (t.isNotEmpty()) {
            lines.add(t)
            if (lines.size > 2) lines.removeAt(0)
            trView?.text = lines.joinToString("\n")
        }
        srcView?.text = if (lang.isNotEmpty()) "[" + lang + "] " + o else o
    }

    private fun buildOverlay(c: Cfg) {
        val dm = resources.displayMetrics
        val d = dm.density
        val w = getSystemService(WINDOW_SERVICE) as WindowManager
        wm = w
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
            background = GradientDrawable().apply { setColor(0xD9101418.toInt()); cornerRadius = 16 * d }
        }
        val close = TextView(this).apply {
            text = "✕"; setTextColor(Color.LTGRAY); textSize = 16f
            gravity = Gravity.END
            setOnClickListener { stopAll() }
        }
        val t = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = c.font
            textDirection = View.TEXT_DIRECTION_RTL
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        val s = TextView(this).apply {
            setTextColor(0xFFAAAAAA.toInt()); textSize = (c.font * 0.7f).coerceAtLeast(10f)
            textDirection = View.TEXT_DIRECTION_LTR
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            visibility = if (c.showOrig) View.VISIBLE else View.GONE
        }
        ll.addView(close); ll.addView(t); ll.addView(s)
        val lp = WindowManager.LayoutParams(
            (dm.widthPixels * 0.92).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.LEFT
        lp.x = (dm.widthPixels * 0.04).toInt()
        lp.y = (dm.heightPixels * 0.68).toInt()
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
        ll.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; true }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = ox + (e.rawX - sx).toInt(); lp.y = oy + (e.rawY - sy).toInt()
                    try { w.updateViewLayout(ll, lp) } catch (_: Exception) { }
                    true
                }
                else -> false
            }
        }
        try {
            w.addView(ll, lp)
            box = ll; trView = t; srcView = s
        } catch (_: Exception) { }
    }

    private fun removeOverlay() {
        box?.let { try { wm?.removeView(it) } catch (_: Exception) { } }
        box = null; trView = null; srcView = null
    }

    override fun onDestroy() {
        active = false
        removeOverlay()
        super.onDestroy()
    }
}
