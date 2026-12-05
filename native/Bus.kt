package com.livedub.live_dub_gemini

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.EventChannel

object Bus {
    @Volatile var running = false
    private var sink: EventChannel.EventSink? = null
    private val h = Handler(Looper.getMainLooper())

    fun attach(s: EventChannel.EventSink?) { sink = s }
    fun emit(m: Map<String, Any?>) { h.post { sink?.success(m) } }
    fun status(v: String) = emit(mapOf("t" to "status", "v" to v))
    fun warn(v: String) = emit(mapOf("t" to "warn", "v" to v))
    fun error(v: String) = emit(mapOf("t" to "error", "v" to v))
    fun state(r: Boolean) { running = r; emit(mapOf("t" to "state", "running" to r)) }
}
