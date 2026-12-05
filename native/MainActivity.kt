package com.livedub.live_dub_gemini

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private var cfg = "{}"
    private var asked = false

    override fun configureFlutterEngine(fe: FlutterEngine) {
        super.configureFlutterEngine(fe)
        EventChannel(fe.dartExecutor.binaryMessenger, "live_dub/ev").setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(a: Any?, s: EventChannel.EventSink?) { Bus.attach(s) }
                override fun onCancel(a: Any?) { Bus.attach(null) }
            })
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        MethodChannel(fe.dartExecutor.binaryMessenger, "live_dub/ctl").setMethodCallHandler { c, r ->
            when (c.method) {
                "loadPrefs" -> r.success(prefs.getString("json", null))
                "savePrefs" -> {
                    prefs.edit().putString("json", c.arguments as String).apply()
                    r.success(null)
                }
                "listModels" -> {
                    val key = c.arguments as String
                    Thread {
                        try {
                            val l = Gemini.listModels(key)
                            runOnUiThread { r.success(l) }
                        } catch (e: Gemini.HttpEx) {
                            runOnUiThread { r.error("list", Gemini.errMsg(e.body), null) }
                        } catch (e: Exception) {
                            runOnUiThread { r.error("list", "تعذّر الاتصال. تأكد من الإنترنت.", null) }
                        }
                    }.start()
                }
                "start" -> {
                    cfg = c.arguments as String
                    asked = false
                    begin()
                    r.success(null)
                }
                "stop" -> {
                    startService(Intent(this, CaptureService::class.java).setAction("STOP"))
                    r.success(null)
                }
                "isRunning" -> r.success(Bus.running)
                "hasOverlay" -> r.success(Settings.canDrawOverlays(this))
                "requestOverlay" -> {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    r.success(null)
                }
                else -> r.notImplemented()
            }
        }
    }

    private fun begin() {
        val needAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        val needNotif = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if ((needAudio || needNotif) && !asked) {
            asked = true
            val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(p.toTypedArray(), 10)
            return
        }
        if (needAudio) {
            Bus.error("صلاحية تسجيل الصوت مطلوبة لالتقاط صوت الجهاز")
            Bus.state(false)
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 11)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 10) begin()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 11) return
        if (res == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", res).putExtra("data", data).putExtra("cfg", cfg)
            startForegroundService(i)
        } else {
            Bus.error("لم يتم منح إذن التقاط الصوت")
            Bus.state(false)
        }
    }
}
